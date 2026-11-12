package com.surveillance.audio.callrec

import android.content.Context
import android.os.Build
import com.surveillance.audio.SettingsManager

/**
 * 設定頁「通話錄音」區塊的狀態說明：依 Android 版本講清楚「這支手機目前怎麼錄、還缺什麼」。
 * 會呼叫 Shizuku（Binder），只能在背景執行緒用。
 */
object CallSetup {

    class Snapshot(
        val text: String,
        val shizuku: ShizukuBridge.State?,
        val a11yEnabled: Boolean
    )

    fun snapshot(ctx: Context): Snapshot {
        val app = ctx.applicationContext
        val sdk = Build.VERSION.SDK_INT
        val s = SettingsManager(app)
        val a11y = try { CallAccessibility.isEnabled(app) } catch (_: Throwable) { false }
        var st: ShizukuBridge.State? = null
        val sb = StringBuilder()

        if (s.callMode == "off") {
            sb.append("已關閉：通話時只把環境錄音切成獨立的「通話」檔案，不嘗試錄對方。")
        } else when {
            sdk <= 27 -> sb.append("Android ${Build.VERSION.RELEASE}：來電時 App 會依序嘗試通話音源（VOICE_CALL）與麥克風，" +
                "能不能錄到對方取決於手機機型；結果會記住，下次直接用。不需要額外設定。")
            sdk == 28 -> sb.append("Android 9：系統不開放通話音源給一般 App，只能錄到本機端（開擴音時也會收到對方的聲音）。不需要額外設定。")
            sdk == 29 -> sb.append("Android 10：通話中系統會把一般 App 的麥克風靜音。啟用下方的「無障礙服務」後可錄到本機端；" +
                "要錄到雙方需 Android 11 以上。\n無障礙服務：" + if (a11y) "已啟用 ✓" else "尚未啟用")
            else -> {
                if (s.callHelperEnabled) {
                    val state = try { ShizukuBridge(app).state() } catch (_: Throwable) { ShizukuBridge.State.ERROR }
                    st = state
                    sb.append("Android ${Build.VERSION.RELEASE}：由 Shizuku 提供的輔助程式錄通話。\nShizuku：").append(state.label)
                    if (state == ShizukuBridge.State.READY) sb.append(" ✓")
                    else sb.append('\n').append(HelperSelfTest.advice(state).removePrefix("→ "))
                    sb.append("\n無障礙備援：").append(if (a11y) "已啟用" else "未啟用")
                        .append("（輔助程式不可用時，用它至少錄到本機端）")
                } else {
                    sb.append("Android ${Build.VERSION.RELEASE}：已關閉輔助程式，通話時只錄環境音")
                    if (a11y) sb.append("（無障礙備援已啟用，可錄到本機端）") else sb.append("。")
                }
            }
        }
        try {
            val g = CallRec.guard(app)
            if (g.isSuspended()) sb.append("\n⚠ 通話錄音強化已暫停：").append(g.summary())
        } catch (_: Throwable) {}
        try { sb.append("\n學習紀錄：").append(CallRec.learner(app).summary()) } catch (_: Throwable) {}
        return Snapshot(sb.toString(), st, a11y)
    }
}
