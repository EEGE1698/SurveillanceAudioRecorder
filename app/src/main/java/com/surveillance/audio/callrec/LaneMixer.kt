package com.surveillance.audio.callrec

/**
 * 把 scrcpy 封包的 PTS 對齊成「連續的樣本位置」（純 Kotlin，可在 JVM 單元測試）。
 *
 * 為什麼需要：VOICE_* 來源在沒有聲音時，AudioRecord.read() 可能直接阻塞、整段不送資料
 * （不是送全零）。若只把收到的封包串起來，靜默期間會被「吃掉」，
 * 後面的聲音整個往前提——錄成的檔案比實際通話短、而且上下行兩條來源互相錯位。
 * scrcpy 官方文件也因此建議通話音訊用 AAC（封包自帶時間戳）而不是直接串 raw；
 * 我們用 raw 是為了在 App 端自己控制時間軸，所以補缺口這件事就落在這裡。
 *
 * 規則：
 *  - 同一條 lane 內以「樣本數」為主、PTS 為輔：PTS 只用來偵測**大缺口**。
 *    AudioRecord.getTimestamp 的值對應的不是這一包的起點，會有數十毫秒的抖動，
 *    若每包都依 PTS 重新定位，就會每包插入／丟棄幾個樣本而產生喀喀聲。
 *  - 缺口 ≥ gapThresholdUs：位置往前跳，被跳過的區段由混音器視為靜音（不實際配置零陣列，
 *    所以一小時的靜默不會吃掉記憶體）。
 *  - PTS 大幅倒退（時鐘跳變）：重設錨點，不丟資料。
 *  - 時間軸原點（originUs）之前的資料丟棄（例如響鈴階段預先啟動而錄到的環境音）。
 */
private const val MAX_REL_US = 10_000_000_000_000L

/**
 * 向負無限大取整的除法（除數必須為正）。
 * Math.floorDiv(long,long) 是 API 24 才有；Android 4.4 沒有，
 * 這裡自備一份純 Kotlin 版，不靠建置工具把它「補」進去。
 */
internal fun floorDivPos(a: Long, b: Long): Long {
    val q = a / b
    return if (a % b < 0L) q - 1L else q
}

class PtsAligner(
    private val sampleRate: Int,
    private val frameBytes: Int,
    private val originUs: Long,
    private val sink: Sink,
    private val gapThresholdUs: Long = 120_000L,
    private val resyncBackUs: Long = 4_000_000L
) {
    interface Sink {
        /** frameIndex：第一個樣本框在共用時間軸上的絕對位置（原點 = 0）。呼叫順序即位置遞增順序。 */
        fun onFrames(frameIndex: Long, data: ByteArray, off: Int, len: Int)
    }

    private var nextIdx = Long.MIN_VALUE

    var gaps = 0
        private set
    var resyncs = 0
        private set
    var trimmedFrames = 0L
        private set
    var totalFrames = 0L
        private set
    var skippedFrames = 0L
        private set

    private fun idxOf(ptsUs: Long): Long {
        // 夾住相對時間，避免來源給出離譜的 PTS 時乘法溢位（約 115 天，遠大於任何真實通話）
        val rel = (ptsUs - originUs).coerceIn(-MAX_REL_US, MAX_REL_US)
        return floorDivPos(rel * sampleRate + 500_000L, 1_000_000L)
    }

    fun push(ptsUs: Long, data: ByteArray, off: Int, len: Int) {
        var frames = len / frameBytes
        if (frames <= 0) return
        var o = off
        val target = idxOf(ptsUs)
        if (nextIdx == Long.MIN_VALUE) {
            nextIdx = target
        } else {
            val diff = target - nextIdx
            val diffUs = diff * 1_000_000L / sampleRate
            if (diffUs >= gapThresholdUs) {
                gaps++
                skippedFrames += diff
                nextIdx = target
            } else if (-diffUs >= resyncBackUs) {
                resyncs++
                nextIdx = target
            }
        }
        if (nextIdx < 0) {
            val drop = minOf(-nextIdx, frames.toLong()).toInt()
            o += drop * frameBytes
            frames -= drop
            nextIdx += drop
            trimmedFrames += drop
        }
        if (frames > 0) {
            sink.onFrames(nextIdx, data, o, frames * frameBytes)
            nextIdx += frames
            totalFrames += frames
        }
    }
}

