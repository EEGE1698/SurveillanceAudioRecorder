@file:Suppress("DEPRECATION")  // API 19/20 的 MediaCodec 緩衝區 API 為必要相容路徑

package com.surveillance.audio.encoder

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.util.Log
import com.surveillance.audio.Compat
import java.nio.ByteBuffer
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream

/**
 * AAC 編碼器 (MediaCodec)，輸出帶 ADTS 標頭的 .aac 檔案。
 *
 * 執行緒安全：encode() 與 stop() 以 codecLock 互斥，
 * 避免錄音迴圈正在 encode 時，pause()/rotate() 從另一個協程呼叫 stop()
 * 造成 MediaCodec 並發存取（IllegalStateException 或原生層 crash）。
 *
 * PTS：呼叫端傳入的 ptsUs 視為「相對此 encoder 起點」的時間戳。
 */
class AacAudioEncoder(
    private val sampleRate: Int,
    private val bitrate: Int,
    private val isMono: Boolean,
    private val outputFile: File,
    private val onAacFrameReady: ((ByteArray) -> Unit)? = null,
    /**
     * 無法繼續編碼時回報：檔案寫入失敗（SD 卡拔除、磁碟滿、唯讀、I/O 錯誤），
     * 以及 MediaCodec 本身失常（狀態錯誤、拿不到 input buffer、長時間無空位）。
     * 這類錯誤**絕不可靜默吞掉**：吞掉的話編碼器會繼續跑、
     * AudioRecord 繼續收音、UI 還顯示「錄音中」，
     * 但音訊其實完全沒有落盤——使用者以為錄到了，實際什麼都沒有。
     * 對一個以「突然中斷保護」為核心需求的 App，這是最危險的失效模式。
     */
    private val onFatal: ((String) -> Unit)? = null
) {
    private var mediaCodec: MediaCodec? = null
    private var outputStream: BufferedOutputStream? = null
    @Volatile private var isActive = false
    /** 是否已發生無法復原的錯誤（只回報一次） */
    @Volatile private var failed = false
    val hasFailed: Boolean get() = failed

    /** 標記失效並回報。呼叫端須持有 codecLock。 */
    private fun failLocked(reason: String) {
        if (failed) return
        failed = true
        isActive = false
        Log.e(TAG, "編碼器失效：$reason")
        try { onFatal?.invoke(reason) } catch (_: Exception) {}
    }

    /** 保護 MediaCodec 不被跨執行緒並發存取 */
    private val codecLock = Any()

    /**
     * API 19/20 沒有 getInputBuffer(int)/getOutputBuffer(int)（API 21 才有），
     * 必須改用 getInputBuffers()/getOutputBuffers() 取得整個陣列。
     * 輸出陣列在收到 INFO_OUTPUT_BUFFERS_CHANGED 時必須重新取得。
     */
    private val legacyBuffers = !Compat.hasIndexedCodecBuffers
    private var legacyInputBuffers: Array<ByteBuffer>? = null
    private var legacyOutputBuffers: Array<ByteBuffer>? = null

    private val profile = 2 // AAC LC
    private val freqIdx = when (sampleRate) {
        96000 -> 0; 88200 -> 1; 64000 -> 2; 48000 -> 3; 44100 -> 4
        32000 -> 5; 24000 -> 6; 22050 -> 7; 16000 -> 8; 12000 -> 9
        11025 -> 10; 8000 -> 11; 7350 -> 12
        else -> 4
    }
    private val chanCfg = if (isMono) 1 else 2
    private val bytesPerSample = chanCfg * 2

    // 重用陣列，降低每幀 GC 壓力
    private val adtsHeaderBuffer = ByteArray(ADTS_HEADER_SIZE)
    private var chunkScratch = ByteArray(INITIAL_SCRATCH_SIZE)
    private var frameScratch = ByteArray(INITIAL_SCRATCH_SIZE + ADTS_HEADER_SIZE)

    /**
     * 啟動編碼器。任何一步失敗都會完整清理後再拋出：
     * 舊版先開 FileOutputStream 才建 MediaCodec，configure/start 失敗時
     * isActive 仍為 false，stop() 會直接 return，串流永遠不會被關——
     * 造成檔案描述元洩漏與 0 位元組殘檔。
     */
    fun start() {
        synchronized(codecLock) {
            check(!isActive) { "Encoder 已啟動" }
            var stream: BufferedOutputStream? = null
            var codec: MediaCodec? = null
            try {
                outputFile.parentFile?.mkdirs()
                stream = BufferedOutputStream(FileOutputStream(outputFile), 32 * 1024)
                val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, chanCfg).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                }
                codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
                codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                codec.start()
                if (legacyBuffers) {
                    @Suppress("DEPRECATION")
                    legacyInputBuffers = codec.inputBuffers
                    @Suppress("DEPRECATION")
                    legacyOutputBuffers = codec.outputBuffers
                }
                // 全部成功才寫入欄位
                outputStream = stream
                mediaCodec = codec
                isActive = true
            } catch (e: Exception) {
                Log.e(TAG, "Encoder 啟動失敗，回捲已建立的資源", e)
                try { codec?.release() } catch (_: Exception) {}
                try { stream?.close() } catch (_: Exception) {}
                outputFile.delete()   // v15：不留 0 位元組殘檔
                mediaCodec = null
                outputStream = null
                legacyInputBuffers = null
                legacyOutputBuffers = null
                isActive = false
                throw e
            }
        }
    }

    private fun inputBufferAt(codec: MediaCodec, index: Int): ByteBuffer? =
        if (legacyBuffers) legacyInputBuffers?.getOrNull(index) else codec.getInputBuffer(index)

    private fun outputBufferAt(codec: MediaCodec, index: Int): ByteBuffer? =
        if (legacyBuffers) legacyOutputBuffers?.getOrNull(index) else codec.getOutputBuffer(index)

    /** 相容呼叫：從 offset 0 開始。 */
    fun encode(buffer: ByteArray, length: Int, ptsUs: Long) = encode(buffer, 0, length, ptsUs)

    /**
     * 分段寫入編碼：MediaCodec 單一 input buffer 上限約 16KB，
     * 長度超過時必須迴圈分批餵入，否則超出部分會被丟棄
     * （Bookmark 一次傾倒 3 分鐘 PCM 時尤其嚴重）。
     * 每一批依已寫入的 sample 數推算對應 PTS。
     */
    /**
     * 分段寫入編碼。
     *
     * 失敗處理（第十四輪修正）：舊版遇到 MediaCodec 例外、拿到 null 的 input buffer、
     * 或長時間沒有空位時只是 break，剩下的 PCM 被靜默丟掉——
     * 而呼叫端照樣推進 totalSamples，時間軸往前跳、音訊卻缺了一段，
     * AudioRecord 繼續收音、UI 繼續顯示錄音中。這和磁碟寫入失敗一樣是「假錄音」。
     * 現在一律視為致命錯誤回報，由錄音器終止並通知使用者。
     *
     * null input buffer 另一個問題：已 dequeue 的 index 沒有 queue 回去，
     * codec 的可用 buffer 會被逐漸耗盡。
     */
    fun encode(buffer: ByteArray, offset: Int, length: Int, ptsUs: Long) {
        if (!isActive || length <= 0) return
        synchronized(codecLock) {
            if (!isActive) return
            val codec = mediaCodec ?: return
            var bytesWritten = 0
            var starvedRetries = 0

            while (bytesWritten < length && isActive) {
                try {
                    val inputIndex = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                    if (inputIndex >= 0) {
                        val input = inputBufferAt(codec, inputIndex)
                        if (input == null) {
                            // index 已被我們取走，必須歸還；歸還後視為 codec 失常
                            try { codec.queueInputBuffer(inputIndex, 0, 0, ptsUs, 0) } catch (_: Exception) {}
                            failLocked("MediaCodec 回傳空的 input buffer（index=$inputIndex）")
                            return
                        }
                        starvedRetries = 0
                        input.clear()
                        val toWrite = minOf(length - bytesWritten, input.remaining())
                        input.put(buffer, offset + bytesWritten, toWrite)
                        val batchPtsUs = ptsUs +
                                (bytesWritten / bytesPerSample) * 1_000_000L / sampleRate
                        codec.queueInputBuffer(inputIndex, 0, toWrite, batchPtsUs, 0)
                        bytesWritten += toWrite
                    } else if (++starvedRetries >= MAX_STARVED_RETRIES) {
                        failLocked("MediaCodec 長時間沒有可用 input buffer，" +
                                "未能送入 ${length - bytesWritten} bytes")
                        return
                    }
                    drainOutput(endOfStream = false)
                } catch (e: Exception) {
                    failLocked("MediaCodec 編碼例外：${e.javaClass.simpleName} ${e.message ?: ""}")
                    return
                }
            }
        }
    }

    fun stop() {
        // 委派給回傳 Unit 的私有方法：若直接把 if 區塊當作 synchronized 的
        // 最後一個運算式，Kotlin 會要求它是完整的 if-else 運算式而編譯失敗。
        synchronized(codecLock) { stopLocked() }
    }

    /** 呼叫端必須已持有 codecLock。 */
    private fun stopLocked() {
        // 不能只看 isActive：失效（failed）後 isActive 已為 false，
        // 但 codec 與輸出串流仍未釋放，必須照樣清理。
        if (mediaCodec == null && outputStream == null) return
        val wasActive = isActive
        isActive = false
        val codec = mediaCodec
        try {
            // 只有正常運作中的 codec 才送 EOS 排空；已失效的 codec 狀態不可信，
            // 對它送 EOS 只會再拋例外，直接釋放即可（已寫入的幀都已在檔案裡）。
            if (codec != null && wasActive && !failed) {
                var eosSent = false
                for (attempt in 0 until MAX_EOS_SEND_ATTEMPTS) {
                    val idx = codec.dequeueInputBuffer(EOS_INPUT_TIMEOUT_US)
                    if (idx >= 0) {
                        inputBufferAt(codec, idx)?.clear()
                        codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                        break
                    }
                    drainOutput(endOfStream = false)
                }
                if (eosSent) drainOutput(endOfStream = true)
                else {
                    Log.w(TAG, "多次嘗試後仍無法送出 EOS，檔尾可能少數幀，僅排空現有輸出")
                    drainOutput(endOfStream = false)
                }
            }
            try { codec?.stop() } catch (_: Exception) {}
        } catch (e: Exception) {
            Log.e(TAG, "Encoder 停止異常", e)
        } finally {
            // release 放在 finally：前面任何一步拋例外都不能讓 codec 洩漏
            try { codec?.release() } catch (_: Exception) {}
            try { outputStream?.flush(); outputStream?.close() } catch (_: Exception) {}
            mediaCodec = null
            outputStream = null
            legacyInputBuffers = null
            legacyOutputBuffers = null
        }
    }

    /**
     * 排空編碼輸出。
     * 重點修正：endOfStream 時遇到 INFO_TRY_AGAIN_LATER 不可無條件 continue，
     * 否則若 EOS 旗標始終未到達（codec 異常／EOS 未成功入列），
     * 會以 100ms 為週期永遠空轉，導致停止錄音時執行緒卡死。
     * 這裡加上重試上限，逾時即放棄等待並正常返回。
     */
    private fun drainOutput(endOfStream: Boolean) {
        val codec = mediaCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var eosWaitCount = 0

        while (true) {
            val timeoutUs = if (endOfStream) EOS_TIMEOUT_US else 0L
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
                    val outputBuffer = outputBufferAt(codec, outputIndex)
                    if (outputBuffer == null) {
                        codec.releaseOutputBuffer(outputIndex, false)
                        continue
                    }
                    val size = bufferInfo.size
                    if (size > 0) {
                        if (chunkScratch.size < size) chunkScratch = ByteArray(size)
                        // 必須依 bufferInfo 明確定位：部分 MediaCodec 實作回傳的
                        // ByteBuffer position 不保證為 0，直接 get() 會讀到錯誤位置
                        // 或拋 BufferUnderflowException。
                        outputBuffer.position(bufferInfo.offset)
                        outputBuffer.limit(bufferInfo.offset + size)
                        outputBuffer.get(chunkScratch, 0, size)
                        fillAdtsHeader(adtsHeaderBuffer, size + ADTS_HEADER_SIZE)
                        try {
                            outputStream?.write(adtsHeaderBuffer, 0, ADTS_HEADER_SIZE)
                            outputStream?.write(chunkScratch, 0, size)
                        } catch (e: Exception) {
                            Log.e(TAG, "檔案寫入失敗，音訊已無法落盤", e)
                            failLocked("儲存空間無法寫入：${e.message ?: "I/O 錯誤"}")
                            codec.releaseOutputBuffer(outputIndex, false)
                            return
                        }
                        val cb = onAacFrameReady
                        if (cb != null) {
                            try {
                                // 串流回呼會跨執行緒持有此陣列，必須給獨立副本
                                val frame = ByteArray(ADTS_HEADER_SIZE + size)
                                System.arraycopy(adtsHeaderBuffer, 0, frame, 0, ADTS_HEADER_SIZE)
                                System.arraycopy(chunkScratch, 0, frame, ADTS_HEADER_SIZE, size)
                                cb.invoke(frame)
                            } catch (_: Exception) { /* 串流不可阻塞編碼 */ }
                        }
                    }
                    codec.releaseOutputBuffer(outputIndex, false)
                    if (bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                    eosWaitCount = 0
                }

                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) return
                    if (++eosWaitCount >= MAX_EOS_WAIT) {
                        Log.w(TAG, "等待 EOS 逾時 (${MAX_EOS_WAIT * EOS_TIMEOUT_US / 1000}ms)，強制結束排空")
                        return
                    }
                }

                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> { /* AAC 無需處理 */ }

                // 僅 API < 21 會回報此值；收到後必須重新取得輸出緩衝陣列，
                // 否則後續 outputBufferAt() 會拿到失效的參考。
                @Suppress("DEPRECATION")
                outputIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> {
                    if (legacyBuffers) legacyOutputBuffers = codec.outputBuffers
                }
                else -> return
            }
        }
    }

    private fun fillAdtsHeader(target: ByteArray, frameLength: Int) {
        target[0] = 0xFF.toByte()
        target[1] = 0xF9.toByte()
        target[2] = (((profile - 1) shl 6) or (freqIdx shl 2) or (chanCfg shr 2)).toByte()
        target[3] = (((chanCfg and 3) shl 6) or ((frameLength shr 11) and 0x03)).toByte()
        target[4] = ((frameLength shr 3) and 0xFF).toByte()
        target[5] = (((frameLength and 7) shl 5) or 0x1F).toByte()
        target[6] = 0xFC.toByte()
    }

    companion object {
        private const val TAG = "AacAudioEncoder"
        private const val ADTS_HEADER_SIZE = 7
        private const val MAX_INPUT_SIZE = 16384
        private const val INITIAL_SCRATCH_SIZE = 8192
        private const val INPUT_TIMEOUT_US = 10_000L
        private const val EOS_TIMEOUT_US = 100_000L
        /** EOS 最多等 10 × 100ms = 1 秒 */
        private const val MAX_EOS_WAIT = 10
        /** 送出 EOS 的嘗試次數與單次逾時 */
        private const val MAX_EOS_SEND_ATTEMPTS = 5
        private const val EOS_INPUT_TIMEOUT_US = 100_000L
        /** input buffer 連續取不到的容忍次數 */
        private const val MAX_STARVED_RETRIES = 50
    }
}
