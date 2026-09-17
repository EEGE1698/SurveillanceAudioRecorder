package com.surveillance.audio.storage

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 暫存檔清潔工：**唯一**負責刪除暫存檔的地方。
 *
 * 判準只有一條——帳本中三個 pending 全部清空才刪。
 * 先前刪除邏輯散落在錄音器、PendingPublisher、UploadWorker 三處，
 * 各自用不同條件判斷，才會反覆出現「該留的被刪、該刪的留著」。
 */
object StagingJanitor {

    private const val TAG = "StagingJanitor"

    /** 檢查單一檔案是否已完成所有階段，是則刪除。 */
    fun sweepOne(context: Context, file: File) {
        val path = file.absolutePath
        if (!file.exists()) { RecordingLedger.forget(context, path); return }
        if (!RecordingLedger.isDeletable(context, path)) return
        if (file.delete()) {
            RecordingLedger.forget(context, path)
            Log.d(TAG, "暫存檔已完成所有階段並刪除: ${file.name}")
        } else {
            Log.w(TAG, "暫存檔刪除失敗: ${file.name}")
        }
    }

    /** 掃描整個暫存區，清掉所有已完成的檔案。 */
    fun sweepAll(context: Context) {
        val dir = AppPrivateStore(context).dir
        dir.listFiles { _, n -> n.endsWith(".aac") }?.forEach { sweepOne(context, it) }
    }
}
