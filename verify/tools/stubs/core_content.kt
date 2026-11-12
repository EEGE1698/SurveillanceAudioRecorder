package androidx.core.content
import android.content.Context
import android.net.Uri
import java.io.File
object ContextCompat {
    fun checkSelfPermission(context: Context, permission: String): Int = 0
    fun getColor(context: Context, id: Int): Int = 0
}
object FileProvider {
    fun getUriForFile(context: Context, authority: String, file: File): Uri = throw RuntimeException("stub")
}