/**
 * 時間驅動的多來源混音器（單聲道 16-bit 小端）。
 *
 * 每條 lane 有一個以「絕對位置」索引的環形緩衝：資料依 PtsAligner 給的位置寫入，
 * 沒寫到的位置就是 0；輸出端依牆鐘（單調時鐘）決定「現在該輸出到哪」，
 * 把所有 lane 同一位置的樣本相加（限幅）。讀過的位置立刻清零，所以環繞回來的舊資料不會重播。
 *
 * 這樣的好處：
 *  - 某條 lane 整段沒有資料（例如對方沒說話、下行來源阻塞）也不會卡住輸出——該 lane 就是靜音；
 *  - 單一來源與雙來源走同一條路徑，不需要分支；
 *  - 輸出長度永遠與通話實際時間一致。
 *
 * latencyUs：輸出落後牆鐘多少。要大於「擷取 → Binder → 這裡」的延遲，否則資料會晚到而被丟掉。
 * 晚到（位置早於已輸出位置）與過早（超出緩衝容量）的資料都會被丟棄並計數，供診斷。
 */
class LaneMixer(
    private val sampleRate: Int,
    val lanes: Int,
    private val originUs: Long,
    private val latencyUs: Long = 300_000L,
    capacitySeconds: Int = 8
) {
    private val cap = sampleRate * capacitySeconds
    private val rings = Array(lanes) { ShortArray(cap) }
    private var readIdx = 0L
    private val block = ByteArray(2 * BLOCK_FRAMES)

    val lateFrames = LongArray(lanes)
    val earlyFrames = LongArray(lanes)
    val writtenFrames = LongArray(lanes)
    var outputFrames = 0L
        private set

    fun frameAt(us: Long): Long = floorDivPos((us - originUs) * sampleRate, 1_000_000L)

    /** 單聲道 16-bit 小端資料。frames 為樣本數。 */
    @Synchronized
    fun write(lane: Int, frameIndex: Long, mono: ByteArray, off: Int, frames: Int) {
        if (lane !in 0 until lanes || frames <= 0) return
        var skip = 0
        if (frameIndex < readIdx) {
            val late = minOf(readIdx - frameIndex, frames.toLong()).toInt()
            lateFrames[lane] += late.toLong()
            skip = late
        }
        var n = frames - skip
        if (n <= 0) return
        val startIdx = frameIndex + skip
        val limit = readIdx + cap
        if (startIdx >= limit) { earlyFrames[lane] += n.toLong(); return }
        if (startIdx + n > limit) {
            val over = (startIdx + n - limit).toInt()
            earlyFrames[lane] += over.toLong()
            n -= over
        }
        val ring = rings[lane]
        var pos = (startIdx % cap).toInt()
        var p = off + skip * 2
        for (k in 0 until n) {
            ring[pos] = PcmConvert.s16(mono, p).toShort()
            p += 2
            pos++
            if (pos == cap) pos = 0
        }
        writtenFrames[lane] += n.toLong()
    }

    /**
     * 輸出到 nowUs − latency（flush=true 則到 nowUs 為止，用於通話結束）。
     * 輸出以多次 sink 呼叫交付，每次最多 BLOCK_FRAMES 個樣本框。
     */
    @Synchronized
    fun drain(nowUs: Long, flush: Boolean, sink: (ByteArray, Int) -> Unit) {
        val target = frameAt(if (flush) nowUs else nowUs - latencyUs)
        while (readIdx < target) {
            val n = minOf(target - readIdx, BLOCK_FRAMES.toLong()).toInt()
            var pos = (readIdx % cap).toInt()
            var o = 0
            for (k in 0 until n) {
                var sum = 0
                for (l in 0 until lanes) {
                    val r = rings[l]
                    sum += r[pos].toInt()
                    r[pos] = 0
                }
                PcmConvert.put16(block, o, PcmConvert.clip16(sum))
                o += 2
                pos++
                if (pos == cap) pos = 0
            }
            readIdx += n
            outputFrames += n
            sink(block, o)
        }
    }

    companion object {
        const val BLOCK_FRAMES = 2048
    }
}
