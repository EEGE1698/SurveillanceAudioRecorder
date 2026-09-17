package com.surveillance.audio.storage

import android.content.Context
import android.util.Log
import com.surveillance.audio.SettingsManager
import java.io.File

/**
 * 發布重試。
 *
 * 為什麼需要：先前規格宣稱「發布失敗會保留暫存檔待下次重試」，
 * 但實作只在分段收尾時嘗試發布一次，之後**沒有任何重試機制**——
 * 檔案會一直掛著「待發布」，最後被保留政策當成暫存清掉，
 * 等於在「目的地暫時失效」這個最需要保護的情境下反而遺失資料。
 *
 * 現在：
 *  - 發布失敗的檔案登記在此清單中
 *  - 保留政策**不得刪除**清單內的檔案（它們是唯一副本）
 *  - 服務啟動時與每次心跳（每分鐘）掃描一次並重試發布
 *  - 發布成功即從清單移除，交由備份流程決定何時刪暫存檔
 */
object PendingPublisher {

    private const val TAG = "PendingPublisher"

    fun markPending(context: Context, file: File) {
        val s = SettingsManager(context)
        s.pendingPublishPaths = s.pendingPublishPaths + file.absolutePath
    }

    private fun unmark(context: Context, path: String) {
        val s = SettingsManager(context)
        s.pendingPublishPaths = s.pendingPublishPaths - path
    }

    fun pendingCount(context: Context): Int = SettingsManager(context).pendingPublishPaths.size

    /**
     * 掃描並重試發布。應在背景執行緒呼叫。
     * @return 本次成功發布的數量
     */
    fun retryAll(context: Context): Int {
        val settings = SettingsManager(context)
        val paths = settings.pendingPublishPaths
        if (paths.isEmpty()) return 0

        val store = StoreFactory.create(context)
        if (store is AppPrivateStore) {
            // 目的地就是暫存區，本來就不需要發布
            paths.forEach { unmark(context, it) }
            return 0
        }
        if (!store.isAvailable()) {
            Log.i(TAG, "目的地仍不可用，稍後再試（待發布 ${paths.size} 個）")
            return 0
        }

        var ok = 0
        val active = settings.activeRecordingPaths
        for (path in paths) {
            val f = File(path)
            if (!f.exists() || f.length() == 0L) { unmark(context, path); continue }
            if (path in active) continue                    // 正在寫入中，跳過
            if (store.publish(f)) {
                Log.i(TAG, "補發布成功: ${f.name}")
                unmark(context, path)
                ok++
                // 發布成功後，暫存檔的去留交給備份流程判斷
                val backupEnabled = settings.cloudBackupEnabled && settings.backupFolderUri != null
                if (!backupEnabled && !f.delete()) Log.w(TAG, "暫存檔刪除失敗: ${f.name}")
            }
        }
        if (ok > 0) Log.i(TAG, "本次補發布 $ok 個，剩餘 ${SettingsManager(context).pendingPublishPaths.size} 個")
        return ok
    }
}
