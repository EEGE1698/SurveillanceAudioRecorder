package androidx.documentfile.provider
import android.content.Context
import android.net.Uri
abstract class DocumentFile {
    abstract val name: String?
    abstract val uri: Uri
    abstract fun isFile(): Boolean
    abstract fun canWrite(): Boolean
    abstract fun length(): Long
    abstract fun lastModified(): Long
    abstract fun delete(): Boolean
    abstract fun renameTo(displayName: String): Boolean
    abstract fun findFile(displayName: String): DocumentFile?
    abstract fun createFile(mimeType: String, displayName: String): DocumentFile?
    abstract fun listFiles(): Array<DocumentFile>
    companion object {
        fun fromTreeUri(context: Context, treeUri: Uri): DocumentFile? = null
        fun fromSingleUri(context: Context, uri: Uri): DocumentFile? = null
    }
}
