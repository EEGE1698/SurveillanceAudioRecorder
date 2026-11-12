package android.util

import java.util.concurrent.CopyOnWriteArrayList

/** JVM 版 Log：收集到清單，不印出（需要時由測試取用）。 */
object Log {
    @JvmField val lines = CopyOnWriteArrayList<String>()
    @JvmField var echo = false
    private fun add(level: String, tag: String?, msg: String?, tr: Throwable? = null) {
        val s = "$level/$tag: $msg" + (if (tr != null) " [$tr]" else "")
        lines.add(s)
        if (echo) System.err.println(s)
    }
    @JvmStatic fun v(tag: String?, msg: String?): Int { add("V", tag, msg); return 0 }
    @JvmStatic fun d(tag: String?, msg: String?): Int { add("D", tag, msg); return 0 }
    @JvmStatic fun i(tag: String?, msg: String?): Int { add("I", tag, msg); return 0 }
    @JvmStatic fun w(tag: String?, msg: String?): Int { add("W", tag, msg); return 0 }
    @JvmStatic fun w(tag: String?, msg: String?, tr: Throwable?): Int { add("W", tag, msg, tr); return 0 }
    @JvmStatic fun w(tag: String?, tr: Throwable?): Int { add("W", tag, "", tr); return 0 }
    @JvmStatic fun e(tag: String?, msg: String?): Int { add("E", tag, msg); return 0 }
    @JvmStatic fun e(tag: String?, msg: String?, tr: Throwable?): Int { add("E", tag, msg, tr); return 0 }
}
