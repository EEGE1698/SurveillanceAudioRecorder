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
    @Volatile private var isPaused = false
    private var recordJob: Job? = null
    private var chunkIndex = 0
    private var recordingsDir: File? = null
    private var streamingServer: AudioStreamingServer? = null
    /**
     * 路由管理器必須存成欄位：錄音中切換音源時要走 switchRoute()，
     * 它才會做 AudioManager 層級的 SCO 啟用／關閉並更新 currentSource。
     * 只呼叫 applyPreferredDevice() 不會啟動 SCO，藍牙等於沒切過去。
     */
    @Volatile private var routeManager: AudioRouteManager? = null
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

    fun start(baseDir: File, server: AudioStreamingServer? = null, routeManager: AudioRouteManager? = null) {
        if (isRunning.getAndSet(true)) return
        isPaused = false
        cleanedUp.set(false)
        bookmarkBusy.set(false)
        currentState = State.RECORDING
        recordingsDir = baseDir
        streamingServer = server
        this.routeManager = routeManager
        chunkIndex = 0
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
                initAudioRecord(routeManager?.getCurrentSource())
                val sampleRate = settings.sampleRate
                val minBufferSize = requireMinBufferSize()

                audioRecord?.startRecording()
                rotateMutex.withLock { rotateEncoderInternal() }

                val segmentMillis = settings.segmentDurationMinutes * 60 * 1000L
                var segmentStart = System.currentTimeMillis()

                val timerJob = launch {
                    while (isRunning.get() && isActive) {
                        delay(1000)
                        if (!isPaused && System.currentTimeMillis() - segmentStart >= segmentMillis) {
                            shouldRotate.set(true)
                        }
                    }
                }

                val buffer = ByteArray(minBufferSize * 2)
                while (isRunning.get() && isActive) {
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
                        segmentStart = System.currentTimeMillis()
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
                publishActiveFiles()
                try { enc?.stop() } catch (_: Exception) {}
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
        val file = File(dir, "BOOKMARK_${timestamp}.aac")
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
            } catch (e: CancellationException) {
                // 取消是正常停止流程的一部分，不可被當成失敗吞掉：
                // CancellationException 也是 Exception，若被下面的 catch 接走，
                // 會破壞結構化併發，並印出誤導的「Bookmark 觸發失敗」。
                // 仍要收掉本地 encoder（避免檔案串流沒關），然後原樣往外拋。
                try { encoder?.stop() } catch (_: Exception) {}
                throw e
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

    /**
     * 錄音中切換音源。
     *
     * 必須走 AudioRouteManager.switchRoute()，它會：
     *  1. 更新 currentSource（autoFallback 與 AudioRecord 重建都依賴它）
     *  2. 啟用／關閉藍牙 SCO（setCommunicationDevice 或 startBluetoothSco）
     *  3. 再綁定 preferredDevice
     * 先前只呼叫 applyPreferredDevice() 會導致：切到藍牙時 SCO 從未啟動、
     * 裝置列舉不到而靜靜地繼續用內建麥克風；切離藍牙時 SCO 也不會被關閉。
     */
    fun switchAudioRoute(source: AudioRouteManager.AudioSource) {
        scope.launch {
            rotateMutex.withLock {
                val rm = routeManager
                if (rm != null) rm.switchRoute(audioRecord, source)
                else audioRecord?.let { applyPreferredDevice(it, source) }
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
        val newFile = File(dir, "REC_${timestamp}_${chunkIndex}.aac")
        val newEncoder = AacAudioEncoder(
            sampleRate = settings.sampleRate,
            bitrate = settings.bitrate,
            isMono = settings.isMono,
            outputFile = newFile,
            onAacFrameReady = { frame -> try { streamingServer?.broadcast(frame) } catch (_: Exception) {} }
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
            routeManager = null
            try { settings.activeRecordingPaths = emptySet() } catch (_: Exception) {}
        } finally {
            scope.cancel()
            Log.d(TAG, "資源釋放完成")
        }
    }

    /** 更新「正在寫入中」的檔案清單，供 UI 排除未閉合的檔案 */
    private fun publishActiveFiles() {
        try {
            val active = mutableSetOf<String>()
            lastFile?.let { active.add(it.absolutePath) }
            bookmarkFile?.let { active.add(it.absolutePath) }
            settings.activeRecordingPaths = active
        } catch (e: Exception) { Log.w(TAG, "更新活動檔案清單失敗", e) }
    }

    private fun enqueueIfValid(f: File) {
        if (f.exists() && f.length() > 0) AudioUploadWorker.enqueue(context, f)
    }

    private fun broadcastError(msg: String) {
        context.sendBroadcast(Intent("com.surveillance.audio.FATAL_ERROR").apply { setPackage(context.packageName); putExtra("message", msg) })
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
