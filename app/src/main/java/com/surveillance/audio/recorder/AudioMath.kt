package com.surveillance.audio.recorder

/**
 * 不依賴 Android 的純運算，獨立成檔以便在 JVM 上直接單元測試。
 */
object PcmLevel {

    /** 預設抽樣間隔：每 16 個樣本取 1 個。 */
    const val DEFAULT_STRIDE = 16

    /**
     * 取這批 16-bit 小端序 PCM 的峰值振幅（0f～1f）。
     * 以固定間隔抽樣降低成本；僅供「體感音量」與通話靜音判斷，不需逐一樣本精算。
     * 立體聲為左右交錯，抽樣間隔為偶數時只會取到單一聲道，屬預期行為。
     */
    fun peak(buf: ByteArray, len: Int, stride: Int = DEFAULT_STRIDE): Float {
        var peak = 0
        var i = 0
        val step = 2 * stride.coerceAtLeast(1)
        val end = minOf(len, buf.size)
        while (i + 1 < end) {
            val lo = buf[i].toInt() and 0xff
            val hi = buf[i + 1].toInt()       // 高位元組已帶符號，直接組出帶符號 16-bit
            val s = (hi shl 8) or lo
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            i += step
        }
        return (peak / 32768f).coerceIn(0f, 1f)
    }
}

/**
 * 通話中「麥克風被系統靜音」偵測。
 *
 * 一般 App 在通話期間，系統（AudioPolicy）會把它的錄音串流靜音：
 * 讀回來的是**全零**的 PCM，而不是「很小聲」。所以門檻必須貼近 0，
 * 不能用 -40 dBFS 之類的「安靜」門檻——安靜房間的底噪峰值就可能低於它，
 * 會在使用者什麼都沒做錯時誤報整通電話都被靜音。
 *
 * 狀態會隨聲音恢復而解除；呼叫端只在「狀態改變」時才需要動作。
 * 錄音迴圈與命令協程會在不同執行緒操作本類別，故以 @Synchronized 保護。
 */
class SilenceDetector(private val threshold: Float, private val warnMs: Long) {

    private var lowMs = 0L

    @get:Synchronized
    var silenced = false
        private set

    /**
     * 餵入一批音訊的峰值與其時間長度。
     * @return true＝剛進入靜音；false＝剛解除；null＝狀態沒變。
     */
    @Synchronized
    fun onFrame(peak: Float, frameMs: Long): Boolean? {
        if (peak < threshold) {
            lowMs += frameMs
            if (!silenced && lowMs >= warnMs) {
                silenced = true
                return true
            }
        } else {
            lowMs = 0L
            if (silenced) {
                silenced = false
                return false
            }
        }
        return null
    }

    @Synchronized
    fun reset() {
        lowMs = 0L
        silenced = false
    }
}
