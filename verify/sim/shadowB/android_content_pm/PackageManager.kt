@file:Suppress("unused", "UNUSED_PARAMETER")
package android.content.pm

/** 測試用：uid 對應的套件名稱由測試決定（回 null＝查不到）。 */
open class PackageManager {
    open fun getPackagesForUid(uid: Int): Array<String>? = null
}
