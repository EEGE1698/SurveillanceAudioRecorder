package com.surveillance.audio.storage

import android.content.Context
import android.util.Log
import com.surveillance.audio.SettingsManager
import org.json.JSONObject
import java.io.File

/**
 * 錄音檔生命週期帳本 —— 單一事實來源。
 *
 * 每個暫存檔一筆記錄：
 *   recording       編碼器仍在寫入
 *   publishPending  尚未發布到目的地
 *   backupPending   尚未完成雲端備份
 *   published       目的地「已確認」有一份完整副本
 *
 * 兩個判準刻意分開（第十四輪修正的核心）：
 *
 *   inFlight          = recording || publishPending || backupPending
 *     → 保留政策不得刪（流程還沒走完）
 *
 *   janitorDeletable  = !inFlight && published（且沒有「備份失敗而保留中」的理由）
 *     → 清潔工可以刪暫存檔（別處已有副本）
 *
 * 第十三輪的錯誤：把「三個階段都結束」當成「可以刪」。
 * 但目的地是 App 私有目錄時，暫存檔就是錄音本身，根本沒有別處的副本——
 * 於是分段一結束錄音就被刪掉。音樂資料夾不可用時工廠也會退回 App 私有目錄，
 * 原本設計成最後保底的路徑反而會清空錄音。
 * 現在必須有 published（目的地確認有副本）才可刪；未登記的檔案一律不刪。
 */
object RecordingLedger {

    private const val TAG = "RecordingLedger"
    private const val PREFS = "recording_ledger"
    private const val KEY = "entries"

    /** 雲端備份失敗而暫留的暫存檔保留多久（自放棄那一刻起算）；期間手動同步仍可補傳。 */
    const val BACKUP_FAILED_KEEP_MS = 7L * 24 * 60 * 60 * 1000

    private val lock = Any()

    data class Entry(
        val path: String,
        val sessionTag: String,
        val recording: Boolean,
        val publishPending: Boolean,
        val backupPending: Boolean,
        val published: Boolean,
        /**
         * 雲端備份重試耗盡仍失敗的時間（毫秒）；0＝沒有失敗。
         * 不再卡住保留政策（backupPending 已放掉），但暫存檔是備份唯一的來源，
         * 先留著讓手動同步還有機會，過了 [BACKUP_FAILED_KEEP_MS] 才交給清潔工。
         */
        val backupFailedAt: Long = 0L
    ) {
        val inFlight: Boolean get() = recording || publishPending || backupPending
        val backupFailed: Boolean get() = backupFailedAt > 0L

        /** 備份失敗的保留期已過（或根本沒失敗過）。 */
        fun backupKeepExpired(now: Long): Boolean = !backupFailed || now - backupFailedAt >= BACKUP_FAILED_KEEP_MS

        /** 此刻清潔工可否刪暫存檔：流程走完、目的地已有副本，且沒有「備份失敗而保留中」的理由。 */
        fun janitorDeletable(now: Long): Boolean = !inFlight && published && backupKeepExpired(now)
    }

    // ── 讀寫（皆須在 lock 內） ──

