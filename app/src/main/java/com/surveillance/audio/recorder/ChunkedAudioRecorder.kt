package com.surveillance.audio.recorder

import android.content.Context
import android.content.Intent
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.surveillance.audio.AudioRouteManager
import com.surveillance.audio.CircularPcmBuffer
import com.surveillance.audio.Compat
import com.surveillance.audio.RecordingStats
import com.surveillance.audio.callrec.AndroidSource
import com.surveillance.audio.callrec.CallMeta
import com.surveillance.audio.callrec.CallRec
import com.surveillance.audio.callrec.ChainRequest
import com.surveillance.audio.callrec.Coverage
import com.surveillance.audio.callrec.DiagLog
import com.surveillance.audio.callrec.InputChain
import com.surveillance.audio.callrec.PcmConvert
import com.surveillance.audio.callrec.PcmFormatConverter
import com.surveillance.audio.callrec.ProbeJudge
import com.surveillance.audio.callrec.SourcePlanner
import com.surveillance.audio.storage.AppPrivateStore
import com.surveillance.audio.storage.NameTemplate
import com.surveillance.audio.storage.StoreFactory
import com.surveillance.audio.storage.PendingPublisher
import com.surveillance.audio.storage.PublishQueue
import com.surveillance.audio.storage.RecordingLedger
import com.surveillance.audio.storage.StagingJanitor
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.encoder.AacAudioEncoder
import com.surveillance.audio.streaming.AudioStreamingServer
import com.surveillance.audio.upload.AudioUploadWorker
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 分段錄音核心：單一 AudioRecord 讀取，雙軌（常規 + Bookmark）編碼。
 *
 * 鎖順序約定（避免死結）：rotateMutex → AacAudioEncoder.codecLock。
 * 錄音迴圈呼叫 encode() 時只取 codecLock，不取 rotateMutex，因此不會反向持鎖。
 */
