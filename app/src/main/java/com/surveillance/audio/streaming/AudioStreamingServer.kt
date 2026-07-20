package com.surveillance.audio.streaming

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.ConcurrentHashMap

class AudioStreamingServer(port: Int = 8080) : NanoHTTPD(port) {
    private val clients = ConcurrentHashMap<PipedOutputStream, ClientStreamer>()
    init { start(SOCKET_READ_TIMEOUT, false); Log.d(TAG, "串流伺服器啟動於 port $port") }

    override fun serve(session: IHTTPSession): Response {
        if (session.uri == "/live.aac") {
            val pipedInput = PipedInputStream()
            val pipedOutput = PipedOutputStream(pipedInput)
            val streamer = ClientStreamer(pipedOutput) { clients.remove(it.outputStream) }
            clients[pipedOutput] = streamer
            return newChunkedResponse(Response.Status.OK, "audio/aac", pipedInput).apply {
                addHeader("Access-Control-Allow-Origin", "*")
                addHeader("Cache-Control", "no-cache")
            }
        }
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found")
    }

    fun broadcast(data: ByteArray) { clients.values.forEach { it.channel.trySend(data) } }
    fun shutdown() { stop(); clients.values.forEach { it.close() }; clients.clear() }

    private class ClientStreamer(val outputStream: PipedOutputStream, private val onDisconnect: (ClientStreamer) -> Unit) {
        val channel = Channel<ByteArray>(capacity = 100, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        private val job = CoroutineScope(Dispatchers.IO).launch {
            for (frame in channel) {
                try { outputStream.write(frame) } catch (e: Exception) { close(); break }
            }
        }
        fun close() { channel.close(); job.cancel(); try { outputStream.close() } catch (_: Exception) {}; onDisconnect(this) }
    }

    companion object { private const val TAG = "AudioStreamingServer" }
}