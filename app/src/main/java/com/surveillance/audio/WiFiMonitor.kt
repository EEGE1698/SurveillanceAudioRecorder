package com.surveillance.audio

import android.content.Context

/**
 * WiFi 連線判定。實作在 Compat 內，因為 NetworkCapabilities 需 API 21、
 * activeNetwork 需 API 23，Android 4.4 必須退回 getActiveNetworkInfo()。
 */
class WiFiMonitor(private val context: Context) {
    fun isWiFiConnected(): Boolean = Compat.isUnmeteredConnected(context)
    fun isUnmetered(): Boolean = Compat.isUnmeteredConnected(context)
}
