package androidx.preference
import android.content.Context
import android.content.SharedPreferences
import android.os.Bundle
import androidx.fragment.app.Fragment
open class Preference {
    var summary: CharSequence? = null
    var title: CharSequence? = null
    var isVisible: Boolean = true
    var isEnabled: Boolean = true
    fun setOnPreferenceClickListener(listener: OnPreferenceClickListener) {}
    fun setOnPreferenceChangeListener(listener: OnPreferenceChangeListener?) {}
    fun interface OnPreferenceClickListener { fun onPreferenceClick(preference: Preference): Boolean }
    fun interface OnPreferenceChangeListener { fun onPreferenceChange(preference: Preference, newValue: Any?): Boolean }
}
abstract class PreferenceFragmentCompat : Fragment() {
    abstract fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?)
    fun setPreferencesFromResource(preferencesResId: Int, key: String?) {}
    fun <T : Preference> findPreference(key: CharSequence): T? = null
}
object PreferenceManager {
    @JvmStatic
    fun getDefaultSharedPreferences(context: Context): SharedPreferences = throw RuntimeException("stub")
}
