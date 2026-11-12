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
 * 存取控制：需隨機 token，每次啟動重新產生；而且只接受本機／區網／私有位址的連線（見 [PrivateNet]）。
 *   http://<手機IP>:<port>/live.aac?token=<token>
 * 伺服器綁在所有網路介面上（熱點、USB 網路共享、乙太網路都連得進來，這是刻意的），
 * 但行動網路上拿到的公開 IP、全球 IPv6 位址的連線會被擋下，不會暴露到網際網路。
 * 注意 HTTP 為明文，token 與音訊在區網內可被監聽，勿在公共 WiFi 使用。
 *
 * 卡住偵測（重要設計說明）：
 * 判斷客戶端是否失效，不能用「最後一次 broadcast 時間」——
 * broadcast 是伺服器主動推送，不論對方有沒有在收都會執行，永遠是「剛剛」。
 * 真正的失效情境是半開連線（WiFi 斷線但無 FIN/RST）：
 * pipe 填滿後 `write()` 會無限期阻塞且不拋例外，該客戶端持續佔用名額。
 * 因此改為量測「是否有一筆寫入卡著沒返回」：
 * 寫入前記錄 `writeStartedAt`，返回後歸零；看門狗只在有進行中的寫入
 * 且超過門檻時才判定卡住——閒置（例如暫停錄音）不會誤判。
 *
 * 另外，協程取消無法中斷阻塞中的 IO，所以看門狗必須直接 close() 該串流，
 * 讓阻塞中的 write() 拋出例外，寫入協程才會真正退出。
 */
class AudioStreamingServer private constructor(port: Int) : NanoHTTPD(port) {

    private val clients = ConcurrentHashMap<PipedOutputStream, ClientStreamer>()
    private val admitLock = Any()

    /** 所有客戶端共用一個 scope，集中管理生命週期；個別取消靠各自的 Job。 */
    private val clientScope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    val token: String = generateToken()

    /** 實際綁定的埠（要求 0 時由系統指派）。 */
    val port: Int get() = listeningPort

    private val watchdog: Job

    init {
        start(SOCKET_READ_TIMEOUT, false)
        watchdog = startStallWatchdog()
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
        // 「檢查人數＋加入」必須是同一個原子操作。ConcurrentHashMap 只保證
        // 單一操作安全，兩個請求同時進來都可能看到 size < 上限而一起加入。
        return try {
            val pipedInput = PipedInputStream(PIPE_BUFFER_SIZE)
            val pipedOutput = PipedOutputStream(pipedInput)
            val admitted = synchronized(admitLock) {
                if (clients.size >= MAX_CLIENTS) null
                else ClientStreamer(pipedOutput, clientScope) { clients.remove(it.outputStream) }
                    .also { clients[pipedOutput] = it }
            }
            if (admitted == null) {
                try { pipedOutput.close() } catch (_: Exception) {}
                Log.w(TAG, "連線數已達上限 $MAX_CLIENTS，拒絕新連線")
                return newFixedLengthResponse(Response.Status.SERVICE_UNAVAILABLE, "text/plain", "Too many clients")
            }
            Log.i(TAG, "新客戶端連線，目前 ${clients.size} 個")
            newChunkedResponse(Response.Status.OK, "audio/aac", pipedInput).apply {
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

    /**
     * 看門狗：定期檢查是否有客戶端的寫入卡住太久，有的話強制斷開。
     * 只看「進行中的寫入」，不看發送時間，故不會在閒置時誤判。
     */
    private fun startStallWatchdog(): Job = clientScope.launch {
        while (isActive) {
            delay(WATCHDOG_INTERVAL_MS)
            val now = System.currentTimeMillis()
            clients.values.toList().forEach { c ->
                val started = c.writeStartedAt
                if (started != 0L && now - started > WRITE_STALL_TIMEOUT_MS) {
                    Log.w(TAG, "客戶端寫入卡住逾 ${WRITE_STALL_TIMEOUT_MS}ms，強制斷開")
                    // 必須 close 才能解除阻塞中的 write()，光取消協程沒有用
                    c.close()
                }
            }
        }
    }

    fun shutdown() {
        try { stop() } catch (_: Exception) {}
        watchdog.cancel()
        clients.values.toList().forEach { it.close() }
        clients.clear()
        clientScope.cancel()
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
        val outputStream: PipedOutputStream,
        sharedScope: CoroutineScope,
        private val onDisconnect: (ClientStreamer) -> Unit
    ) {
        // 每個元素都是完整 ADTS 幀，溢位丟整幀不破壞幀邊界，
        // 客戶端解碼器會在下一個 0xFFF 同步字重新同步。
        val channel = Channel<ByteArray>(
            capacity = CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )

        /** 進行中的寫入起始時間；0 表示目前沒有寫入在進行。 */
        @Volatile var writeStartedAt: Long = 0L
            private set

        private val closed = AtomicBoolean(false)

        private val job = sharedScope.launch {
            try {
                for (frame in channel) {
                    writeStartedAt = System.currentTimeMillis()
                    try {
                        outputStream.write(frame)
                        outputStream.flush()
                    } catch (e: Exception) {
                        break   // 客戶端斷線或被看門狗關閉，屬正常路徑
                    } finally {
                        writeStartedAt = 0L
                    }
                }
            } finally {
                close()
            }
        }

        /** 可能同時由寫入協程的 finally、看門狗與 shutdown 呼叫，需原子化。 */
        fun close() {
            if (!closed.compareAndSet(false, true)) return
            channel.close()
            // 先關串流解除可能阻塞中的 write()，再取消協程
            try { outputStream.close() } catch (_: Exception) {}
            job.cancel()
            onDisconnect(this)
        }
    }

    companion object {
        private const val TAG = "AudioStreamingServer"
        private const val PIPE_BUFFER_SIZE = 256 * 1024
        private const val CHANNEL_CAPACITY = 512
        private const val MAX_CLIENTS = 4
        private const val WATCHDOG_INTERVAL_MS = 5_000L
        /** 單筆寫入卡超過此時間即視為連線失效 */
        private const val WRITE_STALL_TIMEOUT_MS = 15_000L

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
