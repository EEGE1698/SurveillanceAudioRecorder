package com.surveillance.audio.upload

/**
 * 雲端備份的重試記帳（純 Kotlin，沒有 Android 相依，可在 JVM 上直接測試）。
 *
 * 舊版直接拿 WorkManager 的 runAttemptCount 當上限。它把「每一次 Result.retry()」都算進去，
 * 包含根本沒有嘗試傳輸的延後——目前連的不是 WiFi（乙太網路、被判定為不計量的行動網路、
 * 連上但沒通網的 WiFi 都會讓 WorkManager 的 UNMETERED 條件通過）、檔案還在錄製中。
 * 這些延後會把次數燒光，Worker 到上限就「放棄」，還把檔案標成已備份並清掉暫存檔：
 * 雲端沒有副本，本機暫存也沒了，連手動同步都無從重試。
 *
 * 現在分開記：
 *  - **失敗**：真的嘗試寫到目的地、但沒成功（目標不可寫、寫入錯誤、長度不符、更名失敗…）。上限 [MAX_FAILS]。
 *  - **延後**：沒有嘗試傳輸（非 WiFi、錄製中）。不算失敗；另設寬鬆上限 [MAX_DEFERRALS]，
 *    只為了避免永遠每隔數小時喚醒裝置一次（WorkManager 的退避上限是 5 小時，24 次約三天）。
 *
 * 重新排入（手動同步）與成功／放棄時歸零。
 */
class BackupRetryPolicy(private val store: Store) {

    /** 計數的儲存處（Android 端用 SharedPreferences，測試用記憶體）。 */
    interface Store {
        fun get(key: String): Int
        fun put(key: String, value: Int)
        fun remove(key: String)
    }

    enum class Verdict { RETRY, GIVE_UP }

    /** 真的嘗試傳輸了、但沒成功。第 [MAX_FAILS] 次失敗即放棄（不會再空跑一次才發現）。 */
    fun onFailure(path: String): Verdict = bump(failKey(path), MAX_FAILS)

    /** 沒有嘗試傳輸（非 WiFi、檔案還在錄製中）。 */
    fun onDeferral(path: String): Verdict = bump(deferKey(path), MAX_DEFERRALS)

    /** 成功、放棄，或使用者重新排入時歸零。 */
    fun reset(path: String) {
        store.remove(failKey(path)); store.remove(deferKey(path))
    }

    fun failures(path: String): Int = store.get(failKey(path))
    fun deferrals(path: String): Int = store.get(deferKey(path))

    private fun bump(key: String, max: Int): Verdict {
        val n = store.get(key) + 1
        store.put(key, n)
        return if (n >= max) Verdict.GIVE_UP else Verdict.RETRY
    }

    private fun failKey(path: String) = "f:$path"
    private fun deferKey(path: String) = "d:$path"

    companion object {
        /** 真失敗的上限（與舊版的 8 次相同）。 */
        const val MAX_FAILS = 8
        /** 延後的上限：WorkManager 退避最長 5 小時，24 次約三天。 */
        const val MAX_DEFERRALS = 24
        /** 保險絲：記帳邏輯萬一有漏洞，WorkManager 自己的計數也不能讓它無限重試。 */
        const val HARD_CAP = 60
    }
}
