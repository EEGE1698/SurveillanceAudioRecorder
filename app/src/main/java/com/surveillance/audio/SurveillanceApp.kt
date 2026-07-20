package com.surveillance.audio
import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
class SurveillanceApp : Application() {
    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "錄音服務", NotificationManager.IMPORTANCE_LOW).apply { description="背景錄音通知"; setSound(null,null); enableVibration(false) }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
    }
    companion object { const val CHANNEL_ID = "audio_recorder_channel" }
}