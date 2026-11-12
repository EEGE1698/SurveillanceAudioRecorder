package com.surveillance.audio.callrec

import android.accessibilityservice.AccessibilityService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.accessibility.AccessibilityEvent

/**
 * 「什麼都不做」的無障礙服務，目的只有一個：讓本 App 的 UID 被系統登記為無障礙服務。
 *
 * Android 10 以上，通話中一般 App 的麥克風錄音會被系統靜音（只有全零）；
 * 系統對「已啟用無障礙服務的 UID」開了例外，這類 App 用 VOICE_RECOGNITION 來源仍收得到聲音
 * （限本機端麥克風；對方的聲音仍需要 Shizuku 方案）。
 * 這是 Android 10 唯一不需要電腦、不需要 root 的辦法。
 *
 * 本服務不讀取畫面內容、不攔截事件（設定檔中 canRetrieveWindowContent=false），
 * 事件回呼是空的。使用者需在系統「無障礙」設定中手動開啟（Android 13 以上來自 APK 安裝的
 * App 還需先在「應用程式資訊」中允許受限制的設定）。
 */
class CallAccessibilityService : AccessibilityService() {
    override fun onAccessibilityEvent(event: AccessibilityEvent?) { /* 刻意留空 */ }
    override fun onInterrupt() { /* 刻意留空 */ }

    override fun onServiceConnected() {
        super.onServiceConnected()
        CallAccessibility.connected = true
        DiagLog.log("a11y", "無障礙服務已連線")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        CallAccessibility.connected = false
        DiagLog.log("a11y", "無障礙服務已解除")
        return super.onUnbind(intent)
    }
}

object CallAccessibility {
    @Volatile var connected = false

    /** 本 App 的無障礙服務是否已被使用者啟用（讀系統設定，不依賴服務是否正在執行）。 */
    fun isEnabled(ctx: Context): Boolean {
        if (connected) return true
        return try {
            val cr = ctx.applicationContext.contentResolver
            if (Settings.Secure.getInt(cr, Settings.Secure.ACCESSIBILITY_ENABLED, 0) != 1) return false
            val list = Settings.Secure.getString(cr, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
            val me = ComponentName(ctx.packageName, CallAccessibilityService::class.java.name)
            list.split(':').any { entry ->
                val c = ComponentName.unflattenFromString(entry.trim())
                c != null && c == me
            }
        } catch (_: Throwable) { false }
    }

    /** 開啟系統的無障礙設定頁。 */
    fun openSettings(ctx: Context) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Throwable) {}
    }
}
