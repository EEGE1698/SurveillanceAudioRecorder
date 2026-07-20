package com.surveillance.audio.recorder

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import com.surveillance.audio.*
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

class ChunkedAudioRecorder(private val context: Context) {
    private val exceptionHandler = CoroutineExceptionHandler { _, e ->
        Log.e(TAG, "協程未捕捉例外", e)
        broadcastError("系統異常中斷: ${e.message}")
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + exceptionHandler)
    private val rotateMutex = Mutex()
    private val settings = SettingsManager(context)

    private var audioRecord: AudioRecord? = null
    private var currentEncoder: AacAudioEncoder? = null
    private var nextEncoder: AacAudioEncoder? = null // Double Buffer
    private var lastFile: File? = null
    private var isRunning = false
    private var recordJob: Job? = null
    private var chunkIndex = 0
    private var recordingsDir: File? = null
    private var streamingServer: AudioStreamingServer? = null
    private val shouldRotate = AtomicBoolean(false)

    // Bookmark 狀態
    private lateinit var bookmarkBuffer: CircularPcmBuffer
    private var bookmarkEncoder: AacAudioEncoder? = null
    private var bookmarkFile: File? = null
    private var bookmarkJob: Job? = null
    private var bookmarkBasePts = 0L

    // PTS 與退避
    private var totalSamples = 0L
    private var basePts = 0L
    private var retryCount = 0
    private var backoffMs = 1000L

    enum class State { IDLE, RECORDING, PAUSED }
    var currentState = State.IDLE
        private set
    private var isPaused = false

