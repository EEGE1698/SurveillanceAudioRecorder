@file:Suppress("DEPRECATION")  // PhoneStateListener 為 API 31 以下的必要相容路徑

package com.surveillance.audio

import java.io.File
import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.telephony.PhoneStateListener
import android.telephony.TelephonyCallback
import android.telephony.TelephonyManager
import android.media.AudioManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.surveillance.audio.recorder.ChunkedAudioRecorder
import com.surveillance.audio.streaming.AudioStreamingServer
import kotlinx.coroutines.*
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

class AudioRecorderService : Service() {
    private lateinit var chunkedRecorder: ChunkedAudioRecorder
    private lateinit var audioRouteManager: AudioRouteManager
    private var streamingServer: AudioStreamingServer? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private val isRecording = AtomicBoolean(false)
    private var heartbeatJob: Job? = null
    private val heartbeatCounter = AtomicLong(0)
    private var lastHeartbeatTime = 0L
    private var receiversRegistered = false
    private var telephonyManager: TelephonyManager? = null
    private var telephonyCallback: Any? = null

    /**
     * 系統廣播接收器（需 RECEIVER_EXPORTED，因來源為 system UID）。
     * 註：Android 12+ 改用 setCommunicationDevice 後不再發 SCO 廣播，
     * 主要偵測改由 AudioRouteManager 的裝置監聽負責；此處保留作為舊版路徑。
     */
    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    if (intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                        == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                        Log.w(TAG, "藍牙 SCO 斷線（舊版廣播）")
                        audioRouteManager.autoFallback(chunkedRecorder.getAudioRecord())
                    }
                }
                Intent.ACTION_HEADSET_PLUG -> {
                    if (intent.getIntExtra("state", -1) == 0) {
                        Log.w(TAG, "有線耳機拔除")
                        audioRouteManager.autoFallback(chunkedRecorder.getAudioRecord())
                    }
                }
            }
        }
    }

    /** App 內部廣播接收器（RECEIVER_NOT_EXPORTED）。 */
    private val appReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_INTERRUPT -> {
                    Log.w(TAG, "中斷廣播：切斷分段")
                    if (isRecording.get()) chunkedRecorder.forceRotateChunk()
                }
                "com.surveillance.audio.FATAL_ERROR" -> {
                    val msg = intent.getStringExtra("message") ?: "未知錯誤"
                    Log.e(TAG, "致命錯誤: $msg")
                    broadcastStatus("fatal", msg)
                    // 關鍵：錄音器已自行終止，若服務不同步收攤，
                    // isRecording 會永遠停在 true —— WakeLock continue 持有、
                    // 前台通知不消失、心跳持續跑，而且使用者再按「開始錄音」
                    // 會被 getAndSet(true) 擋掉，等同整個 App 卡死只能強制停止。
                    stopRecording()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        chunkedRecorder = ChunkedAudioRecorder(this)
        audioRouteManager = AudioRouteManager(this)
        // setReferenceCounted(false)：心跳會週期性重新 acquire() 以續期，
        // 非計數模式下重複 acquire 只是重設逾時，不會累積計數而導致 release() 放不掉。
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SurveillanceAudio::RecordingWakeLock")
            .apply { setReferenceCounted(false) }
        // 系統廣播（耳機拔插／SCO）來自 system UID，若以 RECEIVER_NOT_EXPORTED
        // 註冊會被直接擋掉。這裡用「兩個獨立的 receiver 實例」分別註冊，
        // 使註冊與反註冊嚴格一對一，不依賴框架對同一實例重複註冊的內部行為。
        val systemFilter = IntentFilter().apply {
            addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            addAction(Intent.ACTION_HEADSET_PLUG)
        }
        val appFilter = IntentFilter().apply {
            addAction(ACTION_INTERRUPT)
            addAction("com.surveillance.audio.FATAL_ERROR")
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(systemReceiver, systemFilter, Context.RECEIVER_EXPORTED)
            registerReceiver(appReceiver, appFilter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(systemReceiver, systemFilter)
            registerReceiver(appReceiver, appFilter, PERM_INTERNAL, null)
        }
        receiversRegistered = true
        registerCallStateListener()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // START_STICKY 重啟時 intent 為 null：此時服務既未進前台也不在錄音，
        // 放著會變成一個空掛在背景的 Service，直接收掉。
        if (intent?.action == null) {
            // 系統以 START_STICKY 重啟服務時 intent 為 null。
            // 若上次是在錄音中被殺掉，嘗試自動恢復；否則收掉空掛的服務。
            if (!isRecording.get()) {
                if (wasRecordingPersisted()) {
                    Log.i(TAG, "服務曾在錄音中被系統終止，嘗試自動恢復")
                    startRecording(null)
                    // startRecording 失敗時自身會還原狀態並 stopSelf
                    if (!isRecording.get()) notifyRecoveryFailed()
                } else {
                    Log.i(TAG, "無動作的重啟，停止服務")
                    stopSelf()
                }
            }
            return START_STICKY
        }
        when (intent.action) {
            ACTION_START -> startRecording(intent)
            ACTION_STOP -> stopRecording()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_BOOKMARK -> triggerBookmark()
            ACTION_INTERRUPT -> { if (isRecording.get()) { Log.w(TAG, "中斷指令：切斷分段"); chunkedRecorder.forceRotateChunk() } }
            ACTION_SWITCH_ROUTE -> {
                // 未帶 extra 或帶入非法值時，values()[ordinal] 會拋
                // ArrayIndexOutOfBoundsException 導致服務閃退
                val ordinal = intent.getIntExtra(EXTRA_AUDIO_SOURCE, -1)
                val sources = AudioRouteManager.AudioSource.values()
                if (ordinal in sources.indices) {
                    chunkedRecorder.switchAudioRoute(sources[ordinal])
                } else {
                    Log.w(TAG, "忽略非法的音源索引: $ordinal")
                }
            }
        }
        return START_STICKY
    }

    private fun startRecording(intent: Intent?) {
        if (isRecording.getAndSet(true)) return

        // 最優先：必須在 startForegroundService() 後 5 秒內進入前台，
        // 否則系統拋 ForegroundServiceDidNotStartInTimeException。
        // 任何提早 return 的路徑都必須排在這之後。
        if (!enterForeground()) {
            isRecording.set(false)
            stopSelf()
            return
        }

        // currentDir() 已保證目錄存在（選外部但外部不可用時會退回內部私有），不會回傳 null
        val dir: File = RecordingStorage.currentDir(this)

        wakeLock?.let { if (!it.isHeld) it.acquire(WAKELOCK_TIMEOUT_MS) }
        // 磁碟 I/O 不可在主執行緒做：遍歷數百個檔案讀 length()/lastModified() 並刪除，
        // 會延遲前台服務啟動（ForegroundServiceDidNotStartInTimeException）或凍結 UI
        CoroutineScope(Dispatchers.IO).launch {
            try { StorageManager(this@AudioRecorderService).runRetentionPolicy() }
            catch (e: Exception) { Log.e(TAG, "保留政策執行失敗", e) }
        }

        val settings = SettingsManager(this)
        streamingServer = if (!settings.streamingEnabled) {
            settings.streamingToken = null
            Log.i(TAG, "串流未啟用（可於設定開啟）")
            null
        } else try {
            AudioStreamingServer.create().also { settings.streamingToken = it.token; settings.streamingPort = it.port }
        } catch (e: Exception) {
            Log.e(TAG, "串流伺服器啟動失敗，僅錄音不串流", e)
            settings.streamingToken = null
            null
        }

        // 路由：先讓 AudioManager 完成 SCO／通訊裝置綁定，
        // 此時 AudioRecord 尚未建立，故傳 null（switchRoute 已支援）
        val sourceOrdinal = intent?.getIntExtra(EXTRA_AUDIO_SOURCE, -1) ?: -1
        val sources = AudioRouteManager.AudioSource.values()
        if (sourceOrdinal in sources.indices) {
            audioRouteManager.switchRoute(null, sources[sourceOrdinal])
        }

        // 路由斷線監聽：Android 12+ 的 setCommunicationDevice 不會發舊版 SCO 廣播，
        // 必須靠 AudioDeviceCallback / OnCommunicationDeviceChangedListener 才收得到
        audioRouteManager.audioRecordProvider = { chunkedRecorder.getAudioRecord() }
        audioRouteManager.startMonitoring()

        persistRecordingState(true)
        CoroutineScope(Dispatchers.IO).launch { chunkedRecorder.start(dir, streamingServer, audioRouteManager) }
        startHeartbeat()
        broadcastStatus("recording")
        Log.i(TAG, "Service 啟動")
    }

    /**
     * 進入前台。targetSdk 34 起，具 foregroundServiceType 的服務應以
     * 明確型別呼叫 startForeground，避免 MissingForegroundServiceTypeException。
     */
    /**
     * 動態註冊通話狀態監聽。
     *
     * 不使用 Manifest 靜態 receiver 接收 PHONE_STATE：靜態隱式廣播在新版
     * Android 上的可靠性隨版本與廠商而異，而服務執行中動態註冊的
     * TelephonyCallback / PhoneStateListener 行為明確且不受該限制影響。
     * 需要 READ_PHONE_STATE 執行期權限；未授權時僅記錄，不影響錄音。
     */
    private fun registerCallStateListener() {
        try {
            val tm = getSystemService(Context.TELEPHONY_SERVICE) as? TelephonyManager ?: return
            telephonyManager = tm
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cb = object : TelephonyCallback(), TelephonyCallback.CallStateListener {
                    override fun onCallStateChanged(state: Int) = handleCallState(state)
                }
                telephonyCallback = cb
                tm.registerTelephonyCallback(mainExecutor, cb)
            } else {
                @Suppress("DEPRECATION")
                val listener = object : PhoneStateListener() {
                    @Deprecated("Deprecated in Java")
                    override fun onCallStateChanged(state: Int, phoneNumber: String?) = handleCallState(state)
                }
                telephonyCallback = listener
                @Suppress("DEPRECATION")
                tm.listen(listener, PhoneStateListener.LISTEN_CALL_STATE)
            }
            Log.i(TAG, "通話狀態監聽已註冊")
        } catch (e: SecurityException) {
            Log.w(TAG, "缺少 READ_PHONE_STATE，來電不會自動切斷分段", e)
        } catch (e: Exception) {
            Log.e(TAG, "註冊通話狀態監聽失敗", e)
        }
    }

    private fun handleCallState(state: Int) {
        if (state == TelephonyManager.CALL_STATE_RINGING ||
            state == TelephonyManager.CALL_STATE_OFFHOOK) {
            if (isRecording.get()) {
                Log.w(TAG, "偵測到通話，切斷目前分段")
                chunkedRecorder.forceRotateChunk()
            }
        }
    }

    private fun unregisterCallStateListener() {
        try {
            val tm = telephonyManager ?: return
            val cb = telephonyCallback
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && cb is TelephonyCallback) {
                tm.unregisterTelephonyCallback(cb)
            } else if (cb is PhoneStateListener) {
                @Suppress("DEPRECATION")
                tm.listen(cb, PhoneStateListener.LISTEN_NONE)
            }
        } catch (e: Exception) { Log.e(TAG, "取消通話狀態監聽失敗", e) }
        telephonyCallback = null
        telephonyManager = null
    }

    private fun wasRecordingPersisted(): Boolean =
        getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).getBoolean(KEY_WAS_RECORDING, false)

    private fun persistRecordingState(active: Boolean) {
        getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_WAS_RECORDING, active).apply()
    }

    /**
     * 自動恢復失敗時提示使用者。
     * Android 14 對麥克風型前台服務有 while-in-use 限制，
     * 背景恢復可能直接被系統拒絕，此時不應靜默失敗。
     */
    private fun notifyRecoveryFailed() {
        try {
            val pi = PendingIntent.getActivity(
                this, 2, Intent(this, MainActivity::class.java),
                Compat.pendingIntentFlags()
            )
            val n = NotificationCompat.Builder(this, SurveillanceApp.CHANNEL_ID)
                .setContentTitle("錄音已中斷")
                .setContentText("系統終止了錄音服務且無法自動恢復，請點此重新開始")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi).setAutoCancel(true).build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .notify(RECOVERY_NOTIFICATION_ID, n)
        } catch (e: Exception) { Log.e(TAG, "恢復失敗通知發送失敗", e) }
    }

    private fun enterForeground(): Boolean {
        return try {
            val notification = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
            true
        } catch (e: Exception) {
            Log.e(TAG, "startForeground 失敗（可能缺少麥克風前台服務權限）", e)
            broadcastStatus("fatal", "無法啟動前台服務：${e.message}")
            // Android 14 對麥克風型 FGS 的 while-in-use 限制是在這裡才拋例外，
            // 不會傳回 BootReceiver 的 try/catch。若只發廣播，開機自動啟動失敗時
            // App 沒開著就沒有任何人收得到，等同靜默失敗——故一律補一則通知。
            notifyStartFailed()
            false
        }
    }

    /** 前台服務啟動被系統拒絕（常見於開機／背景啟動麥克風 FGS）時提醒使用者。 */
    private fun notifyStartFailed() {
        try {
            val pi = PendingIntent.getActivity(
                this, 3, Intent(this, MainActivity::class.java), Compat.pendingIntentFlags()
            )
            val n = NotificationCompat.Builder(this, SurveillanceApp.CHANNEL_ID)
                .setContentTitle("錄音未能啟動")
                .setContentText("系統限制背景啟動麥克風，請點此手動開始錄音")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi).setAutoCancel(true).build()
            (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                .notify(START_FAILED_NOTIFICATION_ID, n)
        } catch (e: Exception) { Log.e(TAG, "啟動失敗通知發送失敗", e) }
    }

    private fun pauseRecording() { if (!isRecording.get()) return; chunkedRecorder.pause(); broadcastStatus("paused") }
    private fun resumeRecording() { if (!isRecording.get()) return; chunkedRecorder.resume(); broadcastStatus("recording") }
    private fun triggerBookmark() {
        if (!isRecording.get()) return
        // 非同步：pre-roll 傾倒與編碼在背景執行，避免卡住主執行緒造成 ANR
        chunkedRecorder.triggerBookmark { file ->
            if (file != null) broadcastStatus("bookmark", file.absolutePath)
            else broadcastStatus("bookmark_failed", "Bookmark 建立失敗或已有標記進行中")
        }
    }

    private fun startHeartbeat() {
        heartbeatCounter.set(0); lastHeartbeatTime = System.currentTimeMillis()
        heartbeatJob = CoroutineScope(Dispatchers.IO).launch {
            while (isRecording.get() && isActive) {
                val c = heartbeatCounter.incrementAndGet()
                val elapsed = System.currentTimeMillis() - lastHeartbeatTime
                lastHeartbeatTime = System.currentTimeMillis()
                // 主動續期，不可等到 isHeld 變 false 才補救：
                // WakeLock 一過期 CPU 就可能休眠，而負責補救的 delay() 本身在休眠時
                // 不會準時醒來，空窗會遠大於心跳間隔，錄音執行緒被凍住即造成丟幀。
                // 非計數模式下重複 acquire() 等同重設逾時。
                wakeLock?.let {
                    try { it.acquire(WAKELOCK_TIMEOUT_MS) }
                    catch (e: Exception) { Log.e(TAG, "WakeLock 續期失敗", e) }
                }
                Log.i(TAG, "HEARTBEAT #$c elapsed=${elapsed}ms wakelock=${wakeLock?.isHeld}")
                delay(60000)
            }
        }
    }

    private fun stopRecording() {
        if (!isRecording.getAndSet(false)) {
            // 未在錄音時收到停止指令（例如服務空閒時被送了 ACTION_STOP）：
            // 若只 return，服務會一直空掛在背景，這裡直接收掉。
            Compat.stopForegroundCompat(this)
            stopSelf()
            return
        }
        Log.i(TAG, "Service 停止")
        persistRecordingState(false)
        heartbeatJob?.cancel()
        audioRouteManager.stopMonitoring()
        chunkedRecorder.stop()
        streamingServer?.shutdown(); streamingServer = null
        SettingsManager(this).streamingToken = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        Compat.stopForegroundCompat(this); stopSelf()
        broadcastStatus("idle")
    }

    private fun broadcastStatus(status: String, extra: String? = null) {
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).apply {
            setPackage(packageName)   // 限定自家套件，避免隱式廣播外洩
            putExtra("status", status)
            putExtra("timestamp", System.currentTimeMillis())
            extra?.let { putExtra("extra", it) }
        })
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), Compat.pendingIntentFlags())
        val stopPi = PendingIntent.getService(this, 1, Intent(this, AudioRecorderService::class.java).apply { action = ACTION_STOP }, Compat.pendingIntentFlags())
        return NotificationCompat.Builder(this, SurveillanceApp.CHANNEL_ID)
            .setContentTitle("監聽錄音進行中").setContentText("背景錄音與即時串流運作中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(pi)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopPi)
            .setOngoing(true).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        super.onDestroy()
        unregisterCallStateListener()
        if (receiversRegistered) {
            // 一個實例對應一次反註冊，數量嚴格相符
            try { unregisterReceiver(systemReceiver) } catch (_: Exception) {}
            try { unregisterReceiver(appReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
        if (isRecording.get()) stopRecording()
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        // App 從最近工作清單滑掉：確保錄音安全落地
        if (isRecording.get()) { Log.w(TAG, "工作被移除，緊急停止"); stopRecording() }
    }

    companion object {
        const val ACTION_START = "com.surveillance.audio.START"
        const val ACTION_STOP = "com.surveillance.audio.STOP"
        const val ACTION_PAUSE = "com.surveillance.audio.PAUSE"
        const val ACTION_RESUME = "com.surveillance.audio.RESUME"
        const val ACTION_INTERRUPT = "com.surveillance.audio.INTERRUPT"
        const val ACTION_BOOKMARK = "com.surveillance.audio.BOOKMARK"
        const val ACTION_SWITCH_ROUTE = "com.surveillance.audio.SWITCH_ROUTE"
        const val ACTION_STATUS_CHANGED = "com.surveillance.audio.STATUS_CHANGED"
        const val EXTRA_AUDIO_SOURCE = "audio_source"
        /** 內部控制廣播的簽章保護權限，防止其他 App 偽造控制廣播（release 版以自簽金鑰最有效） */
        const val PERM_INTERNAL = "com.surveillance.audio.permission.INTERNAL_BROADCAST"
        private const val NOTIFICATION_ID = 1001
        /**
         * WakeLock 逾時。心跳每分鐘續約，故不需設得很長；
         * 設短一點可縮小「服務異常死亡但程序仍在」時的耗電窗口。
         */
        private const val WAKELOCK_TIMEOUT_MS = 15 * 60 * 1000L
        private const val STATE_PREFS = "recorder_state"
        private const val KEY_WAS_RECORDING = "was_recording"
        private const val RECOVERY_NOTIFICATION_ID = 3002
        private const val START_FAILED_NOTIFICATION_ID = 3003
        private const val TAG = "AudioRecorderService"
    }
}