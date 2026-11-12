package com.surveillance.audio.callrec

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 通話錄音的診斷日誌（純 Kotlin）。
 *
 * 目的：這個功能從未在真機上跑過，各機型 HAL、Shizuku 狀態、Android 版本差異很大，
 * 「第一次在使用者手機上不能用」是預期內的事。要能快速修，需要知道每一步發生了什麼——
 * 但使用者不可能去接 logcat。所以把關鍵事件留在記憶體環形緩衝（並可落盤），
 * 設定頁一鍵複製／分享整份報告。
 *
 * 內容只含技術狀態，不含通話內容與電話號碼。
 */
object DiagLog {
    private const val MAX_LINES = 400
    private const val MAX_LINE_CHARS = 320

    private val lines = ArrayDeque<String>()
    private val fmt = ThreadLocal<SimpleDateFormat>()

    /** 每寫一行就呼叫（Android 端用來落盤）。須自行處理例外。 */
    @Volatile
    var persist: ((String) -> Unit)? = null

    private fun stamp(t: Long): String {
        var f = fmt.get()
        if (f == null) { f = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US); fmt.set(f) }
        return f!!.format(Date(t))
    }

    fun log(tag: String, msg: String, now: Long = System.currentTimeMillis()) {
        val line = (stamp(now) + " [" + tag + "] " + msg).let {
            if (it.length > MAX_LINE_CHARS) it.substring(0, MAX_LINE_CHARS) + "…" else it
        }
        synchronized(lines) {
            lines.addLast(line)
            while (lines.size > MAX_LINES) lines.removeFirst()
        }
        try { persist?.invoke(line) } catch (_: Throwable) {}
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() = synchronized(lines) { lines.clear() }

    /** 載入先前落盤的內容（程序重啟後保留歷史）。 */
    fun preload(old: List<String>) = synchronized(lines) {
        lines.clear()
        old.takeLast(MAX_LINES).forEach { lines.addLast(it) }
    }
}

/** 診斷報告組裝。各區塊由呼叫端提供，這裡只負責排版。 */
object DiagReport {
    fun build(env: List<Pair<String, String>>, sections: List<Pair<String, String>>, log: List<String>): String {
        val sb = StringBuilder()
        sb.append("=== 通話錄音診斷報告 ===\n")
        for ((k, v) in env) sb.append(k).append(": ").append(v).append('\n')
        for ((title, body) in sections) {
            sb.append("\n--- ").append(title).append(" ---\n").append(body.trimEnd()).append('\n')
        }
        sb.append("\n--- 事件紀錄（最近 ").append(log.size).append(" 筆）---\n")
        for (l in log) sb.append(l).append('\n')
        return sb.toString()
    }
}
