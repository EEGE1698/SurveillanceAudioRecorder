package com.surveillance.audio.storage

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File

/**
 * 公開音樂資料夾：Music/SurveillanceAudio。
 * 其他 App（檔案總管、音樂播放器）都讀得到，這是使用者最常要的位置。
 *
 *  - API 29+：scoped storage 下不能直寫公開目錄，必須經 MediaStore。
 *             以 IS_PENDING=1 建立、寫完才清除，避免別的 App 讀到半成品。
 *  - API 19~28：直寫公開目錄後通知 MediaScanner 建立索引，
 *             否則重開機前檔案總管仍看不到。
 */
class MusicFolderStore(private val context: Context) : RecordingStore {

    companion object {
        private const val TAG = "MusicFolderStore"
        const val SUBDIR = "SurveillanceAudio"
        private const val MIME = "audio/aac"
    }

    private val useMediaStore = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q

    @Suppress("DEPRECATION")
    private val legacyDir: File
        get() = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), SUBDIR)

    override fun describe(): String = "Music/$SUBDIR"

    override fun isAvailable(): Boolean = try {
        if (useMediaStore) true
        else Environment.getExternalStorageState() == Environment.MEDIA_MOUNTED &&
                (legacyDir.exists() || legacyDir.mkdirs())
    } catch (e: Exception) { false }

    override fun publish(staged: File): Boolean =
        if (useMediaStore) publishViaMediaStore(staged) else publishLegacy(staged)

    private fun publishViaMediaStore(staged: File): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val resolver = context.contentResolver
        val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val relPath = "${Environment.DIRECTORY_MUSIC}/$SUBDIR/"
        var uri: android.net.Uri? = null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, staged.name)
                put(MediaStore.Audio.Media.MIME_TYPE, MIME)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            val expected = staged.length()
            uri = resolver.insert(collection, values) ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                staged.inputStream().use { it.copyTo(out, 64 * 1024) }
            } ?: run { resolver.delete(uri, null, null); return false }

            // 寫入後驗證長度：磁碟滿或複製被截斷時，MediaStore 不會報錯，
            // 少了這一步會把不完整的檔案當成發布成功，接著暫存檔被刪 → 唯一完整副本消失。
            if (!lengthMatches(uri, expected)) {
                Log.e(TAG, "長度不符，捨棄：${staged.name}")
                resolver.delete(uri, null, null)
                return false
            }
            resolver.update(uri, ContentValues().apply {
                put(MediaStore.Audio.Media.IS_PENDING, 0)
            }, null, null)
            true
        } catch (e: Exception) {
            Log.e(TAG, "發布失敗: ${staged.name}", e)
            uri?.let { try { resolver.delete(it, null, null) } catch (_: Exception) {} }
            false
        }
    }

    /**
     * 目的地檔案長度是否等於預期。
     *
     * 不能只信 MediaStore 的 SIZE 欄位：Android 10+ 該欄位要等媒體掃描完成才更新，
     * 剛寫完立刻查常是 0，會把成功的複製誤判成截斷、刪掉重來，結果永遠發布不了
     * （錄音一直卡在「待發布」，每分鐘重試一次又失敗）。
     * 對檔案描述元做 fstat 取得的是寫入當下的真實大小；兩者任一吻合即視為完整。
     */
    private fun lengthMatches(uri: android.net.Uri, expected: Long): Boolean {
        val viaFd = try {
            context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1L
        } catch (e: Exception) { Log.w(TAG, "fstat 失敗，改查 SIZE 欄位", e); -1L }
        if (viaFd == expected) return true
        val viaColumn = queryLength(uri)
        if (viaColumn != expected) {
            Log.e(TAG, "長度不符（預期 $expected，fstat $viaFd，SIZE 欄位 $viaColumn）")
        }
        return viaColumn == expected
    }

    private fun queryLength(uri: android.net.Uri): Long = try {
        context.contentResolver.query(uri, arrayOf(MediaStore.Audio.Media.SIZE), null, null, null)
            ?.use { if (it.moveToFirst()) it.getLong(0) else -1L } ?: -1L
    } catch (e: Exception) { Log.w(TAG, "查詢長度失敗", e); -1L }

    private fun publishLegacy(staged: File): Boolean = try {
        val dir = legacyDir
        if (!dir.exists() && !dir.mkdirs()) false
        else {
            // 暫存 → 驗證長度 → 原子更名，避免留下不完整檔案
            val part = File(dir, staged.name + ".part")
            if (part.exists()) part.delete()
            staged.inputStream().use { i -> part.outputStream().use { i.copyTo(it, 64 * 1024) } }
            if (part.length() != staged.length()) { part.delete(); false }
            else {
                val target = File(dir, staged.name)
                if (target.exists()) target.delete()
                if (!part.renameTo(target)) { part.delete(); false }
                else {
                    try {
                        MediaScannerConnection.scanFile(
                            context, arrayOf(target.absolutePath), arrayOf(MIME), null)
                    } catch (e: Exception) { Log.w(TAG, "MediaScanner 通知失敗", e) }
                    true
                }
            }
        }
    } catch (e: Exception) { Log.e(TAG, "發布失敗: ${staged.name}", e); false }

    override fun list(): List<RecordingEntry> =
        if (useMediaStore) listViaMediaStore() else listLegacy()

    private fun listViaMediaStore(): List<RecordingEntry> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val out = mutableListOf<RecordingEntry>()
        return try {
            val collection = MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            val proj = arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.DATE_MODIFIED)
            // 精確比對而非 LIKE %SUBDIR%——後者會誤抓
            // Music/MySurveillanceAudio、Music/SurveillanceAudio_Test 等其他資料夾，
            // 導致列表混進不屬於本 App 的檔案。
            // MediaStore 的 RELATIVE_PATH 以目錄分隔線結尾，兩種寫法都比對以求保險。
            val relExact = "${Environment.DIRECTORY_MUSIC}/$SUBDIR/"
            context.contentResolver.query(collection, proj,
                "${MediaStore.Audio.Media.RELATIVE_PATH} = ? OR ${MediaStore.Audio.Media.RELATIVE_PATH} = ?",
                arrayOf(relExact, relExact.trimEnd('/')),
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC")?.use { c ->
                while (c.moveToNext()) {
                    val name = c.getString(1) ?: continue
                    if (!name.endsWith(".aac")) continue
                    out.add(RecordingEntry(
                        name = name,
                        sizeBytes = c.getLong(2),
                        lastModified = c.getLong(3) * 1000L,  // DATE_MODIFIED 單位為秒
                        uri = ContentUris.withAppendedId(collection, c.getLong(0))
                    ))
                }
            }
            out
        } catch (e: Exception) { Log.e(TAG, "列舉失敗", e); emptyList() }
    }

    private fun listLegacy(): List<RecordingEntry> =
        legacyDir.listFiles { _, n -> n.endsWith(".aac") }
            ?.map { RecordingEntry(it.name, it.length(), it.lastModified(), file = it) }
            ?.sortedByDescending { it.lastModified } ?: emptyList()

    override fun delete(entry: RecordingEntry): Boolean = try {
        when {
            entry.uri != null -> context.contentResolver.delete(entry.uri, null, null) > 0
            entry.file != null -> entry.file.delete()
            else -> false
        }
    } catch (e: Exception) { Log.e(TAG, "刪除失敗: ${entry.name}", e); false }

    override fun rename(entry: RecordingEntry, newBaseName: String): RecordingEntry? {
        val target = sanitizeAacName(newBaseName) ?: return null
        if (target == entry.name) return entry
        return try {
            when {
                // MediaStore：直接改 DISPLAY_NAME。若系統為避免碰撞自行加序號，
                // 清單重載時會以真實名稱校正，這裡回傳預期名即可代表成功。
                entry.uri != null -> {
                    val values = ContentValues().apply {
                        put(MediaStore.Audio.Media.DISPLAY_NAME, target)
                    }
                    if (context.contentResolver.update(entry.uri, values, null, null) > 0)
                        entry.copy(name = target) else null
                }
                // 舊版直寫路徑：更名實體檔，並通知 MediaScanner 移除舊索引、建立新索引
                entry.file != null -> {
                    val src = entry.file
                    val dst = File(src.parentFile, target)
                    if (dst.exists()) return null
                    if (!src.renameTo(dst)) return null
                    try {
                        MediaScannerConnection.scanFile(context,
                            arrayOf(src.absolutePath, dst.absolutePath), arrayOf(MIME, MIME), null)
                    } catch (e: Exception) { Log.w(TAG, "MediaScanner 通知失敗", e) }
                    entry.copy(name = dst.name, file = dst, sizeBytes = dst.length(),
                        lastModified = dst.lastModified())
                }
                else -> null
            }
        } catch (e: Exception) { Log.e(TAG, "更名失敗: ${entry.name}", e); null }
    }

    /** 使用者看得到的位置，保留政策不得自動刪除。 */
    override val userManaged: Boolean = true
}
