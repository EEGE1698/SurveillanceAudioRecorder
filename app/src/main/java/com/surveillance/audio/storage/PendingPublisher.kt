package com.surveillance.audio.storage

import android.content.Context
import android.os.Build
import android.util.Log
import com.surveillance.audio.Compat
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.upload.AudioUploadWorker
import java.io.File

/**
 * 發布重試：目的地恢復後把先前失敗的暫存檔補發布出去。
 *
 * 待發布清單直接讀帳本（publishPending 為真者），不再自行維護一份集合，
 * 避免 SharedPreferences StringSet 的 read-modify-write 覆蓋問題。
 */
object PendingPublisher {

    private const val TAG = "PendingPublisher"

    fun pendingCount(context: Context): Int = RecordingLedger.publishPendingPaths(context).size

    /**
     * 掃描並重試發布。應在背景執行緒呼叫。
     * @return 本次成功發布的數量
     */
    fun retryAll(context: Context): Int {
        val paths = RecordingLedger.publishPendingPaths(context)
        if (paths.isEmpty()) return 0

        val store = StoreFactory.create(context)
        if (store is AppPrivateStore) {
            // 目的地就是暫存區，本來就不需要發布
            paths.forEach { RecordingLedger.markPublished(context, it) }
            StagingJanitor.sweepAll(context)
            return 0
        }
        if (!store.isAvailable()) {
            Log.i(TAG, "目的地仍不可用，稍後再試（待發布 ${paths.size} 個）")
            return 0
        }

        val settings = SettingsManager(context)
        val recording = RecordingLedger.recordingPaths(context)
        var ok = 0
        for (path in paths) {
            val f = File(path)
            if (!f.exists() || f.length() == 0L) { RecordingLedger.forget(context, path); continue }
            if (path in recording) continue                 // 仍在寫入，跳過
            if (!store.publish(f)) continue

            Log.i(TAG, "補發布成功: ${f.name}")
            RecordingLedger.markPublished(context, path)
            ok++

            // 關鍵：補發布成功後，必須比照正常流程進入備份管線。
            // 舊版在此直接結束，導致這些檔案永遠不會被雲端備份。
            if (backupEnabled(settings)) {
                AudioUploadWorker.enqueue(context, f)
            }
            StagingJanitor.sweepOne(context, f)
        }
        if (ok > 0) Log.i(TAG, "本次補發布 $ok 個，剩餘 ${pendingCount(context)} 個")
        return ok
    }

    /** 與 ChunkedAudioRecorder 一致：4.4 沒有 SAF，不得以 backupFolderUri 判斷。 */
    private fun backupEnabled(settings: SettingsManager): Boolean {
        if (!settings.cloudBackupEnabled) return false
        return if (Compat.hasStorageAccessFramework) settings.backupFolderUri != null else true
    }
}
