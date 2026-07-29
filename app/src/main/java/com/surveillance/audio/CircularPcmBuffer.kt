package com.surveillance.audio

import kotlin.math.min

/**
 * 環形 PCM 緩衝區，用於 Bookmark 的 pre-roll 回溯。
 *
 * 鎖策略（重點）：dumpTo() 只在鎖內做記憶體快照後立即釋放鎖，
 * 編碼動作一律在鎖外執行。若在鎖內直接編碼數百 MB／數百毫秒，
 * 會卡住錄音執行緒的 write()，造成 AudioRecord native 層 overrun 丟幀
 * （這種丟幀不會出現在 App log 裡，極難排查）。
 */
class CircularPcmBuffer(private val capacityBytes: Int) {
    private val buffer = ByteArray(capacityBytes)
    private var head = 0
    private var size = 0
    private val lock = Any()

    fun write(data: ByteArray, length: Int) {
        if (length <= 0) return
        synchronized(lock) {
            var srcOffset = 0
            var len = length
            // 單次寫入超過總容量時，只保留最後 capacityBytes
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
     * 取出目前緩衝內容並交給 sink 處理。
     * 快照在鎖內完成（純 arraycopy，微秒等級），sink 在鎖外呼叫。
     * sink 收到的是一段連續、已依時間順序排好的 PCM。
     *
     * @param sink (buffer, offset, length, ptsUs) -> Unit
     */
    fun dumpTo(sink: (ByteArray, Int, Int, Long) -> Unit) {
        val snapshot: ByteArray
        val snapshotSize: Int

        synchronized(lock) {
            if (size == 0) return
            snapshotSize = size
            snapshot = ByteArray(snapshotSize)
            val tail = if (size == capacityBytes) head else 0

            if (size < capacityBytes) {
                // 尚未填滿：資料在 [0, size)
                System.arraycopy(buffer, 0, snapshot, 0, snapshotSize)
            } else {
                // 已填滿並環繞：先 [tail, capacity)，再 [0, head)
                val firstLen = capacityBytes - tail
                System.arraycopy(buffer, tail, snapshot, 0, firstLen)
                if (head > 0) System.arraycopy(buffer, 0, snapshot, firstLen, head)
            }
        }

        // 鎖已釋放，耗時的編碼在這裡進行
        sink(snapshot, 0, snapshotSize, 0L)
    }
}
