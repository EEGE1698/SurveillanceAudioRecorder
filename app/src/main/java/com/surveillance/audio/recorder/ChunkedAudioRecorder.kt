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
import com.surveillance.audio.storage.AppPrivateStore
import com.surveillance.audio.storage.StoreFactory
import com.surveillance.audio.storage.PendingPublisher
import com.surveillance.audio.storage.RecordingLedger
import com.surveillance.audio.storage.StagingJanitor
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.encoder.AacAudioEncoder
import com.surveillance.audio.streaming.AudioStreamingServer
import com.surveillance.audio.upload.AudioUploadWorker
import kotlinx.coroutines.*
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
        Log.e(TAG, "錄音協程未擷取例外", e)
        broadcastError("系統異常中斷: ${e.message}")
    }

    /** 每次 start() 重建，避免上一輪 cancel 後無法重啟 */
    private var scope: CoroutineScope = createNewScope()
    private val rotateMutex = Mutex()
    private val settings = SettingsManager(context)

    private var audioRecord: AudioRecord? = null

    @Volatile private var currentEncoder: AacAudioEncoder? = null
    @Volatile private var currentEncoderStartSamples = 0L
    @Volatile private var lastFile: File? = null

    private lateinit var bookmarkBuffer: CircularPcmBuffer
    @Volatile private var bookmarkEncoder: AacAudioEncoder? = null
    @Volatile private var bookmarkFile: File? = null
    @Volatile private var bookmarkJob: Job? = null
    @Volatile private var bookmarkStartSamples = 0L
    @Volatile private var bookmarkPreRollSamples = 0L
    private val bookmarkBusy = AtomicBoolean(false)

    private val isRunning = AtomicBoolean(false)
    private val cleanedUp = AtomicBoolean(false)
    /**
     * Session 世代編號。每次 stop() 遞增。
     *
     * 為什麼不用 Boolean：舊版用 stopRequested 旗標，
     * 但「檢查旗標」與「清除旗標」之間仍有窗口——
     * STOP 在那之間進來會被隨後的 `stopRequested.set(false)` 吃掉。
     * 改用單調遞增的世代編號：start() 取號後，之後每一步都比對
     * 自己的號是否仍是最新，過期就自我取消，不存在可被吃掉的旗標。
     */
    private val generation = java.util.concurrent.atomic.AtomicInteger(0)
    @Volatile private var isPaused = false
    private var recordJob: Job? = null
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

    enum class State { IDLE, RECORDING, PAUSED }
    @Volatile var currentState = State.IDLE
        private set

    private fun createNewScope(): CoroutineScope =
        CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)

    /**
     * 啟動錄音。
     *
     * 競態說明：Service 是以 `CoroutineScope(IO).launch { start(...) }` 呼叫本方法，
     * 若使用者在排程與實際執行之間按下停止，舊版會發生——
     * stop() 看到 isRunning 仍為 false 直接 return，接著排隊中的 start() 才執行，
     * **結果是服務已停止、通知已消失，錄音卻在背景開始**。
     * 因此 isRunning 在方法一進來就設為 true（stop() 便攔得到），
     * 並在真正進入錄音迴圈前再確認一次是否已被要求停止。
     */
    fun start(baseDir: File, server: AudioStreamingServer? = null, routeManager: AudioRouteManager? = null) {
        if (isRunning.getAndSet(true)) return
        val myGen = generation.get()
        isPaused = false
        cleanedUp.set(false)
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

        // 重建 scope：上一輪 cleanup() 已將舊 scope cancel
        scope = createNewScope()

        val channels = if (settings.isMono) 1 else 2
        val bytesPerSample = channels * 2
        val maxBookmarkBytes = settings.sampleRate * bytesPerSample * PRE_ROLL_SECONDS
        bookmarkBuffer = CircularPcmBuffer(maxBookmarkBytes)

        recordJob = scope.launch {
            try {
                // 世代比對：若期間已有 stop() 進來，本次啟動即失效
                if (myGen != generation.get() || !isRunning.get()) {
                    Log.w(TAG, "啟動已失效（期間收到停止要求），取消本次錄音")
                    isRunning.set(false)
                    return@launch
                }
                initAudioRecord(routeManager?.getCurrentSource())
                val sampleRate = settings.sampleRate
                val minBufferSize = requireMinBufferSize()

                audioRecord?.startRecording()
                rotateMutex.withLock { rotateEncoderInternal() }

                val segmentMillis = settings.segmentDurationMinutes * 60 * 1000L
                // 用 elapsedRealtime 而非 currentTimeMillis：
                // 後者會因 NTP 校時、使用者改時間、時區變更而跳動，
                // 造成分段提前輪替或遲遲不輪替。
                var segmentStart = android.os.SystemClock.elapsedRealtime()

                val timerJob = launch {
                    while (isRunning.get() && isActive) {
                        delay(1000)
                        if (!isPaused && android.os.SystemClock.elapsedRealtime() - segmentStart >= segmentMillis) {
                            shouldRotate.set(true)
                        }
                    }
                }

                val buffer = ByteArray(minBufferSize * 2)
                while (isRunning.get() && isActive && myGen == generation.get()) {
                    val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                    when (read) {
                        AudioRecord.ERROR_INVALID_OPERATION, AudioRecord.ERROR_BAD_VALUE -> {
                            // 不可裸 continue：若硬體持續回錯，會變成無延遲熱迴圈，
                            // CPU 直接滿載並使裝置過熱。加入退避與連續失敗上限。
                            readErrorCount++
                            Log.e(TAG, "讀取錯誤: $read (連續第 $readErrorCount 次)")
                            if (readErrorCount >= MAX_READ_ERRORS) {
                                broadcastError("音訊讀取持續失敗，錄音已停止")
                                isRunning.set(false); break
                            }
                            delay(READ_ERROR_BACKOFF_MS)
                            continue
                        }
                        AudioRecord.ERROR_DEAD_OBJECT -> {
                            if (retryCount >= MAX_RETRY) {
                                Log.e(TAG, "裝置連續重試失敗，結束錄音")
                                broadcastError("麥克風無法存取，錄音已停止")
                                isRunning.set(false); break
                            }
                            Log.w(TAG, "錄音硬體異常，${backoffMs}ms 後重試...")
                            delay(backoffMs)
                            backoffMs = minOf(backoffMs * 2, 30000L)
                            retryCount++
                            safeReleaseAudioRecord()
                            try {
                                initAudioRecord(routeManager?.getCurrentSource())
                                audioRecord?.startRecording()
                            } catch (e: Exception) {
                                Log.e(TAG, "重建失敗", e); broadcastError("麥克風重設失敗"); isRunning.set(false); break
                            }
                            continue
                        }
                    }
                    if (read <= 0) { if (!isRunning.get()) break else continue }
                    retryCount = 0; backoffMs = 1000L; readErrorCount = 0

                    // 暫停期間：整段丟棄，且「不」推進 totalSamples。
                    // 若在暫停時仍累加，恢復後 bookmark 軌的 PTS 會憑空跳過整段暫停時間，
                    // 造成時間戳斷裂、部分播放器無法正常解碼。
                    // 同時也不寫入環狀緩衝——使用者按暫停就是不要錄這段。
                    if (isPaused) continue

                    val samplesInRead = read / bytesPerSample

                    currentEncoder?.let { enc ->
                        val ptsUs = (totalSamples - currentEncoderStartSamples) * 1_000_000L / sampleRate
                        enc.encode(buffer, 0, read, ptsUs)
                    }
                    bookmarkEncoder?.let { be ->
                        val relSamples = bookmarkPreRollSamples + (totalSamples - bookmarkStartSamples)
                        val ptsUs = relSamples * 1_000_000L / sampleRate
                        be.encode(buffer, 0, read, ptsUs)
                    }
                    // totalSamples 在緩衝區鎖內推進：Bookmark 取快照時才能
                    // 原子地讀到與內容完全對應的樣本數，不會錯位。
                    bookmarkBuffer.write(buffer, read) { totalSamples += samplesInRead }

                    if (shouldRotate.compareAndSet(true, false) && !isPaused) {
                        rotateMutex.withLock { rotateEncoderInternal() }
                        segmentStart = android.os.SystemClock.elapsedRealtime()
                    }
                }
                timerJob.cancel()
            } catch (e: Exception) {
                Log.e(TAG, "錄音主迴圈異常", e)
                broadcastError("錄音過程中斷: ${e.message}")
            } finally {
                cleanup()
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
        val channelConfig = if (settings.isMono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val size = AudioRecord.getMinBufferSize(settings.sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
        if (size == AudioRecord.ERROR || size == AudioRecord.ERROR_BAD_VALUE || size <= 0) {
            throw IllegalStateException(
                "裝置不支援此錄音設定（${settings.sampleRate}Hz / ${if (settings.isMono) "單" else "雙"}聲道），請到設定調整採樣率"
            )
        }
        return size
    }

    private fun initAudioRecord(source: AudioRouteManager.AudioSource?) {
        val sampleRate = settings.sampleRate
        val channelConfig = if (settings.isMono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val minBufferSize = requireMinBufferSize()
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig,
                AudioFormat.ENCODING_PCM_16BIT, minBufferSize * 2)
        } catch (e: SecurityException) {
            throw IllegalStateException("缺少錄音權限", e)
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("AudioRecord 初始化失敗")
        }
        applyPreferredDevice(record, source)
        audioRecord = record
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
        val device = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == targetType }
        record.preferredDevice = device
        if (device != null) Log.i(TAG, "切換音源裝置: ${device.productName}")
        else Log.w(TAG, "未找到指定裝置 $targetType，使用預設")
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

    fun pause() {
        if (!isRunning.get() || isPaused) return
        isPaused = true
        currentState = State.PAUSED
        scope.launch {
            rotateMutex.withLock {
                val enc = currentEncoder
                val f = lastFile
                currentEncoder = null
                lastFile = null
                // 順序與 rotate 一致：必須等 encoder 完全停止（檔案已 flush 關閉）
                // 才把檔案從「錄製中」清單移除，否則 UI／Worker 會在
                // MediaCodec 仍在寫尾端時就認定該檔可用。
                try { enc?.stop() } catch (_: Exception) {}
                publishActiveFiles()
                f?.let { enqueueIfValid(it) }
            }
        }
        Log.d(TAG, "已暫停錄音")
    }

    fun resume() {
        if (!isRunning.get() || !isPaused) return
        isPaused = false
        currentState = State.RECORDING
        scope.launch { rotateMutex.withLock { rotateEncoderInternal() } }
        Log.d(TAG, "已恢復錄音")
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
    fun triggerBookmark(onResult: (File?) -> Unit) {
        if (!isRunning.get()) { onResult(null); return }
        val dir = recordingsDir ?: run { onResult(null); return }
        // 同一時間只允許一個 Bookmark
        if (!bookmarkBusy.compareAndSet(false, true)) {
            Log.w(TAG, "已有 Bookmark 進行中，忽略本次")
            onResult(null); return
        }

        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val file = File(dir, "BOOKMARK_${timestamp}_${sessionTag}.aac")
        val channels = if (settings.isMono) 1 else 2
        val bytesPerSample = channels * 2

        scope.launch {
            var ok = false
            var encoder: AacAudioEncoder? = null
            try {
                encoder = AacAudioEncoder(settings.sampleRate, settings.bitrate, settings.isMono, file)
                encoder.start()
                val enc = encoder

                var encodedSamples = 0L
                fun ptsUs() = encodedSamples * 1_000_000L / settings.sampleRate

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
                repeat(MAX_CATCHUP_PASSES) {
                    if (bookmarkBuffer.pendingSince(mark) <= HANDOFF_THRESHOLD_BYTES) return@repeat
                    val delta = bookmarkBuffer.copySince(mark) ?: return@repeat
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
                    if (!isRunning.get()) {
                        false   // 期間已停止錄音，放棄啟用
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

                bookmarkJob = scope.launch {
                    try {
                        delay(POST_ROLL_SECONDS * 1000L)
                    } finally {
                        rotateMutex.withLock {
                            val e2 = bookmarkEncoder
                            val f2 = bookmarkFile
                            bookmarkEncoder = null
                            bookmarkFile = null
                            try { e2?.stop() } catch (_: Exception) {}
                            publishActiveFiles()
                            f2?.let { enqueueIfValid(it) }
                        }
                        bookmarkBusy.set(false)
                    }
                }

                ok = true
                Log.i(TAG, "Bookmark 已觸發: ${file.name} (pre-roll $encodedSamples samples)")
                onResult(file)
            } catch (e: Exception) {
                Log.e(TAG, "Bookmark 觸發失敗", e)
                try { encoder?.stop() } catch (_: Exception) {}
                bookmarkEncoder = null
                bookmarkFile = null
                onResult(null)
            } finally {
                // 成功時改由 bookmarkJob 的 finally 負責解鎖旗標
                if (!ok) bookmarkBusy.set(false)
            }
        }
    }

    fun switchAudioRoute(source: AudioRouteManager.AudioSource) {
        scope.launch {
            rotateMutex.withLock {
                audioRecord?.let { applyPreferredDevice(it, source) }
            }
        }
    }

    /** 呼叫端必須已持有 rotateMutex。 */
    private suspend fun rotateEncoderInternal() {
        val dir = recordingsDir ?: return
        // 取得鎖之後重新確認狀態：pause() 與錄音迴圈的 rotate 可能同時競逐此鎖，
        // 若 pause 先取得鎖並關閉 encoder，這裡不再檢查就會又開一個檔案，
        // 產生一個暫停期間完全沒有資料、卻仍被排入上傳的空檔。
        if (!isRunning.get() || isPaused) return
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val newFile = File(dir, "REC_${timestamp}_${sessionTag}_${chunkIndex}.aac")
        val newEncoder = AacAudioEncoder(
            sampleRate = settings.sampleRate,
            bitrate = settings.bitrate,
            isMono = settings.isMono,
            outputFile = newFile,
            onAacFrameReady = { frame -> try { streamingServer?.broadcast(frame) } catch (_: Exception) {} },
            onFatalIo = { reason -> handleFatalIo(reason) }
        )
        try {
            newEncoder.start()
        } catch (e: Exception) {
            Log.e(TAG, "新 Encoder 建立失敗，沿用舊 Encoder", e)
            return
        }

        val oldEncoder = currentEncoder
        val oldFile = lastFile
        currentEncoder = newEncoder
        lastFile = newFile
        currentEncoderStartSamples = totalSamples
        chunkIndex++

        // 順序很重要：必須等舊 encoder 完全停止（檔案已 flush 並關閉）
        // 才把舊檔從「錄製中」清單移除。若先移除，UI 會在 MediaCodec
        // 仍在寫尾端資料時就認定該檔可用，播放或上傳會拿到不完整的 AAC。
        try { oldEncoder?.stop() } catch (e: Exception) { Log.e(TAG, "舊 Encoder 停止異常", e) }
        publishActiveFiles()
        oldFile?.let { enqueueIfValid(it) }
    }

    fun stop() {
        // 先遞增世代：即使 start() 還排在佇列中尚未執行，
        // 它取到的號也已過期，進迴圈前會自我取消。
        generation.incrementAndGet()
        if (!isRunning.getAndSet(false)) return
        currentState = State.IDLE
        isPaused = false
        try { audioRecord?.stop() } catch (_: Exception) {}
        // 非阻塞：等錄音協程自然結束後 cleanup()
        scope.launch {
            try { recordJob?.join() } catch (_: Exception) {}
            cleanup()
        }
    }

    private fun cleanup() {
        if (!cleanedUp.compareAndSet(false, true)) return
        try {
            val enc = currentEncoder
            currentEncoder = null
            try { enc?.stop() } catch (_: Exception) {}
            lastFile?.let { enqueueIfValid(it) }
            lastFile = null

            bookmarkJob?.cancel()
            bookmarkJob = null
            val bmEnc = bookmarkEncoder
            bookmarkEncoder = null
            try { bmEnc?.stop() } catch (_: Exception) {}
            bookmarkFile?.let { enqueueIfValid(it) }
            bookmarkFile = null
            bookmarkBusy.set(false)

            safeReleaseAudioRecord()
            streamingServer = null
            // 只清自己這個 session 的錄製中標記。
            // 舊版是整份清空，若使用者停止後立刻重新開始，
            // 舊 session 較晚執行的 cleanup 會把新 session 的保護標記一起抹掉，
            // 導致剛產生的錄音檔被保留政策刪除。
            try { RecordingLedger.clearSessionRecordingFlags(context, sessionTag) } catch (_: Exception) {}
        } finally {
            scope.cancel()
            Log.d(TAG, "資源釋放完成")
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
     * 分段收尾：登記狀態 → 發布 → 交給備份。
     *
     * 所有階段都寫進帳本，暫存檔的刪除只由一個判準決定：
     * 三個 pending（recording / publish / backup）全部清空。
     * 這樣「等備份的暫存檔」自然受保留政策保護，
     * 不會再出現「檔案被刪 → Worker 看到不存在 → 回報成功 → 雲端是空的」。
     */
    private fun enqueueIfValid(f: File) {
        if (!f.exists() || f.length() <= 0L) { RecordingLedger.forget(context, f.absolutePath); return }
        val path = f.absolutePath
        try {
            val store = StoreFactory.create(context)
            val needPublish = store !is AppPrivateStore
            val needBackup = backupEnabled()

            RecordingLedger.markClosed(context, path, needPublish = needPublish, needBackup = needBackup)

            if (needPublish) {
                if (store.publish(f)) {
                    Log.i(TAG, "已發布至 ${store.describe()}: ${f.name}")
                    RecordingLedger.markPublished(context, path)
                } else {
                    // 發布失敗：暫存檔是唯一副本，帳本中 publishPending 維持 true，
                    // 保留政策不會刪它，PendingPublisher 之後會重試。
                    Log.w(TAG, "發布失敗，待重試: ${f.name}")
                }
            }

            if (needBackup) {
                AudioUploadWorker.enqueue(context, f)
            }
            // 三個階段都不需要（目的地即暫存區且未開備份）就直接放行
            settings.activeRecordingPaths = RecordingLedger.recordingPaths(context)
            StagingJanitor.sweepOne(context, f)
        } catch (e: Exception) {
            Log.e(TAG, "收尾流程異常，保留暫存檔", e)
        }
    }

    /**
     * 雲端備份是否有效。
     * API 21+ 需要使用者選過 SAF 備份資料夾；
     * Android 4.4 沒有 SAF，走固定公開資料夾，只要開關打開就成立——
     * 舊版一律檢查 backupFolderUri，導致 4.4 的自動備份永遠不會被排程。
     */
    private fun backupEnabled(): Boolean {
        if (!settings.cloudBackupEnabled) return false
        return if (Compat.hasStorageAccessFramework) settings.backupFolderUri != null else true
    }

    /**
     * 儲存寫入失敗：立即終止整個錄音 session 並明確通知使用者。
     * 不能只記 log 讓 UI 繼續顯示「錄音中」——那會讓使用者以為有錄到。
     */
    private fun handleFatalIo(reason: String) {
        if (!isRunning.get()) return
        Log.e(TAG, "儲存寫入失敗，終止錄音: $reason")
        broadcastError("儲存空間無法寫入（$reason），錄音已停止")
        isRunning.set(false)
        try { audioRecord?.stop() } catch (_: Exception) {}
    }

    private fun broadcastError(msg: String) {
        context.sendBroadcast(Intent("com.surveillance.audio.FATAL_ERROR").apply {
            setPackage(context.packageName)   // 限定自家套件，與其他狀態廣播一致
            putExtra("message", msg)
        })
    }

    companion object {
        private const val TAG = "ChunkedAudioRecorder"
        private const val PRE_ROLL_SECONDS = 180   // 前 3 分鐘
        private const val POST_ROLL_SECONDS = 420  // 後 7 分鐘
        private const val MAX_RETRY = 5
        /** Bookmark 追趕輪數上限 */
        private const val MAX_CATCHUP_PASSES = 4
        /** 落差小於此值即進行原子交接（持鎖編碼此量極快） */
        private const val HANDOFF_THRESHOLD_BYTES = 16 * 1024
        private const val MAX_READ_ERRORS = 50
        private const val READ_ERROR_BACKOFF_MS = 50L
    }
}
