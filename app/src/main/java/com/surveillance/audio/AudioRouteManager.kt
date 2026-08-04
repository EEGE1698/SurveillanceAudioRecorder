package com.surveillance.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.AudioRecord
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.surveillance.audio.Compat

/**
 * 音訊輸入路由管理。
 *
 * 斷線偵測（重點）：
 * Android 12 (API 31) 起改用 setCommunicationDevice() 綁定藍牙，
 * 此路徑「不會」發出舊版的 ACTION_SCO_AUDIO_STATE_UPDATED 廣播——
 * 若服務只監聽該廣播，新系統上藍牙關機時 autoFallback() 永遠不會執行，
 * 錄音會卡在無效路由或整段靜音。
 *
 * 因此這裡自行註冊兩層監聽：
 *  1. AudioDeviceCallback（API 23+）：輸入裝置被移除時觸發，涵蓋藍牙與有線，
 *     是最通用可靠的一層。
 *  2. OnCommunicationDeviceChangedListener（API 31+）：通訊裝置被系統換走時觸發，
 *     補上 setCommunicationDevice 專屬的狀態變化。
 */
class AudioRouteManager(private val context: Context) {

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    enum class AudioSource { BUILTIN_MIC, BLUETOOTH_SCO, WIRED_HEADSET }

    @Volatile private var currentSource = AudioSource.BUILTIN_MIC
    fun getCurrentSource(): AudioSource = currentSource

    /** 由 Service 設定：路由失效時要拿哪個 AudioRecord 來重新綁定 */
    var audioRecordProvider: (() -> AudioRecord?)? = null

    // 型別刻意用 Any?：避免舊版 Dalvik 在載入本類別時就去解析
    // API 23 才存在的 AudioDeviceCallback。實際使用處已有版本守衛。
    private var deviceCallback: Any? = null
    private var commDeviceListener: Any? = null
    private var monitoring = false

    // ───────────────────────── 監聽 ─────────────────────────

