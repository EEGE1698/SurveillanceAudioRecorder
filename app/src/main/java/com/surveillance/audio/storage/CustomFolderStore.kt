package com.surveillance.audio.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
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
 * 效能（重點）：
 * DocumentFile.listFiles() 只取回 Uri，之後每呼叫一次 name／length／lastModified／isFile
 * 都是一次跨程序的 content provider 查詢。本專案 10 分鐘一檔，一週就破千檔，
 * 逐檔查詢 ≈ 4000～5000 次 IPC，歷史列表要載入好幾十秒。
 * 因此列舉與「依檔名找檔案」一律改為對子項目 URI 做**單次**游標查詢（見 queryChildren），
 * 該查詢失敗（個別供應者不支援）才退回 DocumentFile 的逐檔路徑。
 *
 * 列表仍一律在背景執行緒呼叫。
 */
class CustomFolderStore(
    private val context: Context,
    private val treeUri: Uri
) : RecordingStore {

    companion object {
        private const val TAG = "CustomFolderStore"
        private const val PART_SUFFIX = ".part"

        /**
         * 暫存檔用 octet-stream 建立，不可用 audio/aac。
         *
         * 以 audio/aac 建立「xxx.aac.part」時，系統的 DocumentsProvider 會發現副檔名
         * 「part」與 MIME 對不上，自動在後面補 .aac，實際建出「xxx.aac.part.aac」——
         * 這樣一來：
         *  1. 下面「清掉上次殘留的 .part」永遠找不到它；
         *  2. 它以 .aac 結尾，中斷後會被當成一筆真的錄音列在歷史列表裡（內容是半截檔）。
         * octet-stream 則原樣保留檔名。（雲端備份 Worker 一直是用 octet-stream。）
         */
        private const val MIME_PART = "application/octet-stream"
    }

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

    /** 單次查詢取得的子項目。size 為 -1 表示供應者沒有提供。 */
    private class Child(
        val docId: String,
        val name: String,
        val isDir: Boolean,
        val size: Long,
        val modified: Long
    )

    /**
     * 一次查詢取回資料夾內所有子項目。失敗回 null（與「資料夾是空的」區分開）。
     * 需 API 21，呼叫端已由 Compat.hasStorageAccessFramework 保證。
     */
    private fun queryChildren(): List<Child>? {
        if (!Compat.hasStorageAccessFramework) return null
        return try {
            var parentId = DocumentsContract.getTreeDocumentId(treeUri)
            if (DocumentsContract.isDocumentUri(context, treeUri)) {
                parentId = DocumentsContract.getDocumentId(treeUri)
            }
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
            val projection = arrayOf(
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            val cursor = context.contentResolver.query(childrenUri, projection, null, null, null)
                ?: return null
            val out = ArrayList<Child>()
            cursor.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    out.add(Child(
                        docId = id,
                        name = name,
                        isDir = c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR,
                        size = if (c.isNull(3)) -1L else c.getLong(3),
                        modified = if (c.isNull(4)) 0L else c.getLong(4)
                    ))
                }
            }
            out
        } catch (e: Exception) {
            Log.w(TAG, "單次查詢子項目失敗，改用逐檔路徑", e)
            null
        }
    }

    private fun childUri(c: Child): Uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, c.docId)

    /** 依檔名找資料夾內的檔案。優先走單次查詢；查詢本身失敗才退回 DocumentFile.findFile。 */
    private fun findByName(dir: DocumentFile, name: String): DocumentFile? {
        val kids = queryChildren()
        return if (kids != null) {
            kids.firstOrNull { !it.isDir && it.name == name }
                ?.let { DocumentFile.fromSingleUri(context, childUri(it)) }
        } else {
            dir.findFile(name)
        }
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
            val expected = staged.length()
            val partName = staged.name + PART_SUFFIX

            // 暫存 → 驗證長度 → 原子更名，中途失敗不會留下「檔名正確但內容不完整」的錄音
            findByName(dir, partName)?.delete()
            val part = dir.createFile(MIME_PART, partName) ?: return false
            context.contentResolver.openOutputStream(part.uri)?.use { out ->
                staged.inputStream().use { it.copyTo(out, 64 * 1024) }
            } ?: run { part.delete(); return false }

            if (!lengthMatches(part, expected)) {
                Log.e(TAG, "長度不符，捨棄：${staged.name}")
                part.delete(); return false
            }
            findByName(dir, staged.name)?.delete()
            if (!part.renameTo(staged.name)) { part.delete(); return false }
            true
        } catch (e: Exception) {
            Log.e(TAG, "發布失敗: ${staged.name}", e); false
        }
    }

    /**
     * 檔案長度是否等於預期。先問 provider 的 SIZE（便宜）；不符再對檔案描述元 fstat，
     * 因為部分供應者（尤其雲端）剛寫完時回報的 SIZE 會是舊值或 0。兩者任一吻合即視為完整。
     */
    private fun lengthMatches(doc: DocumentFile, expected: Long): Boolean {
        val viaDoc = doc.length()
        if (viaDoc == expected) return true
        val viaFd = try {
            context.contentResolver.openFileDescriptor(doc.uri, "r")?.use { it.statSize } ?: -1L
        } catch (e: Exception) { Log.w(TAG, "fstat 失敗", e); -1L }
        if (viaFd == expected) return true
        Log.e(TAG, "長度不符（預期 $expected，SIZE $viaDoc，fstat $viaFd）")
        return false
    }

    override fun list(): List<RecordingEntry> {
        if (!Compat.hasStorageAccessFramework) return emptyList()
        val kids = queryChildren()
        if (kids != null) {
            return kids
                .filter { !it.isDir && it.name.endsWith(".aac") }
                .map { RecordingEntry(it.name, it.size.coerceAtLeast(0L), it.modified, uri = childUri(it)) }
                .sortedByDescending { it.lastModified }
        }
        // 保底：逐檔查詢（慢，但每個供應者都支援）
        return try {
            root()?.listFiles()
                ?.filter { it.isFile() && (it.name?.endsWith(".aac") == true) }
                ?.map { RecordingEntry(it.name ?: "?", it.length(), it.lastModified(), uri = it.uri) }
                ?.sortedByDescending { it.lastModified } ?: emptyList()
        } catch (e: Exception) { Log.e(TAG, "列舉失敗", e); emptyList() }
    }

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
            val dir = root() ?: return null
            // 同資料夾已有同名 → 拒絕（避免兩個同名檔）
            if (findByName(dir, target) != null) return null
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
