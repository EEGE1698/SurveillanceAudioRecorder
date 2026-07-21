package com.surveillance.audio.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.util.Log
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * AAC 硬體編碼器 (MediaCodec)，輸出帶 ADTS 標頭的 .aac 檔。
 *
 * PTS 策略（已修正）：
 *  - 呼叫端傳入的 ptsUs 一律視為「相對於此 encoder 開始的時間」。
 *  - encoder 內部不再二次扣除 basePtsUs（移除雙重扣除的 glitch）。
 *  - 呼叫端只要保證每個 encoder 的第一個 frame PTS 從 0 遞增即可。
 *
 * 零拷貝：encode() 支援 offset/length，直接把共用緩衝區的片段餵入 MediaCodec，
 * 不再要求呼叫端先 copyOfRange()。
 */
class AacAudioEncoder(
    private val sampleRate: Int,
    private val bitrate: Int,
    private val isMono: Boolean,
    private val outputFile: File,
    private val onAacFrameReady: ((ByteArray) -> Unit)? = null
) {
    private var mediaCodec: MediaCodec? = null
    private var outputStream: BufferedOutputStream? = null
    @Volatile private var isActive = false

    private val profile = 2 // AAC LC
    private val freqIdx = when (sampleRate) {
        96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4
        32000 -> 5; 24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9
        11025 -> 10; 8000 -> 11; 7350 -> 12
        else -> 4
    }
    private val chanCfg = if (isMono) 1 else 2

    fun start() {
        outputFile.parentFile?.mkdirs()
        outputStream = BufferedOutputStream(FileOutputStream(outputFile), 32 * 1024)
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
    }

    /** 相容舊呼叫端：從 offset 0 開始編碼 length 個位元組。 */
    fun encode(buffer: ByteArray, length: Int, ptsUs: Long) = encode(buffer, 0, length, ptsUs)

    /**
     * 零拷貝編碼：直接把 buffer[offset, offset+length) 餵入編碼器。
     * ptsUs 為「相對此 encoder」的時間戳（微秒）。
     */
    fun encode(buffer: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        if (!isActive || length <= 0) return
        val codec = mediaCodec ?: return
        try {
            val inputIndex = codec.dequeueInputBuffer(10000)
            if (inputIndex >= 0) {
                val input = codec.getInputBuffer(inputIndex)
                if (input != null) {
                    input.clear()
                    val toWrite = minOf(length, input.remaining())
                    input.put(buffer, offset, toWrite)
                    codec.queueInputBuffer(inputIndex, 0, toWrite, ptsUs, 0)
                }
            }
            drainOutput(endOfStream = false)
        } catch (e: IllegalStateException) {
            Log.e(TAG, "encode 時 codec 狀態異常", e)
        } catch (e: Exception) {
            Log.e(TAG, "encode 例外", e)
        }
    }

    fun stop() {
        if (!isActive) return
        isActive = false
        val codec = mediaCodec
        try {
            if (codec != null) {
                val idx = codec.dequeueInputBuffer(10000)
                if (idx >= 0) {
                    codec.getInputBuffer(idx)?.clear()
                    codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                }
                drainOutput(endOfStream = true)
                codec.stop()
                codec.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Encoder 關閉異常", e)
        } finally {
            try { outputStream?.flush(); outputStream?.close() } catch (_: Exception) {}
            mediaCodec = null
            outputStream = null
        }
    }

    private fun drainOutput(endOfStream: Boolean) {
        val codec = mediaCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        while (true) {
            val timeoutUs = if (endOfStream) 100000L else 0L
            val outputIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, timeoutUs)
            } catch (e: IllegalStateException) {
                Log.e(TAG, "dequeueOutputBuffer 狀態異常", e); return
            }
            when {
                outputIndex >= 0 -> {
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        codec.releaseOutputBuffer(outputIndex, false)
                        continue
                    }
                    val outputBuffer = codec.getOutputBuffer(outputIndex)
                    if (outputBuffer == null) { codec.releaseOutputBuffer(outputIndex, false); continue }
                    val size = bufferInfo.size
                    if (size > 0) {
                        val chunk = ByteArray(size)
                        outputBuffer.get(chunk)
                        val adtsHeader = createAdtsHeader(size + 7)
                        try {
                            outputStream?.write(adtsHeader)
                            outputStream?.write(chunk)
                        } catch (e: Exception) {
                            Log.e(TAG, "檔案寫入失敗", e)
                        }
                        val cb = onAacFrameReady
                        if (cb != null) {
                            try {
                                val frame = ByteArray(adtsHeader.size + size)
                                System.arraycopy(adtsHeader, 0, frame, 0, adtsHeader.size)
                                System.arraycopy(chunk, 0, frame, adtsHeader.size, size)
                                cb.invoke(frame)
                            } catch (_: Exception) { /* 串流回呼不可阻塞編碼 */ }
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> { if (!endOfStream) return else continue }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { /* AAC 無需處理 */ }
                else -> return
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
