package com.surveillance.audio

/**
 * 錄音即時統計 —— 行程內共享的體感資料。
 *
 * Service 與 Activity 同屬一個程序，錄音迴圈每次讀取都更新這裡，
 * 主畫面與通知只讀不寫。用輕量 @Volatile 欄位而非廣播：
 * 音量每秒變動數十次，用廣播會造成大量 IPC 與 UI 抖動。
 *
 * 「有沒有在錄」仍以 AudioRecorderService.isActivelyRecording 為準
 * （在主執行緒同步設定，無競態）；這裡只提供數字。
 */
object RecordingStats {
    /** 錄音迴圈是否在跑（由錄音器維護，僅供輔助判斷）。 */
    @Volatile var active = false
    /** 是否暫停中。 */
    @Volatile var paused = false
    /** 是否處於通話期間（環境錄音仍在，但系統可能靜音麥克風）。 */
    @Volatile var inCall = false
    /** 通話中麥克風疑似被系統靜音（連續低電平）。 */
    @Volatile var silenced = false

    /** 本 session 固定的取樣率。 */
    @Volatile var sampleRate = 44100
    /** 已錄音訊樣本數（暫停不前進，故代表真正錄到的時間）。 */
    @Volatile var recordedSamples = 0L
    /** 目前分段序號（第幾段，從 1 起算）。 */
    @Volatile var segment = 0
    /** 近期輸入音量峰值 0f~1f。 */
    @Volatile var level = 0f

    /** 已錄毫秒數。 */
    val recordedMillis: Long
        get() { val sr = sampleRate; return if (sr > 0) recordedSamples * 1000L / sr else 0L }

    fun reset(sr: Int) {
        active = false; paused = false; inCall = false; silenced = false
        sampleRate = if (sr > 0) sr else 44100
        recordedSamples = 0L; segment = 0; level = 0f
    }
}
