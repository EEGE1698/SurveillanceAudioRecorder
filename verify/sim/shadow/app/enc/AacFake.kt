package com.surveillance.audio.encoder

import simctl.Sim
import java.io.ByteArrayOutputStream
import java.io.File

/** 測試替身：把收到的 PCM 原封不動存進檔案（stop 時落盤），以便檢查內容。 */
class AacAudioEncoder(
    private val sampleRate: Int,
    private val bitrate: Int,
    private val isMono: Boolean,
    private val outputFile: File,
    private val onAacFrameReady: ((ByteArray) -> Unit)? = null,
    private val onFatal: ((String) -> Unit)? = null
) {
    @Volatile var failed = false
    val hasFailed: Boolean get() = failed
    val pcm = ByteArrayOutputStream()
    val ptsLog = ArrayList<Long>()
    @Volatile var started = false
    @Volatile var stopped = false
    val file: File get() = outputFile

    init { Sim.encoders.add(this) }

    fun start() {
        if (Sim.encoderStartFails) throw IllegalStateException("sim: 編碼器啟動失敗")
        outputFile.parentFile?.mkdirs()
        outputFile.writeBytes(ByteArray(0))
        started = true
    }

    fun encode(buffer: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        synchronized(pcm) { pcm.write(buffer, offset, length); ptsLog.add(ptsUs) }
        Sim.encodeHook?.invoke(this)
    }

    fun stop() {
        if (stopped) return
        stopped = true
        synchronized(pcm) { outputFile.writeBytes(pcm.toByteArray()) }
    }

    fun injectFatal(reason: String) { failed = true; onFatal?.invoke(reason) }
    fun pcmBytes(): ByteArray = synchronized(pcm) { pcm.toByteArray() }
}
