package com.surveillance.audio.upload

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.work.*
import com.surveillance.audio.Compat
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.storage.RecordingLedger
import com.surveillance.audio.storage.StagingJanitor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 雲端備份 Worker（Storage Access Framework，免 API 金鑰）。
 *
 * 完整性策略（重點）：
 * 上傳採「暫存檔 → 驗證長度 → 原子替換」三步：
 *  1. 先寫入 `<name>.part`
 *  2. 複製完成後比對長度，不符即刪除暫存檔並重試
 *  3. 確認無誤才刪除舊檔並把暫存檔更名為正式檔名
 *
 * 這讓中途被取消（例如 ExistingWorkPolicy.REPLACE 取代了進行中的同名工作）
 * 或網路中斷時，雲端上只會留下一個 `.part` 殘檔，
 * 永遠不會出現「檔名正確但內容不完整」的假成功備份。
 *
 * 關於空間檢查：這裡刻意「不」在複製前用 StatFs 預檢。
 * 備份目標是 SAF 樹狀 URI，可能是 Google Drive／OneDrive 等雲端供應者，
 * 其 `uri.path`（形如 `/tree/primary%3ADownload`）並非真實檔案系統路徑，
 * StatFs 會直接拋例外，預檢等於沒做卻給人已檢查的錯覺。
 * 實際的保護來自「長度驗證 + 原子替換」：空間不足造成的截斷寫入
 * 會在長度比對時被攔下，暫存檔刪除後重試，正式檔名永遠不會被污染。
 * 另以 runAttemptCount 設重試上限，避免持續性失敗無限重試耗電。
 */
class AudioUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        // 持續性失敗（例如目標空間長期不足）不該無限重試，
        // 每次重試都會喚醒裝置並重新複製整個檔案。
        if (runAttemptCount >= MAX_ATTEMPTS) {
            val p = inputData.getString(KEY_FILE_PATH)
            Log.e(TAG, "已重試 $runAttemptCount 次仍失敗，放棄：$p")
            // 必須解除 backupPending，否則該暫存檔會永遠卡在保護名單、無法清理
            p?.let {
                RecordingLedger.markBackedUp(applicationContext, it)
                StagingJanitor.sweepOne(applicationContext, File(it))
            }
            return Result.failure()
        }
        val filePath = inputData.getString(KEY_FILE_PATH) ?: return Result.failure()
        val file = File(filePath)

        // 來源不存在 = 備份失敗，不可回報 success：那會把「檔案已被刪掉」
        // 偽裝成備份成功。仍要解除 backupPending，否則帳本會卡住一筆孤兒記錄。
        if (!file.exists()) {
            Log.e(TAG, "來源錄音已不存在，無法備份：$filePath")
            RecordingLedger.markBackedUp(applicationContext, filePath)
            RecordingLedger.forget(applicationContext, filePath)
            return Result.failure()
        }
        if (file.length() == 0L) {
            Log.i(TAG, "空檔案，無須備份：${file.name}")
            finishStaging(file)
            return Result.success()
        }

        val settings = SettingsManager(applicationContext)
        // 以下每個「不需要備份」的終止路徑都必須 finishStaging()，
        // 否則 backupPending 永遠為真，暫存檔會一直留在 protectedPaths：
        // StagingJanitor 不刪、保留政策也不能刪，暫存區只會無限成長。
        if (!settings.cloudBackupEnabled) {
            finishStaging(file)
            return Result.success()
        }

        // WorkManager 的 UNMETERED 意思是「不計量網路」，不等於 WiFi——
        // 乙太網路、甚至被系統判定為不計量的行動網路都可能通過。
        // 若需求就是「只有 WiFi 才傳」，必須在此再確認一次傳輸型態。
        if (!Compat.isUnmeteredConnected(applicationContext)) {
            Log.i(TAG, "目前非 WiFi 連線，延後備份")
            return Result.retry()
        }

        // 正在寫入中的檔案絕不上傳（ADTS 尚未寫完）
        // 讀帳本（唯一事實來源）。舊的 settings 欄位只在輪替時刷新，會把已關檔的檔案
        // 誤判為錄製中而一路 retry 到上限放棄，最後被標成「已備份」——雲端其實沒有。
        if (file.absolutePath in RecordingLedger.recordingPaths(applicationContext)) {
            Log.i(TAG, "檔案錄製中，稍後再傳：${file.name}")
            return Result.retry()
        }

        // Android 4.4 沒有 SAF 樹狀存取（ACTION_OPEN_DOCUMENT_TREE 為 API 21），
        // 改為複製到公開外部儲存的固定資料夾，使用者可讓任何雲端同步 App 指向它。
        if (!Compat.hasStorageAccessFramework) {
            return withContext(Dispatchers.IO) { legacyBackup(file) }
        }

        val folderUriStr = settings.backupFolderUri ?: run {
            Log.w(TAG, "尚未設定備份資料夾，略過：${file.name}")
            finishStaging(file)
            return Result.success()
        }

        return withContext(Dispatchers.IO) {
            var partFile: DocumentFile? = null
            try {
                val dir = DocumentFile.fromTreeUri(applicationContext, Uri.parse(folderUriStr))
                if (dir == null || !dir.canWrite()) {
                    Log.e(TAG, "備份資料夾不可寫，稍後重試")
                    return@withContext Result.retry()
                }

                val expectedLength = file.length()

                // 已存在且長度相符 → 視為已備份
                val existing = dir.findFile(file.name)
                if (existing != null && existing.length() == expectedLength) {
                    Log.d(TAG, "已存在且長度相符，跳過：${file.name}")
                    finishStaging(file)
                    return@withContext Result.success()
                }

                // 清掉上次殘留的暫存檔
                dir.findFile(file.name + PART_SUFFIX)?.delete()

                partFile = dir.createFile("application/octet-stream", file.name + PART_SUFFIX)
                    ?: return@withContext Result.retry()

                try {
                    applicationContext.contentResolver.openOutputStream(partFile.uri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER) }
                    } ?: return@withContext Result.retry()
                } catch (e: java.io.IOException) {
                    // 目標空間不足會在此處拋出。不做事前 StatFs 檢查的原因見類別註解。
                    Log.e(TAG, "寫入失敗（可能是目標空間不足）：${e.message}")
                    partFile.delete()
                    return@withContext Result.retry()
                }

                // 寫入後驗證長度：空間不足導致的截斷會在這裡被攔下
                val written = partFile.length()
                if (written != expectedLength) {
                    Log.e(TAG, "長度不符（預期 $expectedLength，實得 $written），刪除暫存檔重試")
                    partFile.delete()
                    return@withContext Result.retry()
                }

                // 替換正式檔。SAF 沒有真正的原子 replace，各家 provider 的 renameTo()
                // 行為也不保證一致，所以要排出「任何一步失敗都還留著一份完整資料」的順序：
                //   1. 舊備份先改名為 .old 保留（不是直接刪）
                //   2. part 改名為正式檔名
                //   3. 都成功才刪 .old
                // 失敗時還原舊檔，且絕不刪除已驗證完整的 part。
                // 原本「先刪舊檔、rename 失敗再刪 part」會讓兩份同時消失。
                val oldName = file.name + OLD_SUFFIX
                var oldKept = false
                if (existing != null) {
                    try { dir.findFile(oldName)?.delete() } catch (_: Exception) {}
                    oldKept = try { existing.renameTo(oldName) } catch (_: Exception) { false }
                    if (!oldKept) {
                        try { existing.delete() } catch (_: Exception) {}
                    }
                }

                if (!partFile.renameTo(file.name)) {
                    Log.e(TAG, "更名失敗，保留暫存檔以免資料遺失：${file.name}")
                    if (oldKept) {
                        try { dir.findFile(oldName)?.renameTo(file.name) } catch (_: Exception) {}
                    }
                    return@withContext Result.retry()
                }
                if (oldKept) {
                    try { dir.findFile(oldName)?.delete() } catch (_: Exception) {}
                }

                Log.d(TAG, "備份成功: ${file.name} ($written bytes)")
                finishStaging(file)
                Result.success()
            } catch (e: SecurityException) {
                // SAF 授權已被使用者撤銷：重試永遠不會成功，
                // 繼續 retry 只會反覆喚醒裝置浪費電量。
                Log.e(TAG, "備份資料夾授權已失效，請重新選擇資料夾", e)
                try { partFile?.delete() } catch (_: Exception) {}
                finishStaging(file)   // 終局失敗也要解除 backupPending，否則暫存檔永遠清不掉
                Result.failure()
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "備份目標 URI 無效，需重新設定", e)
                try { partFile?.delete() } catch (_: Exception) {}
                finishStaging(file)
                Result.failure()
            } catch (e: Exception) {
                Log.e(TAG, "備份失敗: ${file.name}", e)
                try { partFile?.delete() } catch (_: Exception) {}
                Result.retry()
            }
        }
    }

    /**
     * API 19/20 的備份路徑：直接寫檔到公開資料夾。
     * 一樣採「暫存檔 → 驗證長度 → 原子更名」，語意與 SAF 路徑一致。
     */
    private fun legacyBackup(file: File): Result {
        return try {
            val dir = Compat.legacyBackupDir()
            if (!dir.exists() && !dir.mkdirs()) {
                Log.e(TAG, "無法建立備份資料夾：${dir.absolutePath}")
                return Result.retry()
            }
            val expected = file.length()
            val target = File(dir, file.name)
            if (target.exists() && target.length() == expected) {
                finishStaging(file)          // 舊版此路徑漏了收尾，暫存檔會永遠留著
                return Result.success()
            }

            val part = File(dir, file.name + PART_SUFFIX)
            if (part.exists()) part.delete()

            try {
                file.inputStream().use { input ->
                    part.outputStream().use { out -> input.copyTo(out, COPY_BUFFER) }
                }
            } catch (e: java.io.IOException) {
                Log.e(TAG, "寫入失敗（可能是空間不足）：${e.message}")
                part.delete()
                return Result.retry()
            }

            if (part.length() != expected) {
                Log.e(TAG, "長度不符（預期 $expected，實得 ${part.length()}），刪除暫存檔重試")
                part.delete()
                return Result.retry()
            }
            // 與 SAF 路徑相同的安全順序：舊檔先改名保留 → part 改名 → 才刪舊檔
            val old = File(dir, file.name + OLD_SUFFIX)
            var oldKept = false
            if (target.exists()) {
                if (old.exists()) old.delete()
                oldKept = target.renameTo(old)
                if (!oldKept) target.delete()
            }
            if (!part.renameTo(target)) {
                Log.e(TAG, "更名失敗，保留暫存檔以免資料遺失：${file.name}")
                if (oldKept) old.renameTo(target)
                return Result.retry()
            }
            if (oldKept) old.delete()
            Log.d(TAG, "備份成功（公開資料夾）: ${file.name}")
            finishStaging(file)
            Result.success()
        } catch (e: SecurityException) {
            Log.e(TAG, "缺少外部儲存寫入權限", e)
            finishStaging(file)
            Result.failure()
        } catch (e: Exception) {
            Log.e(TAG, "備份失敗: ${file.name}", e); Result.retry()
        }
    }

    /**
     * 備份完成後的暫存檔處置。
     * 只有在呼叫端明確要求、且該檔不在「正在寫入」與「待發布」清單中時才刪除。
     */
    /**
     * 備份完成後的處置：在帳本標記 backup 階段結束，
     * 再交給唯一的刪除者 StagingJanitor 判斷能否刪除
     * （它會確認 recording / publish 階段也都結束）。
     */
    private fun finishStaging(file: File) {
        RecordingLedger.markBackedUp(applicationContext, file.absolutePath)
        StagingJanitor.sweepOne(applicationContext, file)
    }

    companion object {
        const val KEY_FILE_PATH = "file_path"
        private const val TAG = "AudioUploadWorker"
        private const val PART_SUFFIX = ".part"
        /** 替換正式檔期間，舊備份暫時改用的檔名（成功後才刪除） */
        private const val OLD_SUFFIX = ".old"
        private const val COPY_BUFFER = 64 * 1024
        /** 重試上限，超過即放棄（避免持續性失敗無限喚醒裝置） */
        private const val MAX_ATTEMPTS = 8

        /** 暫存檔的刪除由帳本與 StagingJanitor 統一決定，此處不需要參數。 */
        fun enqueue(context: Context, file: File) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED) // 僅 WiFi
                .setRequiresBatteryNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<AudioUploadWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_FILE_PATH to file.absolutePath))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
                .addTag(TAG_UPLOAD)
                .build()
            // REPLACE 確保手動同步一定生效（KEEP 會在舊工作卡在重試時靜默忽略新請求）。
            // 取消進行中的上傳是安全的：上面的暫存檔機制保證不會留下不完整的正式檔。
            WorkManager.getInstance(context).enqueueUniqueWork(
                "backup_${file.name}",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        const val TAG_UPLOAD = "audio_upload"
    }
}
