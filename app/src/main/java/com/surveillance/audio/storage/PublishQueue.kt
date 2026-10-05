package com.surveillance.audio.storage

import android.content.Context
import android.util.Log
import com.surveillance.audio.Compat
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.encoder.AacAudioEncoder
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

    /**
     * 分段輪替用：在本執行緒上「先停舊編碼器、再走關檔收尾」。
     *
     * 第十五輪補充：第十四輪把發布複製移出了錄音執行緒，但輪替時
     * 舊編碼器的 stop() 仍在錄音執行緒上同步執行——送 EOS 最多嘗試 5 次、
     * 排空最多等 10 次，各 100ms，最壞約 1.5 秒；健康時也要數十毫秒。
     * AudioRecord 的緩衝在 48kHz 單聲道只撐約 80ms，舊機更緊，
     * 與第十四輪修的是同一類問題，只是時間短一些。
     *
     * 輪替時新舊編碼器已在 rotateMutex 內完成交換，錄音迴圈之後只會寫新的，
     * 舊編碼器不再有人餵資料，交給本執行緒停止是安全的（codecLock 亦會保護）。
     * 帳本的 recording 旗標要等 processClosed() 的 markClosed 才清掉，
     * 而那發生在 stop() 之後——「先關檔、才宣告可用」的順序原則依然成立。
     */
    fun submitStopThenClose(context: Context, encoder: AacAudioEncoder, file: File) {
        val app = context.applicationContext
        val path = file.absolutePath
        if (!queued.add(path)) {
            // 理論上不會發生；保險起見仍要停掉編碼器，避免洩漏 codec 與檔案串流
            executor.execute { try { encoder.stop() } catch (_: Exception) {} }
            return
        }
        executor.execute {
            try {
                try { encoder.stop() } catch (e: Exception) { Log.e(TAG, "舊編碼器停止異常: ${file.name}", e) }
                processClosed(app, file)
            } catch (e: Exception) {
                Log.e(TAG, "收尾處理失敗: ${file.name}", e)
            } finally {
                queued.remove(path)
            }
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
