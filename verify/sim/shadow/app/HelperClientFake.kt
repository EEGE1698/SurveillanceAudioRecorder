package com.surveillance.audio.callrec

import android.os.IBinder
import simctl.Sim

/** 測試替身：與真正 HelperClient 同樣的對外形狀，但不碰 Binder。 */
class HelperClient(val listener: Listener) {

    interface Listener {
        fun onFrames(sessionId: Int, lane: Int, ptsUs: Long, data: ByteArray)
        fun onEvent(sessionId: Int, lane: Int, code: Int, msg: String)
        fun onLog(msg: String)
    }

    data class Hello(val protocol: Int, val uid: Int, val pid: Int, val sdk: Int, val device: String)

    @Volatile private var remote: IBinder? = null
    val isAttached: Boolean get() = remote != null

    init { Sim.client = this }

    fun attach(binder: IBinder?) { remote = binder }
    fun detach() { remote = null }

    fun hello(): Hello { Sim.helloThrows?.let { throw it }; return Sim.hello }
    fun install(apkPath: String): Pair<Boolean, String> = Sim.installResult
    fun start(sessionId: Int, originUs: Long, lanes: List<HelperLane>): Pair<Boolean, String> =
        Sim.onStart(sessionId, originUs, lanes)
    fun stop(sessionId: Int) { Sim.onStop(sessionId) }
    fun status(): String = "sim"
}
