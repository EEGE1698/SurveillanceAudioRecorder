package com.surveillance.audio
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == Intent.ACTION_BOOT_COMPLETED && SettingsManager(context).autoStartOnBoot) {
            Log.d(TAG, "開機自動啟動"); context.startForegroundService(Intent(context, AudioRecorderService::class.java).apply { action = AudioRecorderService.ACTION_START })
        }
    }
    companion object { private const val TAG = "BootReceiver" }
}