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
    // 真實的 androidx.appcompat.app.AlertDialog 是 AppCompatDialog 的子類並實作 DialogInterface，
    // 常數 BUTTON_* 由 DialogInterface 繼承；getButton 回傳平台型別（可能為 null）。
    companion object {
        const val BUTTON_POSITIVE = DialogInterface.BUTTON_POSITIVE
        const val BUTTON_NEGATIVE = DialogInterface.BUTTON_NEGATIVE
        const val BUTTON_NEUTRAL = DialogInterface.BUTTON_NEUTRAL
    }
    val window: android.view.Window? = null
    fun show() {}
    fun dismiss() {}
    fun getButton(whichButton: Int): android.widget.Button? = null
    class Builder(context: Context) {
        fun setTitle(title: CharSequence?): Builder = this
        fun setMessage(message: CharSequence?): Builder = this
        fun setView(view: View?): Builder = this
        fun setPositiveButton(text: CharSequence?, listener: DialogInterface.OnClickListener?): Builder = this
        fun setNegativeButton(text: CharSequence?, listener: DialogInterface.OnClickListener?): Builder = this
        fun setNeutralButton(text: CharSequence?, listener: DialogInterface.OnClickListener?): Builder = this
        fun setItems(items: Array<out CharSequence>, listener: DialogInterface.OnClickListener?): Builder = this
        fun setSingleChoiceItems(items: Array<out CharSequence>, checkedItem: Int, listener: DialogInterface.OnClickListener?): Builder = this
        fun setCancelable(flag: Boolean): Builder = this
        fun setOnDismissListener(listener: DialogInterface.OnDismissListener?): Builder = this
        fun create(): AlertDialog = AlertDialog()
        fun show(): AlertDialog = AlertDialog()
    }
}
