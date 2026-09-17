package com.surveillance.audio

import android.content.Context
import java.io.File

/**
 * 錄音檔儲存位置的集中解析，供所有讀寫路徑共用。
 *
 * 使用者可於設定選：
 *  - 內部私有 filesDir：其他 App 一律讀不到，最私密（容量受內部空間限制）。
 *  - App 私有外部 getExternalFilesDir：可用檔案管理員瀏覽、空間大。
 *
 * 寫入一律進 currentDir()；列表與統計掃 listAll()（內部+外部都掃），
 * 讓切換儲存位置後既有錄音不會從清單消失。
 */
object RecordingStorage {
    private const val SUB = "recordings"

    /** 目前設定要寫入的目錄（保證存在；選外部但外部不可用時退回內部）。 */
    fun currentDir(context: Context): File {
        val internal = SettingsManager(context).storageInternal
        val base = if (internal) context.filesDir
                   else (context.getExternalFilesDir(null) ?: context.filesDir)
        return File(base, SUB).apply { if (!exists()) mkdirs() }
    }

    /** 內部 + 外部兩個可能的錄音目錄（僅回傳存在者）。 */
    fun allDirs(context: Context): List<File> {
        val dirs = mutableListOf<File>()
        dirs.add(File(context.filesDir, SUB))
        context.getExternalFilesDir(null)?.let { dirs.add(File(it, SUB)) }
        return dirs.filter { it.exists() }.distinctBy { it.absolutePath }
    }

    /** 兩處所有 .aac 錄音檔（切換儲存位置後舊檔仍會列出）。 */
    fun listAll(context: Context): List<File> =
        allDirs(context).flatMap { d -> d.listFiles { _, n -> n.endsWith(".aac") }?.toList() ?: emptyList() }
}
