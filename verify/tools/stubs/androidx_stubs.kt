// ─────────────────────────────────────────────────────────────────────────
// 編譯驗證用 androidx / material / work / nanohttpd 樁。
// 僅提供本專案實際參照到的型別與成員，供 kotlinc 解析；不產生可執行行為。
// kotlinx.coroutines 用發行版內附的真實 jar，不在此樁。
// ─────────────────────────────────────────────────────────────────────────

// ===== androidx.core.app =====
package androidx.core.app
import android.app.Activity
import android.app.Notification
import android.app.PendingIntent
import android.content.Context
class NotificationCompat {
    class Builder(context: Context, channelId: String) {
        fun setContentTitle(t: CharSequence?): Builder = this
        fun setContentText(t: CharSequence?): Builder = this
        fun setSmallIcon(i: Int): Builder = this
        fun setContentIntent(pi: PendingIntent?): Builder = this
        fun addAction(icon: Int, title: CharSequence?, intent: PendingIntent?): Builder = this
        fun setOngoing(b: Boolean): Builder = this
        fun setCategory(c: String?): Builder = this
        fun setAutoCancel(b: Boolean): Builder = this
        fun setForegroundServiceBehavior(b: Int): Builder = this
        fun setUsesChronometer(b: Boolean): Builder = this
        fun setWhen(w: Long): Builder = this
        fun setOnlyAlertOnce(b: Boolean): Builder = this
        fun setStyle(s: Style?): Builder = this
        fun setPriority(p: Int): Builder = this
        fun build(): Notification = throw RuntimeException("stub")
    }
    abstract class Style
    class BigTextStyle : Style() {
        fun bigText(t: CharSequence?): BigTextStyle = this
    }
    companion object {
        const val FOREGROUND_SERVICE_IMMEDIATE: Int = 1
        const val CATEGORY_SERVICE: String = "service"
        const val PRIORITY_LOW: Int = -1
    }
}
object ActivityCompat {
    fun requestPermissions(activity: Activity, permissions: Array<String>, requestCode: Int) {}
}
