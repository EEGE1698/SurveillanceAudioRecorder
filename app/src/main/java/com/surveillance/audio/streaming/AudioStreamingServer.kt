package com.surveillance.audio.streaming

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 區網即時串流（AAC/ADTS over HTTP chunked）。
 *
 * 存取控制：
 * 此服務會綁定所有網路介面，同一個 WiFi 下的任何裝置都連得到。
 * 錄音內容屬高度敏感資料，因此要求隨機 token 才能取得串流：
 *   http://<手機IP>:8080/live.aac?token=<token>
 * token 於每次啟動重新產生，服務停止即失效。
 *
 * 注意：HTTP 明文傳輸，token 與音訊在區網內可被監聽。
 * 這是區網便利性與安全性的取捨，請勿在公共 WiFi 開啟串流。
 */
class AudioStreamingServer private constructor(port: Int) : NanoHTTPD(port) {

    private val clients = ConcurrentHashMap<PipedOutputStream, ClientStreamer>()

    /** 本次啟動的存取權杖 */
    val token: String = generateToken()

    init {
        start(SOCKET_READ_TIMEOUT, false)
        Log.d(TAG, "串流伺服器啟動於 port ${listeningPort}（已啟用 token 驗證）")
    }

    /** 實際綁定的埠（要求 0 時由系統指派）。 */
    val port: Int get() = listeningPort

    override fun serve(session: IHTTPSession): Response {
        if (session.uri != "/live.aac") {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found")
        }

        // ── 存取控制 ──
        val provided = session.parameters["token"]?.firstOrNull()
        if (provided == null || !constantTimeEquals(provided, token)) {
            Log.w(TAG, "拒絕未授權的串流請求")
            return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "text/plain", "Unauthorized")
        }
        if (clients.size >= MAX_CLIENTS) {
            Log.w(TAG, "連線數已達上限 $MAX_CLIENTS，拒絕新連線")
            return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "text/plain", "Too many clients")
        }

        return try {
            val pipedInput = PipedInputStream(PIPE_BUFFER_SIZE)
            val pipedOutput = PipedOutputStream(pipedInput)
            val streamer = ClientStreamer(pipedOutput) { clients.remove(it.outputStream) }
            clients[pipedOutput] = streamer
            Log.i(TAG, "新客戶端連線，目前 ${clients.size} 個")
            newChunkedResponse(Response.Status.OK, "audio/aac", pipedInput).apply {
                // 不再開放任意跨來源存取
                addHeader("Cache-Control", "no-store")
                addHeader("X-Content-Type-Options", "nosniff")
                addHeader("Connection", "close")
            }
        } catch (e: Exception) {
            Log.e(TAG, "建立串流失敗", e)
            newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "Stream error")
        }
    }

    /** 由編碼器執行緒呼叫：必須非阻塞，絕不可回堵編碼流程。 */
    fun broadcast(data: ByteArray) {
        if (clients.isEmpty()) return
        clients.values.forEach { it.channel.trySend(data) }
    }

    fun shutdown() {
        try { stop() } catch (_: Exception) {}
        clients.values.toList().forEach { it.close() }
        clients.clear()
        Log.d(TAG, "串流伺服器已關閉")
    }

    /** 避免以字串比較時間差推測 token */
    private fun constantTimeEquals(a: String, b: String): Boolean {
        if (a.length != b.length) return false
        var diff = 0
        for (i in a.indices) diff = diff or (a[i].code xor b[i].code)
        return diff == 0
    }

    private fun generateToken(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private class ClientStreamer(
        val outputStream: PipedOutputStream,
        private val onDisconnect: (ClientStreamer) -> Unit
    ) {
        // 元素為完整 ADTS 幀；溢位丟整幀，不破壞幀邊界，
        // 客戶端解碼器會在下一個 0xFFF 同步字重新同步。
        val channel = Channel<ByteArray>(
            capacity = CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        private val closed = AtomicBoolean(false)

        init { scope.launch {
            try {
                for (frame in channel) {
                    try {
                        outputStream.write(frame)
                        outputStream.flush()
                    } catch (e: Exception) {
                        break   // 客戶端斷線屬正常情況
                    }
                }
            } finally {
                close()
            }
        } }

        /** 可能同時由寫入協程的 finally 與外部 shutdown 呼叫，需原子化。 */
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            channel.close()
            try { outputStream.close() } catch (_: Exception) {}
            onDisconnect(this)
            scope.cancel()
        }
    }

    companion object {
        private const val TAG = "AudioStreamingServer"

        /**
         * 依序嘗試偏好埠，全部被佔用時退回系統指派的任意可用埠，
         * 避免因 8080 被其他 App 佔用而導致串流完全無法啟動。
         */
        fun create(preferredPorts: IntArray = intArrayOf(8080, 8081, 8090)): AudioStreamingServer {
            for (p in preferredPorts) {
                try { return AudioStreamingServer(p) }
                catch (e: Exception) { Log.w(TAG, "port $p 無法使用，改試下一個") }
            }
            Log.w(TAG, "偏好埠皆被佔用，改用系統指派")
            return AudioStreamingServer(0)
        }

        private const val PIPE_BUFFER_SIZE = 256 * 1024
        private const val CHANNEL_CAPACITY = 512
        private const val MAX_CLIENTS = 4
    }
}
