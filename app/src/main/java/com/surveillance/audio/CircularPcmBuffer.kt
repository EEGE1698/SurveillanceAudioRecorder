package com.surveillance.audio

import com.surveillance.audio.encoder.AacAudioEncoder
import kotlin.math.min

/**
 * 原生陣列環狀緩衝區：預分配單一連續記憶體，指標覆寫，零 GC。
 * 用於 Bookmark 前 3 分鐘 PCM 回溯。
 */
class CircularPcmBuffer(private val capacityBytes: Int) {
    private val buffer = ByteArray(capacityBytes)
    private var head = 0
    private var size = 0

    fun write(data: ByteArray, length: Int) {
        val spaceAtEnd = capacityBytes - head
        if (length <= spaceAtEnd) {
            System.arraycopy(data, 0, buffer, head, length)
        } else {
            System.arraycopy(data, 0, buffer, head, spaceAtEnd)
            System.arraycopy(data, spaceAtEnd, buffer, 0, length - spaceAtEnd)
        }
        head = (head + length) % capacityBytes
        size = min(size + length, capacityBytes)
    }

    fun clear() { head = 0; size = 0 }

    /**
     * 匯出所有暫存 PCM 至 Encoder，計算連續 PTS。
     * 此處會產生一次性 copy（dump 至 Encoder 時必需），
     * 但日常錄音迴圈中 write() 為零拷貝。
     */
    fun dumpToEncoder(encoder: AacAudioEncoder, sampleRate: Int, channels: Int) {
        if (size == 0) return
        val tail = if (size == capacityBytes) head else 0
        var dummySamples = 0L
        val bytesPerSample = channels * 2

        val writeBlock = { offset: Int, length: Int ->
            val ptsUs = dummySamples * 1_000_000L / sampleRate
            // 此處 copyOfRange 僅在 Bookmark trigger 時執行一次，非持續 GC
            encoder.encode(buffer.copyOfRange(offset, offset + length), length, ptsUs)
            dummySamples += length / bytesPerSample
        }

        if (tail < head) {
            writeBlock(tail, head - tail)
        } else {
            writeBlock(tail, capacityBytes - tail)
            if (head > 0) writeBlock(0, head)
        }
    }
}