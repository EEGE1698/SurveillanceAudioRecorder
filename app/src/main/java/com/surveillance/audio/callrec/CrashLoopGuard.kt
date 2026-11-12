package com.surveillance.audio.callrec

/** 簡單的鍵值儲存抽象（Android 端以 SharedPreferences 實作，測試以記憶體實作）。 */
interface KeyValueStore {
    fun getString(key: String, def: String?): String?
    fun putString(key: String, value: String?)
    fun getLong(key: String, def: Long): Long
    fun putLong(key: String, value: Long)
    fun remove(key: String)
}

/**
 * 防當機迴圈：通話錄音是新增的附加功能，絕不能讓它把「原本就能正常錄音的 App」拖垮。
 *
 * 兩種失效，各有各的偵測：
 *
 * 1. 整個程序死在通話處理中（例如某裝置上的未預期例外、OOM 或被系統殺）：
 *    進入通話處理前在儲存體寫一個「處理中」標記，正常離開才清除。
 *    下次程序啟動若發現標記還在，就知道上次死在通話處理裡。
 *    這種死法可能形成迴圈：服務被系統以 START_STICKY 重啟 → 通話仍在進行 → 再次進入 → 再次死亡。
 *    短時間內累計 crashThreshold 次就暫停通話錄音一段冷卻時間，期間 App 退回原本只錄環境音的行為。
 *
 * 2. helper（Shizuku 的 shell 程序／scrcpy 子程序）反覆啟動失敗或瞬間死亡：
 *    它不會讓 App 當機，但會在每通電話都白白重試、耗電又吵。累計 helperFailThreshold 次同樣暫停。
 *
 * 暫停結束後自動恢復；使用者也可以在設定裡手動重置。
 */
class CrashLoopGuard(
    private val kv: KeyValueStore,
    private val clock: () -> Long,
    private val crashThreshold: Int = 2,
    private val crashWindowMs: Long = 10 * 60_000L,
    private val helperFailThreshold: Int = 3,
    private val helperFailWindowMs: Long = 10 * 60_000L,
    private val cooldownMs: Long = 30 * 60_000L
) {
    // ── 程序層級（整個 App 死在通話處理中） ──

    /** 進入通話處理。tag 供診斷。 */
    fun enterCallSection(tag: String) {
        kv.putString(K_INFLIGHT, clock().toString() + "|" + tag)
    }

    fun leaveCallSection() {
        kv.remove(K_INFLIGHT)
    }

    /**
     * 程序啟動時呼叫。若發現上次死在通話處理中，記一次當機；累計達門檻即暫停。
     * @return 這次呼叫是否「剛好觸發」暫停（供呼叫端顯示通知）。
     */
    fun onProcessStart(): Boolean {
        val raw = kv.getString(K_INFLIGHT, null) ?: return false
        kv.remove(K_INFLIGHT)
        val now = clock()
        val times = pruned(K_CRASHES, now, crashWindowMs) + now
        kv.putString(K_CRASHES, times.joinToString(","))
        if (times.size >= crashThreshold) {
            suspend(now, "上次在通話處理中異常終止（$raw），已連續 ${times.size} 次")
            kv.remove(K_CRASHES)
            return true
        }
        return false
    }

    // ── helper 層級 ──

    fun recordHelperFailure(reason: String) {
        val now = clock()
        val times = pruned(K_FAILS, now, helperFailWindowMs) + now
        kv.putString(K_FAILS, times.joinToString(","))
        if (times.size >= helperFailThreshold) {
            suspend(now, "helper 連續失敗 ${times.size} 次：$reason")
            kv.remove(K_FAILS)
        }
    }

    /** helper 確認運作正常（例如擷取到聲音）：清空失敗累計。 */
    fun recordHelperSuccess() {
        kv.remove(K_FAILS)
    }

    // ── 狀態 ──

    fun isSuspended(): Boolean = clock() < kv.getLong(K_UNTIL, 0L)

    fun suspendedUntil(): Long = kv.getLong(K_UNTIL, 0L)

    fun lastReason(): String? = kv.getString(K_REASON, null)

    fun reset() {
        kv.remove(K_UNTIL); kv.remove(K_REASON); kv.remove(K_CRASHES); kv.remove(K_FAILS); kv.remove(K_INFLIGHT)
    }

    fun summary(): String {
        val now = clock()
        val until = kv.getLong(K_UNTIL, 0L)
        return if (now < until)
            "已暫停（約 ${(until - now + 59_999) / 60_000} 分鐘後自動恢復）：${lastReason() ?: "未知原因"}"
        else "正常"
    }

    private fun suspend(now: Long, reason: String) {
        kv.putLong(K_UNTIL, now + cooldownMs)
        kv.putString(K_REASON, reason)
    }

    private fun pruned(key: String, now: Long, windowMs: Long): List<Long> =
        (kv.getString(key, "") ?: "").split(',')
            .mapNotNull { it.trim().toLongOrNull() }
            .filter { now - it in 0..windowMs }

    companion object {
        private const val K_INFLIGHT = "cg_inflight"
        private const val K_CRASHES = "cg_crashes"
        private const val K_FAILS = "cg_fails"
        private const val K_UNTIL = "cg_suspended_until"
        private const val K_REASON = "cg_reason"
    }
}
