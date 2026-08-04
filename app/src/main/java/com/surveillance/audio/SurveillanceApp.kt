package com.surveillance.audio

import android.app.Application
import android.content.Context as AndroidContext
import androidx.multidex.MultiDex
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.os.Build
import android.util.Log

class SurveillanceApp : Application() {

    /** minSdk 19 需手動安裝 multidex（API 21 以上由系統原生支援）。 */
    override fun attachBaseContext(base: AndroidContext?) {
        super.attachBaseContext(base)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.LOLLIPOP) {
            try { MultiDex.install(this) } catch (e: Exception) { Log.e("SurveillanceApp", "MultiDex 安裝失敗", e) }
        }
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(CHANNEL_ID, "錄音服務", NotificationManager.IMPORTANCE_LOW).apply {
                description = "背景錄音通知"; setSound(null, null); enableVibration(false)
            }
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(ch)
        }
        // 新程序啟動 = 必定沒有活的 encoder，清除上次非正常結束殘留的「錄製中」標記，
        // 否則那些檔案會被同步與播放永久跳過。
        try { StorageManager(this).reconcileStaleActiveFiles() }
        catch (e: Exception) { Log.e("SurveillanceApp", "調解殘留標記失敗", e) }
    }

    companion object { const val CHANNEL_ID = "audio_recorder_channel" }
}
