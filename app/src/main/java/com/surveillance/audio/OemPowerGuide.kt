package com.surveillance.audio

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.appcompat.app.AlertDialog

/**
 * 各家廠商的「省電／背景限制」引導。
 *
 * 為什麼需要：長時間背景錄音最常見的失敗原因不是程式錯，而是廠商 ROM 把 App 歸類成
 * 「可休眠／可清理」——三星 One UI 的「未使用的應用程式進入休眠」「深度休眠」「自動最佳化」，
 * 小米／OPPO／vivo／華為的自啟動與後台管理，Android Go 的記憶體回收。
 * 這些設定無法由 App 自己程式化修改（也不應該），只能明確引導使用者去設。
 *
 * 只在偵測到容易出問題的廠商時顯示一次，使用者可選「不再提醒」。
 */
object OemPowerGuide {

    private const val TAG = "OemPowerGuide"
    private const val PREFS = "oem_power_guide"
    private const val KEY_DONE = "done_v1"

    /** 目前裝置是否屬於需要引導的類型；回傳廠商名稱或 null。 */
    fun vendor(): String? {
        val m = Build.MANUFACTURER.lowercase()
        val b = Build.BRAND.lowercase()
        return when {
            m.contains("samsung") -> "samsung"
            m.contains("xiaomi") || b.contains("redmi") || b.contains("poco") -> "xiaomi"
            m.contains("huawei") || b.contains("honor") -> "huawei"
            m.contains("oppo") || m.contains("realme") || m.contains("oneplus") -> "oppo"
            m.contains("vivo") || m.contains("iqoo") -> "vivo"
            m.contains("tecno") || m.contains("infinix") || m.contains("itel") || m.contains("transsion") -> "transsion"
            m.contains("asus") -> "asus"
            else -> null
        }
    }

    fun isLowRam(activity: Activity): Boolean = try {
        (activity.getSystemService(Activity.ACTIVITY_SERVICE) as android.app.ActivityManager).isLowRamDevice
    } catch (_: Exception) { false }

    fun shouldShow(activity: Activity): Boolean {
        val sp = activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE)
        if (sp.getBoolean(KEY_DONE, false)) return false
        return vendor() != null || isLowRam(activity)
    }

    private fun message(activity: Activity): String {
        val sb = StringBuilder()
        sb.append("要讓錄音在背景、螢幕關閉時也不被系統中斷，請確認：\n\n")
        when (vendor()) {
            "samsung" -> sb.append(
                "【三星 One UI】\n" +
                "1. 設定 → 電池（與裝置維護）→ 背景使用限制\n" +
                "   • 關閉「未使用的應用程式進入休眠」\n" +
                "   • 把本 App 加入「永不進入休眠的應用程式」\n" +
                "   • 確認它不在「休眠中／深度休眠中的應用程式」\n" +
                "2. 設定 → 應用程式 → 本 App → 電池 → 選「不受限制」\n"
            )
            "xiaomi" -> sb.append(
                "【小米／紅米／POCO】\n" +
                "1. 設定 → 應用程式 → 權限 → 自啟動：開啟本 App\n" +
                "2. 設定 → 應用程式 → 本 App → 省電策略 → 選「無限制」\n" +
                "3. 在最近任務中把本 App 鎖定\n"
            )
            "huawei" -> sb.append(
                "【華為／榮耀】\n" +
                "設定 → 電池 → 應用啟動管理 → 本 App 改為「手動管理」，三項（自啟動、關聯啟動、後台活動）全開\n"
            )
            "oppo" -> sb.append(
                "【OPPO／realme／OnePlus】\n" +
                "1. 設定 → 電池 → 本 App → 允許後台運行／允許自啟動\n" +
                "2. 在最近任務中把本 App 鎖定\n"
            )
            "vivo" -> sb.append(
                "【vivo／iQOO】\n" +
                "設定 → 電池 → 後台耗電管理 → 本 App 選「允許後台高耗電」；並開啟自啟動\n"
            )
            "transsion" -> sb.append(
                "【TECNO／Infinix／itel】\n" +
                "設定 → 電池／手機管家 → 自啟動與後台管理 → 允許本 App\n"
            )
            "asus" -> sb.append(
                "【ASUS】\n" +
                "設定 → 電池 → 電池效能最佳化 → 本 App 選「不最佳化」，並允許自動啟動\n"
            )
        }
        if (isLowRam(activity)) {
            sb.append(
                "\n【低記憶體（Android Go）裝置】\n" +
                "系統在記憶體不足時會積極回收背景程式。錄音期間請盡量關閉其他 App，" +
                "並確認電池設定為「不受限制」。\n"
            )
        }
        sb.append("\n這些是系統層級設定，App 無法替你更改。")
        return sb.toString()
    }

    fun show(activity: Activity) {
        try {
            AlertDialog.Builder(activity)
                .setTitle("確保錄音不被中斷")
                .setMessage(message(activity))
                .setPositiveButton("前往本 App 設定") { _, _ ->
                    markDone(activity)
                    openAppSettings(activity)
                }
                .setNegativeButton("稍後") { d, _ -> d.dismiss() }
                .setNeutralButton("不再提醒") { _, _ -> markDone(activity) }
                .show()
        } catch (e: Exception) {
            Log.w(TAG, "顯示省電引導失敗", e)
        }
    }

    private fun markDone(activity: Activity) {
        activity.getSharedPreferences(PREFS, Activity.MODE_PRIVATE).edit().putBoolean(KEY_DONE, true).apply()
    }

    /** 開啟本 App 的系統設定頁；任何 ROM 都有這個頁面，找不到時退回電池最佳化清單。 */
    private fun openAppSettings(activity: Activity) {
        try {
            activity.startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${activity.packageName}"))
            )
        } catch (e: Exception) {
            try {
                activity.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                Log.w(TAG, "無法開啟系統設定頁", e2)
            }
        }
    }
}
