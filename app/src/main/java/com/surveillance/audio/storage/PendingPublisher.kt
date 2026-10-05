package com.surveillance.audio.storage

import android.content.Context
import java.io.File

/**
 * 發布重試的入口。實際工作一律交給 PublishQueue 的單一執行緒，
 * 確保同一檔案不會被重試掃描與正常收尾同時處理。
 */
object PendingPublisher {

    fun pendingCount(context: Context): Int = RecordingLedger.publishPendingPaths(context).size

    /** 把所有待發布檔排入佇列重試。可在任何執行緒呼叫（只做排程，不做 I/O）。 */
    fun retryAll(context: Context): Int {
        val paths = RecordingLedger.publishPendingPaths(context)
        paths.forEach { PublishQueue.submitRetry(context, File(it)) }
        return paths.size
    }
}
