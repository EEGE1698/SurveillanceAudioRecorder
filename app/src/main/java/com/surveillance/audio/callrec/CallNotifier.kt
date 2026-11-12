package com.surveillance.audio.callrec

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.app.NotificationCompat
import com.surveillance.audio.Compat
import com.surveillance.audio.R
import com.surveillance.audio.SettingsActivity

/**
 * 通話錄音的提示通知。
 *
 * 最重要的一則：Shizuku 在「非 root」的手機上每次重新開機後都會停止，必須由使用者重新啟動；
 * 不提示的話，使用者會以為通話一直都有在錄，直到想聽時才發現沒有。
 * 所以通話開始、而輔助程式不可用時發一則通知（限頻，避免每通電話都吵）。
 */
object CallNotifier {
    private const val CHANNEL = "callrec_status"
    private const val ID_NOT_READY = 3003
    private const val ID_GUARD = 3004
    private const val KEY_LAST_NOT_READY = "notif_not_ready_at"
    private const val MIN_INTERVAL_MS = 6L * 3600 * 1000

    private fun ensureChannel(ctx: Context) {
        if (Build.VERSION.SDK_INT >= 26) {
            val ch = NotificationChannel(CHANNEL, "通話錄音提示", NotificationManager.IMPORTANCE_LOW)
            ch.description = "通話錄音無法使用時的提醒"
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }

    private fun post(ctx: Context, id: Int, title: String, text: String) {
        try {
            ensureChannel(ctx)
            val pi = PendingIntent.getActivity(ctx, id, Intent(ctx, SettingsActivity::class.java), Compat.pendingIntentFlags())
            val n = NotificationCompat.Builder(ctx, CHANNEL)
                .setSmallIcon(R.mipmap.ic_launcher)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .build()
            (ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(id, n)
        } catch (t: Throwable) { DiagLog.log("notify", "通知失敗: $t") }
    }

    /** 輔助程式不可用，這通電話無法完整錄音。限頻：六小時內只提醒一次。 */
    fun helperNotReady(ctx: Context, state: ShizukuBridge.State) {
        val app = ctx.applicationContext
        val kv = CallRec.kv(app)
        val now = System.currentTimeMillis()
        val last = kv.getLong(KEY_LAST_NOT_READY, 0L)
        if (now - last in 0 until MIN_INTERVAL_MS) return
        kv.putLong(KEY_LAST_NOT_READY, now)
        val hint = when (state) {
            ShizukuBridge.State.NOT_INSTALLED -> "尚未安裝 Shizuku。"
            ShizukuBridge.State.NOT_RUNNING -> "Shizuku 尚未啟動（手機重新開機後需要重新啟動一次）。"
            ShizukuBridge.State.NEED_PERMISSION, ShizukuBridge.State.DENIED -> "尚未授權本 App 使用 Shizuku。"
            ShizukuBridge.State.TOO_OLD -> "Shizuku 版本過舊。"
            else -> "輔助程式目前不可用。"
        }
        post(app, ID_NOT_READY, "這通電話無法完整錄音", hint + "點此開啟設定查看處理方式。")
    }

    fun guardSuspended(ctx: Context) {
        val app = ctx.applicationContext
        post(app, ID_GUARD, "通話錄音強化功能已暫停",
            "偵測到通話處理中反覆異常，已暫時退回只錄環境音。" + CallRec.guard(app).summary())
    }
}
