// 只供「型別檢查」用的 Shizuku API 替身。簽名逐一對照 Shizuku-API 13.1.5 原始碼
// （api/src/main/java/rikka/shizuku/Shizuku.java）。真實函式庫的靜態方法與這裡的 object 成員
// 呼叫語法相同；監聽介面在程式碼中一律以 object : 匿名物件實作，兩邊都能編譯。
package rikka.shizuku

import android.content.ComponentName
import android.content.ServiceConnection

object Shizuku {
    interface OnBinderReceivedListener { fun onBinderReceived() }
    interface OnBinderDeadListener { fun onBinderDead() }
    interface OnRequestPermissionResultListener { fun onRequestPermissionResult(requestCode: Int, grantResult: Int) }

    fun addBinderReceivedListener(listener: OnBinderReceivedListener) {}
    fun addBinderReceivedListenerSticky(listener: OnBinderReceivedListener) {}
    fun removeBinderReceivedListener(listener: OnBinderReceivedListener): Boolean = true
    fun addBinderDeadListener(listener: OnBinderDeadListener) {}
    fun removeBinderDeadListener(listener: OnBinderDeadListener): Boolean = true
    fun addRequestPermissionResultListener(listener: OnRequestPermissionResultListener) {}
    fun removeRequestPermissionResultListener(listener: OnRequestPermissionResultListener): Boolean = true

    fun pingBinder(): Boolean = false
    fun getVersion(): Int = 0
    fun getUid(): Int = 0
    fun isPreV11(): Boolean = false
    fun checkSelfPermission(): Int = 0
    fun requestPermission(requestCode: Int) {}
    fun shouldShowRequestPermissionRationale(): Boolean = false

    fun bindUserService(args: UserServiceArgs, conn: ServiceConnection) {}
    fun unbindUserService(args: UserServiceArgs, conn: ServiceConnection?, remove: Boolean) {}
    fun peekUserService(args: UserServiceArgs, conn: ServiceConnection): Int = -1

    class UserServiceArgs(val componentName: ComponentName) {
        fun daemon(daemon: Boolean): UserServiceArgs = this
        fun tag(tag: String): UserServiceArgs = this
        fun version(versionCode: Int): UserServiceArgs = this
        fun debuggable(debuggable: Boolean): UserServiceArgs = this
        fun processNameSuffix(processNameSuffix: String): UserServiceArgs = this
    }
}
