package com.surveillance.audio.storage

import android.content.Context
import android.util.Log
import com.surveillance.audio.Compat
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.upload.AudioUploadWorker
import java.io.File
import java.util.Collections
import java.util.concurrent.Executors

/**
 * 發布佇列：單一背景執行緒，依序處理「關檔後」的所有後續工作。
 *
 * 為什麼需要（第十四輪修正）：
 * 分段輪替是在錄音迴圈自己的執行緒上做的。v11 起收尾流程會同步呼叫
 * store.publish()——把整個分段檔（10 分鐘約 5–10MB）複製進 MediaStore／SAF。
 * 複製期間錄音執行緒被卡住，AudioRecord 的內部緩衝只撐得住幾十毫秒，
 * 於是**每個分段交界都會 overrun 掉音**，雙緩衝的「零空窗輪替」形同虛設。
 *
 * 現在錄音執行緒只負責把檔案丟進佇列（微秒級），
 * 帳本登記、發布複製、排入備份、清理暫存都在這條執行緒上依序完成。
 * 單一執行緒也順帶保證同一個檔案不會被兩處同時發布。
 */
object PublishQueue {

    private const val TAG = "PublishQueue"

    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "publish-queue").apply { isDaemon = true }
    }

    /** 已在佇列中的路徑，避免重試掃描與正常收尾重複排入同一檔。 */
    private val queued: MutableSet<String> = Collections.synchronizedSet(HashSet())

    /** 分段剛關檔：登記狀態並嘗試發布。 */
    fun submitClosed(context: Context, file: File) {
        val app = context.applicationContext
        val path = file.absolutePath
        if (!queued.add(path)) return
        executor.execute {
            try { processClosed(app, file) }
            catch (e: Exception) { Log.e(TAG, "收尾處理失敗: ${file.name}", e) }
            finally { queued.remove(path) }
        }
    }

    /** 重試先前發布失敗的檔案。 */
    fun submitRetry(context: Context, file: File) {
        val app = context.applicationContext
        val path = file.absolutePath
        if (!queued.add(path)) return
        executor.execute {
            try { tryPublish(app, file) }
            catch (e: Exception) { Log.e(TAG, "補發布失敗: ${file.name}", e) }
            finally { queued.remove(path) }
        }
    }

    private fun processClosed(context: Context, file: File) {
        val path = file.absolutePath
        if (!file.exists() || file.length() == 0L) { RecordingLedger.forget(context, path); return }

        val settings = SettingsManager(context)
        // 依「設定的目標」判斷，而非「目前實際可用的位置」：
        // 音樂資料夾暫時不可用而退回 App 私有目錄時，檔案仍應等目的地恢復後補發布，
        // 不能因為一次退回就永遠留在私有目錄。
        val finalInStaging =
            StoreFactory.Location.from(settings.storageLocation) == StoreFactory.Location.APP_PRIVATE
        RecordingLedger.markClosed(context, path,
            needPublish = !finalInStaging, needBackup = backupEnabled(settings))

        if (!finalInStaging) tryPublish(context, file)
        else afterPublishStep(context, file)
    }

    /** 嘗試發布；失敗則保持 publishPending，等下次重試。 */
    private fun tryPublish(context: Context, file: File) {
        val path = file.absolutePath
        if (!file.exists()) { RecordingLedger.forget(context, path); return }
        val settings = SettingsManager(context)

        if (StoreFactory.Location.from(settings.storageLocation) == StoreFactory.Location.APP_PRIVATE) {
            // 使用者已改設為 App 私有目錄：不需要發布，但也不得標記為已發布
            RecordingLedger.markPublishNotNeeded(context, path)
            afterPublishStep(context, file)
            return
        }

        val store = StoreFactory.create(context)
        if (store is AppPrivateStore || !store.isAvailable()) {
            // 目的地暫時不可用（含退回私有目錄的情況）。
            // 絕不可呼叫 AppPrivateStore.publish()：它是 no-op 卻回傳 true，
            // 會被誤當成「已有副本」而讓暫存檔被刪。
            Log.i(TAG, "目的地暫不可用，保留待發布: ${file.name}")
            return
        }

        if (store.publish(file)) {
            Log.i(TAG, "已發布至 ${store.describe()}: ${file.name}")
            RecordingLedger.markPublished(context, path)
            afterPublishStep(context, file)
        } else {
            Log.w(TAG, "發布失敗，保留待發布: ${file.name}")
        }
    }

    /** 發布階段結束後：排入備份，並視情況清理。 */
    private fun afterPublishStep(context: Context, file: File) {
        val path = file.absolutePath
        val e = RecordingLedger.entry(context, path) ?: return
        if (e.backupPending) {
            AudioUploadWorker.enqueue(context, file)   // 備份完成後由 Worker 收尾
            return
        }
        if (e.published) {
            StagingJanitor.sweepOne(context, file)     // 別處已有副本，可刪暫存
        } else {
            // 目的地即暫存區且無需備份：流程走完，不再需要追蹤，
            // 移除記錄以免帳本無限成長（之後由保留政策管理）。
            RecordingLedger.forget(context, path)
        }
    }

    /** 4.4 沒有 SAF，不得以 backupFolderUri 判斷備份是否有效。 */
    fun backupEnabled(settings: SettingsManager): Boolean {
        if (!settings.cloudBackupEnabled) return false
        return if (Compat.hasStorageAccessFramework) settings.backupFolderUri != null else true
    }
}
