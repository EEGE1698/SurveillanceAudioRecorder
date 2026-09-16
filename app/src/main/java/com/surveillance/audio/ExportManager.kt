package com.surveillance.audio

import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * 把錄音匯出到「使用者看得到」的位置。
 *
 * 為什麼需要這支：
 * 錄音平時存在 `getExternalFilesDir("recordings")`，實際路徑是
 * `/sdcard/Android/data/<套件名>/files/recordings`。
 * 從 Android 11 (API 30) 起，**檔案總管無法進入 `/Android/data/`**
 * （Google 以 scoped storage 封鎖，連系統內建的 Files 也不行），
 * 而且這些檔案不會被登記進 MediaStore，所以音樂播放器也掃不到。
 *
 * 結果就是「App 列表看得到檔案、檔案總管卻找不到」——
 * 檔案確實存在，只是使用者拿不到。
 *
 * 匯出目標：`Music/SurveillanceAudio/`
 *  - API 29+：透過 MediaStore 寫入（scoped storage 下唯一合法途徑）
 *  - API 19~28：直接寫公開目錄，再通知 MediaScanner 建立索引
 */
object ExportManager {

    private const val TAG = "ExportManager"
    const val EXPORT_SUBDIR = "SurveillanceAudio"
    private const val MIME = "audio/aac"

    sealed class Result {
        data class Success(val displayPath: String) : Result()
        data class Skipped(val reason: String) : Result()
        data class Failure(val reason: String) : Result()
    }

    /** 對使用者顯示的匯出目標描述。 */
    fun exportTargetDescription(): String = "Music/$EXPORT_SUBDIR"

    /** 錄音實際存放位置（供 UI 顯示，讓使用者知道檔案在哪）。 */
    fun internalPathDescription(context: Context): String =
        (context.getExternalFilesDir("recordings") ?: File(context.filesDir, "recordings")).absolutePath

    fun export(context: Context, file: File): Result {
        if (!file.exists() || file.length() == 0L) return Result.Failure("檔案不存在或為空")
        if (file.absolutePath in SettingsManager(context).activeRecordingPaths) {
            return Result.Skipped("錄製中")
        }
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) exportViaMediaStore(context, file)
            else exportLegacy(context, file)
        } catch (e: SecurityException) {
            Log.e(TAG, "缺少儲存權限", e); Result.Failure("缺少儲存權限")
        } catch (e: Exception) {
            Log.e(TAG, "匯出失敗: ${file.name}", e); Result.Failure(e.message ?: "未知錯誤")
        }
    }

    /**
     * API 29+：scoped storage 下不能直接寫公開目錄，必須經 MediaStore。
     * 先以 IS_PENDING=1 建立，寫完才清除——避免其他 App 讀到寫到一半的檔案。
     */
    private fun exportViaMediaStore(context: Context, file: File): Result {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return Result.Failure("版本不符")
        val resolver = context.contentResolver
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relPath = Environment.DIRECTORY_MUSIC + File.separator + EXPORT_SUBDIR

        // 已匯出且大小相同就不重複
        resolver.query(collection, arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.SIZE),
            "${MediaStore.Audio.Media.DISPLAY_NAME}=? AND ${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
            arrayOf(file.name, "$relPath%"), null)?.use { c ->
            if (c.moveToFirst() && c.getLong(1) == file.length()) {
                return Result.Skipped("已匯出")
            }
        }

        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Audio.Media.MIME_TYPE, MIME)
            put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(collection, values) ?: return Result.Failure("無法建立目標檔案")
        try {
            resolver.openOutputStream(uri)?.use { out ->
                file.inputStream().use { it.copyTo(out, 64 * 1024) }
            } ?: return Result.Failure("無法開啟輸出串流")
        } catch (e: Exception) {
            resolver.delete(uri, null, null)   // 失敗不留半成品
            throw e
        }
        resolver.update(uri, ContentValues().apply {
            put(MediaStore.Audio.Media.IS_PENDING, 0)
        }, null, null)
        return Result.Success("${exportTargetDescription()}/${file.name}")
    }

    /**
     * API 19~28：直接寫公開目錄，再通知 MediaScanner 建立索引，
     * 否則檔案總管與音樂 App 在重開機前都看不到。
     */
    private fun exportLegacy(context: Context, file: File): Result {
        @Suppress("DEPRECATION")
        val musicDir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC)
        val dir = File(musicDir, EXPORT_SUBDIR)
        if (!dir.exists() && !dir.mkdirs()) return Result.Failure("無法建立資料夾")

        val target = File(dir, file.name)
        if (target.exists() && target.length() == file.length()) return Result.Skipped("已匯出")

        // 暫存檔 → 驗證長度 → 原子更名，避免留下不完整的檔案
        val part = File(dir, file.name + ".part")
        if (part.exists()) part.delete()
        file.inputStream().use { input -> part.outputStream().use { input.copyTo(it, 64 * 1024) } }
        if (part.length() != file.length()) {
            part.delete(); return Result.Failure("寫入長度不符")
        }
        if (target.exists()) target.delete()
        if (!part.renameTo(target)) { part.delete(); return Result.Failure("更名失敗") }

        // 通知系統建立索引
        try {
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(MIME), null)
        } catch (e: Exception) { Log.w(TAG, "MediaScanner 通知失敗", e) }

        return Result.Success(target.absolutePath)
    }
}
