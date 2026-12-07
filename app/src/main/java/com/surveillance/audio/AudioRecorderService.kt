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
import com.surveillance.audio.callrec.CallController
import com.surveillance.audio.callrec.CallRec
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
    /** 通話錄音總指揮（第十八輪）。建立失敗時為 null，通話處理退回第十七輪的直接切標。 */
    @Volatile private var callController: CallController? = null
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
    /** 上一個通話狀態，用於偵測真正的狀態轉換（避免重複觸發）。 */
    @Volatile private var lastCallState = TelephonyManager.CALL_STATE_IDLE
    /** 目前是否視為通話中。通話中又有插播來電（RINGING）仍屬原通話，不能把它當成結束。不受錄音啟停影響。 */
    @Volatile private var inCall = false
    /** 環境錄音器已啟動（命令通道已建立）。在這之前收到的通話開始，改由啟動後的「接續通話」處理。 */
    @Volatile private var recorderReady = false
    /**
     * 錄音器的「啟動」一律排進這條單一執行緒，依序執行（第二十輪）。
     * 舊版每次啟動都開一個新協程：快速按「開始→停止→開始」時，幾個啟動協程可能同時在跑、
     * 彼此與停止的先後順序也不保證。
     */
    private val lifecycleExec: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "rec-lifecycle").also { it.isDaemon = true } }
    /** 保護 recorderReady 的「檢查＋設定」與停止時的重置不交錯。 */
    private val lifeLock = Any()
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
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
                "com.surveillance.audio.CALL_SILENCED" -> {
                    // 錄音器偵測到通話中麥克風被系統靜音：如實回報，不讓使用者誤以為有錄到
                    Log.w(TAG, "通話中環境錄音疑似被系統靜音")
                    broadcastStatus("call_silenced", "通話中系統已靜音麥克風，這段環境錄音可能是空白")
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
            addAction("com.surveillance.audio.CALL_SILENCED")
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
                    // 帶上次的音源一併恢復，避免退回內建麥克風
                    startRecording(Intent(this, AudioRecorderService::class.java).apply {
                        action = ACTION_START
                        putExtra(EXTRA_AUDIO_SOURCE, lastSourceOrdinal())
                    })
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
                    // 使用者的選擇一律記成「偏好」（含不在錄音時）：重開 App、被系統終止後自動恢復都沿用它。
                    SettingsManager(this).audioSourcePref = sources[ordinal].name
                    if (isRecording.get()) {
                        // 經 AudioRouteManager 切換：它負責藍牙 SCO／通訊裝置的啟停，
                        // 並更新 currentSource，路徑失效時的自動降級才知道「現在用的是藍牙」。
                        // 舊版只對 AudioRecord 設 preferredDevice：API 31 以下根本沒啟用 SCO，
                        // currentSource 也沒更新，錄音中切到藍牙等於沒切，拔掉也不會降級。
                        // 用 selectSource 而不是 switchRoute：它同時把「偏好」改成使用者剛選的來源，
                        // 斷線只會暫時退回內建麥克風，偏好的裝置回來時 restorePreferred() 才知道要恢復成哪一個。
                        audioRouteManager.selectSource(chunkedRecorder.getAudioRecord(), sources[ordinal])
                        // 記住最新選擇：被系統終止後自動恢復時沿用，而不是退回開始錄音時選的那個。
                        persistLastSource(ordinal)
                    }
                } else {
                    Log.w(TAG, "忽略非法的音源索引: $ordinal")
                }
            }
        }
        return START_STICKY
    }

    private fun startRecording(intent: Intent?) {
        if (isRecording.getAndSet(true)) return

        // 先歸零體感統計，使第一則通知顯示 00:00:00／第 1 段，而非上一輪的殘值。
        // 錄音器 start() 內也會再 reset 一次（以實際取樣率），這裡只為首則通知乾淨。
        RecordingStats.reset(SettingsManager(this).sampleRate)

        // 最優先：必須在 startForegroundService() 後 5 秒內進入前台，
        // 否則系統拋 ForegroundServiceDidNotStartInTimeException。
        // 任何提早 return 的路徑都必須排在這之後。
        if (!enterForeground()) {
            isRecording.set(false)
            markState(recording = false)
            // 開機自動啟動：Android 14 的 startForegroundService() 可以先成功，拒絕發生在上面的 startForeground()，
            // BootReceiver 的 try/catch 接不到；而且此時沒有畫面可以顯示錯誤，使用者會以為正在錄音。改發通知請他手動開始。
            if (intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true) {
                try { BootReceiver.notifyManualStart(this) } catch (_: Throwable) {}
            }
            stopSelf()
            return
        }

        // getExternalFilesDir 偶爾回 null（外部儲存暫時卸載）。
        // 不再直接判致命——退回 App 內部 filesDir，與 AppPrivateStore 的保底一致，
        // 至少保住最基本的錄音能力。
        val dir = (getExternalFilesDir("recordings") ?: java.io.File(filesDir, "recordings"))
        if (!dir.exists() && !dir.mkdirs()) {
            Log.e(TAG, "無法建立錄音目錄")
            broadcastStatus("fatal", "無法建立儲存目錄，請檢查儲存空間")
            isRecording.set(false)
            Compat.stopForegroundCompat(this)
            stopSelf()
            return
        }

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
        // 第一則前台通知是在 streamingServer 賦值之前建的，會漏掉「區網串流開啟」；
        // 賦值後立刻補發一次，不必等一分鐘後的心跳才修正。
        updateNotification(paused = false)

        // 路由：先讓 AudioManager 完成 SCO／通訊裝置綁定，
        // 此時 AudioRecord 尚未建立，故傳 null（switchRoute 已支援）。
        // 音源以「使用者偏好」為準並持久化：Intent 帶來的值會更新偏好；
        // 服務被系統殺掉後自動恢復（intent 為 null）、開機自動啟動時，
        // 也能用回使用者原本選的來源，而不是退回預設。
        val sourceOrdinal = intent?.getIntExtra(EXTRA_AUDIO_SOURCE, -1) ?: -1
        val sources = AudioRouteManager.AudioSource.values()
        val preferred = if (sourceOrdinal in sources.indices) {
            sources[sourceOrdinal].also {
                settings.audioSourcePref = it.name
                // 記住本次音源：被系統終止後自動恢復時沿用，否則會退回內建麥克風、
                // 丟失使用者原本選的藍牙／有線。
                persistLastSource(sourceOrdinal)
            }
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
        createCallController(dir)
        launchRecorderStart(dir)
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
     * 排程錄音器的啟動。
     *
     * 舊版是 `CoroutineScope(IO).launch { chunkedRecorder.start(...) }`，有兩個洞：
     *  1. 按下開始後立刻按停止：stop() 先到，排隊中的 start() 才執行，錄音在服務已停止之後才冒出來
     *     （沒有前台通知、使用者以為停了，麥克風卻還在收音）。
     *  2. 停止後立刻再開始：新啟動與舊 session 的收尾同時進行，舊收尾拆掉新 session 剛建好的東西。
     * 現在：要求的當下（主執行緒）取號；排進單一執行緒；先等舊 session 收尾完，再帶著號碼啟動，
     * 號碼過期（期間有停止）錄音器會直接拒絕。
     */
    private fun launchRecorderStart(dir: java.io.File) {
        // 在「要求」的當下把號碼與要用的物件抓好：稍後執行時，欄位可能已被停止／重啟改掉。
        val ticket = chunkedRecorder.ticket()
        val server = streamingServer
        val route = audioRouteManager
        try {
            lifecycleExec.execute { runRecorderStart(ticket, dir, server, route) }
        } catch (t: Throwable) {   // 例如服務已在銷毀、執行緒池已關閉
            Log.e(TAG, "排程錄音器啟動失敗", t)
            abortStart(ticket, "無法啟動錄音：${t.message}")
        }
    }

    /** 在 lifecycleExec 上執行。 */
    private fun runRecorderStart(ticket: Int, dir: java.io.File, server: AudioStreamingServer?, route: AudioRouteManager) {
        // 快速「停止→再開始」時，舊 session 的收尾（關檔、放掉 AudioRecord）可能還在跑，先等它完成。
        // 等待期間若又按了停止，號碼已作廢，下面的 start 會拒絕。
        if (!chunkedRecorder.awaitIdle(START_WAIT_IDLE_MS)) {
            Log.e(TAG, "上一個錄音遲遲沒有收尾完成，放棄這次啟動")
            abortStart(ticket, "上一個錄音尚未收尾完成，請稍後再按一次開始")
            return
        }
        val started = try {
            chunkedRecorder.start(dir, server, route, ticket)
        } catch (t: Throwable) {
            Log.e(TAG, "錄音器啟動丟出例外", t)
            abortStart(ticket, "錄音啟動失敗：${t.message}")
            return
        }
        if (!started) {
            // 期間有人按了停止（號碼作廢）：服務已經收攤，什麼都不用做。
            // 若號碼其實還有效卻被拒絕（理論上不會發生），abortStart 會把狀態收乾淨。
            Log.i(TAG, "啟動要求已過期或被拒絕，略過")
            abortStart(ticket, "錄音器拒絕啟動")
            return
        }
        // 設定「已就緒」要和停止時的重置互斥：停止若在這之前發生，isRecording 已是 false，就不能再把它設回 true，
        // 否則下一次錄音一開始就被誤判成「已就緒」，通話開始的切標命令會被丟進還不存在的命令通道。
        synchronized(lifeLock) {
            if (!isRecording.get() || ticket != chunkedRecorder.ticket()) return
            recorderReady = true
        }
        // 服務是在通話進行中才啟動（例如被系統殺掉後 START_STICKY 重啟）：把進行中的通話接起來。
        // 必須等錄音器啟動之後（命令通道才存在），否則切標命令會被丟掉。
        if (inCall && isRecording.get()) {
            Log.w(TAG, "錄音啟動時通話已在進行中")
            beginCall(callController, incoming = false)
        }
    }

    /**
     * 啟動失敗的收尾。一律回到主執行緒處理，與開始／停止指令序列化：
     * 只有「這次要求還是最新的」才動作，不會誤殺之後重新開始的錄音。
     */
    private fun abortStart(ticket: Int, message: String) {
        mainHandler.post {
            if (!isRecording.get() || ticket != chunkedRecorder.ticket()) return@post
            broadcastStatus("fatal", message)
            stopRecording()
        }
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

    /**
     * 通話狀態處理。
     *
     * 平台事實（已查證 Android 官方文件）：一般使用者安裝的 App
     * 在 Android 10+ 無法取得通話對方／線路音訊（VOICE_CALL/VOICE_DOWNLINK
     * 需系統級 CAPTURE_AUDIO_OUTPUT 權限），且通話期間 App 的 MIC 擷取
     * 常被系統靜音。因此本 App 不「錄通話線路」，而是：
     *  1. 通話一開始，把「環境錄音」切成獨立的 CALL_ 分段（符合「單獨另一個音檔」）
     *  2. 通話期間環境錄音 session 不中斷（符合「原本環境錄音不掉線」）
     *  3. 若系統把麥克風靜音，偵測到後如實提醒（見 CALL_SILENCED）
     * 通話結束恢復一般 REC_ 分段。
     *
     * 只在狀態「真的改變」時動作。
     *
     * 只有 OFFHOOK（已接通或撥出中）才算通話。RINGING 只是響鈴：
     * 此時系統尚未靜音麥克風，若把響鈴也算通話，漏接或拒接時會憑空切出一個
     * 只有響鈴聲的 CALL_ 檔，接聽前那幾秒的環境音也會被誤標成通話段。
     */
    private fun handleCallState(state: Int) {
        if (state == lastCallState) return
        val prev = lastCallState
        lastCallState = state
        // 通話狀態一律更新（即使目前沒在錄音）：之後才開始錄音時要靠它接續進行中的通話。
        // 通話中又有插播來電（OFFHOOK → RINGING）時原通話仍在進行，不能當成結束，
        // 否則一通電話會被切成兩段，插播響鈴期間也不會被當成通話。
        val wasInCall = inCall
        val nowInCall = when (state) {
            TelephonyManager.CALL_STATE_OFFHOOK -> true
            TelephonyManager.CALL_STATE_RINGING -> wasInCall
            else -> false
        }
        inCall = nowInCall
        if (!isRecording.get()) return
        val ctl = callController
        // 響鈴：讓通話錄音總指揮預先把輔助程式準備好（接聽時才不會漏掉開頭）；漏接／拒接則只是結束預熱。
        // 插播來電（已在通話中）不預熱：通話路徑已經就緒。
        if (ctl != null && !wasInCall) {
            try {
                if (state == TelephonyManager.CALL_STATE_RINGING) ctl.onRinging()
                else if (prev == TelephonyManager.CALL_STATE_RINGING && state == TelephonyManager.CALL_STATE_IDLE) ctl.onRingEnd()
            } catch (e: Throwable) { Log.w(TAG, "響鈴預熱失敗", e) }
        }
        if (nowInCall && !wasInCall) {
            if (!recorderReady) {
                // 錄音器還沒啟動完成（例如服務被系統重啟時通話正在進行）：切標命令此刻會被丟掉，
                // 改由 startRecording 在錄音器啟動後依 inCall 接續。
                Log.w(TAG, "偵測到通話但錄音器尚未就緒，稍後接續")
                return
            }
            Log.w(TAG, "偵測到通話：交給通話錄音處理（環境錄音不中斷）")
            beginCall(ctl, incoming = prev == TelephonyManager.CALL_STATE_RINGING)
            broadcastStatus("call_active")
            updateNotification(paused = false)
        } else if (!nowInCall && wasInCall) {
            Log.i(TAG, "通話結束")
            endCall(ctl)
            broadcastStatus(if (chunkedRecorder.currentState == ChunkedAudioRecorder.State.PAUSED) "paused" else "recording")
            updateNotification(paused = chunkedRecorder.currentState == ChunkedAudioRecorder.State.PAUSED)
        }
    }

    /** 建立通話錄音總指揮。失敗不影響錄音：通話處理改走第十七輪的直接切標。 */
    private fun createCallController(dir: java.io.File) {
        callController?.let { try { it.release() } catch (_: Throwable) {} }
        callController = try {
            CallController(this, chunkedRecorder, dir).also { c ->
                c.onChanged = {
                    updateNotification(paused = false)
                    broadcastStatus("call_info", CallRec.callInfo)
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "通話錄音總指揮建立失敗，通話處理退回基本模式", t)
            null
        }
    }

    private fun beginCall(ctl: CallController?, incoming: Boolean) {
        if (ctl != null) {
            try { ctl.onCallBegin(incoming); return } catch (t: Throwable) { Log.e(TAG, "通話錄音啟動失敗，改用基本模式", t) }
        }
        chunkedRecorder.onCallBegin()
    }

    private fun endCall(ctl: CallController?) {
        if (ctl != null) {
            try { ctl.onCallEnd(); return } catch (t: Throwable) { Log.e(TAG, "通話錄音結束失敗，改用基本模式", t) }
        }
        chunkedRecorder.onCallEnd()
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

    private fun persistLastSource(ordinal: Int) =
        getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE)
            .edit().putInt(KEY_LAST_SOURCE, ordinal).commit()

    private fun lastSourceOrdinal(): Int =
        getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE).getInt(KEY_LAST_SOURCE, -1)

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
        chunkedRecorder.pause(); markState(recording = true, paused = true)
        RecordingStats.paused = true; broadcastStatus("paused"); updateNotification(paused = true)
    }
    private fun resumeRecording() {
        if (!isRecording.get()) return
        chunkedRecorder.resume(); markState(recording = true, paused = false)
        RecordingStats.paused = false; broadcastStatus("recording"); updateNotification(paused = false)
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
                val paused = chunkedRecorder.currentState == ChunkedAudioRecorder.State.PAUSED
                broadcastStatus(if (paused) "paused" else "recording")
                // 順手刷新通知的分段數（心跳一分鐘一次，成本可忽略）
                updateNotification(paused)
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
        RecordingStats.active = false; RecordingStats.paused = false
        RecordingStats.inCall = false; RecordingStats.level = 0f
        // lastCallState／inCall 反映的是手機真實狀態，與錄音啟停無關，故不重設：
        // 通話中停止再重新開始錄音時，才能接續進行中的通話。
        synchronized(lifeLock) { recorderReady = false }
        heartbeatJob?.cancel()
        cancelWatchdog()
        micArbiter?.stop(); micArbiter = null
        audioRouteManager.stopMonitoring()
        // 先收通話檔（控制器在自己的執行緒上收尾），再停環境錄音
        try { callController?.release() } catch (e: Throwable) { Log.w(TAG, "釋放通話錄音失敗", e) }
        callController = null
        CallRec.callInfo = ""
        chunkedRecorder.stop()
        streamingServer?.shutdown(); streamingServer = null
        SettingsManager(this).streamingToken = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        // isRecording 已先設為 false，之後才輪到 updateNotification 的一律直接略過；
        // 已在 notify 途中的則由 notifLock 等它做完，再移除通知。
        synchronized(notifLock) { Compat.stopForegroundCompat(this) }
        stopSelf()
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

    private fun buildNotification(paused: Boolean = false): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), Compat.pendingIntentFlags())
        val stopPi = PendingIntent.getService(this, 1, Intent(this, AudioRecorderService::class.java).apply { action = ACTION_STOP }, Compat.pendingIntentFlags())
        // 通知內容如實反映狀態：串流僅在實際啟用時才寫出，不再一律顯示「串流運作中」
        val streaming = streamingServer != null
        val seg = RecordingStats.segment.coerceAtLeast(1)
        val b = NotificationCompat.Builder(this, SurveillanceApp.CHANNEL_ID)
            // setForegroundServiceBehavior 需要 androidx.core 1.7.0+，本專案鎖 1.6.0，保留會編譯失敗。
            // 它只是「Android 12+ 前景通知立即顯示」的提示，拿掉不影響錄音（通知最多延後約 10 秒出現）。
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(pi)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopPi)
            .setOnlyAlertOnce(true)
            .setOngoing(true).setCategory(NotificationCompat.CATEGORY_SERVICE)
        if (paused) {
            b.setContentTitle("錄音已暫停")
                .setContentText("第 $seg 段" + if (streaming) " · 區網串流開啟" else "")
                .setUsesChronometer(false)
        } else {
            val inCall = RecordingStats.inCall
            val callInfo = CallRec.callInfo
            b.setContentTitle(if (inCall) (if (callInfo.isNotEmpty()) callInfo else "通話中 · 環境錄音") else "錄音進行中")
                .setContentText("第 $seg 段" + if (streaming) " · 區網串流開啟" else "")
                // 通知列自帶的計時器：由系統即時走秒，不需每秒喚醒更新
                .setWhen(System.currentTimeMillis() - RecordingStats.recordedMillis)
                .setUsesChronometer(true)
        }
        return b.build()
    }

    /** 重新發出前台通知以更新內容（分段數／暫停／通話）。只在狀態變化與心跳時呼叫。 */
    private fun updateNotification(paused: Boolean) {
        // 與 stopRecording() 的移除前台通知互斥：心跳在 IO 執行緒發通知，停止在主執行緒移除。
        // 若檢查完 isRecording 之後、notify 之前剛好被移除，這則通知會「復活」成
        // 一個已無服務支撐、使用者也滑不掉的幽靈通知。
        synchronized(notifLock) {
            if (!isRecording.get()) return
            try {
                (getSystemService(Context.NOTIFICATION_SERVICE) as android.app.NotificationManager)
                    .notify(NOTIFICATION_ID, buildNotification(paused))
            } catch (e: Exception) { Log.w(TAG, "更新通知失敗", e) }
        }
    }

    private val notifLock = Any()

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        super.onDestroy()
        markState(recording = false)
        try { callController?.release() } catch (_: Throwable) {}
        callController = null
        unregisterCallStateListener()
        if (receiversRegistered) {
            // 一個實例對應一次反註冊，數量嚴格相符
            try { unregisterReceiver(systemReceiver) } catch (_: Exception) {}
            try { unregisterReceiver(appReceiver) } catch (_: Exception) {}
            receiversRegistered = false
        }
        if (isRecording.get()) stopRecording()
        // 還在排隊或等待中的啟動工作一併中止（它們的號碼在 stopRecording 時已作廢，本來就會被拒絕）
        try { lifecycleExec.shutdownNow() } catch (_: Throwable) {}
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
        /** 這次啟動來自開機廣播（BootReceiver）；前台服務被系統拒絕時據此發通知。 */
        const val EXTRA_FROM_BOOT = "com.surveillance.audio.FROM_BOOT"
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
        /** 等上一個錄音完整收尾的上限（收尾最壞約數秒：關檔、停編碼器、放掉 AudioRecord）。 */
        private const val START_WAIT_IDLE_MS = 8_000L
        private const val STATE_PREFS = "recorder_state"
        private const val KEY_WAS_RECORDING = "was_recording"
        private const val KEY_LAST_SOURCE = "last_source_ordinal"
        private const val RECOVERY_NOTIFICATION_ID = 3002
        private const val START_FAILED_NOTIFICATION_ID = 3003
        /** 內部控制廣播的簽章保護權限，防止其他 App 偽造控制廣播 */
        const val PERM_INTERNAL = "com.surveillance.audio.permission.INTERNAL_BROADCAST"
        private const val TAG = "AudioRecorderService"
    }
}