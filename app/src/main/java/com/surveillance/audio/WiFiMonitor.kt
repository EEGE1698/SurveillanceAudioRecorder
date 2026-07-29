package com.surveillance.audio

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities

/**
 * WiFi 連線狀態判定。
 *
 * 注意：舊版曾以 WifiManager.isWifiEnabled 作為後備判斷，那只代表
 * 「WiFi 開關有開」，不代表已連上網路（開著卻沒連線會誤判為可上傳）。
 * 由於本專案 minSdk = 24（> M/23），該後備分支永遠不會執行，已直接移除。
 *
 * 這裡除了 TRANSPORT_WIFI 也檢查 NET_CAPABILITY_VALIDATED，
 * 排除「已連上 AP 但實際無法連外」（需登入的公共熱點）的情況。
 */
class WiFiMonitor(private val context: Context) {

    fun isWiFiConnected(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** 是否為不計費網路（WorkManager UNMETERED 條件的對應判斷）。 */
    fun isUnmetered(): Boolean {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }
}
