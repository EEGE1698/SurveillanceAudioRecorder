package com.surveillance.audio.callrec

import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.Process

/**
 * App 端的 helper 客戶端：對 UserService 的 Binder 發交易，並提供接收 PCM 的 sink Binder。
 *
 * 所有「對 helper 的同步交易」都會阻塞到對方回覆，只能在背景執行緒呼叫（控制器執行緒），
 * 不可在主執行緒。sink 的回呼來自 Binder 執行緒，處理必須很快（只做複製／入隊）。
 *
 * sink 只接受 shell（2000）、root（0）或自己的 uid 的呼叫：Binder 物件本來就只交給 helper，
 * 這是縱深防禦，避免其他程序若猜到介面就能往錄音裡塞資料。
 */
class HelperClient(private val listener: Listener) {

    interface Listener {
        /** data 為單聲道 48kHz s16le，已複製，可保留。 */
        fun onFrames(sessionId: Int, lane: Int, ptsUs: Long, data: ByteArray)
        fun onEvent(sessionId: Int, lane: Int, code: Int, msg: String)
        fun onLog(msg: String)
    }

    data class Hello(val protocol: Int, val uid: Int, val pid: Int, val sdk: Int, val device: String)

    @Volatile private var remote: IBinder? = null

    val isAttached: Boolean get() = remote?.let { try { it.pingBinder() } catch (_: Throwable) { false } } ?: false

    fun attach(binder: IBinder?) { remote = binder }
    fun detach() { remote = null }

    private val sink = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code < IBinder.FIRST_CALL_TRANSACTION || code > HelperProtocol.S_LOG) {
                return super.onTransact(code, data, reply, flags)
            }
            val uid = Binder.getCallingUid()
            if (uid != 2000 && uid != 0 && uid != Process.myUid()) return true   // 靜默丟棄
            try {
                data.enforceInterface(HelperProtocol.SINK_DESCRIPTOR)
                when (code) {
                    HelperProtocol.S_FRAMES -> {
                        val sid = data.readInt(); val lane = data.readInt(); val pts = data.readLong()
                        val bytes = data.createByteArray()
                        if (bytes != null && bytes.isNotEmpty()) listener.onFrames(sid, lane, pts, bytes)
                    }
                    HelperProtocol.S_EVENT -> {
                        val sid = data.readInt(); val lane = data.readInt(); val ev = data.readInt()
                        val msg = data.readString() ?: ""
                        listener.onEvent(sid, lane, ev, msg)
                    }
                    HelperProtocol.S_LOG -> listener.onLog(data.readString() ?: "")
                }
            } catch (_: Throwable) {
                // sink 的例外不能往 Binder 執行緒外傳：丟掉這筆即可
            }
            return true
        }
    }

    private inline fun <T> call(code: Int, write: (Parcel) -> Unit, read: (Parcel) -> T): T {
        val b = remote ?: throw IllegalStateException("helper 尚未連線")
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(HelperProtocol.DESCRIPTOR)
            write(data)
            b.transact(code, data, reply, 0)
            reply.readException()
            return read(reply)
        } finally {
            data.recycle()
            reply.recycle()
        }
    }

    fun hello(): Hello = call(HelperProtocol.T_HELLO,
        { it.writeInt(HelperProtocol.PROTOCOL_VERSION) },
        { Hello(it.readInt(), it.readInt(), it.readInt(), it.readInt(), it.readString() ?: "") })

    /** @return (成功, 說明) */
    fun install(apkPath: String): Pair<Boolean, String> = call(HelperProtocol.T_INSTALL,
        { it.writeString(apkPath) },
        { val ok = it.readInt() != 0; val msg = it.readString() ?: ""; it.readString(); ok to msg })

    /** @return (成功, 說明) */
    fun start(sessionId: Int, originUs: Long, lanes: List<HelperLane>): Pair<Boolean, String> =
        call(HelperProtocol.T_START,
            { p ->
                p.writeStrongBinder(sink)
                p.writeInt(sessionId)
                p.writeLong(originUs)
                p.writeInt(lanes.size)
                for (l in lanes) { p.writeString(l.source); p.writeInt(if (l.dup) 1 else 0) }
            },
            { val ok = it.readInt() != 0; val msg = it.readString() ?: ""; ok to msg })

    fun stop(sessionId: Int) {
        try { call(HelperProtocol.T_STOP, { it.writeInt(sessionId) }, { it.readInt() }) } catch (_: Throwable) {}
    }

    fun status(): String = try { call(HelperProtocol.T_STATUS, { }, { it.readString() ?: "" }) }
        catch (t: Throwable) { "（無法取得 helper 狀態：$t）" }
}