    fun startMonitoring() {
        if (monitoring) return
        monitoring = true

        // AudioDeviceCallback 需 API 23。API 19/20 沒有裝置列舉能力，
        // 只能靠 Service 已註冊的 ACTION_SCO_AUDIO_STATE_UPDATED /
        // ACTION_HEADSET_PLUG 系統廣播偵測拔除。
        if (!Compat.hasAudioDeviceApi) {
            Log.i(TAG, "系統版本過舊，改由系統廣播偵測音源變化")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) registerCommDeviceListener()
            return
        }

        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>?) {
                removed ?: return
                val lostBt = removed.any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                val lostWired = removed.any {
                    it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                            it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if ((lostBt && currentSource == AudioSource.BLUETOOTH_SCO) ||
                    (lostWired && currentSource == AudioSource.WIRED_HEADSET)) {
                    Log.w(TAG, "輸入裝置已移除，觸發自動降級")
                    autoFallback(audioRecordProvider?.invoke())
                }
            }
        }
        deviceCallback = cb
        try {
            audioManager.registerAudioDeviceCallback(cb, mainHandler)
        } catch (e: Exception) {
            Log.e(TAG, "註冊 AudioDeviceCallback 失敗", e)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) registerCommDeviceListener()
        Log.d(TAG, "路由監聽已啟動")
    }

    private fun registerCommDeviceListener() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val listener = AudioManager.OnCommunicationDeviceChangedListener { device ->
                if (currentSource != AudioSource.BLUETOOTH_SCO) return@OnCommunicationDeviceChangedListener
                if (device == null || device.type != AudioDeviceInfo.TYPE_BLUETOOTH_SCO) {
                    Log.w(TAG, "通訊裝置已變更/移除，觸發自動降級")
                    autoFallback(audioRecordProvider?.invoke())
                }
            }
            commDeviceListener = listener
            try {
                audioManager.addOnCommunicationDeviceChangedListener(context.mainExecutor, listener)
            } catch (e: Exception) {
                Log.e(TAG, "註冊 OnCommunicationDeviceChangedListener 失敗", e)
            }
        }
    }

    fun stopMonitoring() {
        if (!monitoring) return
        monitoring = false
        if (Compat.hasAudioDeviceApi) {
            (deviceCallback as? AudioDeviceCallback)?.let {
                try { audioManager.unregisterAudioDeviceCallback(it) } catch (_: Exception) {}
            }
        }
        deviceCallback = null

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (commDeviceListener as? AudioManager.OnCommunicationDeviceChangedListener)?.let {
                try { audioManager.removeOnCommunicationDeviceChangedListener(it) } catch (_: Exception) {}
            }
        }
        commDeviceListener = null
        audioRecordProvider = null
        Log.d(TAG, "路由監聽已停止")
    }

    // ───────────────────────── 切換 ─────────────────────────

    /** @param audioRecord 可為 null（啟動階段尚未建立），此時只做 AudioManager 層級設定。 */
    fun switchRoute(audioRecord: AudioRecord?, target: AudioSource) {
        currentSource = target
        when (target) {
            AudioSource.BLUETOOTH_SCO -> {
                if (!enableBluetoothSco()) {
                    Log.w(TAG, "藍牙 SCO 無法啟用，降級為內建麥克風")
                    currentSource = AudioSource.BUILTIN_MIC
                    clearBtSco()
                    bindDevice(audioRecord, AudioDeviceInfo.TYPE_BUILTIN_MIC)
                    return
                }
                bindDevice(audioRecord, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            }
            AudioSource.WIRED_HEADSET -> {
                clearBtSco(); bindDevice(audioRecord, AudioDeviceInfo.TYPE_WIRED_HEADSET)
            }
            AudioSource.BUILTIN_MIC -> {
                clearBtSco(); bindDevice(audioRecord, AudioDeviceInfo.TYPE_BUILTIN_MIC)
            }
        }
        Log.i(TAG, "路由切換至: $currentSource (AudioRecord=${if (audioRecord != null) "已綁定" else "尚未建立"})")
    }

    private fun enableBluetoothSco(): Boolean {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val btDevice = audioManager.availableCommunicationDevices
                    .find { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (btDevice == null) { Log.w(TAG, "找不到可用的藍牙通訊裝置"); false }
                else audioManager.setCommunicationDevice(btDevice)
            } else {
                @Suppress("DEPRECATION")
                if (!audioManager.isBluetoothScoAvailableOffCall) {
                    Log.w(TAG, "此裝置不支援通話外 SCO"); false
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
        } catch (e: Exception) { Log.w(TAG, "清除 SCO 狀態失敗", e) }
    }

    private fun bindDevice(record: AudioRecord?, type: Int) {
        if (record == null) return
        if (!Compat.hasAudioDeviceApi) {
            // API 19/20 無法指定輸入裝置；藍牙靠 startBluetoothSco() 讓系統改走 SCO，
            // 其餘情況使用系統預設輸入。
            return
        }
        try {
            val target = audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS)
                .firstOrNull { it.type == type }
            record.preferredDevice = target
            if (target != null) Log.i(TAG, "綁定輸入裝置: ${target.productName}")
            else Log.w(TAG, "裝置類型 $type 不存在，改用系統預設")
        } catch (e: Exception) { Log.e(TAG, "綁定裝置失敗", e) }
    }

    /** 目前來源的裝置消失時降級為內建麥克風。 */
    fun autoFallback(audioRecord: AudioRecord?) {
        if (currentSource == AudioSource.BUILTIN_MIC) return
        val targetType = when (currentSource) {
            AudioSource.BLUETOOTH_SCO -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            AudioSource.WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
            else -> return
        }
        val stillPresent = if (!Compat.hasAudioDeviceApi) {
            // 無法列舉裝置：能走到 autoFallback 代表已收到拔除／SCO 斷線廣播，
            // 直接視為不存在並降級。
            false
        } else try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == targetType }
        } catch (e: Exception) { false }

        if (!stillPresent) {
            Log.w(TAG, "$currentSource 已不可用，自動降級為內建麥克風")
            switchRoute(audioRecord, AudioSource.BUILTIN_MIC)
        }
    }

    companion object { private const val TAG = "AudioRouteManager" }
}
