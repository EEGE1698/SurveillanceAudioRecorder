package com.surveillance.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log

/**
 * 監聽來電與低電量事件。偵測到時通知 Service 立即切斷目前分段（forceRotate），
 * 確保「突然中斷」情境下已錄內容安全落地。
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
            context.startService(Intent(context, AudioRecorderService::class.java).apply {
                action = AudioRecorderService.ACTION_INTERRUPT
            })
        } catch (e: Exception) {
            // 背景啟動限制下可能失敗，忽略即可（Service 若在前台會照常運作）
            Log.w(TAG, "無法送出中斷指令", e)
        }
    }

    companion object { private const val TAG = "InterruptReceiver" }
}
