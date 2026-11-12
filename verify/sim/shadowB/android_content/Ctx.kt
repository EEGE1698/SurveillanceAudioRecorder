@file:Suppress("unused", "UNUSED_PARAMETER")
package android.content

import android.content.pm.PackageManager
import android.content.res.AssetManager

/**
 * 模擬 B 用的 Context 替身：只含 CallCaptureService 會呼叫的成員（套件管理員、assets、套件名稱）。
 * android.jar 裡的 Context 是空殼（呼叫就丟 "Stub!"），而且要實作的抽象成員有幾百個。
 * 位元碼簽章與 android.jar 相同，所以對著 android.jar 編好的 App 類別可以直接使用。
 */
abstract class Context {
    abstract fun getPackageManager(): PackageManager
    abstract fun getAssets(): AssetManager
    abstract fun getPackageName(): String
}
