package com.surveillance.audio.callrec

import android.content.Context
import android.os.IBinder
import simctl.Sim

class ShizukuBridge(context: Context) {

    enum class State(val label: String) {
        UNSUPPORTED("系統版本不支援（需 Android 11 以上）"),
        NOT_INSTALLED("尚未安裝 Shizuku"),
        NOT_RUNNING("Shizuku 已安裝但尚未啟動"),
        TOO_OLD("Shizuku 版本過舊，請更新"),
        NEED_PERMISSION("尚未授權本 App 使用 Shizuku"),
        DENIED("已拒絕授權（請到 Shizuku 管理員中允許）"),
        READY("可用"),
        ERROR("Shizuku 狀態檢查失敗")
    }

    interface Callbacks {
        fun onConnected(binder: IBinder)
        fun onDisconnected()
    }

    @Volatile var callbacks: Callbacks? = null
    @Volatile var binder: IBinder? = null
        private set
    @Volatile var lastError: String? = null
        private set

    init { Sim.bridge = this; Sim.bridgeCreated++ }

    fun state(): State = Sim.shizukuState
    fun bind() { Sim.bindCalls++ }
    fun awaitBinder(timeoutMs: Long): IBinder? {
        val d = Sim.bindDelayMs
        if (d > 0) try { Thread.sleep(minOf(d, timeoutMs)) } catch (_: InterruptedException) {}
        return if (Sim.bindOk && (d <= timeoutMs)) { binder = Sim.dummyBinder; Sim.dummyBinder }
        else { lastError = "sim: 連線逾時"; null }
    }
    fun release() { Sim.bridgeReleased++; binder = null }

    companion object { const val MANAGER_PACKAGE = "moe.shizuku.privileged.api" }
}
