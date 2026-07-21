package com.surveillance.audio

import android.content.Context
import android.util.Log
import java.io.File

/**
 * 本地錄音檔的容量與保留期管理。在每次開始錄音時呼叫一次即可。
 */
class StorageManager(private val context: Context) {
    private val settings = SettingsManager(context)

    val recordingDir: File
        get() = (context.getExternalFilesDir("recordings") ?: File(context.filesDir, "recordings"))
            .apply { if (!exists()) mkdirs() }

    private fun recordingFiles(): List<File> =
        recordingDir.listFiles { _, n -> n.endsWith(".aac") }?.toList() ?: emptyList()

    fun totalSizeMb(): Double =
        recordingFiles().sumOf { it.length() } / (1024.0 * 1024.0)

    /** 刪除超過天數限制的檔案。 */
    fun cleanupOldRecordings() {
        val days = settings.autoDeleteDays
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        recordingFiles().filter { it.lastModified() < cutoff }.forEach {
            Log.i(TAG, "清理過期: ${it.name}")
            it.delete()
        }
    }

    /** 超過容量時，從最舊刪到 90% 以下。 */
    fun cleanupByStorageLimit() {
        val maxMb = settings.maxStorageMb
        if (maxMb <= 0) return
        var currentMb = totalSizeMb()
        if (currentMb <= maxMb) return
        val files = recordingFiles().sortedBy { it.lastModified() }
        for (f in files) {
            if (currentMb <= maxMb * 0.9) break
            val mb = f.length() / (1024.0 * 1024.0)
            Log.i(TAG, "空間不足，刪除: ${f.name}")
            if (f.delete()) currentMb -= mb
        }
    }

    fun runRetentionPolicy() {
        cleanupOldRecordings()
        cleanupByStorageLimit()
    }

    companion object { private const val TAG = "StorageManager" }
}
