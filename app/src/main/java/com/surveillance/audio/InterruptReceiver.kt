package com.surveillance.audio
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.telephony.TelephonyManager
import android.util.Log
class InterruptReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        when (intent.action) {
            TelephonyManager.ACTION_PHONE_STATE_CHANGED -> {
                val state = intent.getStringExtra(TelephonyManager.EXTRA_STATE)
                if (state == TelephonyManager.EXTRA_STATE_RINGING || state == TelephonyManager.EXTRA_STATE_OFFHOOK) {
                    Log.d(TAG, "來電中斷"); context.startService(Intent(context, AudioRecorderService::class.java).apply { action = AudioRecorderService.ACTION_INTERRUPT })
                }
            }
            Intent.ACTION_BATTERY_LOW -> {
                Log.d(TAG, "低電量中斷"); context.startService(Intent(context, AudioRecorderService::class.java).apply { action = AudioRecorderService.ACTION_INTERRUPT })
            }
        }
    }
    companion object { private const val TAG = "InterruptReceiver" }
}