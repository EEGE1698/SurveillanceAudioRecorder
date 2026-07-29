package com.surveillance.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log

/**
 * 監聽來電與低電量，通知 Service 立即切斷目前分段（確保已錄內容落地）。
 *
 * 注意：這裡改用 sendBroadcast 而非 startService。
 * Android 8.0 起背景啟動 Service 受限（IllegalStateException），
 * 雖然「已有前台服務執行中」屬於豁免情境，但若使用者當下沒在錄音，
 * startService 仍會拋例外。改用廣播沒有這層限制，
 * 且 AudioRecorderService 本來就已註冊 ACTION_INTERRUPT 的接收器。
 */
class InterruptReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            "android.intent.action.PHONE_STATE" -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                if (state == TelephonyManager.EXTRA_STATE_RINGING ||
                    state == TelephonyManager.EXTRA_STATE_OFFHOOK) {
                    Log.d(TAG, "來電中斷，切斷分段")
                    sendInterrupt(context)
                }
            }
            Intent.ACTION_BATTERY_LOW -> {
                Log.d(TAG, "低電量，切斷分段")
                sendInterrupt(context)
            }
        }
    }

    private fun sendInterrupt(context: Context) {
        try {
            context.sendBroadcast(
                Intent(AudioRecorderService.ACTION_INTERRUPT).apply {
                    // 限定自家套件，避免廣播外洩
                    setPackage(context.packageName)
                }
            )
        } catch (e: Exception) {
            Log.w(TAG, "送出中斷廣播失敗", e)
        }
    }

    companion object { private const val TAG = "InterruptReceiver" }
}
