package com.surveillance.audio.storage

import java.io.File

/**
 * 列表改名的整個流程（第二十輪）。
 *
 * 為什麼需要協調：一個錄音可能同時有「存放位置那份」與「暫存區那份」，暫存區那份還可能正排著雲端備份。
 * 舊版只要帳本顯示「發布／備份尚未完成」就一律不給改名，而預設的 WiFi 備份常常要等數小時，
 * 使用者覺得「改不了名字」。現在除了錄製中與還在發布的檔案以外都能改，改的時候把牽涉到的東西一起搬：
 *
 *  1. 先看狀態：錄製中、還在發布（目的地還沒有副本）→ 拒絕，並說明原因。
 *  2. 改存放位置那份的名字（儲存層規則與以往相同：不能撞名、不能含非法字元）。失敗就整個停住，什麼都沒動。
 *  3. 暫存區那份（雲端備份的來源）一起改名，帳本記錄跟著搬到新路徑，保留旗標與備份狀態都不會掉。
 *     暫存區那份改名失敗不影響主要結果（只是備份會用舊檔名，回傳說明）。
 *  4. 這份檔案正排著備份的話：**先排入新名稱的備份、再取消舊名稱的**。順序反過來的話，
 *     中間一旦被中斷（程序被砍），檔案就沒有任何備份工作在等它。舊工作萬一正好在跑，
 *     它讀到的檔案已不在或已取消，只會空手而回，不會誤標已備份（帳本鍵已搬走）。
 *  5. 通話附註跟著改名，檔案才不會掉出「通話」分頁。
 *
 * 所有外界動作都經由 [Ports]，所以這個流程可以在 JVM 上用替身完整測試。
 */
class RenameCoordinator(private val ports: Ports) {

    interface Ports {
        val stagingDir: File
        fun ledgerEntry(path: String): RecordingLedger.Entry?
        fun ledgerRename(oldPath: String, newPath: String)
        /** 改存放位置那份；失敗回 null。 */
        fun renameVisible(entry: RecordingEntry, target: String): RecordingEntry?
        fun callMetaRename(oldName: String, newName: String)
        fun cancelBackup(file: File)
        fun enqueueBackup(file: File)
    }

    sealed class Outcome {
        data class Done(val newName: String, val note: String? = null) : Outcome()
        /** 現在不能改（狀態不允許）；沒有動任何東西。 */
        data class Refused(val reason: String) : Outcome()
        /** 儲存層拒絕或失敗；沒有動任何東西。 */
        data class Failed(val reason: String) : Outcome()
    }

    /** @param target 已通過 [RenameRules] 檢查、含 .aac 的新檔名。 */
    fun rename(entry: RecordingEntry, target: String): Outcome {
        if (entry.pending) return Outcome.Refused("這個檔案還在發布到存放位置，完成後才能改名")

        val stagingDir = ports.stagingDir
        val visibleFile = entry.file
        // 這個錄音在暫存區的那一份（檔案式存放位置時，可能就是 visibleFile 本身）
        val oldStaging: File? =
            if (visibleFile != null && visibleFile.parentFile?.absoluteFile == stagingDir.absoluteFile) visibleFile
            else File(stagingDir, entry.name).takeIf { it.exists() }

        // ── 1. 狀態檢查 ──
        var backupPending = false
        for (f in listOfNotNull(visibleFile, oldStaging).distinct()) {
            val e = ports.ledgerEntry(f.absolutePath) ?: continue
            if (e.recording) return Outcome.Refused("這個檔案正在錄製中，請先停止錄音或等這一段結束")
            if (e.publishPending) return Outcome.Refused("這個檔案還在發布到存放位置，完成後才能改名")
            if (e.backupPending && f == oldStaging) backupPending = true
        }

        // ── 2. 存放位置那份 ──
        val result = try { ports.renameVisible(entry, target) } catch (_: Throwable) { null }
            ?: return Outcome.Failed("更名失敗（名稱重複，或這個存放位置不支援改名）")
        val newVisible = result.file
        if (visibleFile != null && newVisible != null) {
            // 檔案式：帳本鍵一併搬移（沒登記的檔案——例如舊系統直寫到 Music 的——這是空操作）
            ports.ledgerRename(visibleFile.absolutePath, newVisible.absolutePath)
        }

        // ── 3. 暫存區那份 ──
        var newStaging: File? = oldStaging
        var note: String? = null
        if (oldStaging != null) {
            if (oldStaging == visibleFile) {
                newStaging = newVisible ?: oldStaging
            } else if (ports.ledgerEntry(oldStaging.absolutePath) != null) {
                // 內容式存放位置（MediaStore／SAF）：暫存區的備份來源也跟著改名，雲端才會是新檔名
                val dst = File(stagingDir, result.name)
                val moved = try { !dst.exists() && oldStaging.renameTo(dst) } catch (_: Throwable) { false }
                if (moved) {
                    ports.ledgerRename(oldStaging.absolutePath, dst.absolutePath)
                    newStaging = dst
                } else {
                    note = "存放位置的檔案已改名，但暫存區那份（雲端備份用）沒能一起改名，備份會沿用舊檔名"
                }
            }
        }

        // ── 4. 備份工作搬家（先排新、再取消舊） ──
        if (backupPending && oldStaging != null && newStaging != null && newStaging != oldStaging) {
            try { ports.enqueueBackup(newStaging) } catch (_: Throwable) {}
            try { ports.cancelBackup(oldStaging) } catch (_: Throwable) {}
        }

        // ── 5. 通話附註 ──
        try { ports.callMetaRename(entry.name, result.name) } catch (_: Throwable) {}
        return Outcome.Done(result.name, note)
    }
}
