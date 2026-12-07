package com.surveillance.audio.streaming

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import java.io.InputStream
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 區網即時串流（AAC/ADTS over HTTP chunked）。
 *
 * 存取控制：需隨機 token，每次啟動重新產生；而且只接受本機／區網／私有位址的連線（見 [PrivateNet]）。
 *   http://<手機IP>:<port>/live.aac?token=<token>
 * 伺服器綁在所有網路介面上（熱點、USB 網路共享、乙太網路都連得進來，這是刻意的），
 * 但行動網路上拿到的公開 IP、全球 IPv6 位址的連線會被擋下，不會暴露到網際網路。
 * 注意 HTTP 為明文，token 與音訊在區網內可被監聽，勿在公共 WiFi 使用。
 *
 * v1.0.18 改動（為什麼不再用 PipedInputStream／PipedOutputStream）：
 * Piped 串流會記住「最後一次寫入的執行緒」，並在讀端等待時檢查該執行緒是否還活著，
 * 死掉就丟 `IOException: Pipe broken`。協程的 IO 執行緒閒置約 60 秒會被回收，
 * 於是只要錄音暫停超過一分鐘，所有串流客戶端在恢復時都會被斷線。
 * 現在每個客戶端只有一個有界 Channel（滿了丟最舊的整幀，不破壞 ADTS 幀邊界），
 * HTTP 執行緒直接從 Channel 取資料，沒有「寫入執行緒」可以死。
 *
 * 人數已滿時：踢掉最舊的連線讓新連線進來。
 * 半開連線（對方 WiFi 斷線但沒有 FIN/RST）在沒有新資料時無從得知，
 * 若一律拒絕新連線，這些幽靈連線會永久佔滿名額。
 */
class AudioStreamingServer private constructor(port: Int) : NanoHTTPD(port) {

    private val clients = ConcurrentHashMap<Int, ClientStreamer>()
    private val admitLock = Any()
    private val nextId = AtomicInteger(0)

    val token: String = generateToken()

    /** 實際綁定的埠（要求 0 時由系統指派）。 */
    val port: Int get() = listeningPort

    init {
        start(SOCKET_READ_TIMEOUT, false)
        Log.d(TAG, "串流伺服器啟動於 port $listeningPort（token 驗證已啟用）")
    }

    override fun serve(session: IHTTPSession): Response {
        // 來源位址：NanoHTTPD 會在解析完請求標頭之後以真實的連線位址覆寫 remote-addr／http-client-ip，
        // 客戶端自己送的同名標頭會被蓋掉，無法偽造。查不到位址時維持舊行為（只靠 token）。
        val peer = try { session.headers["remote-addr"] ?: session.headers["http-client-ip"] } catch (_: Throwable) { null }
        if (!peer.isNullOrBlank() && !PrivateNet.isAllowed(peer)) {
            Log.w(TAG, "拒絕非區網位址的串流請求")
            return newFixedLengthResponse(Response.Status.FORBIDDEN, "text/plain", "Forbidden")
        }
        if (session.uri != "/live.aac") {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found")
        }
        val provided = session.parameters["token"]?.firstOrNull()
        if (provided == null || !constantTimeEquals(provided, token)) {
            Log.w(TAG, "拒絕未授權的串流請求")
            return newFixedLengthResponse(Response.Status.UNAUTHORIZED, "text/plain", "Unauthorized")
        }
        return try {
            val client = synchronized(admitLock) {
                // 「檢查人數＋踢舊＋加入」必須是同一個原子操作
                if (clients.size >= MAX_CLIENTS) {
                    clients.values.minByOrNull { it.connectedAt }?.let {
                        Log.w(TAG, "連線數已達上限 $MAX_CLIENTS，中斷最舊的連線")
                        it.close()
                    }
                }
                val c = ClientStreamer(nextId.incrementAndGet()) { done -> clients.remove(done.id) }
                clients[c.id] = c
                c
            }
            Log.i(TAG, "新客戶端連線，目前 ${clients.size} 個")
            newChunkedResponse(Response.Status.OK, "audio/aac", client.input).apply {
                addHeader("Cache-Control", "no-store")
                addHeader("Referrer-Policy", "no-referrer")     // token 在網址裡，不要被當成 Referer 帶給別人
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

    /** 避免以字串比較的時間差推測 token */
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
        val id: Int,
        private val onDisconnect: (ClientStreamer) -> Unit
    ) {
        val connectedAt: Long = System.currentTimeMillis()

        // 每個元素都是完整 ADTS 幀，溢位丟整幀不破壞幀邊界，
        // 客戶端解碼器會在下一個 0xFFF 同步字重新同步。
        val channel = Channel<ByteArray>(
            capacity = CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        private val closed = AtomicBoolean(false)

        /** 交給 NanoHTTPD 的串流：阻塞式從 channel 取下一幀；channel 關閉即回傳 -1（正常結束）。 */
        val input: InputStream = object : InputStream() {
            private var current: ByteArray? = null
            private var pos = 0

            override fun read(): Int {
                val one = ByteArray(1)
                val n = read(one, 0, 1)
                return if (n <= 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                var cur = current
                if (cur == null || pos >= cur.size) {
                    cur = try {
                        runBlocking { channel.receiveCatching().getOrNull() }
                    } catch (e: Exception) { null }
                    if (cur == null) return -1
                    current = cur
                    pos = 0
                }
                val n = minOf(len, cur.size - pos)
                System.arraycopy(cur, pos, b, off, n)
                pos += n
                return n
            }

            override fun close() { this@ClientStreamer.close() }
        }

        /** 可能由 HTTP 執行緒、被踢除與 shutdown 同時呼叫，需原子化。 */
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            channel.close()
            onDisconnect(this)
        }
    }

    companion object {
        private const val TAG = "AudioStreamingServer"
        private const val CHANNEL_CAPACITY = 512
        private const val MAX_CLIENTS = 4

        /**
         * 依序嘗試偏好埠，全部被佔用時退回系統指派的任意可用埠，
         * 避免因 8080 被佔用導致串流完全無法啟動。
         */
        fun create(preferredPorts: IntArray = intArrayOf(8080, 8081, 8090)): AudioStreamingServer {
            for (p in preferredPorts) {
                try { return AudioStreamingServer(p) }
                catch (e: Exception) { Log.w(TAG, "port $p 無法使用，改試下一個") }
            }
            Log.w(TAG, "偏好埠皆被佔用，改用系統指派")
            return AudioStreamingServer(0)
        }
    }
}
