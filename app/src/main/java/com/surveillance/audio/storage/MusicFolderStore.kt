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
        val relPath = Environment.DIRECTORY_MUSIC + File.separator + SUBDIR
        var uri: android.net.Uri? = null
        return try {
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, staged.name)
                put(MediaStore.Audio.Media.MIME_TYPE, MIME)
                put(MediaStore.Audio.Media.RELATIVE_PATH, relPath)
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            uri = resolver.insert(collection, values) ?: return false
            resolver.openOutputStream(uri)?.use { out ->
                staged.inputStream().use { it.copyTo(out, 64 * 1024) }
            } ?: return false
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
            context.contentResolver.query(collection, proj,
                "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?",
                arrayOf("%$SUBDIR%"), "${MediaStore.Audio.Media.DATE_MODIFIED} DESC")?.use { c ->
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

    /** 使用者看得到的位置，保留政策不得自動刪除。 */
    override val userManaged: Boolean = true
}
