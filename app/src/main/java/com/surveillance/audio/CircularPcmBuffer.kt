package com.surveillance.audio

import kotlin.math.min

/**
 * 環形 PCM 緩衝區，用於 Bookmark 的 pre-roll 回溯。
 *
 * 鎖策略：耗時的編碼一律在鎖外進行，鎖內只做 arraycopy。
 * 若在鎖內編碼數百 MB／數百毫秒，會卡住錄音執行緒的 write()，
 * 造成 AudioRecord native 層 overrun 丟幀（不會出現在 App log，極難排查）。
 *
 * 單調寫入計數（`written`）讓呼叫端能以「標記」為基準取回
 * 快照之後新寫入的資料，用來補上 pre-roll 編碼期間產生的落差。
 */
class CircularPcmBuffer(private val capacityBytes: Int) {
    private val buffer = ByteArray(capacityBytes)
    private var head = 0
    private var size = 0
    private var written = 0L      // 累計寫入位元組數，單調遞增
    private val lock = Any()

    /**
     * @param afterWrite 在仍持有鎖時執行，讓呼叫端能把自己的樣本計數器
     *                   與緩衝區內容原子地一起推進（避免標記與內容錯位）。
     */
    fun write(data: ByteArray, length: Int, afterWrite: (() -> Unit)? = null) {
        if (length <= 0) return
        synchronized(lock) {
            var srcOffset = 0
            var len = length
            if (len > capacityBytes) {            // 單次超過總容量時只留最後一段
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
            written += length
            afterWrite?.invoke()
        }
    }

    /**
     * 清空緩衝。`written` 必須一併歸零——否則舊的 mark 會讓 copySince()
     * 以為還有 (written - mark) 個位元組可取，於是從 head 往回讀到已被清掉的
     * 陳舊／全零資料。歸零後舊 mark 會使 diff 為負而安全地回傳 0。
     */
    fun clear() = synchronized(lock) { head = 0; size = 0; written = 0L }

    fun currentSize(): Int = synchronized(lock) { size }

    /** 目前累計寫入量，可作為後續 `copySince` 的基準標記。 */
    fun currentMark(): Long = synchronized(lock) { written }

    /** 快照結果：連續的 PCM 內容，以及對應的寫入標記。 */
    class Snapshot(val data: ByteArray, val mark: Long)

    /** 取得目前完整內容的快照（鎖內只做複製）。 */
    fun snapshot(): Snapshot? = synchronized(lock) { snapshotLocked() }

    /** 取得 `mark` 之後新寫入的資料量（位元組）。 */
    fun pendingSince(mark: Long): Int = synchronized(lock) { pendingSinceLocked(mark) }

    /** 取得 `mark` 之後新寫入的資料（鎖內只做複製）。 */
    fun copySince(mark: Long): Snapshot? = synchronized(lock) { copySinceLocked(mark) }

    /**
     * 原子交接：在同一把鎖內取出剩餘落差並執行 `block`。
     *
     * 用於 Bookmark 啟用的最後一步——必須保證「取出最後一段落差」與
     * 「啟用即時編碼器」之間，錄音迴圈沒有機會寫入新資料，
     * 否則會出現順序錯亂或內容遺漏。
     * 呼叫端須確保 `block` 執行時間極短（落差已先經多輪追趕收斂到極小）。
     */
    fun <T> handoffSince(mark: Long, block: (Snapshot?) -> T): T =
        synchronized(lock) { block(copySinceLocked(mark)) }

    // ── 以下皆須在持有鎖時呼叫 ──

    private fun snapshotLocked(): Snapshot? {
        if (size == 0) return null
        val out = ByteArray(size)
        val tail = if (size == capacityBytes) head else 0
        if (size < capacityBytes) {
            System.arraycopy(buffer, 0, out, 0, size)
        } else {
            val firstLen = capacityBytes - tail
            System.arraycopy(buffer, tail, out, 0, firstLen)
            if (head > 0) System.arraycopy(buffer, 0, out, firstLen, head)
        }
        return Snapshot(out, written)
    }

    private fun pendingSinceLocked(mark: Long): Int {
        val diff = written - mark
        if (diff <= 0) return 0
        return min(diff, capacityBytes.toLong()).toInt()
    }

    private fun copySinceLocked(mark: Long): Snapshot? {
        val len = pendingSinceLocked(mark)
        if (len == 0) return null
        val out = ByteArray(len)
        // 最新 len 個位元組結束於 head（不含），往回推 len
        val start = ((head - len) % capacityBytes + capacityBytes) % capacityBytes
        if (start + len <= capacityBytes) {
            System.arraycopy(buffer, start, out, 0, len)
        } else {
            val firstLen = capacityBytes - start
            System.arraycopy(buffer, start, out, 0, firstLen)
            System.arraycopy(buffer, 0, out, firstLen, len - firstLen)
        }
        return Snapshot(out, written)
    }
}
