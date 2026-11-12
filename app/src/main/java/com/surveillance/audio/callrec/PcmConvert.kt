package com.surveillance.audio.callrec

/**
 * 16-bit 小端 PCM 的格式轉換（純 Kotlin，可在 JVM 單元測試）。
 */
object PcmConvert {

    /**
     * 立體聲 → 單聲道。
     *
     * 一般取左右平均。但有些音訊 HAL 的通話來源只會把資料放在單一聲道、另一聲道全零，
     * 這時直接平均會讓音量掉一半（-6 dB），所以每批資料先看是否有一邊全零，
     * 有的話改取另一邊。每批至多數千位元組，判斷成本可忽略。
     *
     * @return 寫入 dst 的位元組數（= srcLen / 2，srcLen 須為 4 的倍數，多餘位元組捨棄）。
     */
    fun stereoToMono(src: ByteArray, srcOff: Int, srcLen: Int, dst: ByteArray, dstOff: Int): Int {
        val frames = srcLen / 4
        if (frames <= 0) return 0
        var leftSilent = true
        var rightSilent = true
        var i = srcOff
        for (f in 0 until frames) {
            if (src[i] != 0.toByte() || src[i + 1] != 0.toByte()) leftSilent = false
            if (src[i + 2] != 0.toByte() || src[i + 3] != 0.toByte()) rightSilent = false
            if (!leftSilent && !rightSilent) break
            i += 4
        }
        var o = dstOff
        i = srcOff
        for (f in 0 until frames) {
            val l = s16(src, i)
            val r = s16(src, i + 2)
            val m = when {
                leftSilent && !rightSilent -> r
                rightSilent && !leftSilent -> l
                else -> (l + r) shr 1
            }
            put16(dst, o, m)
            i += 4
            o += 2
        }
        return frames * 2
    }

    fun s16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xff) or (b[i + 1].toInt() shl 8)

    /** 一批 16-bit 小端 PCM 的峰值（0～1），逐樣本全掃（批次很小，成本可忽略）。 */
    fun peak(b: ByteArray, off: Int, len: Int): Float {
        var m = 0
        var i = off
        val end = off + (len and 1.inv())
        while (i < end) {
            val v = s16(b, i)
            val a = if (v < 0) -v else v
            if (a > m) m = a
            i += 2
        }
        return (m / 32768f).coerceIn(0f, 1f)
    }

    fun put16(b: ByteArray, i: Int, v: Int) {
        b[i] = v.toByte()
        b[i + 1] = (v shr 8).toByte()
    }

    fun clip16(v: Int): Int = if (v > 32767) 32767 else if (v < -32768) -32768 else v
}

/**
 * 串流式的取樣率／聲道轉換（線性內插）。
 *
 * 用途：舊機用 App 自己的 AudioRecord 錄通話來源時，VOICE_CALL 常常只支援 8k／16k 單聲道，
 * 而錄音 session 的編碼器參數在開始時就固定了（見 ChunkedAudioRecorder 的 sess* 快照），
 * 所以要把通話來源的資料轉成 session 格式再餵給既有編碼器。
 *
 * 狀態會跨呼叫保留（前一個樣本與相位），任意切分輸入得到的輸出相同——
 * 這是單元測試驗證的重點，否則每個分塊交界都會有雜音。
 * 語音經過電話頻寬（<4kHz）限制，線性內插的鏡像失真不是問題。
 *
 * 內插以整數運算：輸出樣本在輸入時間軸上的位置以「1/outRate 個輸入樣本」為單位，
 * 每個輸出樣本推進 inRate 單位，每個輸入樣本 = outRate 單位。
 */
class PcmFormatConverter(
    private val inRate: Int,
    private val inChannels: Int,
    private val outRate: Int,
    private val outChannels: Int
) {
    init {
        require(inRate > 0 && outRate > 0) { "取樣率必須為正" }
        require(inChannels in 1..2 && outChannels in 1..2) { "只支援 1～2 聲道" }
    }

    val isIdentity: Boolean get() = inRate == outRate && inChannels == outChannels

    private var havePrev = false
    private var prev = 0              // 前一個（單聲道化後的）輸入樣本
    private var phase = 0L            // 下一個輸出樣本相對 prev 的位置，範圍 [0, outRate)

    /** 最多會輸出的位元組數（含餘裕），用來配置 dst。 */
    fun maxOutBytes(srcLen: Int): Int {
        val inFrames = srcLen / (2 * inChannels)
        val outFrames = (inFrames.toLong() * outRate / inRate) + 4
        return (outFrames * 2 * outChannels).toInt()
    }

    /**
     * @return 寫入 dst 的位元組數。dst 須至少 maxOutBytes(srcLen) 大。
     */
    fun convert(src: ByteArray, srcOff: Int, srcLen: Int, dst: ByteArray, dstOff: Int = 0): Int {
        val inFrames = srcLen / (2 * inChannels)
        if (inFrames <= 0) return 0
        if (isIdentity) {
            val n = inFrames * 2 * inChannels
            System.arraycopy(src, srcOff, dst, dstOff, n)
            return n
        }
        if (inRate == outRate) {
            // 只換聲道：不需要內插，也就沒有「等下一個樣本」的一個樣本延遲
            var o = dstOff
            var i = srcOff
            for (f in 0 until inFrames) {
                val v = if (inChannels == 1) PcmConvert.s16(src, i)
                        else (PcmConvert.s16(src, i) + PcmConvert.s16(src, i + 2)) shr 1
                i += 2 * inChannels
                PcmConvert.put16(dst, o, v); o += 2
                if (outChannels == 2) { PcmConvert.put16(dst, o, v); o += 2 }
            }
            return o - dstOff
        }
        val outRateL = outRate.toLong()
        val step = inRate.toLong()
        var o = dstOff
        var i = srcOff
        for (f in 0 until inFrames) {
            val cur = if (inChannels == 1) PcmConvert.s16(src, i)
                      else (PcmConvert.s16(src, i) + PcmConvert.s16(src, i + 2)) shr 1
            i += 2 * inChannels
            if (!havePrev) {
                // 第一個樣本只當作起點：位置 0 的輸出樣本會在讀到第二個樣本時輸出（值恰為它本身）
                havePrev = true
                prev = cur
                phase = 0L
                continue
            }
            while (phase < outRateL) {
                val v = prev + ((cur - prev).toLong() * phase / outRateL).toInt()
                PcmConvert.put16(dst, o, v); o += 2
                if (outChannels == 2) { PcmConvert.put16(dst, o, v); o += 2 }
                phase += step
            }
            phase -= outRateL
            prev = cur
        }
        return o - dstOff
    }

    fun reset() { havePrev = false; prev = 0; phase = 0L }
}
