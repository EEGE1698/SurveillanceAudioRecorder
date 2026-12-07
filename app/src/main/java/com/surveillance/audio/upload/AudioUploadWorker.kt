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
 * 重試上限由 [BackupRetryPolicy] 記帳：真失敗與「延後」（非 WiFi、錄製中）分開算，
 * 延後不會燒掉失敗次數；放棄時改記「備份失敗」並保留暫存檔，不再假裝成已備份。
 */
class AudioUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {

    /** 重試記帳；計數放 SharedPreferences，跨行程、跨 Worker 重啟都在。 */
    private val policy by lazy { BackupRetryPolicy(PrefsAttemptStore(applicationContext)) }

    override suspend fun doWork(): Result {
        val filePath = inputData.getString(KEY_FILE_PATH) ?: return Result.failure()
        val file = File(filePath)
        // 保險絲：就算記帳邏輯有漏洞，也不能無限喚醒裝置
        if (runAttemptCount >= BackupRetryPolicy.HARD_CAP) {
            return giveUp(file, "WorkManager 已執行 $runAttemptCount 次")
        }
        if (!file.exists() || file.length() == 0L) {
            // 檔案已不在（被刪、被改名、或根本是空檔）：沒有東西可備份，帳本記錄也不必再留。
            // 重試不會讓不存在的檔案變出來，所以仍回成功（回失敗只會讓 WorkManager 白白重排）；
            // 但要留下一行警告：若是暫存檔在複製前就不見了，雲端不會有這個檔案，事後才查得到原因。
            Log.w(TAG, "來源檔${if (file.exists()) "是空檔" else "已不存在"}，略過備份：${file.name}")
            RecordingLedger.forget(applicationContext, filePath)
            resetAttempts(filePath)
            return Result.success()
        }

        val settings = SettingsManager(applicationContext)
        if (!settings.cloudBackupEnabled) {
            // 排入佇列之後使用者才關掉備份：這個檔案不會再被備份了。
            // 必須放掉 backupPending，否則它永遠算「流程未走完」——
            // 保留政策與清潔工都不敢動它，每個分段在暫存區多留一份副本，直到把儲存空間吃光。
            finishStaging(file)
            return Result.success()
        }

        // WorkManager 的 UNMETERED 意思是「不計量網路」，不等於 WiFi——
        // 乙太網路、甚至被系統判定為不計量的行動網路都可能通過。
        // 若需求就是「只有 WiFi 才傳」，必須在此再確認一次傳輸型態。
        if (!Compat.isUnmeteredConnected(applicationContext)) {
            Log.i(TAG, "目前非 WiFi 連線，延後備份")
            return deferred(file, "一直不是 WiFi 連線")      // 沒有嘗試傳輸，不算失敗
        }

        // 正在寫入中的檔案絕不上傳（ADTS 尚未寫完）
        // 讀帳本（唯一事實來源）。舊的 settings 欄位只在輪替時刷新，會把已關檔的檔案
        // 誤判為錄製中而一路 retry 到上限放棄，最後被標成「已備份」——雲端其實沒有。
        if (file.absolutePath in RecordingLedger.recordingPaths(applicationContext)) {
            Log.i(TAG, "檔案錄製中，稍後再傳：${file.name}")
            return deferred(file, "檔案一直處於錄製中")      // 沒有嘗試傳輸，不算失敗
        }

        // Android 4.4 沒有 SAF 樹狀存取（ACTION_OPEN_DOCUMENT_TREE 為 API 21），
        // 改為複製到公開外部儲存的固定資料夾，使用者可讓任何雲端同步 App 指向它。
        if (!Compat.hasStorageAccessFramework) {
            return withContext(Dispatchers.IO) { legacyBackup(file) }
        }

        val folderUriStr = settings.backupFolderUri ?: run {
            Log.w(TAG, "尚未設定備份資料夾，略過：${file.name}")
            finishStaging(file)      // 同上：不備份就要放掉旗標，否則暫存檔永遠清不掉
            return Result.success()
        }

        return withContext(Dispatchers.IO) {
            var partFile: DocumentFile? = null
            try {
                val dir = DocumentFile.fromTreeUri(applicationContext, Uri.parse(folderUriStr))
                if (dir == null || !dir.canWrite()) {
                    Log.e(TAG, "備份資料夾不可寫，稍後重試")
                    return@withContext failed(file, "備份資料夾一直不可寫")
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
                    ?: return@withContext failed(file, "無法在備份資料夾建立檔案")

                try {
                    applicationContext.contentResolver.openOutputStream(partFile.uri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out, COPY_BUFFER) }
                    } ?: run {
                        partFile.delete()
                        return@withContext failed(file, "無法開啟備份檔的輸出串流")
                    }
                } catch (e: java.io.IOException) {
                    // 目標空間不足會在此處拋出。不做事前 StatFs 檢查的原因見類別註解。
                    Log.e(TAG, "寫入失敗（可能是目標空間不足）：${e.message}")
                    partFile.delete()
                    return@withContext failed(file, "寫入一直失敗（${e.message}）")
                }

                // 寫入後驗證長度：空間不足導致的截斷會在這裡被攔下
                val written = partFile.length()
                if (written != expectedLength) {
                    Log.e(TAG, "長度不符（預期 $expectedLength，實得 $written），刪除暫存檔重試")
                    partFile.delete()
                    return@withContext failed(file, "寫入後長度一直不符")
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
                    Log.e(TAG, "更名失敗：${file.name}")
                    partFile.delete()
                    // 舊備份先前被改名成 .old 保留：改回原名，雲端那份舊備份才不會從正式檔名上消失
                    if (oldKept) {
                        try { dir.findFile(oldName)?.renameTo(file.name) } catch (_: Exception) {}
                    }
                    return@withContext failed(file, "備份檔一直無法更名")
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
                // 放掉 backupPending（否則永遠卡住），但雲端沒有副本——記成「備份失敗」並保留暫存檔，
                // 使用者重新選擇資料夾後按同步還補得回來。舊版這裡當成已備份、連暫存檔一起清掉。
                giveUp(file, "備份資料夾授權已失效")
            } catch (e: IllegalArgumentException) {
                Log.e(TAG, "備份目標 URI 無效，需重新設定", e)
                try { partFile?.delete() } catch (_: Exception) {}
                giveUp(file, "備份目標 URI 無效")
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 工作被取代／取消（例如手動同步以 REPLACE 排入新工作）：不是失敗，不記帳；
                // 殘留的 .part 由下次執行開頭清掉。
                try { partFile?.delete() } catch (_: Exception) {}
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "備份失敗: ${file.name}", e)
                try { partFile?.delete() } catch (_: Exception) {}
                failed(file, "備份一直出錯（${e.javaClass.simpleName}）")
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
                return failed(file, "一直無法建立備份資料夾")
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
                return failed(file, "寫入一直失敗（${e.message}）")
            }

            if (part.length() != expected) {
                Log.e(TAG, "長度不符（預期 $expected，實得 ${part.length()}），刪除暫存檔重試")
                part.delete()
                return failed(file, "寫入後長度一直不符")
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
                Log.e(TAG, "更名失敗：${file.name}")
                part.delete()
                // 舊備份先前被改名成 .old 保留：改回原名，不要讓舊備份從正式檔名上消失
                if (oldKept) old.renameTo(target)
                return failed(file, "備份檔一直無法更名")
            }
            if (oldKept) old.delete()
            Log.d(TAG, "備份成功（公開資料夾）: ${file.name}")
            finishStaging(file)
            Result.success()
        } catch (e: SecurityException) {
            Log.e(TAG, "缺少外部儲存寫入權限", e)
            giveUp(file, "缺少外部儲存寫入權限")      // 重試不會好；暫存檔保留，授權後可手動同步
        } catch (e: Exception) {
            Log.e(TAG, "備份失敗: ${file.name}", e)
            failed(file, "備份一直出錯（${e.javaClass.simpleName}）")
        }
    }

    /**
     * 備份階段結束後的處置：在帳本標記 backup 階段結束，
     * 再交給唯一的刪除者 StagingJanitor 判斷能否刪除
     * （它會確認 recording / publish 階段也都結束，且目的地已有副本）。
     *
     * 「結束」不一定代表「成功備份」：備份被關閉、沒設定資料夾、授權失效、
     * 檔案已消失時，同樣要呼叫它把 backupPending 放掉——
     * 否則該檔會被永遠當成「流程未走完」而卡在暫存區。
     */
    private fun finishStaging(file: File) {
        RecordingLedger.markBackedUp(applicationContext, file.absolutePath)
        resetAttempts(file.absolutePath)
        StagingJanitor.sweepOne(applicationContext, file)
    }

    /**
     * 真的嘗試傳輸了、但沒成功：記一次失敗，沒超過上限就稍後重試，超過就放棄。
     * 記帳本身出錯（SharedPreferences 異常）時退回「照常重試」——寧可多試，也不能讓記帳錯誤弄丟備份。
     */
    private fun failed(file: File, reason: String): Result {
        val verdict = try { policy.onFailure(file.absolutePath) } catch (e: Exception) {
            Log.w(TAG, "重試記帳失敗，照常重試", e); BackupRetryPolicy.Verdict.RETRY
        }
        return if (verdict == BackupRetryPolicy.Verdict.RETRY) Result.retry() else giveUp(file, reason)
    }

    /** 沒有嘗試傳輸（非 WiFi、錄製中）：不算失敗，只受寬鬆的延後上限約束。 */
    private fun deferred(file: File, reason: String): Result {
        val verdict = try { policy.onDeferral(file.absolutePath) } catch (e: Exception) {
            Log.w(TAG, "重試記帳失敗，照常重試", e); BackupRetryPolicy.Verdict.RETRY
        }
        return if (verdict == BackupRetryPolicy.Verdict.RETRY) Result.retry() else giveUp(file, reason)
    }

    /**
     * 放棄這個檔案的雲端備份。
     * 必須放掉 backupPending（否則暫存檔永遠卡在保護名單），但**不能**標成「已備份」更不能順手清掉暫存檔——
     * 雲端沒有副本，暫存檔是唯一的來源。改記「備份失敗」：暫存檔保留一段時間，手動同步成功才轉成已備份。
     */
    private fun giveUp(file: File, reason: String): Result {
        Log.e(TAG, "放棄雲端備份（$reason）：${file.name}；暫存檔保留，可手動同步重試")
        RecordingLedger.markBackupGaveUp(applicationContext, file.absolutePath)
        resetAttempts(file.absolutePath)
        return Result.failure()
    }

    private fun resetAttempts(path: String) {
        try { policy.reset(path) } catch (e: Exception) { Log.w(TAG, "重試記帳歸零失敗", e) }
    }

    /** 重試計數的 SharedPreferences 實作。 */
    private class PrefsAttemptStore(context: Context) : BackupRetryPolicy.Store {
        private val sp = context.getSharedPreferences("backup_attempts", Context.MODE_PRIVATE)
        override fun get(key: String): Int = sp.getInt(key, 0)
        override fun put(key: String, value: Int) { sp.edit().putInt(key, value).apply() }
        override fun remove(key: String) { sp.edit().remove(key).apply() }
    }

    companion object {
        const val KEY_FILE_PATH = "file_path"
        private const val TAG = "AudioUploadWorker"
        private const val PART_SUFFIX = ".part"
        /** 替換正式檔期間，舊備份暫時改用的檔名（成功後才刪除） */
        private const val OLD_SUFFIX = ".old"
        private const val COPY_BUFFER = 64 * 1024

        /** 暫存檔的刪除由帳本與 StagingJanitor 統一決定，此處不需要參數。 */
        fun enqueue(context: Context, file: File) {
            // 重新排入（手動同步、發布完成後的首次排入）＝新的一輪：記帳歸零；
            // 先前「備份失敗」的檔案回到「備份進行中」，保留政策在 Worker 跑完之前不得動它。
            // 這些是輔助記帳，出任何錯都不能妨礙排入備份本身。
            try {
                BackupRetryPolicy(PrefsAttemptStore(context)).reset(file.absolutePath)
                RecordingLedger.markBackupRetry(context, file.absolutePath)
            } catch (e: Exception) {
                Log.w(TAG, "排入備份前的記帳整理失敗（不影響排入）", e)
            }
            // 只要求 WiFi（不計量網路）。舊版另外要求「電量不低」：低電量時工作一直排隊、不會備份，
            // 畫面上卻看不出來，使用者以為已在備份——而電量低正是手機隨時可能關機、最該趕快備份的時候。
            // 需求是「連上 WiFi 就傳」，所以不加電量條件。
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED) // 僅 WiFi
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
                workName(file),
                ExistingWorkPolicy.REPLACE,
                request
            )
        }

        /**
         * 取消某個檔案排程中的備份（列表改名之後，備份改以新檔名排入，舊名稱的工作要撤掉）。
         * 該檔的重試計數一併清掉。出任何錯都只記錄，不丟出——這是輔助動作。
         */
        fun cancel(context: Context, file: File) {
            try { BackupRetryPolicy(PrefsAttemptStore(context)).reset(file.absolutePath) } catch (e: Exception) {
                Log.w(TAG, "重試記帳歸零失敗", e)
            }
            try { WorkManager.getInstance(context).cancelUniqueWork(workName(file)) } catch (e: Exception) {
                Log.w(TAG, "取消備份工作失敗：${file.name}", e)
            }
        }

        /** 排入與取消要用同一個名稱，所以集中在一處。 */
        private fun workName(file: File) = "backup_${file.name}"

        const val TAG_UPLOAD = "audio_upload"
    }
}
