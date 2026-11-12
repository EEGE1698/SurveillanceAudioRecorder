package com.surveillance.audio

import android.util.Log
import android.content.Context
import java.io.File

/**
 * 本地錄音檔的容量與保留期管理。
 *
 * 重要：所有刪除路徑都必須排除 `activeRecordingPaths`——
 * 保留政策是在錄音啟動時以背景協程執行，與錄音器的啟動是並行的，
 * 若不排除，正在寫入的分段或 Bookmark 檔可能被刪掉，造成資料遺失。
 */
class StorageManager(private val context: Context) {
    private val settings = SettingsManager(context)

    val recordingDir: File
        get() = (context.getExternalFilesDir("recordings") ?: File(context.filesDir, "recordings"))
            .apply { if (!exists()) mkdirs() }

    /** 全部錄音檔（含正在寫入者），僅供統計用。 */
    private fun allRecordingFiles(): List<File> =
        recordingDir.listFiles { _, n -> n.endsWith(".aac") }?.toList() ?: emptyList()

    /** 可安全刪除的檔案：排除正在寫入中的。 */
    /**
     * 可安全刪除的檔案。排除兩類：
     *  1. 正在寫入中的
     *  2. 發布失敗待重試的——它們是唯一副本，刪掉就真的沒了
     */
    private fun deletableFiles(): List<File> {
        // 唯一判準來自帳本：recording / publishPending / backupPending 任一為真即不得刪。
        // 這自然涵蓋了「已發布但仍在等雲端備份」的暫存檔——
        // 舊版沒保護它，等 WiFi 的那幾小時內會被清掉，
        // Worker 起來看到檔案不存在便回報成功，雲端其實是空的。
        val protectedPaths = com.surveillance.audio.storage.RecordingLedger.protectedPaths(context)
        return allRecordingFiles().filter { it.absolutePath !in protectedPaths }
    }

    fun totalSizeMb(): Double =
        allRecordingFiles().sumOf { it.length() } / (1024.0 * 1024.0)

    /** 刪除超過天數限制的檔案（不動正在寫入者）。 */
    fun cleanupOldRecordings() {
        val days = settings.autoDeleteDays
        if (days <= 0) return
        val cutoff = System.currentTimeMillis() - days * 24L * 60 * 60 * 1000
        deletableFiles().filter { it.lastModified() < cutoff }.forEach {
            Log.i(TAG, "清理過期: ${it.name}")
            it.delete()
        }
    }

    /** 超過容量時，從最舊刪到 90% 以下（不動正在寫入者）。 */
    fun cleanupByStorageLimit() {
        val maxMb = settings.maxStorageMb
        if (maxMb <= 0) return
        var currentMb = totalSizeMb()
        if (currentMb <= maxMb) return
        for (f in deletableFiles().sortedBy { it.lastModified() }) {
            if (currentMb <= maxMb * 0.9) break
            val mb = f.length() / (1024.0 * 1024.0)
            Log.i(TAG, "空間不足，刪除: ${f.name}")
            if (f.delete()) currentMb -= mb
        }
    }

    /**
     * 保留政策只作用於 App 私有暫存區。
     * 使用者選定的位置（音樂資料夾／自訂資料夾）屬其自行管理，
     * 擅自刪除他看得到、可能已另作他用的檔案是不能接受的。
     */
    fun runRetentionPolicy() {
        cleanupOldRecordings()
        cleanupByStorageLimit()
        // 雲端備份失敗而暫留的暫存檔：過了保留期就放手（目的地已有副本）
        try { com.surveillance.audio.storage.StagingJanitor.sweepExpiredBackupFailures(context) }
        catch (e: Exception) { Log.w(TAG, "清理備份失敗的暫存檔時出錯", e) }
    }

    /**
     * 程序啟動時呼叫：清除上一輪殘留的「錄製中」標記。
     *
     * `activeRecordingPaths` 的語意是「此刻有活的 encoder 正在寫入」。
     * App 被強制關閉時不會執行 cleanup，這些路徑會殘留在 SharedPreferences，
     * 導致那些檔案之後**永遠**被手動同步與播放跳過（靜默漏傳）。
     * 由於本方法只在新程序啟動時執行，此時必定沒有任何 encoder 存活，
     * 直接清空即為正確語意。被中斷的 ADTS 檔仍可播放至截斷處。
     */
    fun reconcileStaleActiveFiles() {
        val stale = settings.activeRecordingPaths
        if (stale.isEmpty()) return
        Log.w(TAG, "偵測到 ${stale.size} 筆殘留的錄製中標記（上次非正常結束），已清除")
        stale.forEach { path ->
            val f = File(path)
            if (f.exists()) Log.i(TAG, "  釋放: ${f.name} (${f.length()} bytes)")
        }
        settings.activeRecordingPaths = emptySet()
    }

    companion object { private const val TAG = "StorageManager" }
}
