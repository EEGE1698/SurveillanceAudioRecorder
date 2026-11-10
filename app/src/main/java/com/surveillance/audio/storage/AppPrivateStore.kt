package com.surveillance.audio.storage

import android.content.Context
import java.io.File

/**
 * App 私有目錄（預設）。
 * 免任何權限、永遠可寫，但位於 /Android/data/<套件名>/，
 * Android 11 起檔案總管無法進入，其他 App 也讀不到。
 *
 * 此實作的 publish() 是 no-op——錄音本來就寫在這裡，不需要搬移。
 */
class AppPrivateStore(private val context: Context) : RecordingStore {

    val dir: File
        get() = (context.getExternalFilesDir("recordings") ?: File(context.filesDir, "recordings"))
            .apply { if (!exists()) mkdirs() }

    override fun describe(): String = dir.absolutePath

    override fun isAvailable(): Boolean = dir.exists() || dir.mkdirs()

    /** 錄音即寫在此處，無需搬移。 */
    override fun publish(staged: File): Boolean = true

    override fun list(): List<RecordingEntry> =
        dir.listFiles { _, n -> n.endsWith(".aac") }
            ?.map { RecordingEntry(it.name, it.length(), it.lastModified(), file = it) }
            ?.sortedByDescending { it.lastModified } ?: emptyList()

    override fun delete(entry: RecordingEntry): Boolean = entry.file?.delete() ?: false

    override fun rename(entry: RecordingEntry, newBaseName: String): RecordingEntry? {
        val src = entry.file ?: return null
        if (!src.exists()) return null
        val target = sanitizeAacName(newBaseName) ?: return null
        val dst = File(src.parentFile, target)
        if (dst.name == src.name) return entry          // 沒有變更
        if (dst.exists()) return null                   // 同名碰撞
        if (!src.renameTo(dst)) return null
        return RecordingEntry(dst.name, dst.length(), dst.lastModified(), file = dst)
    }

    /** App 私有區由本程式管理，保留政策可作用。 */
    override val userManaged: Boolean = false
}
