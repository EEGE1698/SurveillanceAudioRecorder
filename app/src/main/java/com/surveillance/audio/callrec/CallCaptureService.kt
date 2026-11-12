package com.surveillance.audio.callrec

import android.content.Context
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Binder
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.Process
import android.os.RemoteException
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest
import java.util.zip.ZipFile

/**
 * 以 shell 身分（uid 2000）執行的 helper 服務，由 Shizuku 的 UserService 機制啟動。
 *
 * ⚠ 這個類別跑在「另一個程序」：不是 App 的程序，沒有 Application、沒有 Activity、
 * Context.registerReceiver／getContentResolver 等多數 API 不能用。所以只用純 Java／Kotlin 標準庫、
 * Binder／Parcel、LocalSocket 與 ProcessBuilder。不要在這裡引用 App 其他類別（SettingsManager 等）。
 *
 * Shizuku 以反射建立：先找 (Context) 建構式，沒有再用無參數建構式。兩個都提供。
 * 此類別不得混淆（已 minifyEnabled=false；若日後開啟混淆，需 keep 此類別與兩個建構式）。
 *
 * 做的事：
 *  1. T_INSTALL：把 assets 內的 scrcpy-server.jar 解到 /data/local/tmp，驗證 SHA-256。
 *  2. T_START：依通道規格啟動 scrcpy-server 子程序（每條通道一個），解析串流後以 oneway 交易
 *     把單聲道 PCM＋PTS 送回 App 提供的 sink Binder。
 *  3. T_STOP／App 死亡／T_DESTROY：結束所有子程序。絕不留下仍在收音的孤兒程序。
 */
class CallCaptureService : Binder {

    private var appContext: Context? = null

    constructor() : super()
    constructor(context: Context) : super() { appContext = context }

    private class Session(
        val id: Int,
        val sink: IBinder,
        val runners: List<LaneRunner>,
        val death: IBinder.DeathRecipient
    )

    private val lock = Any()
    @Volatile private var session: Session? = null
    private var ownerUid = -1
    private var jarPath: String? = null
    private val ring = ArrayDeque<String>()
    private val rnd = java.util.Random()

    private fun log(msg: String) {
        Log.i(TAG, msg)
        synchronized(ring) {
            ring.addLast(msg.take(300))
            while (ring.size > 80) ring.removeFirst()
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == HelperProtocol.T_DESTROY) {
            try { shutdown("destroy") } catch (_: Throwable) {}
            System.exit(0)
            return true
        }
        if (code < IBinder.FIRST_CALL_TRANSACTION || code > HelperProtocol.T_STATUS) {
            return super.onTransact(code, data, reply, flags)
        }
        try {
            data.enforceInterface(HelperProtocol.DESCRIPTOR)
            val uid = Binder.getCallingUid()
            if (code == HelperProtocol.T_HELLO) {
                if (ownerUid == -1) ownerUid = uid
            }
            if (ownerUid != -1 && uid != ownerUid) {
                reply?.writeException(SecurityException("呼叫端 uid 不符"))
                return true
            }
            when (code) {
                HelperProtocol.T_HELLO -> {
                    data.readInt()   // clientProtocol：目前只做記錄用途
                    reply?.writeNoException()
                    reply?.writeInt(HelperProtocol.PROTOCOL_VERSION)
                    reply?.writeInt(Process.myUid())
                    reply?.writeInt(Process.myPid())
                    reply?.writeInt(Build.VERSION.SDK_INT)
                    reply?.writeString(Build.MANUFACTURER + " " + Build.MODEL)
                }
                HelperProtocol.T_INSTALL -> {
                    val apk = data.readString()
                    val r = install(apk)
                    reply?.writeNoException()
                    reply?.writeInt(if (r.first != null) 1 else 0)
                    reply?.writeString(r.second)
                    reply?.writeString(r.first ?: "")
                }
                HelperProtocol.T_START -> {
                    val sink = data.readStrongBinder()
                    val sid = data.readInt()
                    val origin = data.readLong()
                    val n = data.readInt()
                    val lanes = ArrayList<HelperLane>()
                    for (i in 0 until n.coerceIn(0, MAX_LANES)) {
                        val src = data.readString()
                        val dup = data.readInt() != 0
                        if (!Scrcpy.isKnownSource(src)) {
                            reply?.writeNoException(); reply?.writeInt(0); reply?.writeString("不認得的來源: $src")
                            return true
                        }
                        lanes.add(HelperLane(src!!, dup))
                    }
                    val err = if (sink == null) "sink 為空" else if (lanes.isEmpty()) "沒有通道" else start(sink, sid, origin, lanes)
                    reply?.writeNoException()
                    reply?.writeInt(if (err == null) 1 else 0)
                    reply?.writeString(err ?: "ok")
                }
                HelperProtocol.T_STOP -> {
                    val sid = data.readInt()
                    synchronized(lock) {
                        val s = session
                        if (s != null && (sid == s.id || sid == 0)) stopLocked("App 要求停止")
                    }
                    reply?.writeNoException()
                    reply?.writeInt(1)
                }
                HelperProtocol.T_STATUS -> {
                    reply?.writeNoException()
                    reply?.writeString(status())
                }
            }
            return true
        } catch (t: Throwable) {
            log("交易 $code 例外: $t")
            try { reply?.writeException(RuntimeException(t.toString())) } catch (_: Throwable) {}
            return true
        }
    }