class ChunkedAudioRecorder(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, e ->
        // v1.0.18：只記錄，不再一律當成致命錯誤。
        // 這個 scope 底下除了主錄音迴圈，還有切換音源、暫停／恢復、重點標記等輔助協程，
        // 任何一個的非預期例外都不該把「正在進行的錄音」一起終止（主迴圈自己有 catch 與 finally）。
        Log.e(TAG, "錄音協程未擷取例外（錄音繼續）", e)
    }

    /** 每次 start() 重建，避免上一輪 cancel 後無法重啟 */
    private var scope: CoroutineScope = createNewScope()
    private val rotateMutex = Mutex()
    private val settings = SettingsManager(context)

    @Volatile private var audioRecord: AudioRecord? = null

    // ── 通話來源鏈（第十八輪） ──
    // 通話期間「環境錄音」的輸入可以依序換成 VOICE_CALL／MIC／VOICE_RECOGNITION…（見 InputChain）。
    // 這些欄位除 chainState 外都只由錄音迴圈執行緒讀寫；chainState 另供計時器執行緒讀判定。
    private sealed class InputCmd {
        class UseChain(val req: ChainRequest) : InputCmd()
        object Restore : InputCmd()
    }
    private val pendingInput = java.util.concurrent.atomic.AtomicReference<InputCmd?>(null)
    private val advanceRequested = AtomicBoolean(false)
    @Volatile private var chainState: InputChain? = null
    /** 來源鏈自己開的 AudioRecord（需要在通話結束時換回一般麥克風）。 */
    private var chainOwnsRecord = false
    private var acceptNotified = false
    /** 來源格式與 session 不同時的讀取緩衝與轉換器（null = 直接讀進 frameBuf）。 */
    private var rawBuf: ByteArray? = null
    private var conv: PcmFormatConverter? = null
    private var frameBuf = ByteArray(0)
    private var baseFrameBytes = 0
    private var routeMgr: AudioRouteManager? = null
    @Volatile private var callCoverage = Coverage.UNKNOWN
    @Volatile private var callPlanId = ""

    @Volatile private var currentEncoder: AacAudioEncoder? = null
    @Volatile private var currentEncoderStartSamples = 0L
    @Volatile private var lastFile: File? = null

    private lateinit var bookmarkBuffer: CircularPcmBuffer
    @Volatile private var bookmarkEncoder: AacAudioEncoder? = null
    @Volatile private var bookmarkFile: File? = null
    @Volatile private var bookmarkJob: Job? = null
    /** Bookmark 真正結束時的回呼（成功與否, 檔案）。只會被呼叫一次。 */
    /**
     * 用 AtomicReference 而非 @Volatile 欄位：取用點有三處——正常結束（持鎖）、
     * cleanup（持鎖）、以及 handleBookmarkFatal（在編碼器回呼裡、**不持鎖**）。
     * 「讀出來再設 null」若不是原子操作，鎖外那一處可能和鎖內同時讀到非空值，
     * 回呼就會被呼叫兩次（一次成功、一次失敗）。getAndSet(null) 保證只有一方拿得到。
     */
    private val bookmarkCompletion =
        java.util.concurrent.atomic.AtomicReference<((Boolean, File?) -> Unit)?>(null)
    @Volatile private var bookmarkStartSamples = 0L
    @Volatile private var bookmarkPreRollSamples = 0L
    private val bookmarkBusy = AtomicBoolean(false)

    private val isRunning = AtomicBoolean(false)
    /**
     * Session 生命週期：世代號、「同時只有一個 session」、每個 session 只收尾一次。
     *
     * 為什麼不用 Boolean：舊版用 stopRequested 旗標，
     * 但「檢查旗標」與「清除旗標」之間仍有窗口——
     * STOP 在那之間進來會被隨後的 `stopRequested.set(false)` 吃掉。
     * 改用單調遞增的世代編號：要求啟動的當下取號（[ticket]），
     * 之後每一步都比對自己的號是否仍是最新，過期就不啟動，不存在可被吃掉的旗標。
     *
     * 第二十輪：舊版在 start() 裡面才取號——stop 先到、排隊中的 start 後到時，
     * 取到的已是遞增過的新號，錄音在服務停止之後才冒出來；
     * 另外「停止→立刻再開始」時，舊 session 較晚執行的收尾會拆掉新 session。
     * 這些規則集中在 [SessionLifecycle]（純 Kotlin、有壓力測試）。
     */
    private val lifecycle = SessionLifecycle()
    @Volatile private var isPaused = false
    private var recordJob: Job? = null
    @Volatile private var commands: Channel<Cmd>? = null
    private var chunkIndex = 0
    /** 每個錄音 session 的短識別碼，避免同秒重啟造成檔名碰撞 */
    private var sessionTag: String = ""
    private var recordingsDir: File? = null
    private var streamingServer: AudioStreamingServer? = null

    private val shouldRotate = AtomicBoolean(false)

    @Volatile private var totalSamples = 0L
    private var retryCount = 0
    private var backoffMs = 1000L
    private var readErrorCount = 0

    // 本 session 啟動時固定的音訊參數快照。
    // 若直接讀 settings，使用者錄音中途改採樣率／聲道／位元率，
    // 下一次分段會用新參數建 encoder，但 AudioRecord 仍是舊參數 → 之後整段全毀。
    // 一律用啟動當下的快照，設定變更只在下次「重新開始」才生效。
    private var sessSampleRate = 44100
    private var sessMono = true
    private var sessBitrate = 128000
    private val sessChannels get() = if (sessMono) 1 else 2
    private val sessBytesPerSample get() = sessChannels * 2

    // 檔名組成順序的快照（第二十輪）：和音訊參數一樣整個 session 固定，錄音中途改設定下次才生效。
    private var sessNameOrder = NameTemplate.DEFAULT_ORDER
    private var sessNameLabel = ""
    private var sessNamePad = false

    /** 目前分段的檔名前綴：一般為 REC，通話期間切為 CALL（獨立音檔）。 */
    @Volatile private var segmentTag = "REC"
    @Volatile private var inCall = false
    /** 通話中麥克風被系統靜音的偵測（連續數秒近乎全零，聲音回來即解除）。 */
    private val silenceDetector = SilenceDetector(SILENCE_PEAK, SILENCE_WARN_MS)
    /** 同一通話只跳一次提示，避免靜音／有聲反覆切換時洗版。 */
    private var callSilenceWarned = false

    /**
     * 目前分段的起點（elapsedRealtime）。
     * 必須是欄位而不是迴圈裡的區域變數：分段也會因通話開始／結束、暫停後恢復而輪替，
     * 這些路徑都不在迴圈內。計時基準若沒跟著重置，新分段會被舊起點算成「已超時」，
     * 一開始就被切掉，留下只有幾秒的碎檔（例如第 9 分 50 秒接電話，
     * CALL 段 10 秒後就被截斷；或暫停一小時後恢復，立刻又輪替一次）。
     */
    @Volatile private var segmentStartMs = 0L

    @Volatile private var captureStartedAt = 0L

    /** 目前使用的收音來源類型（AUTO 時會依「是否被系統靜音」自動調整）。 */
    @Volatile private var activeCaptureType: String = "CAMCORDER"
    /** 連續換類型的次數；一旦偵測到有聲音就歸零。 */
    private var captureSwitchCount = 0
    @Volatile private var micSilentReported = false

    /**
     * 麥克風「靜音／恢復」回報（在錄音執行緒呼叫）。
     * silent=true 代表目前收到的是全 0 的資料（被系統、其他 App 或通話佔走）。
     */
    @Volatile var onMicState: ((silent: Boolean, captureType: String) -> Unit)? = null
    fun currentCaptureType(): String = activeCaptureType

    enum class State { IDLE, RECORDING, PAUSED }
    @Volatile var currentState = State.IDLE
        private set

    private fun createNewScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    /**
     * 要求啟動的當下（同步）取號；之後把號碼交給 [start]。
     * 取號與真正啟動之間若有 [stop]，這個號碼就作廢，[start] 會拒絕。
     */
    fun ticket(): Int = lifecycle.ticket()

    /**
     * 等到上一個 session 完整收尾（資源都放掉了）。不可在主執行緒呼叫。
     * @return false＝逾時，上一個 session 仍未收尾（此時 [start] 也會拒絕）。
     */
    fun awaitIdle(timeoutMs: Long): Boolean = lifecycle.awaitIdle(timeoutMs)

    /**
     * 啟動錄音。
     *
     * 競態說明：Service 是在另一個執行緒呼叫本方法，
     * 若使用者在「要求」與「實際執行」之間按下停止，舊版會發生——
     * stop() 看到 isRunning 仍為 false 直接 return，接著排隊中的 start() 才執行，
     * 而它在方法內才取世代號、取到的已是 stop 遞增後的新號，
     * **結果是服務已停止、通知已消失，錄音卻在背景開始**。
     * 現在由呼叫端在「要求」當下用 [ticket] 取號傳進來，並與 stop() 互斥地檢查：
     * 號碼過期、或上一個 session 還沒收尾，一律拒絕（回傳 false，什麼都不動）。
     *
     * @param ticket [ticket] 取得的號碼；null＝不檢查過期（只給測試與舊呼叫端）。
     * @return true＝已啟動；false＝被拒絕（過期或上一個 session 尚未收尾）。
     */
    fun start(baseDir: File, server: AudioStreamingServer? = null, routeManager: AudioRouteManager? = null,
              ticket: Int? = null): Boolean = lifecycle.locked {
        val sess = lifecycle.tryBegin(ticket)
        if (sess == null) {
            Log.w(TAG, "拒絕啟動：要求已過期（期間收到停止）或上一個錄音尚未收尾")
            return@locked false
        }
        try {
            isRunning.set(true)
            startLocked(sess, baseDir, server, routeManager)
            true
        } catch (t: Throwable) {
            // 啟動過程中丟例外：不能留下「存活中」的假 session，否則之後永遠無法再啟動
            Log.e(TAG, "啟動例外，放棄本次錄音", t)
            isRunning.set(false)
            try { commands?.close() } catch (_: Throwable) {}
            commands = null
            try { scope.cancel() } catch (_: Throwable) {}
            currentState = State.IDLE
            RecordingStats.active = false
            lifecycle.finish(sess)
            throw t
        }
    }

    private fun startLocked(sess: SessionLifecycle.Session, baseDir: File, server: AudioStreamingServer?, routeManager: AudioRouteManager?) {
        val myGen = sess.gen
        // 參數快照：整個 session 固定，錄音中途改設定不影響本次
        sessSampleRate = settings.sampleRate
        sessMono = settings.isMono
        sessBitrate = settings.bitrate
        // 檔名順序：讀不到一律退回預設（舊格式），不能影響錄音啟動
        try {
            sessNameOrder = settings.nameOrder; sessNameLabel = settings.nameLabel; sessNamePad = settings.nameSeqPad
        } catch (_: Throwable) {
            sessNameOrder = NameTemplate.DEFAULT_ORDER; sessNameLabel = ""; sessNamePad = false
        }
        segmentTag = "REC"; inCall = false; silenceDetector.reset(); callSilenceWarned = false
        chainState = null; pendingInput.set(null); advanceRequested.set(false)
        chainOwnsRecord = false; acceptNotified = false; rawBuf = null; conv = null
        callCoverage = Coverage.UNKNOWN; callPlanId = ""
        routeMgr = routeManager
        segmentStartMs = android.os.SystemClock.elapsedRealtime()
        shouldRotate.set(false)
        RecordingStats.reset(sessSampleRate)
        RecordingStats.active = true
        isPaused = false
        bookmarkBusy.set(false)
        currentState = State.RECORDING
        recordingsDir = baseDir
        streamingServer = server
        chunkIndex = 0
        // 檔名只到秒 + chunkIndex 每個 session 重置，
        // 同一秒內停止再啟動會產生完全相同的檔名，而 FileOutputStream 會直接截斷舊檔。
        // 加上 session 識別碼確保全域唯一。
        sessionTag = java.util.UUID.randomUUID().toString().take(6)
        totalSamples = 0L
        retryCount = 0
        backoffMs = 1000L
        readErrorCount = 0

        // 重建 scope：上一輪清理時已將舊 scope cancel
        scope = createNewScope()

        // 命令通道：暫停／恢復依序處理
        val cmdChannel = Channel<Cmd>(Channel.UNLIMITED)
        commands = cmdChannel
        scope.launch {
            for (cmd in cmdChannel) {
                // 單一指令失敗不可讓整個指令通道消失（否則之後暫停／恢復全都失效）
                try { rotateMutex.withLock { applyCommand(cmd) } }
                catch (e: CancellationException) { throw e }
                catch (e: Exception) { Log.e(TAG, "處理指令失敗: $cmd", e) }
            }
        }

        val channels = sessChannels
        val bytesPerSample = sessBytesPerSample
        // Android Go／低記憶體裝置：前 3 分鐘的 PCM 環狀緩衝在 48kHz 立體聲時約 35MB，
        // Bookmark 取快照時還會再複製一份，低階機的 Java heap 上限（常見 64～128MB）
        // 很容易直接 OutOfMemoryError 而在「開始錄音」就崩潰。先依可用 heap 縮短預錄長度；
        // 真的配置失敗時，再由 allocatePreRollBuffer 逐級退讓。
        val wantBytes = sessSampleRate * bytesPerSample * PRE_ROLL_SECONDS
        val maxBookmarkBytes = allowedPreRollBytes(wantBytes)
        bookmarkBuffer = allocatePreRollBuffer(maxBookmarkBytes, bytesPerSample)
        // 收音來源類型：AUTO 時由「上次實際有聲音的類型」開始，否則從最耐搶的 CAMCORDER 開始
        activeCaptureType = pickInitialCaptureType()
        captureSwitchCount = 0
        micSilentReported = false

        recordJob = scope.launch {
            try {
                // 世代比對：若期間已有 stop() 進來，本次啟動即失效
                if (myGen != lifecycle.generation || !isRunning.get()) {
                    Log.w(TAG, "啟動已失效（期間收到停止要求），取消本次錄音")
                    isRunning.set(false)
                    return@launch
                }
                initAudioRecord(routeManager?.getCurrentSource())
                val sampleRate = sessSampleRate
                val minBufferSize = requireMinBufferSize()

                audioRecord?.startRecording()
                captureStartedAt = android.os.SystemClock.elapsedRealtime()
                rotateMutex.withLock { rotateEncoderInternal() }

                // 設定值異常（0、負數）時不可讓分段時長變成 0：那會每秒輪替一次。
                val segmentMillis = settings.segmentDurationMinutes.coerceIn(1, 24 * 60) * 60 * 1000L
                // 用 elapsedRealtime 而非 currentTimeMillis：
                // 後者會因 NTP 校時、使用者改時間、時區變更而跳動，
                // 造成分段提前輪替或遲遲不輪替。
                // 起點由 rotateEncoderInternal() 在每次真正換檔時重置（見 segmentStartMs）。
                val timerJob = launch {
                    while (isRunning.get() && isActive) {
                        delay(1000)
                        if (!isPaused && android.os.SystemClock.elapsedRealtime() - segmentStartMs >= segmentMillis) {
                            shouldRotate.set(true)
                        }
                        // 通話來源鏈：目前候選在判定窗口內一直是全零 → 要求換下一個。
                        // read() 可能阻塞（VOICE_* 沒聲音時不一定會送資料），所以停掉 AudioRecord 把它踢醒，
                        // 由錄音迴圈接手換來源。已出過聲的候選不翻案；暫停中不判定（暫停時資料被丟棄，聽不到聲音）。
                        val ch = chainState
                        if (ch != null && !isPaused && ch.accepted == null &&
                            ch.verdict() == ProbeJudge.Verdict.REJECTED &&
                            advanceRequested.compareAndSet(false, true)) {
                            try { audioRecord?.stop() } catch (_: Throwable) {}
                        }
                    }
                }

                baseFrameBytes = minBufferSize * 2
                frameBuf = ByteArray(baseFrameBytes)
                var silentRunMs = 0L
                var lastSwitchAt = 0L
                var loopFaults = 0
                var lastFaultAt = 0L
                while (isRunning.get() && isActive && myGen == lifecycle.generation) {
                  try {
                    // 通話來源鏈：套用「通話開始／結束」與「換下一個候選」。沒有通話時這裡不做任何事。
                    if (inputChangePending()) processInputChanges()
                    val buffer = frameBuf
                    val raw = rawBuf
                    val rec = audioRecord
                    val read: Int = if (raw == null) {
                        rec?.read(buffer, 0, buffer.size) ?: -1
                    } else {
                        // 來源格式與 session 不同（例如 VOICE_CALL 只支援 8k 單聲道）：讀進 raw，轉成 session 格式再往下走
                        val n = rec?.read(raw, 0, raw.size) ?: -1
                        val cv = conv
                        if (n > 0 && cv != null) cv.convert(raw, 0, n, buffer, 0) else n
                    }
                    // 計時器要求換候選時會 stop() 目前的 AudioRecord 來踢醒阻塞中的 read，
                    // 這次回來的錯誤碼不能算進「讀取失敗」；資料（若有）丟棄一批，影響約 40ms。
                    if (inputChangePending()) continue
                    if (read < 0) {
                        // v1.0.18：任何讀取錯誤（含 DEAD_OBJECT）都不放棄錄音。
                        // 麥克風被別的 App／通話短暫佔走、HAL 重置時，持續退避重建，
                        // 空窗期用靜音補齊，檔案時間軸與實際時間一致；只有使用者停止或
                        // 儲存空間等真正不可恢復的錯誤才會結束。
                        Log.w(TAG, "讀取錯誤 $read，進入麥克風復原")
                        if (!recoverMic(myGen, sampleRate, bytesPerSample)) break
                        silentRunMs = 0
                        continue
                    }
                    if (read == 0) {
                        // 沒有資料：短暫讓出，避免無延遲空轉把 CPU 吃滿
                        if (!isRunning.get()) break
                        delay(5); continue
                    }
                    readErrorCount = 0

                    // 暫停期間：整段丟棄，且「不」推進 totalSamples。
                    // 若在暫停時仍累加，恢復後 bookmark 軌的 PTS 會憑空跳過整段暫停時間，
                    // 造成時間戳斷裂、部分播放器無法正常解碼。
                    // 同時也不寫入環狀緩衝——使用者按暫停就是不要錄這段。
                    if (isPaused) { RecordingStats.level = 0f; continue }

                    // ── 麥克風是否被系統靜音 ──
                    // 被其他 App／通話搶走時，Android 10+ 不會停止我們的 AudioRecord，
                    // 而是持續回傳「全 0」資料。連續一段時間完全是 0 即視為被靜音，
                    // 通知畫面，並在「自動」模式下換一種收音來源類型重試。
                    val chunkMs = read * 1000L / (sampleRate.toLong() * bytesPerSample)
                    // 通話中（來源鏈與通話靜音偵測自己負責）不在這裡換收音類型，免得兩套互相打架
                    val mutedCheckActive = !inCall && chainState == null
                    if (!mutedCheckActive) {
                        silentRunMs = 0
                    } else if (peakAbs(buffer, read) <= DIGITAL_SILENCE_PEAK) {
                        silentRunMs += chunkMs
                        if (!micSilentReported && silentRunMs >= SILENT_REPORT_MS) {
                            micSilentReported = true
                            try { onMicState?.invoke(true, activeCaptureType) } catch (_: Exception) {}
                        }
                        val now = android.os.SystemClock.elapsedRealtime()
                        val holdMs = if (captureSwitchCount >= CAPTURE_ORDER.size) SWITCH_HOLD_AFTER_FULL_CYCLE_MS else SWITCH_COOLDOWN_MS
                        if (silentRunMs >= SILENCE_SWITCH_MS && now - lastSwitchAt >= holdMs && settings.captureSource == "AUTO") {
                            lastSwitchAt = now
                            silentRunMs = 0
                            if (captureSwitchCount >= CAPTURE_ORDER.size) captureSwitchCount = 0
                            switchCaptureType()
                            continue
                        }
                    } else {
                        if (micSilentReported) {
                            micSilentReported = false
                            try { onMicState?.invoke(false, activeCaptureType) } catch (_: Exception) {}
                        }
                        if (silentRunMs > 0 || captureSwitchCount > 0) {
                            // 這個類型確認有聲音：記住它，下次錄音直接從這個類型開始
                            captureSwitchCount = 0
                            if (settings.captureSource == "AUTO" && settings.workingCaptureSource != activeCaptureType) {
                                settings.workingCaptureSource = activeCaptureType
                            }
                        }
                        silentRunMs = 0
                    }

                    // totalSamples 在緩衝區鎖內推進（見 consumePcm）：Bookmark 取快照時才能
                    // 原子地讀到與內容完全對應的樣本數，不會錯位。
                    consumePcm(buffer, read, sampleRate, bytesPerSample)

                    // —— 錄音體感：更新即時統計（供主畫面與通知讀取）——
                    val peak = PcmLevel.peak(buffer, read)
                    RecordingStats.level = peak
                    RecordingStats.recordedSamples = totalSamples
                    RecordingStats.segment = chunkIndex
                    val ch = chainState
                    if (ch != null) {
                        // 來源鏈的判定要精確（全零 vs. 很小聲），用逐樣本峰值而不是上面的抽樣值
                        ch.onBatch(PcmConvert.peak(buffer, 0, read))
                        if (!acceptNotified) {
                            val acc = ch.accepted
                            if (acc != null) { acceptNotified = true; onChainAccepted(acc.coverage, acc.id) }
                        }
                    }
                    // 通話中靜音偵測：一般（非系統預載）App 在通話中，麥克風串流會被系統靜音，
                    // 讀回來是「全零」。連續數秒全零即提醒，避免使用者以為有錄到卻一片空白；
                    // 聲音恢復就解除狀態（舊版旗標只升不降，畫面會一直卡在「疑似靜音」）。
                    // 探測中（還沒出過聲、也還不是最後一個候選）的全零是預期內的，不算「被系統靜音」。
                    val probing = ch != null && ch.accepted == null && ch.current?.isLast != true
                    if (inCall && probing) {
                        silenceDetector.reset(); RecordingStats.silenced = false
                    } else if (inCall) {
                        val frameMs = (read / bytesPerSample) * 1000L / sessSampleRate
                        when (silenceDetector.onFrame(peak, frameMs)) {
                            true -> {
                                RecordingStats.silenced = true
                                if (!callSilenceWarned) {
                                    callSilenceWarned = true
                                    broadcastCallSilenced()
                                }
                            }
                            false -> RecordingStats.silenced = false
                            null -> Unit
                        }
                    }

                    // 起點重置在 rotateEncoderInternal() 內，這裡不用再補。
                    if (shouldRotate.compareAndSet(true, false) && !isPaused) {
                        rotateMutex.withLock { rotateEncoderInternal() }
                    }
                  } catch (e: CancellationException) {
                    throw e
                  } catch (e: Exception) {
                    // 單次迭代的非預期例外（編碼器競態、短暫 I/O 錯誤…）不該讓整段錄音結束。
                    // 記錄後略過這一輪；10 秒內連續超過上限才視為不可恢復。
                    val nowF = android.os.SystemClock.elapsedRealtime()
                    if (nowF - lastFaultAt > 10_000L) loopFaults = 0
                    lastFaultAt = nowF
                    loopFaults++
                    Log.e(TAG, "錄音迴圈單次迭代例外（第 $loopFaults 次）", e)
                    if (loopFaults > MAX_LOOP_FAULTS) throw e
                    delay(20)
                  }
                }
                timerJob.cancel()
            } catch (e: Exception) {
                Log.e(TAG, "錄音主迴圈異常", e)
                broadcastError("錄音過程中斷: ${e.message}")
            } catch (e: Throwable) {
                // 例如 OutOfMemoryError：不是 Exception，但主迴圈已經結束，一定要讓服務知道
                Log.e(TAG, "錄音主迴圈發生嚴重錯誤", e)
                broadcastError("錄音過程中斷: ${e.javaClass.simpleName}")
            } finally {
                cleanupSafely(sess)
            }
        }
        Log.d(TAG, "錄音已啟動")
    }

    /**
     * 取得最小緩衝區大小並驗證。
     * getMinBufferSize() 在裝置不支援該取樣率／聲道組合時會回傳
     * ERROR(-1) 或 ERROR_BAD_VALUE(-2)，若不檢查就拿去 `ByteArray(size * 2)`
     * 會直接拋 NegativeArraySizeException 崩潰。
     */
    private fun requireMinBufferSize(): Int {
        val channelConfig = if (sessMono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val size = AudioRecord.getMinBufferSize(sessSampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
        if (size == AudioRecord.ERROR || size == AudioRecord.ERROR_BAD_VALUE || size <= 0) {
            throw IllegalStateException(
                "裝置不支援此錄音設定（${sessSampleRate}Hz / ${if (sessMono) "單" else "雙"}聲道），請到設定調整採樣率"
            )
        }
        return size
    }

    private fun initAudioRecord(source: AudioRouteManager.AudioSource?) {
        val sampleRate = sessSampleRate
        val channelConfig = if (sessMono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val minBufferSize = requireMinBufferSize()
        // 緩衝區：至少 1 秒。舊版只有 minBufferSize*2（48kHz 立體聲約 40ms），
        // 錄音執行緒只要被編碼／磁碟 I/O／GC 卡住超過這個時間，系統就會靜默丟棄收到的聲音，
        // 檔案因此比實際時間短（立體聲實測短約 7%）。
        val bytesPerFrame = if (sessMono) 2 else 4
        val bufferBytes = maxOf(minBufferSize * 2, sampleRate * bytesPerFrame)

        // 依序嘗試：目前類型 → 其餘類型。某些裝置不支援特定類型（初始化失敗）時自動換下一個。
        val candidates = if (settings.captureSource == "AUTO") {
            val i = CAPTURE_ORDER.indexOf(activeCaptureType).coerceAtLeast(0)
            (0 until CAPTURE_ORDER.size).map { CAPTURE_ORDER[(i + it) % CAPTURE_ORDER.size] }
        } else listOf(settings.captureSource, "MIC").distinct()

        var lastError: Exception? = null
        for (type in candidates) {
            var record: AudioRecord? = null
            try {
                record = AudioRecord(captureSourceId(type), sampleRate, channelConfig,
                    AudioFormat.ENCODING_PCM_16BIT, bufferBytes)
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release(); record = null
                    Log.w(TAG, "收音來源類型 $type 初始化失敗，改試下一個")
                    continue
                }
                activeCaptureType = type
                Log.i(TAG, "收音來源類型: $type，緩衝區 ${bufferBytes}B")
                applyPreferredDevice(record, source)
                audioRecord = record
                return
            } catch (e: SecurityException) {
                try { record?.release() } catch (_: Exception) {}
                throw IllegalStateException("缺少錄音權限", e)
            } catch (e: Exception) {
                try { record?.release() } catch (_: Exception) {}
                lastError = e
                Log.w(TAG, "收音來源類型 $type 建立失敗: ${e.message}")
            }
        }
        throw IllegalStateException("AudioRecord 初始化失敗", lastError)
    }

    /** 類型名稱 → MediaRecorder.AudioSource；不支援的類型一律退回 MIC。 */
    private fun captureSourceId(type: String): Int {
        val sdk = android.os.Build.VERSION.SDK_INT
        return when (type) {
            "VOICE_RECOGNITION" -> MediaRecorder.AudioSource.VOICE_RECOGNITION
            "CAMCORDER" -> MediaRecorder.AudioSource.CAMCORDER
            "VOICE_COMMUNICATION" -> MediaRecorder.AudioSource.VOICE_COMMUNICATION
            "UNPROCESSED" -> if (sdk >= 24) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.MIC
            "VOICE_PERFORMANCE" -> if (sdk >= 29) MediaRecorder.AudioSource.VOICE_PERFORMANCE else MediaRecorder.AudioSource.MIC
            else -> MediaRecorder.AudioSource.MIC
        }
    }

    /** 本次錄音從哪個收音來源類型開始。 */
    private fun pickInitialCaptureType(): String {
        val fixed = settings.captureSource
        if (fixed != "AUTO") return fixed
        val last = settings.workingCaptureSource
        return if (last in CAPTURE_ORDER) last else CAPTURE_ORDER.first()
    }

    /**
     * 依可用 heap 決定預錄緩衝上限。
     * Android Go 等低記憶體裝置（isLowRamDevice）的 heap 上限常只有 64～128MB，
     * 預錄緩衝＋快照複製＋編碼器必須共用，所以最多只用 heap 的 1/5。
     */
    private fun allowedPreRollBytes(want: Int): Int {
        return try {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            var heapMb = am.memoryClass
            if (am.isLowRamDevice) heapMb = minOf(heapMb, 64)
            val cap = heapMb.toLong() * 1024 * 1024 / 5
            val allowed = minOf(want.toLong(), maxOf(cap, 4L * 1024 * 1024)).toInt()
            if (allowed < want) Log.w(TAG, "可用記憶體有限（heap ${heapMb}MB），預錄緩衝縮為 ${allowed / 1024 / 1024}MB")
            allowed
        } catch (e: Exception) { minOf(want, 16 * 1024 * 1024) }
    }

    /** 被系統靜音時換下一種收音來源類型並重建 AudioRecord。 */
    private fun switchCaptureType() {
        val i = CAPTURE_ORDER.indexOf(activeCaptureType).coerceAtLeast(0)
        val next = CAPTURE_ORDER[(i + 1) % CAPTURE_ORDER.size]
        Log.w(TAG, "收音疑似被系統靜音，收音來源類型 $activeCaptureType → $next")
        captureSwitchCount++
        activeCaptureType = next
        safeReleaseAudioRecord()
        try {
            initAudioRecord(routeMgr?.getCurrentSource())
            audioRecord?.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "換收音來源類型後重建失敗，交給麥克風復原流程", e)
        }
    }

    /** 把一段 PCM 送進所有軌道（常規、重點標記、預錄環狀緩衝）。呼叫端須確認未暫停。 */
    private fun consumePcm(buf: ByteArray, len: Int, sampleRate: Int, bytesPerSample: Int) {
        val samplesInRead = len / bytesPerSample
        currentEncoder?.let { enc ->
            val ptsUs = (totalSamples - currentEncoderStartSamples) * 1_000_000L / sampleRate
            enc.encode(buf, 0, len, ptsUs)
        }
        bookmarkEncoder?.let { be ->
            val relSamples = bookmarkPreRollSamples + (totalSamples - bookmarkStartSamples)
            val ptsUs = relSamples * 1_000_000L / sampleRate
            be.encode(buf, 0, len, ptsUs)
        }
        bookmarkBuffer.write(buf, len) { totalSamples += samplesInRead }
    }

    /** 以全 0 補齊時間軸（麥克風暫時取不到時），讓檔案長度與實際時間一致。 */
    private fun feedSilence(durationMs: Long, sampleRate: Int, bytesPerSample: Int) {
        if (isPaused || durationMs <= 0) return
        val chunkBytes = (sampleRate * bytesPerSample / 10).let { it - it % bytesPerSample }  // 100ms
        val zeros = ByteArray(chunkBytes)
        var remainingMs = minOf(durationMs, MAX_GAP_FILL_MS)
        while (remainingMs > 0 && isRunning.get()) {
            consumePcm(zeros, chunkBytes, sampleRate, bytesPerSample)
            remainingMs -= 100
        }
    }

    /**
     * 麥克風讀取失敗後的復原：永不放棄（直到使用者停止）。
     * 退避重建 AudioRecord，期間以靜音補齊時間軸。回傳 false 代表錄音已被要求停止。
     */
    private suspend fun recoverMic(gen: Int, sampleRate: Int, bytesPerSample: Int): Boolean {
        var backoff = 100L
        var lastFeedAt = android.os.SystemClock.elapsedRealtime()
        var attempts = 0
        // 通話中的靜音由通話那一套（來源鏈、靜音偵測）回報；這裡只回報環境錄音的麥克風中斷
        if (!micSilentReported && !inCall) {
            micSilentReported = true
            try { onMicState?.invoke(true, activeCaptureType) } catch (_: Exception) {}
        }
        while (isRunning.get() && gen == lifecycle.generation) {
            attempts++
            // 復原期間若來了「通話開始／結束」或「換候選」的要求先套用：
            // 來源鏈可能打得開別的來源（例如 VOICE_CALL），不必等一般麥克風回來。
            if (inputChangePending()) processInputChanges()
            if (audioRecord?.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                safeReleaseAudioRecord()
                try {
                    reopenActiveInput(routeMgr)
                } catch (e: Exception) {
                    if (attempts % 10 == 1) Log.w(TAG, "麥克風復原失敗（第 $attempts 次）: ${e.message}")
                }
            }
            if (audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                val now = android.os.SystemClock.elapsedRealtime()
                feedSilence(now - lastFeedAt, sampleRate, bytesPerSample)
                Log.i(TAG, "麥克風已復原（第 $attempts 次嘗試）")
                return true
            }
            delay(backoff)
            backoff = minOf(backoff * 2, RECOVER_BACKOFF_MAX_MS)
            val now = android.os.SystemClock.elapsedRealtime()
            feedSilence(now - lastFeedAt, sampleRate, bytesPerSample)
            lastFeedAt = now
        }
        return false
    }

    private fun peakAbs(b: ByteArray, len: Int): Int {
        var m = 0
        var i = 0
        while (i + 1 < len) {
            val s = (b[i].toInt() and 0xFF) or (b[i + 1].toInt() shl 8)
            val a = if (s < 0) -s else s
            if (a > m) m = a
            i += 2
        }
        return m
    }

    /** 編碼器回報失效：近一分鐘內次數不多就改開新分段繼續錄，過多才視為不可恢復。 */
    private val encoderFailTimes = ArrayDeque<Long>()
    private fun onEncoderFailed(reason: String) {
        if (!isRunning.get()) return
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(encoderFailTimes) {
            encoderFailTimes.addLast(now)
            while (encoderFailTimes.isNotEmpty() && now - encoderFailTimes.first() > 60_000L) encoderFailTimes.removeFirst()
            if (encoderFailTimes.size > MAX_ENCODER_FAILS_PER_MIN) {
                handleFatal(reason)
                return
            }
        }
        Log.w(TAG, "編碼器失效，改開新分段繼續錄音: $reason")
        shouldRotate.set(true)
    }

    private fun applyPreferredDevice(record: AudioRecord, source: AudioRouteManager.AudioSource?) {
        source ?: return
        // AudioDeviceInfo / getDevices / preferredDevice 皆為 API 23。
        // Android 4.4 無法指定輸入裝置，藍牙改由 AudioRouteManager 的
        // legacy startBluetoothSco() 讓系統整體切到 SCO 路徑。
        if (!Compat.hasAudioDeviceApi) {
            Log.i(TAG, "系統版本過舊，無法指定輸入裝置，使用系統預設")
            return
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val targetType = when (source) {
            AudioRouteManager.AudioSource.BLUETOOTH_SCO -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            AudioRouteManager.AudioSource.WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
            else -> AudioDeviceInfo.TYPE_BUILTIN_MIC
        }
        val device = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == targetType ||
                // 「有線」來源同時涵蓋 USB 耳機麥克風，與 AudioRouteManager 的判斷一致
                (source == AudioRouteManager.AudioSource.WIRED_HEADSET && it.type == AudioDeviceInfo.TYPE_USB_HEADSET)
        }
        record.preferredDevice = device
        if (device != null) Log.i(TAG, "切換音源裝置: ${device.productName}")
        else Log.w(TAG, "未找到指定裝置 $targetType，使用預設")
    }

    // ───────────────────────── 通話來源鏈（錄音迴圈執行緒） ─────────────────────────

    private fun inputChangePending(): Boolean = advanceRequested.get() || pendingInput.get() != null

    /** 套用待處理的輸入變更。只在錄音迴圈執行緒呼叫（AudioRecord 只由它操作）。 */
    private fun processInputChanges() {
        try {
            when (val cmd = pendingInput.getAndSet(null)) {
                is InputCmd.UseChain -> beginChain(cmd.req)
                is InputCmd.Restore -> endChain()
                null -> Unit
            }
            if (advanceRequested.compareAndSet(true, false)) advanceChain()
        } catch (t: Throwable) {
            // 來源鏈是附加功能：任何失敗都退回一般麥克風，不能連累環境錄音
            DiagLog.log("chain", "來源鏈處理例外，退回麥克風: $t")
            dropChainToMic()
        }
    }

    private fun beginChain(req: ChainRequest) {
        val ch = InputChain(req, SourcePlanner.formatCandidates(sessSampleRate, sessMono)) {
            android.os.SystemClock.elapsedRealtime()
        }
        chainState = ch
        acceptNotified = false
        silenceDetector.reset(); RecordingStats.silenced = false
        val first = ch.nextChoice()
        if (first == null) { dropChainToMic(); return }
        // 第一個候選就是 session 格式的麥克風：沿用目前的串流，不重開（重開會漏掉約 100ms）
        if (first.candidate.source == AndroidSource.MIC && first.rate == sessSampleRate && first.mono == sessMono &&
            audioRecord != null && !chainOwnsRecord) {
            ch.opened(first)
            DiagLog.log("chain", "沿用現有麥克風串流：" + ch.describe())
            return
        }
        openNextCandidate(ch, first)
    }

    /** 從 [start]（或下一個）開始逐一嘗試，打得開就停；全部打不開就退回一般麥克風。 */
    private fun openNextCandidate(ch: InputChain, start: InputChain.Choice?) {
        var choice = start ?: ch.nextChoice()
        while (choice != null) {
            safeReleaseAudioRecord()
            val rec = openRecord(choice)
            if (rec != null) {
                audioRecord = rec
                chainOwnsRecord = true
                configureConverter(choice, rec)
                ch.opened(choice)
                silenceDetector.reset(); RecordingStats.silenced = false
                DiagLog.log("chain", "已開啟 ${choice.candidate.id}@${choice.rate}Hz/${if (choice.mono) "單" else "雙"}聲道" +
                    "（候選 ${choice.index + 1}/${ch.size}${if (choice.isLast) "，最後一個" else ""}）")
                return
            }
            DiagLog.log("chain", "打不開 ${choice.candidate.id}@${choice.rate}Hz/${if (choice.mono) "單" else "雙"}聲道")
            choice = ch.nextChoice()
        }
        DiagLog.log("chain", "來源鏈用盡，退回一般麥克風")
        dropChainToMic()
    }

    private fun advanceChain() {
        val ch = chainState ?: return
        if (ch.accepted != null) return
        DiagLog.log("chain", "${ch.current?.candidate?.id ?: "?"} 窗口內沒有聲音，換下一個")
        ch.skipCandidate()
        openNextCandidate(ch, null)
    }

    /** 通話結束：換回一般麥克風（若來源鏈自己開過串流）。 */
    private fun endChain() {
        val owned = chainOwnsRecord
        chainState = null
        acceptNotified = false
        if (owned) dropChainToMic()
        else { rawBuf = null; conv = null }
    }

    /** 放棄來源鏈，換回 session 格式的一般麥克風。連麥克風都開不了則視同致命。 */
    private fun dropChainToMic() {
        chainState = null
        chainOwnsRecord = false
        acceptNotified = false
        rawBuf = null; conv = null
        if (frameBuf.size != baseFrameBytes) frameBuf = ByteArray(baseFrameBytes)
        safeReleaseAudioRecord()
        try {
            initAudioRecord(routeMgr?.getCurrentSource())
            audioRecord?.startRecording()
        } catch (e: Exception) {
            Log.e(TAG, "換回麥克風失敗", e)
            DiagLog.log("chain", "換回麥克風失敗: $e")
            broadcastError("麥克風重設失敗")
            isRunning.set(false)
        }
    }

    /** DEAD_OBJECT 之後重建：來源鏈使用中就重開目前候選，打不開才退回麥克風。 */
    private fun reopenActiveInput(routeManager: AudioRouteManager?) {
        val ch = chainState
        val cur = ch?.current
        if (ch != null && cur != null && chainOwnsRecord) {
            val rec = openRecord(cur)
            if (rec != null) {
                audioRecord = rec
                configureConverter(cur, rec)
                return
            }
            DiagLog.log("chain", "重建時打不開 ${cur.candidate.id}，退回麥克風")
            chainState = null; chainOwnsRecord = false; rawBuf = null; conv = null
            if (frameBuf.size != baseFrameBytes) frameBuf = ByteArray(baseFrameBytes)
        }
        initAudioRecord(routeManager?.getCurrentSource())
        audioRecord?.startRecording()
    }

    /**
     * 開啟並啟動一個候選的 AudioRecord。任何失敗（含 Error）都回 null：
     * 某些裝置對不支援的來源／格式組合會直接丟例外。
     */
    private fun openRecord(c: InputChain.Choice): AudioRecord? {
        var rec: AudioRecord? = null
        try {
            val cfg = if (c.mono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
            val min = AudioRecord.getMinBufferSize(c.rate, cfg, AudioFormat.ENCODING_PCM_16BIT)
            if (min <= 0) return null
            rec = AudioRecord(c.candidate.source, c.rate, cfg, AudioFormat.ENCODING_PCM_16BIT, min * 2)
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); return null }
            // 指定輸入裝置只對一般麥克風類來源有意義；VOICE_CALL 走電信路徑，不能指定
            if (c.candidate.source != AndroidSource.VOICE_CALL) {
                try { applyPreferredDevice(rec, routeMgr?.getCurrentSource()) } catch (_: Throwable) {}
            }
            rec.startRecording()
            if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) { rec.release(); return null }
            return rec
        } catch (t: Throwable) {
            DiagLog.log("chain", "開啟例外 ${c.candidate.id}: $t")
            try { rec?.release() } catch (_: Throwable) {}
            return null
        }
    }

    /** 來源格式與 session 不同就要轉換；緩衝依來源的最小緩衝配置。 */
    private fun configureConverter(c: InputChain.Choice, rec: AudioRecord) {
        if (c.rate == sessSampleRate && c.mono == sessMono) {
            rawBuf = null; conv = null
            if (frameBuf.size != baseFrameBytes) frameBuf = ByteArray(baseFrameBytes)
            return
        }
        val cfg = if (c.mono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val min = AudioRecord.getMinBufferSize(c.rate, cfg, AudioFormat.ENCODING_PCM_16BIT).coerceAtLeast(1024)
        val raw = ByteArray(min * 2)
        val cv = PcmFormatConverter(c.rate, if (c.mono) 1 else 2, sessSampleRate, sessChannels)
        rawBuf = raw
        conv = cv
        frameBuf = ByteArray(maxOf(baseFrameBytes, cv.maxOutBytes(raw.size)))
    }

    /** 候選第一次出聲：記下涵蓋範圍，並補寫到目前這個通話檔的附註。 */
    private fun onChainAccepted(cov: Coverage, id: String) {
        callCoverage = cov
        callPlanId = id
        DiagLog.log("chain", "$id 已確認出聲（涵蓋=${cov}）")
        val f = lastFile ?: return
        val nm = f.name
        scope.launch { CallMeta.put(context, nm, cov, id) }
    }

    /** 通話結束時把這通電話的結果寫進學習紀錄。 */
    private fun learnApp(ch: InputChain) {
        try {
            DiagLog.log("chain", "通話結束：" + ch.describe())
            CallRec.learner(context).record("app", ch.accepted?.id, SourcePlanner.APP_MIC_ID)
        } catch (t: Throwable) { DiagLog.log("chain", "學習紀錄失敗: $t") }
    }

    fun getAudioRecord(): AudioRecord? = audioRecord

    /**
     * 安全釋放 AudioRecord：先確認確實在錄音才 stop，並保證參考被清空。
     * 若不清空，後續清理會對已釋放的物件再次操作。
     */
    private fun safeReleaseAudioRecord() {
        audioRecord?.let { record ->
            try {
                if (record.recordingState == AudioRecord.RECORDSTATE_RECORDING) record.stop()
            } catch (e: Exception) { Log.w(TAG, "AudioRecord 停止失敗", e) }
            try { record.release() } catch (e: Exception) { Log.w(TAG, "AudioRecord 釋放失敗", e) }
        }
        audioRecord = null
    }

    /**
     * 暫停／恢復都送進同一個命令通道，由單一消費者依序在 rotateMutex 內執行。
     *
     * 舊版各自 scope.launch，而且在取得鎖之前就先改 isPaused。
     * 快速按「暫停→恢復」時兩個協程的執行順序不保證：
     * 恢復先建好新 encoder、暫停後到又把它關掉，最後 isPaused=false、
     * currentEncoder=null——UI 顯示錄音中，但之後的聲音完全沒寫進檔案。
     * 通道保證「先送先做」，狀態也只在鎖內改變。
     */
    fun pause() {
        if (!isRunning.get()) return
        commands?.trySend(Cmd.Pause)
    }

    fun resume() {
        if (!isRunning.get()) return
        commands?.trySend(Cmd.Resume)
    }

    private sealed class Cmd {
        object Pause : Cmd()
        object Resume : Cmd()
        class CallBegin(val chain: ChainRequest?) : Cmd()
        object CallEnd : Cmd()
    }

    /**
     * 通話開始／結束。與 pause/resume 走同一命令通道，
     * 確保「切換檔名前綴 + 分段輪替」在 rotateMutex 內原子完成，
     * 不與錄音迴圈的分段輪替或暫停互相插隊。
     */
    /**
     * @param chain 通話期間環境錄音的輸入來源鏈（舊機：VOICE_CALL→MIC→…；Android 10+：無障礙的 VOICE_RECOGNITION）。
     *              null＝維持一般麥克風（與第十七輪相同，只切標為 CALL）。
     */
    fun onCallBegin(chain: ChainRequest? = null) { if (isRunning.get()) commands?.trySend(Cmd.CallBegin(chain)) }
    fun onCallEnd() { if (isRunning.get()) commands?.trySend(Cmd.CallEnd) }

    /** 呼叫端必須持有 rotateMutex。 */
    private suspend fun applyCommand(cmd: Cmd) {
        if (!isRunning.get()) return
        when (cmd) {
            is Cmd.CallBegin -> {
                if (inCall) return
                inCall = true; RecordingStats.inCall = true
                silenceDetector.reset(); callSilenceWarned = false; RecordingStats.silenced = false
                callCoverage = Coverage.UNKNOWN; callPlanId = ""
                // 通話段獨立成檔（CALL_ 前綴）。暫停中則只改前綴，恢復時才開新檔。
                segmentTag = "CALL"
                if (!isPaused) rotateEncoderInternal()
                // 先有 CALL 檔、再換來源；來源由錄音迴圈在下一輪套用（AudioRecord 只有迴圈執行緒碰）
                cmd.chain?.let { pendingInput.set(InputCmd.UseChain(it)) }
                Log.i(TAG, "通話開始：環境錄音切為獨立分段 (CALL)" + (cmd.chain?.let { "，來源鏈 ${it.candidates.size} 個候選" } ?: ""))
                DiagLog.log("rec", "通話開始：CALL 分段；來源鏈=" + (cmd.chain?.candidates?.joinToString(">") { it.id } ?: "無"))
            }
            is Cmd.CallEnd -> {
                if (!inCall) return
                inCall = false; RecordingStats.inCall = false
                silenceDetector.reset(); callSilenceWarned = false; RecordingStats.silenced = false
                segmentTag = "REC"
                // 學習：記下這通電話中哪個來源真的出過聲（下次直接用，省下探測時間）
                chainState?.let { learnApp(it) }
                if (chainState != null) pendingInput.set(InputCmd.Restore)
                if (!isPaused) rotateEncoderInternal()
                Log.i(TAG, "通話結束：環境錄音恢復一般分段 (REC)")
                DiagLog.log("rec", "通話結束：恢復 REC 分段")
            }
            is Cmd.Pause -> {
                if (isPaused) return
                isPaused = true
                currentState = State.PAUSED
                val enc = currentEncoder
                val f = lastFile
                currentEncoder = null
                lastFile = null
                // 先停 encoder（檔案 flush 關閉）才更新錄製中清單，與 rotate 一致
                try { enc?.stop() } catch (_: Exception) {}
                publishActiveFiles()
                f?.let { enqueueIfValid(it) }
                Log.d(TAG, "已暫停錄音")
            }
            is Cmd.Resume -> {
                if (!isPaused) return
                // 先建好 encoder 再解除暫停，錄音迴圈恢復時 encoder 已就緒
                rotateEncoderInternal(allowWhilePaused = true)
                // 暫停期間資料被丟棄、來源鏈聽不到聲音；判定時鐘要從恢復重新算，否則一恢復就被誤判全零
                chainState?.let { ch -> if (ch.accepted == null) ch.current?.let { ch.opened(it) } }
                isPaused = false
                currentState = State.RECORDING
                Log.d(TAG, "已恢復錄音")
            }
        }
    }

    fun forceRotateChunk() { if (isRunning.get() && !isPaused) shouldRotate.set(true) }

    /**
     * 觸發 Bookmark（非同步）。
     *
     * 重要：encoder 啟動與 pre-roll 傾倒（可能數十 MB、上千次編碼迭代）
     * 一律在背景協程執行。若同步執行會卡住呼叫端執行緒
     * （Service.onStartCommand 在主執行緒上），造成 ANR。
     *
     * @param onResult 完成時回呼，失敗為 null。在背景執行緒呼叫。
     */
    /**
     * @param onResult    Bookmark「開始」的結果（已接上即時軌，後 7 分鐘仍在錄）
     * @param onCompleted Bookmark「結束」：成功收尾或中途失效。
     *   舊版只在開始時回報，UI 便以為檔案已完成，但其實還要再錄 7 分鐘。
     */
    fun triggerBookmark(onResult: (File?) -> Unit, onCompleted: ((Boolean, File?) -> Unit)? = null) {
        if (!isRunning.get()) { onResult(null); return }
        val dir = recordingsDir ?: run { onResult(null); return }
        // 同一時間只允許一個 Bookmark
        if (!bookmarkBusy.compareAndSet(false, true)) {
            Log.w(TAG, "已有 Bookmark 進行中，忽略本次")
            onResult(null); return
        }

        val file = File(dir, segmentName("BOOKMARK", null))
        val channels = sessChannels
        val bytesPerSample = sessBytesPerSample

        scope.launch {
            var ok = false
            var encoder: AacAudioEncoder? = null
            try {
                encoder = AacAudioEncoder(sessSampleRate, sessBitrate, sessMono, file,
                    onFatal = { reason -> handleBookmarkFatal(reason) })
                encoder.start()
                val enc = encoder

                var encodedSamples = 0L
                fun ptsUs() = encodedSamples * 1_000_000L / sessSampleRate

                // 第一段：pre-roll 快照。鎖內只複製，編碼在鎖外。
                val snap = bookmarkBuffer.snapshot()
                var mark = snap?.mark ?: bookmarkBuffer.currentMark()
                if (snap != null) {
                    enc.encode(snap.data, 0, snap.data.size, ptsUs())
                    encodedSamples += snap.data.size / bytesPerSample
                }

                // 追趕：編碼 pre-roll（可能長達數 MB）期間錄音仍在繼續，
                // 那段音訊既不在快照裡、也還沒被即時軌收到。
                // 逐輪把落差編掉；每一輪落差都會大幅縮小，很快收斂到可忽略。
                // 用 for + break 明確表達「落差夠小就停止追趕」。
                // 舊版用 repeat + return@repeat，那只等於 continue，
                // 剩下的輪次照跑——結果雖由最後的原子交接兜住，但語意容易被誤讀。
                for (pass in 0 until MAX_CATCHUP_PASSES) {
                    if (enc.hasFailed) break
                    if (bookmarkBuffer.pendingSince(mark) <= HANDOFF_THRESHOLD_BYTES) break
                    val delta = bookmarkBuffer.copySince(mark) ?: break
                    mark = delta.mark
                    enc.encode(delta.data, 0, delta.data.size, ptsUs())
                    encodedSamples += delta.data.size / bytesPerSample
                }

                // 原子交接：在緩衝區鎖內取出最後一小段落差並同時啟用即時軌，
                // 確保這兩件事之間錄音迴圈沒有機會寫入新資料（不漏、不亂序）。
                // 此時落差已收斂到 HANDOFF_THRESHOLD_BYTES 以下，持鎖時間極短。
                // 注意：這裡刻意「不」把整段快照與編碼包進 rotateMutex——
                // 編碼 pre-roll 可能耗時數秒，持鎖那麼久會卡住 pause() 與分段輪替。
                // 需要防護的其實只有「啟用」這個瞬間與並行 stop() 的競爭，
                // 因此在鎖內重新確認 isRunning，未在錄音就不啟用。
                val activated = bookmarkBuffer.handoffSince(mark) { tail ->
                    if (!isRunning.get() || enc.hasFailed) {
                        false   // 期間已停止錄音或編碼器已失效，放棄啟用
                    } else {
                        if (tail != null) {
                            enc.encode(tail.data, 0, tail.data.size, ptsUs())
                            encodedSamples += tail.data.size / bytesPerSample
                        }
                        bookmarkPreRollSamples = encodedSamples
                        bookmarkStartSamples = totalSamples
                        bookmarkFile = file
                        bookmarkEncoder = enc
                        true
                    }
                }

                if (!activated) {
                    Log.w(TAG, "啟用前錄音已停止，收尾 Bookmark: ${file.name}")
                    try { enc.stop() } catch (_: Exception) {}
                    enqueueIfValid(file)
                    onResult(null)
                    return@launch      // ok 仍為 false，由 finally 釋放 bookmarkBusy
                }
                publishActiveFiles()
                bookmarkCompletion.set(onCompleted)

                bookmarkJob = scope.launch {
                    try {
                        delay(POST_ROLL_SECONDS * 1000L)
                    } finally {
                        // NonCancellable：此 Job 可能被取消（停止錄音、Bookmark 失效）。
                        // 在已取消的協程裡呼叫可掛起的 withLock 會立刻拋出，
                        // 舊版因此跳過 bookmarkBusy.set(false)，該次錄音之後再也無法標記重點。
                        withContext(NonCancellable) {
                            rotateMutex.withLock {
                                val e2 = bookmarkEncoder
                                val f2 = bookmarkFile
                                val done = bookmarkCompletion.getAndSet(null)
                                bookmarkEncoder = null
                                bookmarkFile = null
                                try { e2?.stop() } catch (_: Exception) {}
                                publishActiveFiles()
                                f2?.let { enqueueIfValid(it) }
                                if (f2 != null) try { done?.invoke(true, f2) } catch (_: Exception) {}
                            }
                            bookmarkBusy.set(false)
                        }
                    }
                }

                ok = true
                Log.i(TAG, "Bookmark 已觸發: ${file.name} (pre-roll $encodedSamples samples)")
                onResult(file)
            } catch (e: Throwable) {
                // 含 OutOfMemoryError：Android Go／低記憶體裝置取預錄快照（可能數十 MB）時會 OOM。
                // OOM 不是 Exception，若不在這裡接住，會落到協程的全域例外處理器，
                // 被當成「致命錯誤」連主錄音一起停掉——只因為標了一個重點。
                Log.e(TAG, "Bookmark 觸發失敗（主錄音不受影響）", e)
                try { encoder?.stop() } catch (_: Throwable) {}
                bookmarkEncoder = null
                bookmarkFile = null
                try { onResult(null) } catch (_: Throwable) {}
            } finally {
                // 成功時改由 bookmarkJob 的 finally 負責解鎖旗標
                if (!ok) bookmarkBusy.set(false)
            }
        }
    }

    /**
     * 依本次 session 的檔名順序組出檔名（見 [NameTemplate]）。預設順序與舊版格式完全相同。
     * 任何環節出錯都退回舊格式——錄音不能因為檔名組不出來而失敗。
     * @param seq 段號；重點檔沒有段號，傳 null。
     */
    private fun segmentName(type: String, seq: Int?): String {
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val date = timestamp.substringBefore('_')
        val time = timestamp.substringAfter('_')
        return try {
            NameTemplate.format(sessNameOrder, sessNameLabel, sessNamePad, type, date, time, sessionTag, seq)
        } catch (_: Throwable) {
            NameTemplate.legacy(type, date, time, sessionTag, seq)
        }
    }

    /** 呼叫端必須已持有 rotateMutex。 */
    private suspend fun rotateEncoderInternal(allowWhilePaused: Boolean = false) {
        val dir = recordingsDir ?: return
        // 取得鎖之後重新確認狀態：pause() 與錄音迴圈的 rotate 可能同時競逐此鎖，
        // 若 pause 先取得鎖並關閉 encoder，這裡不再檢查就會又開一個檔案，
        // 產生一個暫停期間完全沒有資料、卻仍被排入上傳的空檔。
        if (!isRunning.get() || (isPaused && !allowWhilePaused)) return
        val newFile = File(dir, segmentName(segmentTag, chunkIndex))
        // 先在帳本登記再建立 encoder：encoder.start() 會立刻把檔案建出來，
        // 而 markRecording 原本要等到後面 publishActiveFiles() 才執行，
        // 中間存在「檔案已存在但尚未受保護」的空窗——與並行執行的保留政策
        // 相遇時，這個剛建好的分段可能直接被當成可刪檔案刪掉。
        RecordingLedger.markRecording(context, newFile.absolutePath, sessionTag)
        val newEncoder = AacAudioEncoder(
            sampleRate = sessSampleRate,
            bitrate = sessBitrate,
            isMono = sessMono,
            outputFile = newFile,
            onAacFrameReady = { frame -> try { streamingServer?.broadcast(frame) } catch (_: Exception) {} },
            // v1.0.18：編碼器失效先改開新分段繼續錄，近一分鐘內反覆失效才視為不可恢復
            onFatal = { reason -> onEncoderFailed(reason) }
        )
        try {
            newEncoder.start()
        } catch (e: Exception) {
            // 還原登記（1.0.7）：此檔不會成為 lastFile，留著會永遠卡在 recording 狀態，
            // 使它被播放／上傳跳過，也讓 StagingJanitor 永遠不敢刪。
            try { RecordingLedger.forget(context, newFile.absolutePath) } catch (_: Exception) {}
            val old = currentEncoder
            if (old == null || old.hasFailed) {
                // 沒有可沿用的舊 encoder（首次啟動或暫停後恢復）（v15）。
                // 舊版在此直接 return：currentEncoder 維持 null，錄音迴圈照跑、
                // UI 顯示錄音中，但沒有任何資料寫進檔案。
                handleFatal("無法建立編碼器：${e.message ?: e.javaClass.simpleName}")
            } else {
                Log.e(TAG, "新 Encoder 建立失敗，沿用舊 Encoder 繼續寫入", e)
                // 沿用舊檔時也要重算起點：否則計時器因「已超時」而每秒再要求一次輪替，
                // 變成每秒開檔、失敗、刪檔的重試風暴。下一次重試等到再過一個分段時長。
                segmentStartMs = android.os.SystemClock.elapsedRealtime()
                shouldRotate.set(false)
            }
            return
        }

        val oldEncoder = currentEncoder
        val oldFile = lastFile
        currentEncoder = newEncoder
        lastFile = newFile
        if (segmentTag == "CALL") {
            // 通話檔附註（涵蓋範圍／方案）：歷史清單據此顯示「雙方／僅本機端」。背景寫入，不卡錄音。
            val nm = newFile.name; val cov = callCoverage; val pl = callPlanId
            scope.launch { CallMeta.put(context, nm, cov, pl) }
        }
        currentEncoderStartSamples = totalSamples
        chunkIndex++
        RecordingStats.segment = chunkIndex
        // 每一次真正換檔都重置分段計時，並清掉尚未消化的輪替請求：
        // 輪替可能由計時器、通話開始／結束、暫停後恢復、低電量中斷任一方觸發，
        // 新檔一出現，其餘觸發都已過時，否則剛開的新檔會緊接著又被切一次。
        segmentStartMs = android.os.SystemClock.elapsedRealtime()
        shouldRotate.set(false)

        // 順序很重要：必須等舊 encoder 完全停止（檔案已 flush 並關閉）
        // 才把舊檔從「錄製中」清單移除。若先移除，UI 會在 MediaCodec
        // 仍在寫尾端資料時就認定該檔可用，播放或上傳會拿到不完整的 AAC。
        // 新檔先登記為錄製中；舊檔在帳本中仍維持錄製中，
        // 直到發布執行緒停完舊編碼器、markClosed 之後才釋放。
        publishActiveFiles()
        // 舊編碼器的 stop()（EOS＋排空，最壞約 1.5 秒）不在此執行——
        // 本函式常由錄音迴圈呼叫，同步停會讓 AudioRecord overrun，交給發布執行緒。
        if (oldEncoder != null && oldFile != null) {
            PublishQueue.submitStopThenClose(context, oldEncoder, oldFile)
        } else {
            try { oldEncoder?.stop() } catch (e: Exception) { Log.e(TAG, "舊 Encoder 停止異常", e) }
            oldFile?.let { enqueueIfValid(it) }
        }
    }

    fun stop() {
        // 與 start() 互斥：start() 檢查號碼、設定欄位的整段臨界區不會和這裡交錯。
        lifecycle.locked {
            // 先作廢世代：還沒執行的 start 手上的號碼從此過期，會被拒絕。
            val sess = lifecycle.requestStop()
            if (!isRunning.getAndSet(false)) return@locked
            currentState = State.IDLE
            isPaused = false
            try { audioRecord?.stop() } catch (_: Exception) {}
            // 非阻塞：等錄音協程自然結束後清理。
            // 現在就把要等的工作與要收尾的 session 抓在手上——協程稍後才跑，
            // 到時共用欄位可能已經指向別的 session。
            if (sess != null) {
                val job = recordJob
                scope.launch {
                    try { job?.join() } catch (_: Exception) {}
                    cleanupSafely(sess)
                }
            }
        }
    }

    /**
     * 經過 rotateMutex 的清理。舊版 cleanup 直接讀寫 currentEncoder／bookmark 等參考，
     * 可能與 pause、resume、rotate、Bookmark 收尾同時執行，造成重複關閉或漏排上傳。
     * 以 NonCancellable 包住：在已被取消的協程 finally 中也要完整跑完。
     */
    private suspend fun cleanupSafely(sess: SessionLifecycle.Session) = withContext(NonCancellable) {
        rotateMutex.withLock { cleanupLocked(sess) }
    }

    /**
     * 呼叫端必須持有 rotateMutex。
     * 收尾權杖綁在 session 上：每個 session 只收尾一次，而且不會因為新 session 啟動而再通過一次。
     * 新 session 要等這裡的 finally 跑完（[SessionLifecycle.finish]）才能開始，
     * 所以下面讀寫的共用欄位此刻一定屬於 [sess] 自己。
     */
    private fun cleanupLocked(sess: SessionLifecycle.Session) {
        if (!sess.claimCleanup()) return
        // 診斷：累計送進編碼器的樣本數換算成秒數，對照實際經過的時間。
        // 兩者差距大 = 收音端（AudioRecord／HAL）少收；差距小但檔案偏短 = 編碼端掉資料。
        try {
            val sr = sessSampleRate
            val elapsedMs = android.os.SystemClock.elapsedRealtime() - captureStartedAt
            Log.i(TAG, "錄音統計：累計 ${totalSamples} 樣本 = ${"%.2f".format(totalSamples.toDouble() / sr)} 秒；" +
                "經過 ${"%.2f".format(elapsedMs / 1000.0)} 秒；收音來源類型 $activeCaptureType")
        } catch (_: Exception) {}
        commands?.close()
        commands = null
        try {
            val enc = currentEncoder
            currentEncoder = null
            try { enc?.stop() } catch (_: Exception) {}
            lastFile?.let { enqueueIfValid(it) }
            lastFile = null

            bookmarkJob?.cancel()
            bookmarkJob = null
            val bmEnc = bookmarkEncoder
            val bmFile = bookmarkFile
            val bmDone = bookmarkCompletion.getAndSet(null)
            bookmarkEncoder = null
            try { bmEnc?.stop() } catch (_: Exception) {}
            bmFile?.let { enqueueIfValid(it) }
            bookmarkFile = null
            // 錄音停止時 Bookmark 提前結束：檔案完整但較短，仍算完成
            if (bmFile != null) try { bmDone?.invoke(true, bmFile) } catch (_: Exception) {}
            bookmarkBusy.set(false)

            chainState = null
            pendingInput.set(null)
            safeReleaseAudioRecord()
            streamingServer = null
            // 只清自己這個 session 的錄製中標記。
            // 舊版是整份清空，若使用者停止後立刻重新開始，
            // 舊 session 較晚執行的 cleanup 會把新 session 的保護標記一起抹掉，
            // 導致剛產生的錄音檔被保留政策刪除。
            try { RecordingLedger.clearSessionRecordingFlags(context, sessionTag) } catch (_: Exception) {}
        } finally {
            RecordingStats.active = false
            RecordingStats.inCall = false
            RecordingStats.level = 0f
            // 錄音協程自己因錯誤結束（讀取持續失敗等）時沒有人呼叫 stop()，isRunning 仍是 true；
            // 不重置的話，之後的 start() 會被當成「已在錄音」。
            isRunning.set(false)
            currentState = State.IDLE
            scope.cancel()
            Log.d(TAG, "資源釋放完成")
            // 最後一步：放行下一個 session（等著的 start 此刻才可以開始）
            lifecycle.finish(sess)
        }
    }

    /** 更新「正在寫入中」的檔案清單，供 UI 排除未閉合的檔案 */
    /**
     * 把「正在寫入」的檔案登記進帳本。
     * 帳本是唯一事實來源，UI 的「錄製中」與保留政策的保護名單都讀它。
     */
    private fun publishActiveFiles() {
        try {
            lastFile?.let { RecordingLedger.markRecording(context, it.absolutePath, sessionTag) }
            bookmarkFile?.let { RecordingLedger.markRecording(context, it.absolutePath, sessionTag) }
            // 相容：部分 UI 仍讀 SettingsManager 的舊欄位
            settings.activeRecordingPaths = RecordingLedger.recordingPaths(context)
        } catch (e: Exception) { Log.w(TAG, "更新帳本失敗", e) }
    }

    /**
     * 分段收尾。可能在錄音執行緒上被呼叫（分段輪替），所以這裡只做一件事：
     * 把檔案丟進發布佇列（微秒級）。登記、整檔複製、排備份、清理暫存
     * 全部在 PublishQueue 的背景執行緒上依序完成。
     * 舊版在此同步複製整個分段檔，錄音執行緒被卡住導致每個分段交界都掉音。
     */
    private fun enqueueIfValid(f: File) {
        if (!f.exists() || f.length() <= 0L) { RecordingLedger.forget(context, f.absolutePath); return }
        PublishQueue.submitClosed(context, f)
    }

    /**
     * 主軌無法繼續錄音（儲存寫入失敗、MediaCodec 失常、無法建立編碼器）：
     * 立即終止整個 session 並明確通知使用者。
     * 不能只記 log 讓 UI 繼續顯示「錄音中」——那會讓使用者以為有錄到。
     */
    private fun handleFatal(reason: String) {
        if (!isRunning.get()) return
        Log.e(TAG, "錄音異常終止: $reason")
        broadcastError("$reason，錄音已停止")
        isRunning.set(false)
        try { audioRecord?.stop() } catch (_: Exception) {}
    }

    /**
     * Bookmark 軌失效：只收掉 Bookmark，主錄音照常進行。
     * （若是磁碟滿這類共通原因，主軌稍後也會自己觸發 handleFatal。）
     */
    private fun handleBookmarkFatal(reason: String) {
        Log.e(TAG, "Bookmark 編碼器失效（主錄音不受影響）: $reason")
        val done = bookmarkCompletion.getAndSet(null)
        scope.launch {
            rotateMutex.withLock {
                val enc = bookmarkEncoder
                val f = bookmarkFile
                bookmarkEncoder = null
                bookmarkFile = null
                try { enc?.stop() } catch (_: Exception) {}
                publishActiveFiles()
                f?.let { enqueueIfValid(it) }
                try { done?.invoke(false, f) } catch (_: Exception) {}
            }
            bookmarkJob?.cancel()
        }
    }

    private fun broadcastError(msg: String) {
        context.sendBroadcast(Intent("com.surveillance.audio.FATAL_ERROR").apply {
            setPackage(context.packageName)   // 限定自家套件，與其他狀態廣播一致
            putExtra("message", msg)
        })
    }

    private fun broadcastCallSilenced() {
        context.sendBroadcast(Intent("com.surveillance.audio.CALL_SILENCED").apply {
            setPackage(context.packageName)
        })
    }

    /**
     * 配置 Bookmark 的回溯緩衝（預設 3 分鐘 PCM：44.1kHz 單聲道約 16MB，48kHz 立體聲約 35MB）。
     *
     * 這塊記憶體在每次錄音開始就要一次配齊，Android 4.4 一類的舊機堆積上限只有 48～64MB，
     * 配不到時拋的是 OutOfMemoryError（Error，不是 Exception），沒人接就整個 App 崩潰——
     * 而錄音本身明明還能進行。所以配不到就逐次對半縮短回溯長度，
     * 讓「標記重點」這個附加功能降級，絕不連累主錄音。
     */
    private fun allocatePreRollBuffer(wantedBytes: Int, bytesPerSample: Int): CircularPcmBuffer {
        val minBytes = sessSampleRate * bytesPerSample * MIN_PRE_ROLL_SECONDS
        var bytes = wantedBytes
        while (true) {
            try {
                return CircularPcmBuffer(bytes)
            } catch (e: OutOfMemoryError) {
                // 維持整數個取樣框的對齊，否則快照開頭會切在樣本中間而整段雜音
                val next = (bytes / 2) / bytesPerSample * bytesPerSample
                if (next < minBytes) throw e
                Log.w(TAG, "記憶體不足，Bookmark 回溯緩衝由 ${bytes / 1024}KB 縮為 ${next / 1024}KB")
                bytes = next
            }
        }
    }

    companion object {
        private const val TAG = "ChunkedAudioRecorder"
        private const val PRE_ROLL_SECONDS = 180   // 前 3 分鐘
        /** 記憶體吃緊時回溯緩衝最短只縮到這個長度，再不行就放棄（拋出 OOM）。 */
        private const val MIN_PRE_ROLL_SECONDS = 10
        private const val POST_ROLL_SECONDS = 420  // 後 7 分鐘
        private const val MAX_RETRY = 5
        /** Bookmark 追趕輪數上限 */
        private const val MAX_CATCHUP_PASSES = 4
        /** 落差小於此值即進行原子交接（持鎖編碼此量極快） */
        private const val HANDOFF_THRESHOLD_BYTES = 16 * 1024
        private const val MAX_READ_ERRORS = 50
        private const val READ_ERROR_BACKOFF_MS = 50L
        /**
         * 低於此峰值視為「被系統靜音」：4/32768（約 -78 dBFS，也就是只剩 3 個 LSB 以內）。
         * 系統靜音時讀回的是全零；真實麥克風即使在很安靜的房間，底噪也遠高於這個值。
         * 舊版用 0.01（-40 dBFS），安靜房間的底噪峰值就會低於它，造成整通電話誤報靜音。
         */
        private const val SILENCE_PEAK = 4f / 32768f
        /** 通話中連續全零超過此毫秒數即判定被靜音。 */
        private const val SILENCE_WARN_MS = 3000L

        /**
         * 收音來源類型的嘗試順序（AUTO）。
         * 在 Android 10 / MediaTek 實機上，另一個 App 同時錄音時：
         * MIC、VOICE_RECOGNITION、UNPROCESSED、VOICE_PERFORMANCE 會被系統靜音，
         * CAMCORDER 與 VOICE_COMMUNICATION 不會。故優先 CAMCORDER；其他裝置由「被靜音就換下一個」自動適應。
         */
        val CAPTURE_ORDER = listOf("CAMCORDER", "VOICE_COMMUNICATION", "MIC", "VOICE_RECOGNITION", "UNPROCESSED")

        /** 取樣值絕對值 ≤ 此值視為「數位靜音」（被靜音的 AudioRecord 會回傳精確的 0）。 */
        private const val DIGITAL_SILENCE_PEAK = 1
        /** 連續數位靜音多久開始對畫面回報。 */
        private const val SILENT_REPORT_MS = 1000L
        /** 連續數位靜音多久換收音來源類型。 */
        private const val SILENCE_SWITCH_MS = 1500L
        private const val SWITCH_COOLDOWN_MS = 5_000L
        /** 全部類型都試過仍靜音（例如硬體麥克風開關關閉）：放慢嘗試頻率，避免一直重建。 */
        private const val SWITCH_HOLD_AFTER_FULL_CYCLE_MS = 30_000L
        /** 單次復原補靜音的上限，避免一次塞入過長的 PCM。 */
        private const val MAX_GAP_FILL_MS = 5 * 60_000L
        private const val RECOVER_BACKOFF_MAX_MS = 2_000L
        private const val MAX_ENCODER_FAILS_PER_MIN = 3
        /** 10 秒內錄音迴圈單次迭代例外的容忍次數 */
        private const val MAX_LOOP_FAULTS = 30
    }
}
