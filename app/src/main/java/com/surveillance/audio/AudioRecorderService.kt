package com.surveillance.audio

import android.app.Notification
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import com.surveillance.audio.recorder.ChunkedAudioRecorder
import com.surveillance.audio.streaming.AudioStreamingServer
import kotlinx.coroutines.*
import java.io.File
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

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_INTERRUPT -> { Log.w(TAG, "中斷廣播"); chunkedRecorder.forceRotateChunk() }
                AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                    if (intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1) == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) {
                        Log.w(TAG, "藍牙斷線"); audioRouteManager.autoFallback(chunkedRecorder.getAudioRecord())
                    }
                }
                Intent.ACTION_HEADSET_PLUG -> {
                    if (intent.getIntExtra("state", -1) == 0) {
                        Log.w(TAG, "有線拔除"); audioRouteManager.autoFallback(chunkedRecorder.getAudioRecord())
                    }
                }
                "com.surveillance.audio.FATAL_ERROR" -> {
                    val msg = intent.getStringExtra("message") ?: "未知錯誤"
                    Log.e(TAG, "致命錯誤: $msg"); broadcastStatus("fatal", msg)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        chunkedRecorder = ChunkedAudioRecorder(this)
        audioRouteManager = AudioRouteManager(this)
        wakeLock = (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SurveillanceAudio::RecordingWakeLock")
        val filter = IntentFilter().apply {
            addAction(ACTION_INTERRUPT); addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
            addAction(Intent.ACTION_HEADSET_PLUG); addAction("com.surveillance.audio.FATAL_ERROR")
        }
        registerReceiver(statusReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording(intent)
            ACTION_STOP -> stopRecording()
            ACTION_PAUSE -> pauseRecording()
            ACTION_RESUME -> resumeRecording()
            ACTION_BOOKMARK -> triggerBookmark()
            ACTION_INTERRUPT -> { if (isRecording.get()) { Log.w(TAG, "中斷指令：切斷分段"); chunkedRecorder.forceRotateChunk() } }
            ACTION_SWITCH_ROUTE -> {
                val ordinal = intent.getIntExtra(EXTRA_AUDIO_SOURCE, 0)
                chunkedRecorder.switchAudioRoute(AudioRouteManager.AudioSource.values()[ordinal])
            }
        }
        return START_STICKY
    }

    private fun startRecording(intent: Intent?) {
        if (isRecording.getAndSet(true)) return
        wakeLock?.acquire(10 * 60 * 60 * 1000L)
        val dir = getExternalFilesDir("recordings") ?: return
        dir.mkdirs()
        try { StorageManager(this).runRetentionPolicy() } catch (e: Exception) { Log.e(TAG, "保留政策執行失敗", e) }
        streamingServer = AudioStreamingServer(8080)
        startForeground(NOTIFICATION_ID, buildNotification())
        val sourceOrdinal = intent?.getIntExtra(EXTRA_AUDIO_SOURCE, -1) ?: -1
        if (sourceOrdinal >= 0) audioRouteManager.switchRoute(null, AudioRouteManager.AudioSource.values()[sourceOrdinal])
        CoroutineScope(Dispatchers.IO).launch { chunkedRecorder.start(dir, streamingServer, audioRouteManager) }
        startHeartbeat()
        broadcastStatus("recording")
        Log.i(TAG, "Service 啟動")
    }

    private fun pauseRecording() { if (!isRecording.get()) return; chunkedRecorder.pause(); broadcastStatus("paused") }
    private fun resumeRecording() { if (!isRecording.get()) return; chunkedRecorder.resume(); broadcastStatus("recording") }
    private fun triggerBookmark() { if (!isRecording.get()) return; val file = chunkedRecorder.triggerBookmark(); broadcastStatus("bookmark", file?.absolutePath) }

    private fun startHeartbeat() {
        heartbeatCounter.set(0); lastHeartbeatTime = System.currentTimeMillis()
        heartbeatJob = CoroutineScope(Dispatchers.IO).launch {
            while (isRecording.get() && isActive) {
                val c = heartbeatCounter.incrementAndGet()
                val elapsed = System.currentTimeMillis() - lastHeartbeatTime
                lastHeartbeatTime = System.currentTimeMillis()
                Log.i(TAG, "HEARTBEAT #$c elapsed=${elapsed}ms wakelock=${wakeLock?.isHeld}")
                delay(60000)
            }
        }
    }

    private fun stopRecording() {
        if (!isRecording.getAndSet(false)) return
        Log.i(TAG, "Service 停止")
        heartbeatJob?.cancel()
        chunkedRecorder.stop()
        streamingServer?.shutdown(); streamingServer = null
        if (wakeLock?.isHeld == true) wakeLock?.release()
        stopForeground(STOP_FOREGROUND_REMOVE); stopSelf()
        broadcastStatus("idle")
    }

    private fun broadcastStatus(status: String, extra: String? = null) {
        sendBroadcast(Intent(ACTION_STATUS_CHANGED).apply {
            putExtra("status", status); putExtra("timestamp", System.currentTimeMillis()); extra?.let { putExtra("extra", it) }
        })
    }

    private fun buildNotification(): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val stopPi = PendingIntent.getService(this, 1, Intent(this, AudioRecorderService::class.java).apply { action = ACTION_STOP }, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        return NotificationCompat.Builder(this, SurveillanceApp.CHANNEL_ID)
            .setContentTitle("監聽錄音進行中").setContentText("背景錄音與即時串流運作中")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now).setContentIntent(pi)
            .addAction(android.R.drawable.ic_media_pause, "停止", stopPi)
            .setOngoing(true).setCategory(NotificationCompat.CATEGORY_SERVICE).build()
    }

    override fun onBind(intent: Intent?): IBinder? = null
    override fun onDestroy() {
        super.onDestroy()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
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
        private const val NOTIFICATION_ID = 1001
        private const val TAG = "AudioRecorderService"
    }
}