    // ───────────────────────── 安裝 jar ─────────────────────────

    /** @return (jar 路徑 or null, 說明) */
    private fun install(apkPath: String?): Pair<String?, String> {
        val dir = File(HelperProtocol.JAR_DIR)
        val dest = File(dir, HelperProtocol.jarFileName())
        try {
            if (jarOk(dest)) { jarPath = dest.absolutePath; return dest.absolutePath to "已就緒（沿用既有檔案）" }
            val tmp = File(dir, HelperProtocol.jarFileName() + ".part")
            var how = ""
            var copied = false
            if (!apkPath.isNullOrEmpty()) {
                try {
                    ZipFile(apkPath).use { zf ->
                        val e = zf.getEntry("assets/" + Scrcpy.JAR_ASSET)
                        if (e != null) { zf.getInputStream(e).use { copyTo(it, tmp) }; copied = true; how = "APK" }
                    }
                } catch (t: Throwable) { log("從 APK 取出失敗: $t") }
            }
            if (!copied) {
                val ctx = appContext
                if (ctx != null) {
                    try { ctx.assets.open(Scrcpy.JAR_ASSET).use { copyTo(it, tmp) }; copied = true; how = "assets" }
                    catch (t: Throwable) { log("從 assets 取出失敗: $t") }
                }
            }
            if (!copied) return null to "找不到 scrcpy-server.jar（APK 路徑=$apkPath）"
            if (!jarOk(tmp)) { tmp.delete(); return null to "scrcpy-server.jar 雜湊不符，已拒絕使用" }
            tmp.setReadable(true, false)
            if (dest.exists()) dest.delete()
            if (!tmp.renameTo(dest)) return null to "無法寫入 ${dest.absolutePath}"
            dest.setReadable(true, false)
            jarPath = dest.absolutePath
            return dest.absolutePath to "已安裝（來源 $how）"
        } catch (t: Throwable) {
            return null to "安裝例外: $t"
        }
    }

