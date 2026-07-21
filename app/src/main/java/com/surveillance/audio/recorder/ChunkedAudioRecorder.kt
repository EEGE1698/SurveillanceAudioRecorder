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
 * 分段錄音核心。單一 AudioRecord 讀取，雙軌（常規 + Bookmark）編碼。
 *
 * 已修正問題：
 *  1. rotateMutex 非可重入導致的自我死結（start 與 rotateEncoder 各自 withLock）。
 *  2. PTS 雙重扣除：改為每個 encoder 各自維護「開始樣本數」，餵入相對 PTS。
 *  3. stop() 的 runBlocking 阻塞主執行緒 → 改為非阻塞，join 在 IO 協程完成。
 *  4. cleanup 被 stop() 與協程 finally 重複呼叫 → 以 AtomicBoolean 保護只跑一次。
 */
class ChunkedAudioRecorder(private val context: Context) {

    private val exceptionHandler = CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "協程未捕捉例外", e)
        broadcastError("系統異常中斷: ${e.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val rotateMutex = Mutex()
    private val settings = SettingsManager(context)

    private var audioRecord: AudioRecord? = null

    // ── 常規軌 ──
    private var currentEncoder: AacAudioEncoder? = null
    private var currentEncoderStartSamples = 0L   // 此檔第一個 sample 對應的 totalSamples
    private var lastFile: File? = null

    // ── Bookmark 軌 ──
    private lateinit var bookmarkBuffer: CircularPcmBuffer
    private var bookmarkEncoder: AacAudioEncoder? = null
    private var bookmarkFile: File? = null
    private var bookmarkJob: Job? = null
    private var bookmarkStartSamples = 0L         // bookmark encoder 的相對基準
    private var bookmarkPreRollSamples = 0L       // dump 進去的前 N 分鐘樣本數（PTS 需接續）

    private val isRunning = AtomicBoolean(false)
    private val cleanedUp = AtomicBoolean(false)
    @Volatile private var isPaused = false
    private var recordJob: Job? = null
    private var chunkIndex = 0
    private var recordingsDir: File? = null
    private var streamingServer: AudioStreamingServer? = null
    private val shouldRotate = AtomicBoolean(false)

    private var totalSamples = 0L
    private var retryCount = 0
    private var backoffMs = 1000L

    enum class State { IDLE, RECORDING, PAUSED }
    @Volatile var currentState = State.IDLE
        private set

    fun start(baseDir: File, server: AudioStreamingServer? = null, routeManager: AudioRouteManager? = null) {
        if (isRunning.getAndSet(true)) return
        isPaused = false
        cleanedUp.set(false)
        currentState = State.RECORDING
        recordingsDir = baseDir
        streamingServer = server
        chunkIndex = 0
        totalSamples = 0L
        retryCount = 0
        backoffMs = 1000L

        val channels = if (settings.isMono) 1 else 2
        val bytesPerSample = channels * 2
        val maxBookmarkBytes = settings.sampleRate * bytesPerSample * PRE_ROLL_SECONDS
        bookmarkBuffer = CircularPcmBuffer(maxBookmarkBytes)

        recordJob = scope.launch {
            try {
                initAudioRecord(routeManager?.getCurrentSource())
                val sampleRate = settings.sampleRate
                val channelConfig = if (settings.isMono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)

                audioRecord?.startRecording()
                // 第一個 encoder（不經過 withLock，因為主迴圈尚未平行存取）
                rotateEncoderInternal()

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
                            Log.e(TAG, "讀取錯誤: $read"); continue
                        }
                        AudioRecord.ERROR_DEAD_OBJECT -> {
                            if (retryCount >= 5) {
                                Log.e(TAG, "麥克風持續失效，放棄重試")
                                broadcastError("麥克風無法存取，錄音已終止")
                                isRunning.set(false); break
                            }
                            Log.w(TAG, "硬體失效，${backoffMs}ms 後重試...")
                            delay(backoffMs)
                            backoffMs = minOf(backoffMs * 2, 30000L)
                            retryCount++
                            try { audioRecord?.stop() } catch (_: Exception) {}
                            try { audioRecord?.release() } catch (_: Exception) {}
                            try {
                                initAudioRecord(routeManager?.getCurrentSource())
                                audioRecord?.startRecording()
                            } catch (e: Exception) {
                                Log.e(TAG, "重建失敗", e); broadcastError("麥克風重建失敗"); isRunning.set(false); break
                            }
                            continue
                        }
                    }
                    if (read <= 0) { if (!isRunning.get()) break else continue }
                    retryCount = 0; backoffMs = 1000L

                    val samplesInRead = read / bytesPerSample

                    if (!isPaused) {
                        // 常規軌：相對此檔的 PTS
                        currentEncoder?.let { enc ->
                            val ptsUs = (totalSamples - currentEncoderStartSamples) * 1_000_000L / sampleRate
                            enc.encode(buffer, 0, read, ptsUs)
                        }
                        // Bookmark 軌：相對 bookmark encoder 的 PTS（接續 pre-roll）
                        bookmarkEncoder?.let { be ->
                            val relSamples = bookmarkPreRollSamples + (totalSamples - bookmarkStartSamples)
                            val ptsUs = relSamples * 1_000_000L / sampleRate
                            be.encode(buffer, 0, read, ptsUs)
                        }
                    }
                    // 環狀緩衝：不論暫停與否都持續填入，讓 pre-roll 永遠可用
                    bookmarkBuffer.write(buffer, read)

                    totalSamples += samplesInRead

                    if (shouldRotate.compareAndSet(true, false) && !isPaused) {
                        rotateMutex.withLock { rotateEncoderInternal() }
                        segmentStart = System.currentTimeMillis()
                    }
                }
                timerJob.cancel()
            } catch (e: Exception) {
                Log.e(TAG, "主迴圈例外", e)
                broadcastError("錄音迴圈崩潰: ${e.message}")
            } finally {
                cleanup()
            }
        }
        Log.d(TAG, "已啟動")
    }

    private fun initAudioRecord(source: AudioRouteManager.AudioSource?) {
        val sampleRate = settings.sampleRate
        val channelConfig = if (settings.isMono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)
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
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val targetType = when (source) {
            AudioRouteManager.AudioSource.BLUETOOTH_SCO -> AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            AudioRouteManager.AudioSource.WIRED_HEADSET -> AudioDeviceInfo.TYPE_WIRED_HEADSET
            else -> AudioDeviceInfo.TYPE_BUILTIN_MIC
        }
        val device = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.type == targetType }
        record.preferredDevice = device
        if (device != null) Log.i(TAG, "路由: ${device.productName}") else Log.w(TAG, "裝置不存在，使用預設")
    }

    fun getAudioRecord(): AudioRecord? = audioRecord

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
                try { enc?.stop() } catch (_: Exception) {}
                f?.let { enqueueIfValid(it) }
            }
        }
        Log.d(TAG, "已暫停")
    }

    fun resume() {
        if (!isRunning.get() || !isPaused) return
        isPaused = false
        currentState = State.RECORDING
        scope.launch { rotateMutex.withLock { rotateEncoderInternal() } }
        Log.d(TAG, "已繼續")
    }

    fun forceRotateChunk() { if (isRunning.get() && !isPaused) shouldRotate.set(true) }

    fun triggerBookmark(): File? {
        val dir = recordingsDir ?: return null
        if (bookmarkJob?.isActive == true) return null
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val file = File(dir, "BOOKMARK_${timestamp}.aac")
        val channels = if (settings.isMono) 1 else 2
        val bytesPerSample = channels * 2
        val newEncoder = AacAudioEncoder(settings.sampleRate, settings.bitrate, settings.isMono, file)
        return try {
            newEncoder.start()
            // 先把環狀緩衝（前 N 分鐘）零拷貝倒入
            var dumped = 0L
            bookmarkBuffer.dumpTo(settings.sampleRate, channels) { buf, off, len, pts ->
                newEncoder.encode(buf, off, len, pts)
                dumped += len / bytesPerSample
            }
            bookmarkPreRollSamples = dumped
            bookmarkStartSamples = totalSamples
            bookmarkFile = file
            bookmarkEncoder = newEncoder
            // 後 M 分鐘由主迴圈持續餵入，到時停止
            bookmarkJob = scope.launch {
                delay(POST_ROLL_SECONDS * 1000L)
                rotateMutex.withLock {
                    val enc = bookmarkEncoder
                    val f = bookmarkFile
                    bookmarkEncoder = null
                    bookmarkFile = null
                    try { enc?.stop() } catch (_: Exception) {}
                    f?.let { enqueueIfValid(it) }
                }
            }
            Log.i(TAG, "Bookmark 已觸發: ${file.name} (pre-roll ${dumped} samples)")
            file
        } catch (e: Exception) {
            Log.e(TAG, "Bookmark 觸發失敗", e)
            bookmarkEncoder = null; bookmarkFile = null
            null
        }
    }

    fun switchAudioRoute(source: AudioRouteManager.AudioSource) {
        scope.launch {
            rotateMutex.withLock {
                audioRecord?.let { applyPreferredDevice(it, source) }
            }
        }
    }

    /**
     * Double Buffer 分段：先啟動新 encoder，成功後才替換並停止舊 encoder，零空窗。
     * 注意：呼叫者必須已持有 rotateMutex（或處於尚無並行的啟動階段）。
     */
    private suspend fun rotateEncoderInternal() {
        val dir = recordingsDir ?: return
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
            Log.e(TAG, "新 Encoder 啟動失敗，保留舊 Encoder", e)
            return
        }

        val oldEncoder = currentEncoder
        val oldFile = lastFile
        currentEncoder = newEncoder
        lastFile = newFile
        currentEncoderStartSamples = totalSamples   // 新檔 PTS 從 0
        chunkIndex++

        // 停止舊 encoder（在鎖外亦可，但這裡已在鎖內，時間很短）
        try { oldEncoder?.stop() } catch (e: Exception) { Log.e(TAG, "舊 Encoder 停止例外", e) }
        oldFile?.let { enqueueIfValid(it) }
    }

    fun stop() {
        if (!isRunning.getAndSet(false)) return
        currentState = State.IDLE
        isPaused = false
        // 解除 read() 阻塞
        try { audioRecord?.stop() } catch (_: Exception) {}
        // 非阻塞：等待錄音協程結束後自然觸發 finally -> cleanup()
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
            val bmEnc = bookmarkEncoder
            bookmarkEncoder = null
            try { bmEnc?.stop() } catch (_: Exception) {}
            bookmarkFile?.let { enqueueIfValid(it) }
            bookmarkFile = null

            try { audioRecord?.stop() } catch (_: Exception) {}
            try { audioRecord?.release() } catch (_: Exception) {}
            audioRecord = null
            streamingServer = null
        } finally {
            scope.cancel()
            Log.d(TAG, "資源已釋放")
        }
    }

    private fun enqueueIfValid(f: File) {
        if (f.exists() && f.length() > 0) AudioUploadWorker.enqueue(context, f)
    }

    private fun broadcastError(msg: String) {
        context.sendBroadcast(Intent("com.surveillance.audio.FATAL_ERROR").apply { putExtra("message", msg) })
    }

    companion object {
        private const val TAG = "ChunkedAudioRecorder"
        private const val PRE_ROLL_SECONDS = 180   // Bookmark 前 3 分鐘
        private const val POST_ROLL_SECONDS = 420  // Bookmark 後 7 分鐘
    }
}
