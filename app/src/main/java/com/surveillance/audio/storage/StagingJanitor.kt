package com.surveillance.audio.storage

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 暫存檔清潔工：唯一負責刪除暫存檔的地方。
 *
 * 規則（第十四輪）：
 *  - 未登記在帳本的檔案：一律不碰（不知道別處有沒有副本）
 *  - 流程未走完（inFlight）：不碰
 *  - 已確認目的地有副本（published）：刪除暫存檔
 *  - 未發布但流程已走完：代表最終位置就是暫存區（App 私有目錄），
 *    檔案「保留」，只是停止追蹤，交給保留政策管理
 */
object StagingJanitor {

    private const val TAG = "StagingJanitor"

    fun sweepOne(context: Context, file: File) {
        val path = file.absolutePath
        if (!file.exists()) { RecordingLedger.forget(context, path); return }
        val e = RecordingLedger.entry(context, path) ?: return
        if (e.inFlight) return
        // 雲端備份沒成功：暫存檔是備份唯一的來源，先留著，手動同步還有機會；過了保留期才放手
        if (!e.backupKeepExpired(System.currentTimeMillis())) return
        if (e.published) {
            if (file.delete()) {
                RecordingLedger.forget(context, path)
                Log.d(TAG, "目的地已有副本，刪除暫存檔: ${file.name}")
            } else Log.w(TAG, "暫存檔刪除失敗: ${file.name}")
        } else {
            RecordingLedger.forget(context, path)
        }
    }

    /** 把備份失敗且已過保留期的暫存檔清掉（保留政策執行時順便呼叫）。 */
    fun sweepExpiredBackupFailures(context: Context) {
        RecordingLedger.backupFailedPaths(context).forEach { sweepOne(context, File(it)) }
    }

    fun sweepAll(context: Context) {
        AppPrivateStore(context).dir.listFiles { _, n -> n.endsWith(".aac") }?.forEach { sweepOne(context, it) }
    }
}
