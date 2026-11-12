@file:Suppress("unused")
package android.content

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import java.io.File

/** 只含程式實際會呼叫到的成員；由測試的 FakeContext 繼承實作。 */
abstract class Context {
    open fun getApplicationContext(): Context = this
    abstract fun getApplicationInfo(): ApplicationInfo
    abstract fun getFilesDir(): File
    open fun getPackageManager(): PackageManager? = null
    abstract fun getPackageName(): String
    abstract fun getSharedPreferences(name: String, mode: Int): SharedPreferences
    abstract fun getSystemService(name: String): Any?
}
