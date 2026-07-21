package com.surveillance.audio

import kotlin.math.min

/**
 * 原生陣列環狀緩衝區：預分配單一連續記憶體，指標覆寫，寫入零 GC。
 * 用於 Bookmark 前 N 分鐘 PCM 回溯。
 *
 * 執行緒安全：write() 與 dumpTo() 皆以同一把鎖保護，避免 dump 時被覆寫。
 */
class CircularPcmBuffer(private val capacityBytes: Int) {
    private val buffer = ByteArray(capacityBytes)
    private var head = 0   // 下一個寫入位置
    private var size = 0   // 目前有效位元組數
    private val lock = Any()

    fun write(data: ByteArray, length: Int) {
        if (length <= 0) return
        synchronized(lock) {
            // 若單次寫入超過總容量，只保留最後 capacityBytes
            var srcOffset = 0
            var len = length
            if (len > capacityBytes) {
                srcOffset = len - capacityBytes
                len = capacityBytes
            }
            val spaceAtEnd = capacityBytes - head
            if (len <= spaceAtEnd) {
                System.arraycopy(data, srcOffset, buffer, head, len)
            } else {
                System.arraycopy(data, srcOffset, buffer, head, spaceAtEnd)
                System.arraycopy(data, srcOffset + spaceAtEnd, buffer, 0, len - spaceAtEnd)
            }
            head = (head + len) % capacityBytes
            size = min(size + len, capacityBytes)
        }
    }

    fun clear() = synchronized(lock) { head = 0; size = 0 }

    fun currentSize(): Int = synchronized(lock) { size }

    /**
     * 真正的零拷貝匯出：以 (buffer, offset, length, ptsUs) 回呼呼叫端，
     * 直接把內部連續記憶體片段交給編碼器，不產生任何臨時陣列。
     * 若資料橫跨環狀邊界，分兩段回呼（各自連續）。
     *
     * @param sink (buffer, offset, length, ptsUs) -> Unit
     */
    fun dumpTo(sampleRate: Int, channels: Int, sink: (ByteArray, Int, Int, Long) -> Unit) {
        synchronized(lock) {
            if (size == 0) return
            val bytesPerSample = channels * 2
            var emittedSamples = 0L
            // 資料的起點：緩衝滿了就是 head（最舊資料），否則從 0 開始
            val tail = if (size == capacityBytes) head else 0

            fun emit(offset: Int, length: Int) {
                if (length <= 0) return
                val ptsUs = emittedSamples * 1_000_000L / sampleRate
                sink(buffer, offset, length, ptsUs)
                emittedSamples += length / bytesPerSample
            }

            if (tail < head || size < capacityBytes) {
                // 未環繞：單一連續區段 [tail, tail+size)
                emit(tail, size)
            } else {
                // 環繞：先 [tail, capacity)，再 [0, head)
                emit(tail, capacityBytes - tail)
                if (head > 0) emit(0, head)
            }
        }
    }
}
