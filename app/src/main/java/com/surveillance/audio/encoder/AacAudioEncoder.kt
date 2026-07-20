package com.surveillance.audio.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.io.File
import java.io.FileOutputStream

class AacAudioEncoder(
    private val sampleRate: Int,
    private val bitrate: Int,
    private val isMono: Boolean,
    private val outputFile: File,
    private val onAacFrameReady: ((ByteArray) -> Unit)? = null
) {
    private var mediaCodec: MediaCodec? = null
    private var outputStream: FileOutputStream? = null
    private var isActive = false
    private var basePtsUs = 0L // 每個新檔案歸零用

    private val profile = 2
    private val freqIdx = when (sampleRate) {
        96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4
        32000 -> 5; 24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9
        11025 -> 10; 8000 -> 11; 7350 -> 12
        else -> 4
    }
    private val chanCfg = if (isMono) 1 else 2

    fun start() {
        outputFile.parentFile?.mkdirs()
        outputStream = FileOutputStream(outputFile)
        val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, chanCfg).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384)
        }
        mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
            configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        isActive = true
        basePtsUs = 0L
    }

    /** 零拷貝編碼。ptsUs 為絕對時間，內部減去 basePtsUs 使每個檔案從 0 開始 */
    fun encode(buffer: ByteArray, length: Int, ptsUs: Long) {
        if (!isActive) return
        val codec = mediaCodec ?: return
        val inputIndex = codec.dequeueInputBuffer(10000)
        if (inputIndex >= 0) {
            codec.getInputBuffer(inputIndex)?.apply { clear(); put(buffer, 0, length) }
            codec.queueInputBuffer(inputIndex, 0, length, ptsUs - basePtsUs, 0)
        }
        drainOutput(endOfStream = false)
    }

    fun stop() {
        if (!isActive) return
        isActive = false
        val codec = mediaCodec ?: return
        try {
            val idx = codec.dequeueInputBuffer(10000)
            if (idx >= 0) { codec.getInputBuffer(idx)?.clear(); codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM) }
            drainOutput(endOfStream = true)
            codec.stop(); codec.release()
        } catch (e: Exception) { Log.e(TAG, "Encoder 關閉異常", e)
        } finally {
            try { outputStream?.flush(); outputStream?.close() } catch (_: Exception) {}
            mediaCodec = null; outputStream = null
        }
    }

    private fun drainOutput(endOfStream: Boolean) {
        val codec = mediaCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val timeoutUs = if (endOfStream) 100000L else 10000L
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            when {
                outputIndex >= 0 -> {
                    val outputBuffer = codec.getOutputBuffer(outputIndex) ?: continue
                    val chunk = ByteArray(bufferInfo.size)
                    outputBuffer.get(chunk); outputBuffer.clear()
                    val adtsHeader = createAdtsHeader(chunk.size + 7)
                    try { outputStream?.write(adtsHeader); outputStream?.write(chunk) } catch (e: Exception) { Log.e(TAG, "檔案寫入失敗", e) }
                    if (onAacFrameReady != null) {
                        try {
                            val frame = ByteArray(adtsHeader.size + chunk.size)
                            System.arraycopy(adtsHeader, 0, frame, 0, adtsHeader.size)
                            System.arraycopy(chunk, 0, frame, adtsHeader.size, chunk.size)
                            onAacFrameReady.invoke(frame)
                        } catch (_: Exception) {}
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> { if (!endOfStream) break }
                else -> break
            }
        }
    }

    private fun createAdtsHeader(frameLength: Int): ByteArray {
        val header = ByteArray(7)
        header[0] = 0xFF.toByte()
        header[1] = 0xF9.toByte()
        header[2] = (((profile - 1) shl 6) or (freqIdx shl 2) or (chanCfg shr 2)).toByte()
        header[3] = (((chanCfg and 3) shl 6) or ((frameLength shr 11) and 0x03)).toByte()
        header[4] = ((frameLength shr 3) and 0xFF).toByte()
        header[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
        header[6] = 0xFC.toByte()
        return header
    }

    companion object { private const val TAG = "AacAudioEncoder" }
}