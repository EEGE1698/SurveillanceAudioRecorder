package com.surveillance.audio.storage

import android.content.Context
import android.util.Log
import org.json.JSONObject

/**
 * 錄音檔生命週期帳本 —— 單一事實來源。
 *
 * 背景：先前每個檔案的狀態散落在三處各自推測——
 * `activeRecordingPaths`、`pendingPublishPaths`、以及 WorkManager 佇列。
 * 三者無法原子地一起更新，於是不斷冒出交叉競態：
 * 「已發布卻沒排備份」「等備份的檔被保留政策刪掉」
 * 「舊 session 的 cleanup 清掉新 session 的保護標記」。
 * 用再多 Boolean 去補都只是換一個洞。
 *
 * 現在每個暫存檔只有一筆記錄，三個階段旗標一起原子更新：
 *
 *   RECORDING ──► CLOSED ──► PUBLISHED ──► BACKED_UP ──► 可刪除
 *                    │            │
 *                    └ publishPending 為 true 時代表發布失敗待重試
 *
 * 刪除條件（唯一判準）：三個 pending 都清空。
 * 保護條件：任一 pending 為真，保留政策就不得刪。
 *
 * 實作：整份帳本存成單一 JSON，所有讀改寫都在同一把行程鎖內完成，
 * 避免 SharedPreferences StringSet 的 read-modify-write 覆蓋問題。
 * Service 與 Activity 同屬一個行程，行程鎖即足夠。
 */
object RecordingLedger {

    private const val TAG = "RecordingLedger"
    private const val PREFS = "recording_ledger"
    private const val KEY = "entries"

    private val lock = Any()

    /** 一個暫存檔的完整狀態。 */
    data class Entry(
        val path: String,
        val sessionTag: String,
        /** 編碼器仍在寫入 */
        val recording: Boolean,
        /** 尚未成功發布到目的地 */
        val publishPending: Boolean,
        /** 尚未完成雲端備份 */
        val backupPending: Boolean
    ) {
        /** 三個階段都結束，暫存檔可以刪了。 */
        val deletable: Boolean get() = !recording && !publishPending && !backupPending
    }

    // ── 讀寫（皆須在 lock 內） ──

    private fun load(context: Context): MutableMap<String, Entry> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            ?: return mutableMapOf()
        return try {
            val obj = JSONObject(raw)
            val out = mutableMapOf<String, Entry>()
            obj.keys().forEach { path ->
                val o = obj.getJSONObject(path)
                out[path] = Entry(
                    path = path,
                    sessionTag = o.optString("s", ""),
                    recording = o.optBoolean("r", false),
                    publishPending = o.optBoolean("p", false),
                    backupPending = o.optBoolean("b", false)
                )
            }
            out
        } catch (e: Exception) {
            Log.e(TAG, "帳本解析失敗，重置", e); mutableMapOf()
        }
    }

    private fun save(context: Context, map: Map<String, Entry>, durable: Boolean = false) {
        val obj = JSONObject()
        map.values.forEach { e ->
            obj.put(e.path, JSONObject().apply {
                put("s", e.sessionTag); put("r", e.recording)
                put("p", e.publishPending); put("b", e.backupPending)
            })
        }
        val editor = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, obj.toString())
        // 關鍵狀態用 commit：程序被強制終止時 apply 的非同步寫入可能還沒落盤
        if (durable) editor.commit() else editor.apply()
    }

    private fun mutate(context: Context, durable: Boolean = false, block: (MutableMap<String, Entry>) -> Unit) {
        synchronized(lock) {
            val map = load(context)
            block(map)
            save(context, map, durable)
        }
    }

    // ── 狀態轉移 ──

    /** 開始寫入一個新分段。 */
    fun markRecording(context: Context, path: String, sessionTag: String) = mutate(context, durable = true) {
        it[path] = Entry(path, sessionTag, recording = true, publishPending = false, backupPending = false)
    }

    /**
     * 編碼器已停止、檔案已關閉。
     * @param needPublish 是否還要發布到目的地（目的地即暫存區時為 false）
     * @param needBackup  是否還要雲端備份
     */
    fun markClosed(context: Context, path: String, needPublish: Boolean, needBackup: Boolean) =
        mutate(context, durable = true) { map ->
            val cur = map[path]
            map[path] = (cur ?: Entry(path, "", false, false, false)).copy(
                recording = false, publishPending = needPublish, backupPending = needBackup
            )
        }

    fun markPublished(context: Context, path: String) = mutate(context, durable = true) { map ->
        map[path]?.let { map[path] = it.copy(publishPending = false) }
    }

    fun markBackedUp(context: Context, path: String) = mutate(context, durable = true) { map ->
        map[path]?.let { map[path] = it.copy(backupPending = false) }
    }

    fun forget(context: Context, path: String) = mutate(context) { it.remove(path) }

    // ── 查詢 ──

    /** 保留政策不得刪除的檔案：任一階段未完成者。 */
    fun protectedPaths(context: Context): Set<String> = synchronized(lock) {
        load(context).values.filter { !it.deletable }.map { it.path }.toSet()
    }

    /** 正在寫入中的檔案（UI 顯示「錄製中」、禁止播放／上傳）。 */
    fun recordingPaths(context: Context): Set<String> = synchronized(lock) {
        load(context).values.filter { it.recording }.map { it.path }.toSet()
    }

    /** 發布失敗待重試的檔案（UI 才該標「待發布」）。 */
    fun publishPendingPaths(context: Context): List<String> = synchronized(lock) {
        load(context).values.filter { !it.recording && it.publishPending }.map { it.path }
    }

    fun isDeletable(context: Context, path: String): Boolean = synchronized(lock) {
        load(context)[path]?.deletable ?: true
    }

    /**
     * 程序啟動時的調解：上一輪若非正常結束，`recording` 旗標會殘留。
     * 新程序必定沒有存活的編碼器，故一律把 recording 清為 false，
     * 並依檔案是否仍存在移除孤兒記錄。留下的 publish/backup pending 會被後續流程接手。
     */
    fun reconcileOnStartup(context: Context) = mutate(context, durable = true) { map ->
        val it = map.entries.iterator()
        var fixed = 0
        while (it.hasNext()) {
            val e = it.next()
            if (!java.io.File(e.key).exists()) { it.remove(); continue }
            if (e.value.recording) { map[e.key] = e.value.copy(recording = false); fixed++ }
        }
        if (fixed > 0) Log.w(TAG, "調解 $fixed 筆殘留的錄製中標記（上次非正常結束）")
    }

    /**
     * 清理指定 session 的記錄。
     * **只清自己這個 session**——舊 session 的 cleanup 若把整份帳本清空，
     * 會連新 session 剛建立的保護標記一起抹掉，導致新錄音檔被保留政策刪除。
     */
    fun clearSessionRecordingFlags(context: Context, sessionTag: String) = mutate(context, durable = true) { map ->
        map.values.filter { it.sessionTag == sessionTag && it.recording }.forEach {
            map[it.path] = it.copy(recording = false)
        }
    }
}
