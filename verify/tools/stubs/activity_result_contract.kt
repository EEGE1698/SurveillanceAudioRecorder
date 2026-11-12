package androidx.activity.result.contract
import android.net.Uri
abstract class ActivityResultContract<I, O>
object ActivityResultContracts {
    class OpenDocumentTree : ActivityResultContract<Uri?, Uri?>()
}