    private fun copyTo(input: InputStream, dest: File) {
        FileOutputStream(dest).use { out ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
    }

    private fun jarOk(f: File): Boolean {
        if (!f.isFile || f.length() != Scrcpy.JAR_SIZE) return false
        return try { sha256(f).equals(Scrcpy.JAR_SHA256, ignoreCase = true) } catch (_: Throwable) { false }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(32 * 1024)
            while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val sb = StringBuilder()
        for (b in md.digest()) sb.append(String.format("%02x", b))
        return sb.toString()
    }

    // ───────────────────────── 工作階段 ─────────────────────────

    /** @return 錯誤訊息；null 表示成功。 */
    private fun start(sink: IBinder, sid: Int, originUs: Long, lanes: List<HelperLane>): String? {
        synchronized(lock) {
            stopLocked("新工作階段取代舊的")
            val jar = jarPath?.takeIf { jarOk(File(it)) }
                ?: return "jar 尚未安裝或已失效，請先執行安裝"
            val death = IBinder.DeathRecipient {
                log("App 端 Binder 已死，結束工作階段")
                Thread({ synchronized(lock) { stopLocked("App 已結束") } }, "callrec-death").start()
            }
            try { sink.linkToDeath(death, 0) } catch (e: RemoteException) { return "sink 已失效" }
            val env = RealEnv(jar)
            val listener = SinkListener(sid, sink)
            val runners = ArrayList<LaneRunner>()
            for ((i, l) in lanes.withIndex()) {
                runners.add(LaneRunner(i, l, newScid(), env, listener))
            }
            session = Session(sid, sink, runners, death)
            log("啟動工作階段 $sid：" + lanes.joinToString(" + ") { it.source + if (it.dup) "(dup)" else "" } +
                " originUs=$originUs")
            runners.forEach { it.start() }
            return null
        }
    }

    private fun newScid(): Int {
        var v = rnd.nextInt() and 0x7fffffff
        if (v == 0) v = 1
        return v
    }

    /** 呼叫端必須持有 lock。 */
    private fun stopLocked(why: String) {
        val s = session ?: return
        session = null
        log("結束工作階段 ${s.id}（$why）")
        try { s.sink.unlinkToDeath(s.death, 0) } catch (_: Throwable) {}
        for (r in s.runners) { try { r.stop() } catch (_: Throwable) {} }
    }

    private fun shutdown(why: String) {
        synchronized(lock) { stopLocked(why) }
    }

    private fun status(): String {
        val sb = StringBuilder()
        sb.append("helper pid=").append(Process.myPid()).append(" uid=").append(Process.myUid())
            .append(" sdk=").append(Build.VERSION.SDK_INT).append('\n')
        sb.append("jar=").append(jarPath ?: "未安裝").append('\n')
        val s = session
        if (s == null) sb.append("工作階段：無\n")
        else {
            sb.append("工作階段 ").append(s.id).append('\n')
            for (r in s.runners) sb.append("  ").append(r.describe()).append('\n')
        }
        sb.append("--- 最近日誌 ---\n")
        synchronized(ring) { for (l in ring) sb.append(l).append('\n') }
        return sb.toString()
    }

    /** 把通道資料交回 App。所有交易都是 oneway：helper 不會被 App 端的處理速度拖住。 */
    private inner class SinkListener(private val sid: Int, private val sink: IBinder) : LaneListener {
        @Volatile private var dead = false
        @Volatile private var dropped = 0L

        override fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int) {
            send(HelperProtocol.S_FRAMES) { p ->
                p.writeInt(sid); p.writeInt(lane); p.writeLong(ptsUs); p.writeByteArray(mono, off, len)
            }
        }

        override fun onEvent(lane: Int, code: Int, msg: String) {
            log("L$lane ${HelperProtocol.eventName(code)} $msg")
            send(HelperProtocol.S_EVENT) { p -> p.writeInt(sid); p.writeInt(lane); p.writeInt(code); p.writeString(msg) }
        }

        override fun onLog(msg: String) {
            log(msg)
            send(HelperProtocol.S_LOG) { p -> p.writeString(msg) }
        }

        private fun send(code: Int, w: (Parcel) -> Unit) {
            if (dead) return
            val p = Parcel.obtain()
            try {
                p.writeInterfaceToken(HelperProtocol.SINK_DESCRIPTOR)
                w(p)
                sink.transact(code, p, null, IBinder.FLAG_ONEWAY)
            } catch (e: DeadObjectException) {
                dead = true
                Thread({ synchronized(lock) { if (session?.sink === sink) stopLocked("sink 已失效") } }, "callrec-sinkdead").start()
            } catch (e: RemoteException) {
                // 交易緩衝區吃緊（TransactionTooLargeException 等）：丟掉這一筆，不結束工作階段
                if (++dropped % 50 == 1L) log("sink 交易失敗（已丟棄 $dropped）: ${e.javaClass.simpleName}")
            } catch (_: Throwable) {
            } finally {
                p.recycle()
            }
        }
    }

    /** 真實環境：ProcessBuilder 啟動 app_process、LocalSocket 連抽象 socket。 */
    private class RealEnv(private val jar: String) : LaneEnv {
        override fun spawn(args: List<String>): ServerProc? {
            return try {
                val bin = if (File("/system/bin/app_process").exists()) "/system/bin/app_process" else "app_process"
                val cmd = ArrayList<String>()
                cmd.add(bin); cmd.add("/"); cmd.add(Scrcpy.SERVER_MAIN_CLASS); cmd.addAll(args)
                val pb = ProcessBuilder(cmd)
                // 必須覆蓋 CLASSPATH：本程序是 Shizuku 以 app_process 啟動的，繼承來的 CLASSPATH 指向 Shizuku 自己的 jar
                pb.environment()["CLASSPATH"] = jar
                pb.redirectErrorStream(true)
                val p = pb.start()
                object : ServerProc {
                    override val stdout: InputStream get() = p.inputStream
                    override fun isAlive(): Boolean = try { p.exitValue(); false } catch (_: IllegalThreadStateException) { true }
                    override fun exitValue(): Int = try { p.exitValue() } catch (_: IllegalThreadStateException) { -1 }
                    override fun destroy() { try { p.destroy() } catch (_: Throwable) {} }
                }
            } catch (t: Throwable) {
                Log.w(TAG, "啟動 scrcpy 子程序失敗", t)
                null
            }
        }

        override fun connect(socketName: String): StreamConn? {
            val s = LocalSocket()
            return try {
                s.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
                object : StreamConn {
                    override val input: InputStream = s.inputStream
                    override fun close() { try { s.close() } catch (_: Throwable) {} }
                }
            } catch (e: IOException) {
                try { s.close() } catch (_: Throwable) {}
                null
            } catch (t: Throwable) {
                try { s.close() } catch (_: Throwable) {}
                null
            }
        }

        override fun nowMs(): Long = System.currentTimeMillis()
        override fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }
    }

    companion object {
        private const val TAG = "CallCaptureService"
        private const val MAX_LANES = 4
    }
}
