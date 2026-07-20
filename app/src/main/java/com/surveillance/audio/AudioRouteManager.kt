package com.surveillance.audio

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.util.Log

class AudioRouteManager(private val context: Context) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    enum class AudioSource { BUILTIN_MIC, BLUETOOTH_SCO, WIRED_HEADSET }
    private var currentSource = AudioSource.BUILTIN_MIC
    fun getCurrentSource(): AudioSource = currentSource

    fun switchRoute(audioRecord: AudioRecord?, target: AudioSource) {
        if (audioRecord == null) return
        currentSource = target
        when (target) {
            AudioSource.BLUETOOTH_SCO -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val devices = audioManager.availableCommunicationDevices
                    val btDevice = devices.find { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    if (btDevice != null) audioManager.setCommunicationDevice(btDevice)
                } else {
                    audioManager.startBluetoothSco()
                    audioManager.isBluetoothScoOn = true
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
        Log.i(TAG, "路由切換至: $target")
    }

    private fun clearBtSco() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            audioManager.clearCommunicationDevice()
        } else {
            audioManager.stopBluetoothSco()
            audioManager.isBluetoothScoOn = false
        }
    }

    private fun bindDevice(record: AudioRecord, type: Int) {
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
        val target = devices.firstOrNull { it.type == type }
        if (target != null) {
            record.preferredDevice = target
            Log.i(TAG, "綁定: ${target.productName}")
        } else {
            record.preferredDevice = null
            Log.w(TAG, "裝置 $type 不存在，使用預設")
        }
    }

    fun autoFallback(audioRecord: AudioRecord?) {
        if (currentSource == AudioSource.BLUETOOTH_SCO) {
            val hasBt = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
            if (!hasBt) {
                Log.w(TAG, "藍牙斷線，自動降級")
                switchRoute(audioRecord, AudioSource.BUILTIN_MIC)
            }
        }
    }

    companion object { private const val TAG = "AudioRouteManager" }
}