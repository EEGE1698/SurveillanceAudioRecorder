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

    override fun rename(entry: RecordingEntry, newBaseName: String): RecordingEntry? {
        if (!Compat.hasStorageAccessFramework) return null
        val target = sanitizeAacName(newBaseName) ?: return null
        if (target == entry.name) return entry
        val uri = entry.uri ?: return null
        return try {
            // 同資料夾已有同名 → 拒絕（避免兩個同名檔）
            if (root()?.findFile(target) != null) return null
            val doc = DocumentFile.fromSingleUri(context, uri) ?: return null
            // SAF renameTo 在部分雲端供應者（Drive/OneDrive）會失敗並回 false，
            // 此時如實回報失敗，不假裝成功。
            if (!doc.renameTo(target)) {
                Log.w(TAG, "SAF 更名被拒（此供應者可能不支援）：${entry.name}")
                return null
            }
            entry.copy(name = target, uri = doc.uri)
        } catch (e: Exception) { Log.e(TAG, "更名失敗: ${entry.name}", e); null }
    }

    override val userManaged: Boolean = true
}
