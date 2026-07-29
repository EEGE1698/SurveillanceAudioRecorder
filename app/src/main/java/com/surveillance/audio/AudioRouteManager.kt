package com.surveillance.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.util.Log

/**
 * 音訊輸入路由管理。
 *
 * 重點修正：原本 switchRoute() 開頭若 audioRecord == null 就整個 return，
 * 但 Service 在「錄音尚未建立」的啟動階段就是傳 null 呼叫此方法——
 * 導致 currentSource 從未被設定、藍牙 SCO 也從未啟動，
 * 使用者選的藍牙來源被完全忽略（ChunkedAudioRecorder 後續讀到的仍是預設 BUILTIN_MIC）。
 *
 * 現在拆成兩件事：
 *  1. AudioManager 層級的通訊裝置／SCO 設定 —— 不需要 AudioRecord，一律執行。
 *  2. AudioRecord.preferredDevice 綁定 —— 只有拿得到 AudioRecord 時才做。
 */
class AudioRouteManager(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    enum class AudioSource { BUILTIN_MIC, BLUETOOTH_SCO, WIRED_HEADSET }

    @Volatile private var currentSource = AudioSource.BUILTIN_MIC
    fun getCurrentSource(): AudioSource = currentSource

    /**
     * @param audioRecord 可為 null（啟動階段尚未建立），此時只做 AudioManager 層級設定。
     */
    fun switchRoute(audioRecord: AudioRecord?, target: AudioSource) {
        // 先記錄目標，讓稍後建立的 AudioRecord 能讀到正確來源
        currentSource = target

        when (target) {
            AudioSource.BLUETOOTH_SCO -> {
                val ok = enableBluetoothSco()
                if (!ok) {
                    Log.w(TAG, "藍牙 SCO 無法啟用，降級為內建麥克風")
                    currentSource = AudioSource.BUILTIN_MIC
                    clearBtSco()
                    bindDevice(audioRecord, AudioDeviceInfo.TYPE_BUILTIN_MIC)
                    return
                }
                bindDevice(audioRecord, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            }
            AudioSource.WIRED_HEADSET -> {
                clearBtSco()
                bindDevice(audioRecord, AudioDeviceInfo.TYPE_WIRED_HEADSET)
            }
            AudioSource.BUILTIN_MIC -> {
                clearBtSco()
                bindDevice(audioRecord, AudioDeviceInfo.TYPE_BUILTIN_MIC)
            }
        }
        Log.i(TAG, "路由切換至: $currentSource (AudioRecord=${if (audioRecord != null) "已綁定" else "尚未建立"})")
    }

    /** @return 是否成功啟用 SCO 路徑 */
    private fun enableBluetoothSco(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = audioManager.availableCommunicationDevices
                    .find { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (btDevice == null) {
                    Log.w(TAG, "找不到可用的藍牙通訊裝置")
                    false
                } else {
                    val ok = audioManager.setCommunicationDevice(btDevice)
                    if (!ok) Log.w(TAG, "setCommunicationDevice 回傳失敗")
                    ok
                }
            } else {
                @Suppress("DEPRECATION")
                if (!audioManager.isBluetoothScoAvailableOffCall) {
                    Log.w(TAG, "此裝置不支援通話外 SCO")
                    false
                } else {
                    @Suppress("DEPRECATION")
                    audioManager.startBluetoothSco()
                    @Suppress("DEPRECATION")
                    audioManager.isBluetoothScoOn = true
                    true
                }
            }
        } catch (e: SecurityException) {
            Log.e(TAG, "缺少藍牙權限（BLUETOOTH_CONNECT）", e); false
        } catch (e: Exception) {
            Log.e(TAG, "啟用藍牙 SCO 失敗", e); false
        }
    }

    private fun clearBtSco() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                audioManager.stopBluetoothSco()
                @Suppress("DEPRECATION")
                audioManager.isBluetoothScoOn = false
            }
        } catch (e: Exception) {
            Log.w(TAG, "清除 SCO 狀態失敗", e)
        }
    }

    /** audioRecord 為 null 時安全跳過（啟動階段正常情況）。 */
    private fun bindDevice(record: AudioRecord?, type: Int) {
        if (record == null) return
        try {
            val target = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == type }
            record.preferredDevice = target
            if (target != null) Log.i(TAG, "綁定輸入裝置: ${target.productName}")
            else Log.w(TAG, "裝置類型 $type 不存在，改用系統預設")
        } catch (e: Exception) {
            Log.e(TAG, "綁定裝置失敗", e)
        }
    }

    /** 藍牙斷線時自動降級為內建麥克風。 */
    fun autoFallback(audioRecord: AudioRecord?) {
        if (currentSource != AudioSource.BLUETOOTH_SCO) return
        val hasBt = try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
        } catch (e: Exception) { false }
        if (!hasBt) {
            Log.w(TAG, "藍牙已斷線，自動降級為內建麥克風")
            switchRoute(audioRecord, AudioSource.BUILTIN_MIC)
        }
    }

    companion object { private const val TAG = "AudioRouteManager" }
}