    private fun load(context: Context): MutableMap<String, Entry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return mutableMapOf()
        return try {
            val obj = JSONObject(raw)
            val out = mutableMapOf<String, Entry>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val path = keys.next()
                val o = obj.getJSONObject(path)
                out[path] = Entry(
                    path = path,
                    sessionTag = o.optString("s", ""),
                    recording = o.optBoolean("r", false),
                    publishPending = o.optBoolean("p", false),
                    backupPending = o.optBoolean("b", false),
                    published = o.optBoolean("u", false),
                    backupFailedAt = o.optLong("f", 0L)
                )
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "帳本解析失敗，重置", e); mutableMapOf()
        }
    }

    private fun save(context: Context, map: Map<String, Entry>, durable: Boolean) {
        val obj = JSONObject()
        map.values.forEach { e ->
            obj.put(e.path, JSONObject().apply {
                put("s", e.sessionTag); put("r", e.recording)
                put("p", e.publishPending); put("b", e.backupPending); put("u", e.published)
                if (e.backupFailed) put("f", e.backupFailedAt)
            })
        }
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, obj.toString())
        if (durable) editor.commit() else editor.apply()
    }

    private fun mutate(context: Context, durable: Boolean, block: (MutableMap<String, Entry>) -> Unit) {
        synchronized(lock) {
            val map = load(context)
            block(map)
            save(context, map, durable)
        }
    }

    // ── 狀態轉移 ──

    /**
     * 開始寫入新分段。在錄音執行緒上呼叫，故用 apply（非同步落盤）：
     * 行程內讀取立即可見；若行程被殺，啟動時的調解本來就會清掉 recording 旗標，
     * 所以這一筆不需要同步寫盤，避免在錄音執行緒上做阻塞式磁碟 I/O。
     */
    fun markRecording(context: Context, path: String, sessionTag: String) = mutate(context, durable = false) {
        it[path] = Entry(path, sessionTag, recording = true, publishPending = false,
            backupPending = false, published = false)
    }

    /** 編碼器已關檔。須在發布佇列（非錄音執行緒）上呼叫。 */
    fun markClosed(context: Context, path: String, needPublish: Boolean, needBackup: Boolean) =
        mutate(context, durable = true) { map ->
            val cur = map[path] ?: Entry(path, "", false, false, false, false)
            map[path] = cur.copy(recording = false, publishPending = needPublish, backupPending = needBackup)
        }

    /** 目的地已確認有完整副本。只有這個轉移會讓暫存檔變成可刪。 */
    fun markPublished(context: Context, path: String) = mutate(context, durable = true) { map ->
        map[path]?.let { map[path] = it.copy(publishPending = false, published = true) }
    }

    /**
     * 不需要發布（使用者把存放位置設為 App 私有目錄：暫存檔即錄音本身）。
     * 刻意「不」設 published——別處沒有副本，暫存檔永遠不可被清潔工刪除。
     */
    fun markPublishNotNeeded(context: Context, path: String) = mutate(context, durable = true) { map ->
        map[path]?.let { map[path] = it.copy(publishPending = false) }
    }

    fun markBackedUp(context: Context, path: String) = mutate(context, durable = true) { map ->
        map[path]?.let { map[path] = it.copy(backupPending = false, backupFailedAt = 0L) }
    }

    /**
     * 雲端備份重試耗盡仍失敗。
     * 要放掉 backupPending（否則該檔永遠算「流程未走完」，保留政策不敢動它），
     * 但**不能**標成「已備份」：舊版這裡呼叫 markBackedUp 並立刻清掉暫存檔，
     * 雲端沒有副本、本機暫存也沒了，連手動同步都無從重試。
     * 現在記成 backupFailed：暫存檔保留一段時間（見 StagingJanitor），手動同步成功才會轉成已備份。
     */
    fun markBackupGaveUp(context: Context, path: String, now: Long = System.currentTimeMillis()) =
        mutate(context, durable = true) { map ->
            map[path]?.let { map[path] = it.copy(backupPending = false, backupFailedAt = now) }
        }

    /**
     * 使用者重新排入備份（手動同步）：「備份失敗」的檔案回到「備份進行中」，
     * 保留政策在 Worker 跑完之前不得動它。沒失敗過的檔案什麼都不做、不寫盤
     * （同步整批檔案時這會被連續呼叫很多次，而且在主執行緒上）。
     */
    fun markBackupRetry(context: Context, path: String) {
        synchronized(lock) {
            val map = load(context)
            val e = map[path] ?: return
            if (!e.backupFailed) return
            map[path] = e.copy(backupPending = true, backupFailedAt = 0L)
            save(context, map, durable = true)
        }
    }

    /** 備份失敗而保留中的暫存檔。 */
    fun backupFailedPaths(context: Context): List<String> = synchronized(lock) {
        load(context).values.filter { it.backupFailed }.map { it.path }
    }

    fun forget(context: Context, path: String) = mutate(context, durable = false) { it.remove(path) }

    /**
     * 更名時搬移帳本鍵（路徑即鍵）。
     * 僅對檔案式位置（App 私有目錄）有意義——該處暫存檔即錄音本身，
     * 改名後保留政策／備份狀態必須跟著新路徑走，否則舊鍵成孤兒、新檔不受保護。
     * 只在未登記（別處管理的目的地檔）時靜默跳過。
     */
    fun rename(context: Context, oldPath: String, newPath: String) = mutate(context, durable = true) { map ->
        map.remove(oldPath)?.let { map[newPath] = it.copy(path = newPath) }
    }

    // ── 查詢 ──

    /** 保留政策不得刪除者：流程尚未走完的檔案。 */
    fun protectedPaths(context: Context): Set<String> = synchronized(lock) {
        load(context).values.filter { it.inFlight }.map { it.path }.toSet()
    }

    fun recordingPaths(context: Context): Set<String> = synchronized(lock) {
        load(context).values.filter { it.recording }.map { it.path }.toSet()
    }

    fun publishPendingPaths(context: Context): List<String> = synchronized(lock) {
        load(context).values.filter { !it.recording && it.publishPending }.map { it.path }
    }

    /** 未登記的檔案一律回傳 false：不知道它有沒有別處的副本，就不准刪。 */
    fun isJanitorDeletable(context: Context, path: String): Boolean = synchronized(lock) {
        load(context)[path]?.janitorDeletable(System.currentTimeMillis()) ?: false
    }

    fun entry(context: Context, path: String): Entry? = synchronized(lock) { load(context)[path] }

    /**
     * 程序啟動時呼叫（SurveillanceApp.onCreate）。
     *  1. 清掉殘留的 recording 旗標——新行程不可能有存活的編碼器
     *  2. 移除檔案已不存在的孤兒記錄
     *  3. 遷移 v12 的 pendingPublishPaths：升級後那些發布失敗的檔案
     *     既不在帳本裡（不受保護、不會被重試），也只剩暫存區這一份
     */
    /**
     * 程序啟動時調解。回傳「上次錄到一半被終止」的孤兒檔路徑。
     *
     * 第十五輪修正：第十四輪只把殘留的 recording 清成 false，
     * 但這些檔從未走過 markClosed——publishPending／backupPending／published 全為 false，
     * 於是既不會被發布、不會被備份、也不在保護名單內，最後被保留政策按天數刪掉。
     * 而它們正是「錄到一半被系統殺掉」的那一段，也就是本 App 的突然中斷保護
     * 最該保住的資料。呼叫端必須把回傳的路徑送回 PublishQueue 走正常收尾。
     *
     * 只會在新程序啟動（Application.onCreate）時執行，當下必定沒有存活的編碼器，
     * 不會誤判正在錄的檔案。
     */
    fun reconcileOnStartup(context: Context): List<String> {
        val orphans = mutableListOf<String>()
        mutate(context, durable = true) { map ->
        var fixed = 0
        val iter = map.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            if (!File(e.key).exists()) { iter.remove(); continue }
            if (e.value.recording) { e.setValue(e.value.copy(recording = false)); orphans.add(e.key); fixed++ }
        }
        if (fixed > 0) Log.w(TAG, "調解 $fixed 筆殘留的錄製中標記（上次非正常結束）")

        val settings = SettingsManager(context)
        val legacy = settings.pendingPublishPaths
        if (legacy.isNotEmpty()) {
            var migrated = 0
            legacy.forEach { p ->
                if (File(p).exists() && map[p] == null) {
                    map[p] = Entry(p, "legacy", recording = false, publishPending = true,
                        backupPending = false, published = false)
                    migrated++
                }
            }
            settings.pendingPublishPaths = emptySet()
            Log.i(TAG, "遷移 v12 待發布檔 $migrated 筆")
        }
        }
        return orphans
    }

    /** 只清自己這個 session 的 recording 旗標，不碰其他 session。 */
    fun clearSessionRecordingFlags(context: Context, sessionTag: String) = mutate(context, durable = true) { map ->
        map.values.filter { it.sessionTag == sessionTag && it.recording }.forEach {
            map[it.path] = it.copy(recording = false)
        }
    }
}
