package com.surveillance.audio.recorder

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 錄音 session 的生命週期協調（純 Kotlin，沒有 Android 相依，可在 JVM 上直接壓力測試）。
 *
 * ChunkedAudioRecorder 的 start／stop／收尾全靠它保證三件事：
 *
 *  1. **號碼在「要求啟動」的當下取**。服務按下開始時先 [ticket]，之後才（在另一個執行緒）真正啟動。
 *     這段時間內只要有 [requestStop]，號碼就作廢，[tryBegin] 一律拒絕。
 *     舊版是在 start() 裡面才取號：stop 先到時，排隊中的 start 取到的已經是遞增後的新號，
 *     於是「服務已停止、通知已消失，錄音卻在背景開始」。
 *
 *  2. **同一時間最多一個 session**。上一個 session 必須 [finish]（完整收尾）之後才能開下一個，
 *     [awaitIdle] 讓呼叫端等到那一刻。舊版快速「停止→再開始」時，舊 session 較晚執行的收尾
 *     會拆掉新 session 剛建好的編碼器、命令通道、協程範圍，畫面顯示錄音中，實際什麼都沒錄。
 *
 *  3. **收尾權杖綁在 session 物件上**（[Session.claimCleanup]），每個 session 只做一次收尾。
 *     舊版用一個共用的 cleanedUp 旗標，新 session 啟動時會把它重置成 false，
 *     於是舊 session 的第二個收尾觸發者（stop() 與錄音協程的 finally 各有一個）又通過一次，
 *     對新 session 的資源動手。
 *
 * 所有狀態變更都在同一把鎖內；[locked] 讓呼叫端把「檢查＋改自己的欄位」放進同一個臨界區，
 * start() 與 stop() 因此不可能交錯。臨界區內只做瞬間完成的事（不等收尾、不做 I/O）。
 */
class SessionLifecycle {

    class Session internal constructor(val gen: Int) {
        private val claimed = AtomicBoolean(false)
        internal val finished = CountDownLatch(1)

        /** 搶收尾權：每個 session 只有第一個呼叫的人拿到 true。 */
        fun claimCleanup(): Boolean = claimed.compareAndSet(false, true)

        /** 收尾已完整結束（資源都放掉了）。 */
        val isFinished: Boolean get() = finished.count == 0L
    }

    private val lock = Any()
    private var gen = 0
    private var current: Session? = null

    /** 目前的世代號（每次 [requestStop] 加一）。 */
    val generation: Int get() = synchronized(lock) { gen }

    /** 在「要求啟動」的當下（同步、通常在主執行緒）取號，交給之後才執行的啟動。 */
    fun ticket(): Int = synchronized(lock) { gen }

    /** 有沒有 session 還活著（已開始、尚未完整收尾）。 */
    val isBusy: Boolean get() = synchronized(lock) { current?.let { !it.isFinished } ?: false }

    /**
     * 開始一個新 session。
     * @param ticket 要求啟動時取的號；null＝不檢查（只給測試與舊呼叫端）。
     * @return 新 session；號碼已過期（期間有 stop）或上一個 session 尚未收尾時為 null。
     */
    fun tryBegin(ticket: Int? = null): Session? = synchronized(lock) {
        if (ticket != null && ticket != gen) return null
        val cur = current
        if (cur != null && !cur.isFinished) return null
        Session(gen).also { current = it }
    }

    /**
     * 停止要求：作廢所有已經取走的號。
     * @return 目前還活著的 session（呼叫端要為它排收尾）；沒有則 null。
     */
    fun requestStop(): Session? = synchronized(lock) {
        gen++
        current?.takeIf { !it.isFinished }
    }

    /** 這個 session 已完整收尾。重複呼叫無害。 */
    fun finish(s: Session) { s.finished.countDown() }

    /**
     * 等到沒有 session 存活。要在「不是主執行緒」的地方呼叫。
     * @return true＝已閒置；false＝逾時（或被中斷）而上一個 session 仍未收尾。
     */
    fun awaitIdle(timeoutMs: Long): Boolean {
        val s = synchronized(lock) { current } ?: return true
        return try { s.finished.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { s.isFinished }
    }

    /** 在生命週期鎖內執行 [block]（可重入）。 */
    inline fun <T> locked(block: () -> T): T = synchronized(monitor()) { block() }

    @PublishedApi internal fun monitor(): Any = lock
}