    fun start(baseDir: File, server: AudioStreamingServer? = null, routeManager: AudioRouteManager? = null) {
        if (isRunning) return
        isRunning = true; isPaused = false; currentState = State.RECORDING
        recordingsDir = baseDir; streamingServer = server
        chunkIndex = 0; totalSamples = 0L; basePts = 0L; retryCount = 0; backoffMs = 1000L

        val channels = if (settings.isMono) 1 else 2
        val maxBookmarkBytes = settings.sampleRate * channels * 2 * 180
        bookmarkBuffer = CircularPcmBuffer(maxBookmarkBytes)

        recordJob = scope.launch {
            try {
                initAudioRecord(routeManager?.getCurrentSource())
                val sampleRate = settings.sampleRate
                val channelConfig = if (settings.isMono) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
                val minBufferSize = AudioRecord.getMinBufferSize(sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT)

                audioRecord?.startRecording()
                rotateMutex.withLock { rotateEncoder() }

                val segmentMillis = settings.segmentDurationMinutes * 60 * 1000L
                var segmentStart = System.currentTimeMillis()

                val timerJob = launch {
                    while (isRunning && isActive) {
                        delay(1000)
                        if (!isPaused && System.currentTimeMillis() - segmentStart >= segmentMillis) shouldRotate.set(true)
                    }
                }

                val buffer = ByteArray(minBufferSize * 2)
                while (isRunning && isActive) {
                    val read = audioRecord?.read(buffer, 0, buffer.size) ?: -1
                    when (read) {
                        AudioRecord.ERROR_INVALID_OPERATION, AudioRecord.ERROR_BAD_VALUE -> {
                            Log.e(TAG, "讀取錯誤: $read"); continue
                        }
                        AudioRecord.ERROR_DEAD_OBJECT -> {
                            if (retryCount >= 5) {
                                Log.e(TAG, "麥克風持續被佔用，放棄重試")
                                broadcastError("麥克風無法存取，錄音已終止")
                                stop(); break
                            }
                            Log.w(TAG, "硬體失效，${backoffMs}ms 後重試...")
                            delay(backoffMs)
                            backoffMs = minOf(backoffMs * 2, 30000L)
                            retryCount++
                            try { audioRecord?.release() } catch (_: Exception) {}
                            try { initAudioRecord(routeManager?.getCurrentSource()); audioRecord?.startRecording() } catch (e: Exception) {
                                Log.e(TAG, "重建失敗", e); broadcastError("麥克風重建失敗"); stop(); break
                            }
                            continue
                        }
                    }
                    if (read <= 0) { if (!isRunning) break; continue }
                    retryCount = 0; backoffMs = 1000L

                    val samplesInRead = read / (channels * 2)
                    val currentPtsUs = (totalSamples - basePts) * 1_000_000L / sampleRate

                    if (!isPaused) {
                        // 1. 常規編碼
                        currentEncoder?.encode(buffer, read, currentPtsUs)
                        // 2. Bookmark 雙軌持續寫入（修補漏洞：後 7 分鐘同步餵入）
                        bookmarkEncoder?.let { be ->
                            val bookmarkPtsUs = (totalSamples - bookmarkBasePts) * 1_000_000L / sampleRate
                            be.encode(buffer, read, bookmarkPtsUs)
                        }
                    }
                    // 3. 環狀緩衝寫入（零拷貝）
                    bookmarkBuffer.write(buffer, read)

                    totalSamples += samplesInRead

                    if (shouldRotate.compareAndSet(true, false) && !isPaused) {
                        rotateMutex.withLock { rotateEncoder() }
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
        val record = AudioRecord(MediaRecorder.AudioSource.MIC, sampleRate, channelConfig, AudioFormat.ENCODING_PCM_16BIT, minBufferSize * 2)
        if (record.state != AudioRecord.STATE_INITIALIZED) { record.release(); throw IllegalStateException("AudioRecord 初始化失敗") }
        source?.let {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val targetType = when (it) {
                AudioRouteManager.AudioSource.BLUETOOTH_SCO -> android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                AudioRouteManager.AudioSource.WIRED_HEADSET -> android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
                else -> android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
            }
            val device = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).firstOrNull { d -> d.type == targetType }
            if (device != null) { record.preferredDevice = device; Log.i(TAG, "路由: ${device.productName}") }
            else { record.preferredDevice = null; Log.w(TAG, "裝置不存在，使用預設") }
        }
        audioRecord = record
    }

    fun getAudioRecord(): AudioRecord? = audioRecord

    fun pause() {
        if (!isRunning || isPaused) return
        isPaused = true; currentState = State.PAUSED
        scope.launch {
            rotateMutex.withLock {
                try { currentEncoder?.stop() } catch (_: Exception) {}
                lastFile?.let { if (it.exists() && it.length() > 0) AudioUploadWorker.enqueue(context, it) }
                currentEncoder = null; lastFile = null
            }
        }
        Log.d(TAG, "已暫停")
    }

    fun resume() {
        if (!isRunning || !isPaused) return
        isPaused = false; currentState = State.RECORDING
        scope.launch { rotateMutex.withLock { rotateEncoder() } }
        Log.d(TAG, "已繼續")
    }

    fun forceRotateChunk() { if (isRunning && !isPaused) shouldRotate.set(true) }

    fun triggerBookmark(): File? {
        val dir = recordingsDir ?: return null
        if (bookmarkJob?.isActive == true) return null
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val file = File(dir, "BOOKMARK_${timestamp}.aac")
        bookmarkFile = file
        val newEncoder = AacAudioEncoder(settings.sampleRate, settings.bitrate, settings.isMono, file)
        try {
            newEncoder.start()
            bookmarkEncoder = newEncoder
            bookmarkBasePts = totalSamples
            // 匯出前 3 分鐘環狀緩衝
            bookmarkBuffer.dumpToEncoder(newEncoder, settings.sampleRate, if (settings.isMono) 1 else 2)
            bookmarkJob = scope.launch {
                delay(7 * 60 * 1000L)
                rotateMutex.withLock {
                    try { bookmarkEncoder?.stop() } finally {
                        bookmarkFile?.let { if (it.exists() && it.length() > 0) AudioUploadWorker.enqueue(context, it) }
                        bookmarkEncoder = null; bookmarkFile = null
                    }
                }
            }
            Log.i(TAG, "Bookmark 已觸發: ${file.name}")
            return file
        } catch (e: Exception) {
            Log.e(TAG, "Bookmark 觸發失敗", e)
            bookmarkEncoder = null; bookmarkFile = null
            return null
        }
    }

    fun switchAudioRoute(source: AudioRouteManager.AudioSource) {
        scope.launch {
            rotateMutex.withLock {
                audioRecord?.let {
                    val am = context.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
                    val targetType = when (source) {
                        AudioRouteManager.AudioSource.BLUETOOTH_SCO -> android.media.AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                        AudioRouteManager.AudioSource.WIRED_HEADSET -> android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET
                        else -> android.media.AudioDeviceInfo.TYPE_BUILTIN_MIC
                    }
                    val device = am.getDevices(android.media.AudioManager.GET_DEVICES_INPUTS).firstOrNull { d -> d.type == targetType }
                    if (device != null) { it.preferredDevice = device; Log.i(TAG, "動態切換: ${device.productName}") }
                    else { it.preferredDevice = null }
                }
            }
        }
    }

    /** Double Buffer：先啟動新 Encoder，成功後再停止舊的，零空窗 */
    private suspend fun rotateEncoder() {
        val dir = recordingsDir ?: return
        val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
        val newFile = File(dir, "REC_${timestamp}_${chunkIndex}.aac")
        val newEncoder = AacAudioEncoder(
            sampleRate = settings.sampleRate, bitrate = settings.bitrate,
            isMono = settings.isMono, outputFile = newFile,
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
        rotateMutex.withLock {
            currentEncoder = newEncoder
            lastFile = newFile
            chunkIndex++
            basePts = totalSamples // PTS 歸零
        }

        try { oldEncoder?.stop() } catch (e: Exception) { Log.e(TAG, "舊 Encoder 停止例外", e) }
        finally { oldFile?.let { if (it.exists() && it.length() > 0) AudioUploadWorker.enqueue(context, it) } }
    }

    fun stop() {
        if (!isRunning) return
        isRunning = false; isPaused = false; currentState = State.IDLE
        // 1. 先解除 read() 阻塞
        try { audioRecord?.stop() } catch (_: Exception) {}
        runBlocking { recordJob?.join() }
        // 2. 協程已結束，安全清理
        cleanup()
    }

    private fun cleanup() {
        try { currentEncoder?.stop() } catch (_: Exception) {}
        lastFile?.let { if (it.exists() && it.length() > 0) AudioUploadWorker.enqueue(context, it) }
        try { bookmarkEncoder?.stop() } catch (_: Exception) {}
        bookmarkFile?.let { if (it.exists() && it.length() > 0) AudioUploadWorker.enqueue(context, it) }
        bookmarkJob?.cancel()
        try { audioRecord?.release() } catch (_: Exception) {}
        scope.cancel()
        audioRecord = null; currentEncoder = null; bookmarkEncoder = null
        lastFile = null; bookmarkFile = null; streamingServer = null
        Log.d(TAG, "資源已釋放")
    }

    private fun broadcastError(msg: String) {
        context.sendBroadcast(Intent("com.surveillance.audio.FATAL_ERROR").apply { putExtra("message", msg) })
    }

    companion object { private const val TAG = "ChunkedAudioRecorder" }
}