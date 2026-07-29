package com.surveillance.audio.upload

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import androidx.work.*
import com.surveillance.audio.SettingsManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * 雲端備份 Worker（改用 Storage Access Framework，免 API 金鑰）。
 *
 * 使用者在設定中透過系統選擇器指定一個備份資料夾——可以是
 * Google Drive / OneDrive / Dropbox / 本機資料夾等任何支援 SAF 的位置。
 * WorkManager 以 UNMETERED（WiFi）為條件排程，連上 WiFi 才複製。
 *
 * 備份成功後「不」刪除本地檔（避免雲端同步尚未真正完成就遺失）；
 * 本地清理交由 StorageManager 的容量/天數政策處理。
 */
class AudioUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        val filePath = inputData.getString(KEY_FILE_PATH) ?: return Result.failure()
        val file = File(filePath)
        if (!file.exists() || file.length() == 0L) return Result.success() // 沒東西可傳

        val settings = SettingsManager(applicationContext)
        if (!settings.cloudBackupEnabled) return Result.success()

        val folderUriStr = settings.backupFolderUri
            ?: run {
                Log.w(TAG, "尚未設定備份資料夾，略過：${file.name}")
                return Result.success()
            }

        return withContext(Dispatchers.IO) {
            try {
                val treeUri = Uri.parse(folderUriStr)
                val dir = DocumentFile.fromTreeUri(applicationContext, treeUri)
                if (dir == null || !dir.canWrite()) {
                    Log.e(TAG, "備份資料夾不可寫，稍後重試")
                    return@withContext Result.retry()
                }

                // 已存在且大小相同 → 視為已備份
                val existing = dir.findFile(file.name)
                if (existing != null && existing.length() == file.length()) {
                    Log.d(TAG, "已存在，跳過：${file.name}")
                    return@withContext Result.success()
                }
                existing?.delete() // 大小不同表示上次沒傳完，刪掉重傳

                val target = dir.createFile("audio/aac", file.name)
                    ?: return@withContext Result.retry()

                applicationContext.contentResolver.openOutputStream(target.uri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out, 32 * 1024) }
                } ?: return@withContext Result.retry()

                Log.d(TAG, "備份成功: ${file.name}")
                Result.success()
            } catch (e: Exception) {
                Log.e(TAG, "備份失敗: ${file.name}", e)
                Result.retry()
            }
        }
    }

    companion object {
        const val KEY_FILE_PATH = "file_path"
        private const val TAG = "AudioUploadWorker"

        fun enqueue(context: Context, file: File) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED) // 僅 WiFi
                .setRequiresBatteryNotLow(true)
                .build()
            val request = OneTimeWorkRequestBuilder<AudioUploadWorker>()
                .setConstraints(constraints)
                .setInputData(workDataOf(KEY_FILE_PATH to file.absolutePath))
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, TimeUnit.MILLISECONDS)
                .addTag("audio_upload")
                // 以檔名為唯一鍵，避免同一檔重複排隊
                .build()
            // 用 REPLACE 而非 KEEP：
            // KEEP 只會在「同名工作尚未結束」時跳過。若上次上傳中斷後卡在
            // ENQUEUED/重試狀態（例如等不到 WiFi），使用者按「手動同步」時
            // 新請求會被靜默忽略，該檔案再也無法重新觸發上傳。
            // REPLACE 會取消舊的並排入新的，確保手動同步一定生效。
            WorkManager.getInstance(context).enqueueUniqueWork(
                "backup_${file.name}",
                ExistingWorkPolicy.REPLACE,
                request
            )
        }
    }
}
