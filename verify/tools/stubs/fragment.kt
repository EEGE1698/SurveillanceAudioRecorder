package androidx.fragment.app
import android.content.Context
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
open class Fragment {
    val activity: android.app.Activity? = null
    val view: android.view.View? = null
    val isAdded: Boolean = true
    val context: Context? = null
    fun startActivity(intent: android.content.Intent) {}
    open fun onResume() {}
    fun requireContext(): Context = throw RuntimeException("stub")
    fun <I, O> registerForActivityResult(
        contract: ActivityResultContract<I, O>, callback: (O) -> Unit
    ): ActivityResultLauncher<I> = ActivityResultLauncher()
}
class FragmentTransaction {
    fun replace(containerViewId: Int, fragment: Fragment): FragmentTransaction = this
    fun commit(): Int = 0
}
class FragmentManager {
    fun beginTransaction(): FragmentTransaction = FragmentTransaction()
}
