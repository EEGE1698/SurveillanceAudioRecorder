package com.surveillance.audio.streaming

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * 區網即時串流（AAC/ADTS over HTTP chunked）。
 *
 * 緩衝設計：
 *  - PipedInputStream 預設僅 1024 bytes，遠小於一次 AAC 幀突發量，
 *    寫入端會頻繁阻塞（甚至在讀端稍慢時卡死該客戶端協程）。
 *    這裡明確指定 256KB。
 *  - Channel 每個元素都是「一個完整的 ADTS 幀」（header + payload 已在編碼器組好），
 *    因此溢位時丟棄的是整幀，不會截斷幀結構、也不會破壞 ADTS 同步字；
 *    客戶端解碼器會在下一個 0xFFF sync word 重新同步。
 *    仍加大容量以降低丟幀機率。
 */
class AudioStreamingServer(port: Int = 8080) : NanoHTTPD(port) {

    private val clients = ConcurrentHashMap<PipedOutputStream, ClientStreamer>()

    init {
        start(SOCKET_READ_TIMEOUT, false)
        Log.d(TAG, "串流伺服器啟動於 port $port")
    }

    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/live.aac") {
            return try {
                val pipedInput = PipedInputStream(PIPE_BUFFER_SIZE)
                val pipedOutput = PipedOutputStream(pipedInput)
                val streamer = ClientStreamer(pipedOutput) { clients.remove(it.outputStream) }
                clients[pipedOutput] = streamer
                Log.i(TAG, "新客戶端連線，目前 ${clients.size} 個")
                newChunkedResponse(Response.Status.OK, "audio/aac", pipedInput).apply {
                    addHeader("Access-Control-Allow-Origin", "*")
                    addHeader("Cache-Control", "no-cache")
                    addHeader("Connection", "close")
                }
            } catch (e: Exception) {
                Log.e(TAG, "建立串流失敗", e)
                newFixedLengthResponse(Response.Status.INTERNAL_ERROR, "text/plain", "Stream error")
            }
        }
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found")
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

    private class ClientStreamer(
        val outputStream: PipedOutputStream,
        private val onDisconnect: (ClientStreamer) -> Unit
    ) {
        // 元素為完整 ADTS 幀；溢位丟整幀，不破壞幀邊界
        val channel = Channel<ByteArray>(
            capacity = CHANNEL_CAPACITY,
            onBufferOverflow = BufferOverflow.DROP_OLDEST
        )
        private val scope = CoroutineScope(Dispatchers.IO)
        private var closed = false

        private val job = scope.launch {
            try {
                for (frame in channel) {
                    try {
                        outputStream.write(frame)
                        outputStream.flush()
                    } catch (e: Exception) {
                        // 客戶端斷線（Pipe broken）屬正常情況，不需噪音式記錄
                        break
                    }
                }
            } finally {
                close()
            }
        }

        fun close() {
            if (closed) return
            closed = true
            channel.close()
            try { outputStream.close() } catch (_: Exception) {}
            onDisconnect(this)
            scope.cancel()
        }
    }

    companion object {
        private const val TAG = "AudioStreamingServer"
        /** 預設 1024 bytes 太小，寫入端會頻繁阻塞 */
        private const val PIPE_BUFFER_SIZE = 256 * 1024
        private const val CHANNEL_CAPACITY = 512
    }
}
