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
     * 檔案寫入失敗時回報（SD 卡拔除、磁碟滿、儲存變唯讀、I/O 錯誤）。
     * 這類錯誤**絕不可靜默吞掉**：吞掉的話編碼器會繼續跑、
     * AudioRecord 繼續收音、UI 還顯示「錄音中」，
     * 但音訊其實完全沒有落盤——使用者以為錄到了，實際什麼都沒有。
     * 對一個以「突然中斷保護」為核心需求的 App，這是最危險的失效模式。
     */
    private val onFatalIo: ((String) -> Unit)? = null
) {
    private var mediaCodec: MediaCodec? = null
    private var outputStream: BufferedOutputStream? = null
    @Volatile private var isActive = false
    /** 是否已發生無法復原的寫入失敗 */
    @Volatile private var ioFailed = false
    val hasIoFailure: Boolean get() = ioFailed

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

    fun start() {
        synchronized(codecLock) {
            outputFile.parentFile?.mkdirs()
            outputStream = BufferedOutputStream(FileOutputStream(outputFile), 32 * 1024)
            val format = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, chanCfg).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
            }
            mediaCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }
            if (legacyBuffers) {
                @Suppress("DEPRECATION")
                legacyInputBuffers = mediaCodec?.inputBuffers
                @Suppress("DEPRECATION")
                legacyOutputBuffers = mediaCodec?.outputBuffers
            }
            isActive = true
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
                        starvedRetries = 0
                        val input = inputBufferAt(codec, inputIndex)
                        if (input != null) {
                            input.clear()
                            val toWrite = minOf(length - bytesWritten, input.remaining())
                            input.put(buffer, offset + bytesWritten, toWrite)
                            val batchPtsUs = ptsUs +
                                    (bytesWritten / bytesPerSample) * 1_000_000L / sampleRate
                            codec.queueInputBuffer(inputIndex, 0, toWrite, batchPtsUs, 0)
                            bytesWritten += toWrite
                        } else {
                            // 拿不到 buffer，避免死轉
                            if (++starvedRetries >= MAX_STARVED_RETRIES) break
                        }
                    } else {
                        // 編碼器暫時沒有空位：先排空輸出騰出空間，超過上限就放棄本批
                        if (++starvedRetries >= MAX_STARVED_RETRIES) {
                            Log.w(TAG, "input buffer 長時間不可用，捨棄剩餘 ${length - bytesWritten} bytes")
                            break
                        }
                    }
                    drainOutput(endOfStream = false)
                } catch (e: IllegalStateException) {
                    Log.e(TAG, "encode 狀態異常", e); break
                } catch (e: Exception) {
                    Log.e(TAG, "encode 錯誤", e); break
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
        if (!isActive) return
        isActive = false
        val codec = mediaCodec
        try {
            if (codec != null) {
                // EOS 必須盡力送出：送不出去的話，codec 內部緩衝的最後幾幀
                // 永遠不會輸出，檔尾會被截斷。這裡用較長逾時多次嘗試。
                var eosSent = false
                for (attempt in 0 until MAX_EOS_SEND_ATTEMPTS) {
                    val idx = codec.dequeueInputBuffer(EOS_INPUT_TIMEOUT_US)
                    if (idx >= 0) {
                        inputBufferAt(codec, idx)?.clear()
                        codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eosSent = true
                        break
                    }
                    // 取不到 input buffer 通常是輸出塞住，先排空再試
                    drainOutput(endOfStream = false)
                }
                if (eosSent) {
                    drainOutput(endOfStream = true)
                } else {
                    Log.w(TAG, "多次嘗試後仍無法送出 EOS，檔尾可能少數幀，僅排空現有輸出")
                    drainOutput(endOfStream = false)
                }
                codec.stop()
                codec.release()
            }
        } catch (e: Exception) {
            Log.e(TAG, "Encoder 停止異常", e)
        } finally {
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
                            if (!ioFailed) {
                                ioFailed = true
                                isActive = false          // 立即停止接受新資料
                                onFatalIo?.invoke(e.message ?: "儲存空間無法寫入")
                            }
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
