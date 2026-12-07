package com.surveillance.audio

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * 麥克風仲裁監看（API 24+）。
 *
 * Android 10 起，多個 App 同時收音時由系統決定誰拿到真實聲音，其餘的 App
 * 不會被停止，而是收到「全 0 的靜音資料」（isClientSilenced）。
 * 這個類別只負責「看見」這件事並回報，讓畫面與日誌能明確告知使用者
 * 「錄音目前是被系統靜音的」，不做任何繞過系統的動作。
 *
 * 與 AudioRecord 相關的 API 21+ 型別全放在這個類別內，
 * 且只在 API 24 以上才會被實際使用，避免舊版 Dalvik 載入時解析不到。
 */
class MicArbiter(
    context: Context,
    /** 目前 AudioRecord 的 audioSessionId；尚未建立時回傳 0 */
    private val ownSessionId: () -> Int,
    /** 狀態改變時回呼：本 App 是否被系統靜音、其他同時收音的 App 數量 */
    private val onState: (ownSilenced: Boolean, otherClients: Int) -> Unit
) {
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var callback: Any? = null
    @Volatile private var lastSilenced = false
    @Volatile private var lastOthers = -1

    fun start() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || callback != null) return
        val cb = object : AudioManager.AudioRecordingCallback() {
            override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>?) {
                evaluate(configs ?: emptyList())
            }
        }
        callback = cb
        try {
            am.registerAudioRecordingCallback(cb, Handler(Looper.getMainLooper()))
            evaluate(am.activeRecordingConfigurations)
        } catch (e: Exception) {
            Log.w(TAG, "註冊錄音仲裁監看失敗", e)
        }
    }

    fun stop() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return
        (callback as? AudioManager.AudioRecordingCallback)?.let {
            try { am.unregisterAudioRecordingCallback(it) } catch (_: Exception) {}
        }
        callback = null
        lastSilenced = false
        lastOthers = -1
    }

    /** 主動重新評估（例如 AudioRecord 剛重建、session id 變了）。 */
    fun refresh() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || callback == null) return
        try { evaluate(am.activeRecordingConfigurations) } catch (_: Exception) {}
    }

    private fun evaluate(configs: List<AudioRecordingConfiguration>) {
        val sid = ownSessionId()
        var silenced = false
        var others = 0
        for (c in configs) {
            val isOwn = sid != 0 && c.clientAudioSessionId == sid
            if (isOwn) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) silenced = c.isClientSilenced
            } else {
                others++
            }
        }
        if (silenced != lastSilenced || others != lastOthers) {
            lastSilenced = silenced
            lastOthers = others
            Log.w(TAG, "麥克風狀態：本 App 被系統靜音=$silenced，其他同時收音的 App=$others")
            try { onState(silenced, others) } catch (e: Exception) { Log.w(TAG, "回報麥克風狀態失敗", e) }
        }
    }

    companion object { private const val TAG = "MicArbiter" }
}
