package com.surveillance.audio.callrec

/**
 * 通話混音管線（純 Kotlin，可在 JVM 單元測試）：
 *
 *   helper 通道封包（單聲道 48kHz，含 PTS）
 *     → PtsAligner（依 PTS 補缺口、丟棄原點之前的資料）
 *     → LaneMixer（時間驅動、多通道相加）
 *     → Output（單聲道 PCM 區塊＋該區塊在通話時間軸上的 PTS）
 *
 * 輸出由 [pump] 依牆鐘推進，與資料有沒有到達無關——對方沒說話、某條通道整段沒資料，
 * 輸出長度仍與通話實際時間一致（沒資料的位置就是靜音）。
 *
 * 通道數固定為建立時的 laneCount（取各方案中最多的通道數）；方案切換時用到的通道少於上限，
 * 沒用到的通道恆為靜音。方案切換不重建管線，所以同一通電話始終是同一條連續時間軸。
 *
 * 執行緒：onFrames 來自 Binder 執行緒，pump 來自控制器執行緒，兩者以同一把鎖串接。
 */
class CallPipeline(
    val laneCount: Int,
    private val originUs: Long,
    private val sampleRate: Int = Scrcpy.SAMPLE_RATE,
    latencyUs: Long = 800_000L,
    private val out: Output,
    private val onPeak: ((lane: Int, peak: Float) -> Unit)? = null
) {
    interface Output {
        /** data 只在呼叫期間有效。ptsUs 為此區塊第一個樣本在通話時間軸上的位置（微秒）。 */
        fun onPcm(data: ByteArray, len: Int, ptsUs: Long)
    }

    private val lock = Any()
    private val mixer = LaneMixer(sampleRate, laneCount, originUs, latencyUs)
    private val aligners = Array(laneCount) { lane ->
        PtsAligner(sampleRate, 2, originUs, object : PtsAligner.Sink {
            override fun onFrames(frameIndex: Long, data: ByteArray, off: Int, len: Int) {
                mixer.write(lane, frameIndex, data, off, len / 2)
            }
        })
    }

    private var emittedFrames = 0L

    /** 每條通道收到的樣本數與最近一次峰值，供診斷。 */
    val receivedFrames = LongArray(laneCount)
    val lastPeak = FloatArray(laneCount)

    val outputFrames: Long get() = synchronized(lock) { emittedFrames }
    val outputMs: Long get() = synchronized(lock) { emittedFrames * 1000L / sampleRate }

    /** 單聲道 16-bit 小端。 */
    fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int) {
        if (lane !in 0 until laneCount || len < 2) return
        val peak = PcmConvert.peak(mono, off, len)
        synchronized(lock) {
            receivedFrames[lane] += (len / 2).toLong()
            lastPeak[lane] = peak
            aligners[lane].push(ptsUs, mono, off, len)
        }
        try { onPeak?.invoke(lane, peak) } catch (_: Throwable) {}
    }

    /** 把到 nowUs − 延遲 為止的混音交給 Output；flush = true 則輸出到 nowUs（通話結束）。 */
    fun pump(nowUs: Long, flush: Boolean) {
        synchronized(lock) {
            mixer.drain(nowUs, flush) { block, len ->
                val pts = emittedFrames * 1_000_000L / sampleRate
                emittedFrames += (len / 2).toLong()
                out.onPcm(block, len, pts)
            }
        }
    }

    /** 診斷快照。 */
    fun stats(): String = synchronized(lock) {
        val sb = StringBuilder()
        sb.append("輸出 ").append(emittedFrames * 1000L / sampleRate).append("ms")
        for (l in 0 until laneCount) {
            sb.append(" | L").append(l)
                .append(" 收到 ").append(receivedFrames[l] * 1000L / sampleRate).append("ms")
                .append(" 缺口 ").append(aligners[l].gaps)
                .append(" 倒退 ").append(aligners[l].resyncs)
                .append(" 修剪 ").append(aligners[l].trimmedFrames * 1000L / sampleRate).append("ms")
                .append(" 晚到丟棄 ").append(mixer.lateFrames[l] * 1000L / sampleRate).append("ms")
                .append(" 過早丟棄 ").append(mixer.earlyFrames[l] * 1000L / sampleRate).append("ms")
        }
        sb.toString()
    }

    /** 全部通道晚到而被丟掉的樣本數（用來判斷延遲設定是否太小）。 */
    fun lateFramesTotal(): Long = synchronized(lock) { mixer.lateFrames.sum() }
}
