package com.surveillance.audio.callrec

/**
 * App ↔ helper（Shizuku 以 shell 身分啟動的 UserService）之間的 Binder 協定。
 * 純常數，不依賴 Android。兩端以相同的 Parcel 欄位順序讀寫（見 CallCaptureService／HelperClient）。
 *
 * 為什麼自己定義 transaction 而不寫 AIDL：Gradle 建置要啟用 aidl 功能、且 UserService
 * 只是一個「無參數建構式的 Binder 子類」，用原始 transaction 最單純，少一層產生程式碼的相依。
 */
object HelperProtocol {
    /** 協定版本。欄位順序變動時遞增，HELLO 時兩端比對，不符就拒絕並提示重新綁定。 */
    const val PROTOCOL_VERSION = 1

    /** UserService 版本：helper 程式碼更新時遞增，讓 Shizuku 重建服務程序。 */
    const val SERVICE_VERSION = 1

    const val DESCRIPTOR = "com.surveillance.audio.callrec.CallCaptureService"
    const val SINK_DESCRIPTOR = "com.surveillance.audio.callrec.HelperSink"

    // ── App → helper ──
    /** 請求：clientProtocol:int。回覆：protocol:int, uid:int, pid:int, sdk:int, 裝置描述:String。 */
    const val T_HELLO = 1
    /** 請求：apkPath:String。回覆：ok:int, message:String, jarPath:String。 */
    const val T_INSTALL = 2
    /** 請求：sink:IBinder, sessionId:int, originUs:long, laneCount:int, (source:String, dup:int)*。回覆：ok:int, message:String。 */
    const val T_START = 3
    /** 請求：sessionId:int。回覆：ok:int。 */
    const val T_STOP = 4
    /** 請求：無。回覆：狀態文字:String。 */
    const val T_STATUS = 5

    /** Shizuku 慣例：UserService 的 destroy 交易碼，收到後呼叫 System.exit(0)。 */
    const val T_DESTROY = 16777115

    // ── helper → App（oneway） ──
    /** sessionId:int, lane:int, ptsUs:long, data:byte[]（單聲道 48kHz s16le）。 */
    const val S_FRAMES = 1
    /** sessionId:int, lane:int, code:int, message:String。 */
    const val S_EVENT = 2
    /** message:String。 */
    const val S_LOG = 3

    // ── 通道事件碼 ──
    const val EV_STARTED = 1
    const val EV_CONNECTED = 2
    const val EV_FIRST_DATA = 3
    /** 伺服器明確停用音訊（msg = capture-failed 或 config-error）：多半是 Android 11 螢幕鎖定，或此來源不可用。 */
    const val EV_DISABLED = 4
    const val EV_ERROR = 5
    const val EV_ENDED = 6

    fun eventName(code: Int): String = when (code) {
        EV_STARTED -> "STARTED"
        EV_CONNECTED -> "CONNECTED"
        EV_FIRST_DATA -> "FIRST_DATA"
        EV_DISABLED -> "DISABLED"
        EV_ERROR -> "ERROR"
        EV_ENDED -> "ENDED"
        else -> "EV_$code"
    }

    /** helper 把 jar 放在 shell 可寫、可執行的位置。 */
    const val JAR_DIR = "/data/local/tmp"
    fun jarFileName(): String = "callrec-scrcpy-${Scrcpy.VERSION}.jar"
}
