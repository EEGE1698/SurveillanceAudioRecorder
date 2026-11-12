package androidx.appcompat.app
import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.view.View
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContract
import androidx.fragment.app.FragmentManager
open class AppCompatActivity : Activity() {
    val supportFragmentManager: FragmentManager = FragmentManager()
    fun <I, O> registerForActivityResult(
        contract: ActivityResultContract<I, O>, callback: (O) -> Unit
    ): ActivityResultLauncher<I> = ActivityResultLauncher()
    open fun onSupportNavigateUp(): Boolean = true
}
class AlertDialog {
    val window: android.view.Window? = null
    fun show() {}
    fun dismiss() {}
    class Builder(context: Context) {
        fun setTitle(title: CharSequence?): Builder = this
        fun setMessage(message: CharSequence?): Builder = this
        fun setView(view: View?): Builder = this
        fun setPositiveButton(text: CharSequence?, listener: DialogInterface.OnClickListener?): Builder = this
        fun setNegativeButton(text: CharSequence?, listener: DialogInterface.OnClickListener?): Builder = this
        fun setNeutralButton(text: CharSequence?, listener: DialogInterface.OnClickListener?): Builder = this
        fun setItems(items: Array<CharSequence>, listener: DialogInterface.OnClickListener?): Builder = this
        fun setCancelable(flag: Boolean): Builder = this
        fun setOnDismissListener(listener: DialogInterface.OnDismissListener?): Builder = this
        fun create(): AlertDialog = AlertDialog()
        fun show(): AlertDialog = AlertDialog()
    }
}
