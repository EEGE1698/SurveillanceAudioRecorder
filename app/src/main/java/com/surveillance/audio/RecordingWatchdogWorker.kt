package com.surveillance.audio

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.work.Worker
import androidx.work.WorkerParameters

/**
 * 錄音看門狗（每 15 分鐘）。
 *
 * 要解決的情境：錄音進行中，App 程序被廠商 ROM（三星 One UI 的休眠／深度休眠、
 * 小米／OPPO／vivo 的後台管理、Android Go 的記憶體回收）悄悄殺掉，
 * 前台服務也一起消失，而且系統沒有（或不被允許）自動重啟——
 * 使用者以為還在錄，其實早就停了，而且沒有任何地方告訴他。
 *
 * 做法：錄音期間登記這個週期性工作；它在新程序中醒來時檢查
 * 「持久化旗標說應該在錄音，但服務實際不在」，
 * 就先嘗試重新啟動錄音服務；被系統拒絕（Android 12+ 背景啟動限制、14+ 麥克風 FGS 限制）
 * 則發出明確通知，讓使用者一點就能繼續。
 *
 * 這是補救機制，不是保證：被深度休眠的 App 連這個工作也可能被延後，
 * 所以仍需要 OemPowerGuide 引導使用者把本 App 排除在休眠清單外。
 */
class RecordingWatchdogWorker(context: Context, params: WorkerParameters) : Worker(context, params) {

    override fun doWork(): Result {
        val app = applicationContext
        val wasRecording = app.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_WAS_RECORDING, false)
        if (!wasRecording) return Result.success()
        // 同程序靜態旗標：服務還活著就什麼都不用做
        if (AudioRecorderService.isActivelyRecording) return Result.success()

        Log.w(TAG, "持久化狀態顯示應在錄音，但錄音服務不在，嘗試恢復")
        try {
            Compat.startServiceCompat(app, Intent(app, AudioRecorderService::class.java).apply {
                action = AudioRecorderService.ACTION_START
            })
        } catch (e: Exception) {
            Log.w(TAG, "無法在背景重啟錄音服務，改為通知使用者", e)
            notifyInterrupted(app)
        }
        return Result.success()
    }

    private fun notifyInterrupted(context: Context) {
        try {
            val pi = PendingIntent.getActivity(
                context, 4, Intent(context, MainActivity::class.java), Compat.pendingIntentFlags()
            )
            val n = NotificationCompat.Builder(context, SurveillanceApp.CHANNEL_ID)
                .setContentTitle("錄音已中斷")
                .setContentText("錄音被系統停止了，請點此重新開始")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi).setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIFICATION_ID, n)
        } catch (e: Exception) {
            Log.e(TAG, "發送中斷通知失敗", e)
        }
    }

    companion object {
        private const val TAG = "RecordingWatchdog"
        const val UNIQUE_NAME = "recording_watchdog"
        private const val STATE_PREFS = "recorder_state"
        private const val KEY_WAS_RECORDING = "was_recording"
        private const val NOTIFICATION_ID = 3004
    }
}
