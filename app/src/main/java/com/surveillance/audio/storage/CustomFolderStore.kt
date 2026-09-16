package com.surveillance.audio.storage

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.documentfile.provider.DocumentFile
import com.surveillance.audio.Compat
import java.io.File

/**
 * 使用者透過系統選擇器指定的任意資料夾（Storage Access Framework）。
 * 可以是內部儲存的任何位置、SD 卡，或 Google Drive／OneDrive 等雲端供應者。
 *
 * 需要 API 21（ACTION_OPEN_DOCUMENT_TREE）。
 * Android 4.4 不支援，工廠會自動退回其他位置。
 *
 * 注意：SAF 的 listFiles() 每個檔案都是一次 content provider 查詢，
 * 檔案很多時會偏慢，因此列表一律在背景執行緒呼叫。
 */
class CustomFolderStore(
    private val context: Context,
    private val treeUri: Uri
) : RecordingStore {

    companion object { private const val TAG = "CustomFolderStore" }

    /**
     * DocumentFile.fromTreeUri 需要 API 21。
     * StoreFactory 建立本類別前已用 Compat.hasStorageAccessFramework 擋過，
     * 這裡再檢查一次做自我防護——避免日後有人繞過工廠直接 new 而在 4.4 上崩潰。
     */
    private fun root(): DocumentFile? {
        if (!Compat.hasStorageAccessFramework) return null
        return try {
            DocumentFile.fromTreeUri(context, treeUri)
        } catch (e: Exception) { Log.e(TAG, "無法解析資料夾 URI", e); null }
    }

    override fun describe(): String =
        root()?.name?.let { "自訂資料夾：$it" } ?: "自訂資料夾（無法存取）"

    override fun isAvailable(): Boolean = root()?.canWrite() == true

    override fun publish(staged: File): Boolean {
        val dir = root()
        if (dir == null || !dir.canWrite()) {
            Log.e(TAG, "資料夾不可寫（授權可能已被撤銷）")
            return false
        }
        return try {
            // 暫存 → 驗證長度 → 原子更名
            dir.findFile(staged.name + ".part")?.delete()
            val part = dir.createFile("audio/aac", staged.name + ".part") ?: return false
            context.contentResolver.openOutputStream(part.uri)?.use { out ->
                staged.inputStream().use { it.copyTo(out, 64 * 1024) }
            } ?: run { part.delete(); return false }

            if (part.length() != staged.length()) {
                Log.e(TAG, "長度不符，捨棄：${staged.name}")
                part.delete(); return false
            }
            dir.findFile(staged.name)?.delete()
            if (!part.renameTo(staged.name)) { part.delete(); return false }
            true
        } catch (e: Exception) {
            Log.e(TAG, "發布失敗: ${staged.name}", e); false
        }
    }

    override fun list(): List<RecordingEntry> = try {
        root()?.listFiles()
            ?.filter { it.isFile() && (it.name?.endsWith(".aac") == true) }
            ?.map { RecordingEntry(it.name ?: "?", it.length(), it.lastModified(), uri = it.uri) }
            ?.sortedByDescending { it.lastModified } ?: emptyList()
    } catch (e: Exception) { Log.e(TAG, "列舉失敗", e); emptyList() }

    override fun delete(entry: RecordingEntry): Boolean = try {
        if (!Compat.hasStorageAccessFramework) false
        else entry.uri?.let { DocumentFile.fromSingleUri(context, it)?.delete() } ?: false
    } catch (e: Exception) { Log.e(TAG, "刪除失敗: ${entry.name}", e); false }

    override val userManaged: Boolean = true
}
