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
        // 帳本調解：清殘留的錄製中旗標、移除孤兒、遷移 v12 待發布清單。
        // 第十三輪寫了這個方法卻從未呼叫，強制關閉後那些檔案會永遠顯示錄製中、
        // 無法播放，也永遠不被清理。
        // 調解帳本，並把上次被終止時錄到一半的分段送回正常收尾流程
        // （發布到使用者選定位置、排入備份），否則它們會被擱置到保留政策刪除。
        try {
            val orphans = com.surveillance.audio.storage.RecordingLedger.reconcileOnStartup(this)
            orphans.forEach {
                com.surveillance.audio.storage.PublishQueue.submitClosed(this, java.io.File(it))
            }
            if (orphans.isNotEmpty()) Log.w("SurveillanceApp", "補收尾 ${orphans.size} 個中斷的分段")
        } catch (e: Exception) { Log.e("SurveillanceApp", "帳本調解失敗", e) }
        try { StorageManager(this).reconcileStaleActiveFiles() }
        catch (e: Exception) { Log.e("SurveillanceApp", "調解殘留標記失敗", e) }
        // 通話錄音：還原診斷歷史、結算「上次是否死在通話處理中」（防當機迴圈）。附加功能，失敗不影響 App。
        try { com.surveillance.audio.callrec.CallRec.init(this) }
        catch (t: Throwable) { Log.e("SurveillanceApp", "通話錄音初始化失敗", t) }
    }

    companion object { const val CHANNEL_ID = "audio_recorder_channel" }
}
