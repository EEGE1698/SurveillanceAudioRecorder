@file:Suppress("DEPRECATION")  // PhoneStateListener 為 API 31 以下的必要相容路徑

package com.surveillance.audio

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
import com.surveillance.audio.storage.PendingPublisher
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
    private var micArbiter: MicArbiter? = null
    @Volatile private var micDataSilent = false     // 收到的資料連續全 0
    @Volatile private var micSysSilenced = false    // 系統回報本 App 的收音被靜音
    @Volatile private var micOthers = 0             // 其他同時收音的 App 數量

    /** 錄音期間每 15 分鐘檢查一次：錄音是否被系統悄悄殺掉（見 RecordingWatchdogWorker）。 */
    private fun scheduleWatchdog() {
        try {
            val req = androidx.work.PeriodicWorkRequestBuilder<RecordingWatchdogWorker>(
                15, java.util.concurrent.TimeUnit.MINUTES
            ).build()
            androidx.work.WorkManager.getInstance(applicationContext).enqueueUniquePeriodicWork(
                RecordingWatchdogWorker.UNIQUE_NAME, androidx.work.ExistingPeriodicWorkPolicy.REPLACE, req
            )
        } catch (e: Exception) { Log.w(TAG, "登記錄音看門狗失敗", e) }
    }

    private fun cancelWatchdog() {
        try { androidx.work.WorkManager.getInstance(applicationContext).cancelUniqueWork(RecordingWatchdogWorker.UNIQUE_NAME) }
        catch (e: Exception) { Log.w(TAG, "取消錄音看門狗失敗", e) }
    }

    /** 合併「資料偵測」與「系統回報」，對畫面廣播：silent,收音來源類型,其他App數 */
    private fun publishMicState() {
        val silent = micDataSilent || micSysSilenced
        micSilentStatic = silent
        micOthersStatic = micOthers
        micCaptureTypeStatic = chunkedRecorder.currentCaptureType()
        broadcastStatus("mic_state", "$silent,$micCaptureTypeStatic,$micOthers")
    }

    /**
     * 系統廣播接收器（需 RECEIVER_EXPORTED，因來源為 system UID）。
     * 註：Android 12+ 改用 setCommunicationDevice 後不再發 SCO 廣播，
     * 主要偵測改由 AudioRouteManager 的裝置監聽負責；此處保留作為舊版路徑。
     */
    private val systemReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    val st = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                    if (st == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                        Log.w(TAG, "藍牙 SCO 斷線（舊版廣播）")
                        audioRouteManager.autoFallback(chunkedRecorder.getAudioRecord())
                    } else if (st == AudioManager.SCO_AUDIO_STATE_CONNECTED) {
                        // 偏好是藍牙而先前降級過：連回來了，確認已恢復
                        audioRouteManager.restorePreferred(chunkedRecorder.getAudioRecord())
                    }
                }
                Intent.ACTION_HEADSET_PLUG -> {
                    when (intent.getIntExtra("state", -1)) {
                        0 -> {
                            Log.w(TAG, "有線耳機拔除")
                            audioRouteManager.autoFallback(chunkedRecorder.getAudioRecord())
                        }
                        1 -> {
                            // 偏好是有線耳機而先前降級過：插回來就自動恢復
                            // （只有帶麥克風的耳機才算；無麥克風的耳機 findWiredInput 會是 null）
                            Log.i(TAG, "有線耳機插入，嘗試恢復偏好音源")
                            audioRouteManager.restorePreferred(chunkedRecorder.getAudioRecord())
                        }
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
        // 音源狀態：「使用者選的」與「實際在用的」。耳機斷線時實際暫時是內建麥克風，
        // 但使用者的選擇保留，裝置回來自動恢復。畫面依這兩個值顯示提示。
        audioRouteManager.onSourceChanged = { preferred, actual ->
            Log.i(TAG, "音源狀態：偏好=$preferred 實際=$actual")
            broadcastStatus("source_changed", "${preferred.name},${actual.name}")
        }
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
            // API 33 以下動態註冊的 receiver 預設是 exported，其他 App 送得進
            // FATAL_ERROR 就能停掉錄音。要求簽章權限即可擋掉外部發送方。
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
                    SettingsManager(this).audioSourcePref = sources[ordinal].name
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
            markState(recording = false)
            stopSelf()
            return
        }

        val dir = getExternalFilesDir("recordings")
        if (dir == null) {
            Log.e(TAG, "無法取得錄音目錄")
            broadcastStatus("fatal", "無法取得儲存目錄，請檢查儲存空間")
            isRecording.set(false)
            Compat.stopForegroundCompat(this)
            stopSelf()
            return
        }
        dir.mkdirs()

        wakeLock?.let { if (!it.isHeld) it.acquire(WAKELOCK_TIMEOUT_MS) }
        // 磁碟 I/O 不可在主執行緒做：遍歷數百個檔案讀 length()/lastModified() 並刪除，
        // 會延遲前台服務啟動（ForegroundServiceDidNotStartInTimeException）或凍結 UI
        CoroutineScope(Dispatchers.IO).launch {
            // 先補發布上次失敗的檔案，再跑保留政策
            // （順序很重要：補發布成功後這些檔才會脫離保護、可被清理）
            try { PendingPublisher.retryAll(this@AudioRecorderService) }
            catch (e: Exception) { Log.e(TAG, "補發布失敗", e) }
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
        // 此時 AudioRecord 尚未建立，故傳 null（switchRoute 已支援）。
        // 音源以「使用者偏好」為準並持久化：Intent 帶來的值會更新偏好；
        // 服務被系統殺掉後自動恢復（intent 為 null）、開機自動啟動時，
        // 也能用回使用者原本選的來源，而不是退回預設。
        val sourceOrdinal = intent?.getIntExtra(EXTRA_AUDIO_SOURCE, -1) ?: -1
        val sources = AudioRouteManager.AudioSource.values()
        val preferred = if (sourceOrdinal in sources.indices) {
            sources[sourceOrdinal].also { settings.audioSourcePref = it.name }
        } else {
            runCatching { AudioRouteManager.AudioSource.valueOf(settings.audioSourcePref) }
                .getOrDefault(AudioRouteManager.AudioSource.BUILTIN_MIC)
        }
        audioRouteManager.selectSource(null, preferred)

        // 麥克風狀態（被系統靜音／恢復）：資料層偵測，供畫面顯示「目前聽不到聲音」
        chunkedRecorder.onMicState = { silent, _ ->
            micDataSilent = silent
            publishMicState()
        }

        // 路由斷線監聽：Android 12+ 的 setCommunicationDevice 不會發舊版 SCO 廣播，
        // 必須靠 AudioDeviceCallback / OnCommunicationDeviceChangedListener 才收得到
        audioRouteManager.audioRecordProvider = { chunkedRecorder.getAudioRecord() }
        audioRouteManager.startMonitoring()

        persistRecordingState(true)
        markState(recording = true)
        CoroutineScope(Dispatchers.IO).launch { chunkedRecorder.start(dir, streamingServer, audioRouteManager) }
        // 麥克風仲裁監看：其他 App 同時收音時，系統可能把我們的錄音靜音（資料全 0）。
        // 這裡只負責偵測與回報，讓使用者知道哪一段沒有聲音。
        micArbiter = MicArbiter(
            this,
            ownSessionId = { chunkedRecorder.getAudioRecord()?.audioSessionId ?: 0 },
            onState = { silenced, others ->
                micSysSilenced = silenced
                micOthers = others
                publishMicState()
            }
        ).also { it.start() }
        startHeartbeat()
        scheduleWatchdog()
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
            // 用 commit 而非 apply：START_STICKY 自癒依賴此旗標，
            // 程序被強制終止時 apply 的非同步寫入可能還沒落盤。
            .edit().putBoolean(KEY_WAS_RECORDING, active).commit()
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

    private fun pauseRecording() {
        if (!isRecording.get()) return
        chunkedRecorder.pause(); markState(recording = true, paused = true); broadcastStatus("paused")
    }
    private fun resumeRecording() {
        if (!isRecording.get()) return
        chunkedRecorder.resume(); markState(recording = true, paused = false); broadcastStatus("recording")
    }
    private fun triggerBookmark() {
        if (!isRecording.get()) return
        // 非同步：pre-roll 傾倒與編碼在背景執行，避免卡住主執行緒造成 ANR
        chunkedRecorder.triggerBookmark(
            onResult = { file ->
                if (file != null) broadcastStatus("bookmark", file.absolutePath)
                else broadcastStatus("bookmark_failed", "Bookmark 建立失敗或已有標記進行中")
            },
            onCompleted = { ok, file ->
                if (ok) broadcastStatus("bookmark_completed", file?.absolutePath)
                else broadcastStatus("bookmark_failed", "重點片段錄製中斷，已保留已錄部分")
            }
        )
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
                // 第二道保險：週期性重播狀態，即使 Activity 錯過了變更廣播，
                // 最多一分鐘內也會自行校正。
                broadcastStatus(if (chunkedRecorder.currentState == ChunkedAudioRecorder.State.PAUSED) "paused" else "recording")
                // 目的地可能在錄音期間恢復（SD 卡插回、雲端重新登入），
                // 每分鐘嘗試補發布一次待發布檔案。
                try { PendingPublisher.retryAll(this@AudioRecorderService) }
                catch (e: Exception) { Log.w(TAG, "補發布重試失敗", e) }
                delay(60000)
            }
        }
    }

    private fun stopRecording() {
        if (!isRecording.getAndSet(false)) return
        Log.i(TAG, "Service 停止")
        persistRecordingState(false)
        markState(recording = false)
        heartbeatJob?.cancel()
        cancelWatchdog()
        micArbiter?.stop(); micArbiter = null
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
            // setForegroundServiceBehavior 需要 androidx.core 1.7.0+，本專案鎖 1.6.0，
            // 保留會直接編譯失敗。它只是「通知立即顯示」的提示，移除不影響錄音功能。
            .setContentTitle("監聽錄音進行中").setContentText("背景錄音與即時串流運作中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(pi)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopPi)
            .setOngoing(true).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        super.onDestroy()
        markState(recording = false)
        unregisterCallStateListener()
        if (receiversRegistered) {
            // 一個實例對應一次反註冊，數量嚴格相符
            try { unregisterReceiver(systemReceiver) } catch (_: Exception) {}
            try { unregisterReceiver(appReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
        if (isRecording.get()) stopRecording()
    }

    /**
     * App 從最近工作清單被滑掉。
     *
     * 語意選擇：**繼續錄音**，只切斷當前分段確保已錄內容落地。
     * 舊版是直接 stopRecording()，但那等於讓「滑掉 App」= 結束整段監控，
     * 與本專案「背景長時間錄音」的產品目標直接衝突，
     * 也讓前台服務、WakeLock、開機自啟這些設計失去意義。
     *
     * 前台服務本來就會在工作被移除後繼續存活，使用者若要停止，
     * 可從通知列的停止鍵或回到 App 操作。
     */
    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        if (isRecording.get()) {
            Log.i(TAG, "工作被移除，切斷當前分段後繼續背景錄音")
            chunkedRecorder.forceRotateChunk()
        }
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
        private const val NOTIFICATION_ID = 1001

        /**
         * 目前是否正在錄音。Service 與 Activity 同屬一個程序，
         * 以此旗標讓 Activity 在 onResume 時能立即取得真實狀態。
         *
         * 為什麼需要：狀態只在「變化時」廣播一次，而 Activity 在背景會
         * 反註冊接收器，若期間被系統回收，重建後永遠等不到廣播，
         * 畫面會停在版面預設的「待命」——但服務其實還在錄音，
         * 造成「通知列顯示錄音中、主頁顯示待命」的矛盾狀態。
         * 程序被殺時此旗標隨之重置為 false，與服務一同消失，語意正確。
         */
        @Volatile
        @JvmStatic
        var isActivelyRecording: Boolean = false
            private set

        /** 目前是否為暫停中（錄音未停止但不寫入）。 */
        @Volatile
        @JvmStatic
        var isPausedState: Boolean = false
            private set

        internal fun markState(recording: Boolean, paused: Boolean = false) {
            isActivelyRecording = recording
            isPausedState = paused
            if (!recording) { micSilentStatic = false; micOthersStatic = 0 }
        }

        /** 麥克風目前是否被系統靜音／收到全 0（供 Activity 重建時校正畫面）。 */
        @Volatile @JvmStatic var micSilentStatic: Boolean = false
            internal set
        /** 其他同時在收音的 App 數量。 */
        @Volatile @JvmStatic var micOthersStatic: Int = 0
            internal set
        /** 目前使用的收音來源類型（CAMCORDER／MIC…）。 */
        @Volatile @JvmStatic var micCaptureTypeStatic: String = ""
            internal set
        /**
         * WakeLock 逾時。心跳每分鐘續約，故不需設得很長；
         * 設短一點可縮小「服務異常死亡但程序仍在」時的耗電窗口。
         */
        private const val WAKELOCK_TIMEOUT_MS = 15 * 60 * 1000L
        private const val STATE_PREFS = "recorder_state"
        private const val KEY_WAS_RECORDING = "was_recording"
        private const val RECOVERY_NOTIFICATION_ID = 3002
        private const val START_FAILED_NOTIFICATION_ID = 3003
        /** 內部控制廣播的簽章保護權限，防止其他 App 偽造控制廣播 */
        const val PERM_INTERNAL = "com.surveillance.audio.permission.INTERNAL_BROADCAST"
        private const val TAG = "AudioRecorderService"
    }
}