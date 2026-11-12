package com.surveillance.audio

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat

/** 會觸發「開機自動錄音」的廣播動作。純字串比對，JVM 上可直接測試。 */
object BootActions {
    /** 部分廠牌（小米、華為、HTC 等）的「快速開機」不送標準的 BOOT_COMPLETED，改送這兩個。 */
    const val QUICKBOOT = "android.intent.action.QUICKBOOT_POWERON"
    const val HTC_QUICKBOOT = "com.htc.intent.action.QUICKBOOT_POWERON"

    fun isBoot(action: String?): Boolean =
        action == Intent.ACTION_BOOT_COMPLETED || action == QUICKBOOT || action == HTC_QUICKBOOT
}

/**
 * 開機自動啟動。
 *
 * 重要限制說明：
 * BOOT_COMPLETED 本身雖是 Android 12 背景啟動前台服務的「豁免情境」，
 * 但 Android 14 (API 34) 對 **麥克風型別** 的前台服務另有 while-in-use 限制——
 * 背景啟動 microphone FGS 會被拒絕（ForegroundServiceStartNotAllowedException
 * 或 SecurityException）。
 *
 * 拒絕可能發生在兩個地方：
 *  1. startForegroundService() 本身就丟例外——這裡的 try/catch 接得到，改發通知。
 *  2. startForegroundService() 先成功，服務啟動後呼叫 startForeground() 才被拒絕——
 *     例外在服務裡，這裡接不到。服務會依啟動意圖上的 [AudioRecorderService.EXTRA_FROM_BOOT]
 *     知道這是開機啟動，失敗時同樣呼叫 [notifyManualStart]（舊版這條路徑沒有通知，使用者完全不知道沒在錄）。
 * 不假設一定會成功，也不讓 App 在開機瞬間閃退。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (!BootActions.isBoot(intent.action)) return
        if (!SettingsManager(context).autoStartOnBoot) return

        Log.d(TAG, "開機自動啟動（${intent.action}）")
        try {
            val serviceIntent = Intent(context, AudioRecorderService::class.java).apply {
                action = AudioRecorderService.ACTION_START
                putExtra(AudioRecorderService.EXTRA_FROM_BOOT, true)
            }
            Compat.startServiceCompat(context, serviceIntent)
        } catch (e: Exception) {
            // Android 14+ 常見：背景無法啟動麥克風前台服務
            Log.w(TAG, "開機自動啟動被系統拒絕，改為通知提醒", e)
            notifyManualStart(context)
        }
    }

    companion object {
        private const val TAG = "BootReceiver"
        private const val BOOT_NOTIFICATION_ID = 3001

        /** 開機自動錄音沒能啟動：發一則通知，點下去開 App 手動開始。出任何錯只記錄。 */
        fun notifyManualStart(context: Context) {
            try {
                val pi = android.app.PendingIntent.getActivity(
                    context, 0,
                    Intent(context, MainActivity::class.java),
                    Compat.pendingIntentFlags()
                )
                val n = NotificationCompat.Builder(context, SurveillanceApp.CHANNEL_ID)
                    .setContentTitle("開機自動錄音未啟動")
                    .setContentText("系統限制背景啟動麥克風，請點此手動開始錄音")
                    .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                    .setContentIntent(pi)
                    .setAutoCancel(true)
                    .build()
                (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
                    .notify(BOOT_NOTIFICATION_ID, n)
            } catch (e: Exception) {
                Log.e(TAG, "發送提醒通知失敗", e)
            }
        }
    }
}
