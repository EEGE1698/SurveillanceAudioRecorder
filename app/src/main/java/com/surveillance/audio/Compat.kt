package com.surveillance.audio

import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import java.io.File

/**
 * 版本相容集中處。
 *
 * 本專案 minSdk = 19（Android 4.4 KitKat）。
 * 所有「新版才有」的 API 一律經由此處或明確的 SDK_INT 判斷取用，
 * 避免在舊機上拋 NoSuchMethodError / NoClassDefFoundError。
 */
object Compat {

    /** 裝置列舉與 preferredDevice 綁定需要 API 23。 */
    val hasAudioDeviceApi: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    /** SAF 樹狀資料夾選擇（ACTION_OPEN_DOCUMENT_TREE）需要 API 21。 */
    val hasStorageAccessFramework: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP

    /** MediaCodec 的 getInputBuffer(int)/getOutputBuffer(int) 需要 API 21。 */
    val hasIndexedCodecBuffers: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP

    /** Doze 與電池最佳化白名單需要 API 23（KitKat 沒有 Doze）。 */
    val hasBatteryOptimization: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.M

    /**
     * PendingIntent 旗標。
     * FLAG_IMMUTABLE 為 API 23 新增；API 31 起則強制要求明確指定可變性。
     */
    fun pendingIntentFlags(base: Int = PendingIntent.FLAG_UPDATE_CURRENT): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) base or PendingIntent.FLAG_IMMUTABLE
        else base

    /**
     * 啟動前台服務。startForegroundService 為 API 26 新增，
     * API 19~25 直接呼叫會 NoSuchMethodError（編譯期看不出來，執行期才炸）。
     */
    fun startServiceCompat(context: Context, intent: Intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }

    /** STOP_FOREGROUND_REMOVE 為 API 24；以下使用布林多載。 */
    @Suppress("DEPRECATION")
    fun stopForegroundCompat(service: Service, removeNotification: Boolean = true) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            service.stopForeground(
                if (removeNotification) Service.STOP_FOREGROUND_REMOVE else Service.STOP_FOREGROUND_DETACH
            )
        } else {
            service.stopForeground(removeNotification)
        }
    }

    /**
     * 是否連上不計費（WiFi）網路。
     * NetworkCapabilities 需 API 21、activeNetwork 需 API 23，
     * 以下退回 getActiveNetworkInfo()。
     */
    @Suppress("DEPRECATION")
    fun isUnmeteredConnected(context: Context): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                    caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        } else {
            val info = cm.activeNetworkInfo ?: return false
            info.isConnected && info.type == ConnectivityManager.TYPE_WIFI
        }
    }

    /**
     * API 19 沒有 SAF 樹狀存取，備份改寫入公開外部儲存的固定資料夾，
     * 使用者可用任何雲端同步 App 指向該資料夾。
     */
    fun legacyBackupDir(): File {
        @Suppress("DEPRECATION")
        val root = android.os.Environment.getExternalStorageDirectory()
        return File(root, "SurveillanceAudioBackup")
    }
}
