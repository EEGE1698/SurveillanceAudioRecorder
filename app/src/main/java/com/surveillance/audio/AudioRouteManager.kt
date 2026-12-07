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

    /** 目前「實際」生效的來源。裝置斷線時會暫時變成 BUILTIN_MIC。 */
    @Volatile private var currentSource = AudioSource.BUILTIN_MIC
    fun getCurrentSource(): AudioSource = currentSource

    /**
     * 使用者「選擇」的來源（偏好）。只有使用者自己改選才會變；
     * 裝置斷線只會讓 currentSource 暫時退回內建麥克風，偏好不變，
     * 裝置回來時就自動恢復成偏好的來源。
     */
    @Volatile private var preferredSource = AudioSource.BUILTIN_MIC
    fun getPreferredSource(): AudioSource = preferredSource

    /** 使用者（或服務啟動時載入的設定）選擇音源。 */
    fun selectSource(audioRecord: AudioRecord?, source: AudioSource) {
        preferredSource = source
        lastPreferredSource = source
        switchRoute(audioRecord, source)
    }

    /**
     * 偏好的耳機／藍牙回來了：自動恢復。
     * @return 是否已恢復為偏好的來源
     */
    fun restorePreferred(audioRecord: AudioRecord?): Boolean {
        val want = preferredSource
        if (want == AudioSource.BUILTIN_MIC || currentSource == want) return false
        val available = try {
            when (want) {
                AudioSource.WIRED_HEADSET -> findWiredInput() != null
                AudioSource.BLUETOOTH_SCO ->
                    Compat.hasAudioDeviceApi &&
                        audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).any { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                else -> false
            }
        } catch (e: Exception) { false }
        if (!available) return false
        switchRoute(audioRecord, want)
        val ok = currentSource == want
        if (ok) Log.i(TAG, "偏好的音源已回來，自動恢復為 $want")
        return ok
    }

    /** 由 Service 設定：路由失效時要拿哪個 AudioRecord 來重新綁定 */
    var audioRecordProvider: (() -> AudioRecord?)? = null

    /**
     * 實際使用的來源與使用者要求的不同時通知（例如藍牙／有線耳機不存在而降級為內建麥克風）。
     * 畫面上的音源清單必須跟著同步，否則清單顯示「有線」、實際卻在用內建麥克風，
     * 使用者無從得知。
     */
    var onSourceChanged: ((requested: AudioSource, actual: AudioSource) -> Unit)? = null

    private var lastNotifiedActual: AudioSource? = null

    /** 通知畫面「使用者偏好的來源」與「目前實際生效的來源」。 */
    private fun notifySourceChanged(@Suppress("UNUSED_PARAMETER") requested: AudioSource, actual: AudioSource) {
        lastNotifiedActual = actual
        try { onSourceChanged?.invoke(preferredSource, actual) } catch (e: Exception) { Log.w(TAG, "通知音源變更失敗", e) }
    }

    /** 目前可用的有線耳機麥克風輸入（3.5mm 或 USB）。API 23 以前無法列舉，回傳 null。 */
    private fun findWiredInput(): AudioDeviceInfo? {
        if (!Compat.hasAudioDeviceApi) return null
        return try {
            audioManager.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
            }
        } catch (e: Exception) { null }
    }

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
            override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>?) {
                added ?: return
                // 使用者偏好的耳機／藍牙之前斷線過，現在回來了 → 自動恢復
                if (preferredSource != AudioSource.BUILTIN_MIC && currentSource != preferredSource) {
                    if (restorePreferred(audioRecordProvider?.invoke())) {
                        notifySourceChanged(preferredSource, currentSource)
                        return
                    }
                }
                // 耳機／藍牙插入時，系統預設輸入可能改走耳機麥克風。
                // 目前實際來源是內建麥克風（偏好「本機」，或偏好的裝置還沒好），
                // 就把輸入重新釘回內建麥克風，不被新裝置搶走。
                if (currentSource == AudioSource.BUILTIN_MIC && added.any { it.isSource }) {
                    Log.i(TAG, "偵測到新輸入裝置，重新綁定內建麥克風")
                    bindDevice(audioRecordProvider?.invoke(), AudioDeviceInfo.TYPE_BUILTIN_MIC)
                }
            }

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
                    lastActualSource = currentSource
                    notifySourceChanged(target, AudioSource.BUILTIN_MIC)
                    return
                }
                bindDevice(audioRecord, AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
            }
            AudioSource.WIRED_HEADSET -> {
                clearBtSco()
                // v1.0.15：沒有有線耳機麥克風時，舊版只記一行日誌、清單卻停在「有線」，
                // 實際收的是系統預設（內建麥克風）。現在明確降級並通知畫面。
                val wired = findWiredInput()
                if (Compat.hasAudioDeviceApi && wired == null) {
                    Log.w(TAG, "找不到有線耳機麥克風，改用內建麥克風")
                    currentSource = AudioSource.BUILTIN_MIC
                    bindDevice(audioRecord, AudioDeviceInfo.TYPE_BUILTIN_MIC)
                    lastActualSource = currentSource
                    notifySourceChanged(target, AudioSource.BUILTIN_MIC)
                    return
                }
                bindDevice(audioRecord, wired?.type ?: AudioDeviceInfo.TYPE_WIRED_HEADSET)
            }
            AudioSource.BUILTIN_MIC -> {
                clearBtSco(); bindDevice(audioRecord, AudioDeviceInfo.TYPE_BUILTIN_MIC)
            }
        }
        lastActualSource = currentSource
        Log.i(TAG, "路由切換至: $currentSource (偏好=$preferredSource, AudioRecord=${if (audioRecord != null) "已綁定" else "尚未建立"})")
        if (lastNotifiedActual != currentSource) notifySourceChanged(target, currentSource)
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
            // 只是「暫時」退回內建麥克風：preferredSource 不動，裝置回來時自動恢復
            Log.w(TAG, "$currentSource 已不可用，暫時改用內建麥克風（偏好 $preferredSource 保留，裝置回來自動恢復）")
            switchRoute(audioRecord, AudioSource.BUILTIN_MIC)
        }
    }

    companion object {
        private const val TAG = "AudioRouteManager"

        /**
         * 最近一次實際生效的來源（跨程序內的 Activity／Service 共用）。
         * Activity 在背景被回收後重建時，靠它把音源清單校正回實際狀態。
         */
        @Volatile var lastActualSource: AudioSource = AudioSource.BUILTIN_MIC

        /** 最近一次的使用者偏好（供 Activity 重建時顯示「暫時改用內建，接回後恢復」）。 */
        @Volatile var lastPreferredSource: AudioSource = AudioSource.BUILTIN_MIC
    }
}
