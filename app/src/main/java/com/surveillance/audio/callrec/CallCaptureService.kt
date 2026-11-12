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
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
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
    /** 第一個通過檢查的 HELLO 的 uid；之後只有它能呼叫（見 [HelperAuth]）。 */
    @Volatile private var ownerUid = -1
    private val ownerLock = Any()
    private var jarPath: String? = null
    /** 最近一次 T_INSTALL 給的（通過檢查的）APK 路徑；jar 被清掉時用它自己補回來。 */
    @Volatile private var lastApkPath: String? = null
    private val jarStore = JarStore(File(HelperProtocol.JAR_DIR), HelperProtocol.jarFileName(),
        Scrcpy.JAR_SIZE, Scrcpy.JAR_SHA256) { msg -> log(msg) }
    private val ring = ArrayDeque<String>()
    /** scid 是抽象 socket 名稱的一部分，要不可預測：不用 java.util.Random（可由少量輸出推回內部狀態）。 */
    private val rnd = java.security.SecureRandom()

    private fun log(msg: String) {
        Log.i(TAG, msg)
        synchronized(ring) {
            ring.addLast(msg.take(300))
            while (ring.size > 80) ring.removeFirst()
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == HelperProtocol.T_DESTROY) {
            // Shizuku 伺服端結束使用者服務時送來。這筆交易不帶介面描述子（Shizuku 自己送的），
            // 所以不能比照其他交易 enforceInterface，改驗呼叫端 uid。
            // 舊版完全不驗：任何拿得到這個 Binder 的程序都能讓 helper（System.exit）結束，
            // 通話錄到一半就沒了。
            // 信任：helper 自己的 uid（Shizuku 伺服端是它的父程序，uid 相同）、系統層級 uid（< 10000：
            // root／system／shell，伺服端不論以 adb 或 root 啟動都落在這裡，且本來就能殺掉這個程序）、
            // 以及已握手的 App。其餘一般 App 的 uid 一律忽略。
            val uid = Binder.getCallingUid()
            if (!HelperAuth.destroyAllowed(uid, Process.myUid(), ownerUid)) {
                log("忽略不受信任的 T_DESTROY（uid=$uid）")
                try { reply?.writeException(SecurityException("呼叫端 uid 不符")) } catch (_: Throwable) {}
                return true
            }
            // 先把子程序收乾淨（LaneRunner.stop 會確認它們真的結束），再清掉 jar，最後才結束自己：
            // System.exit 不會等任何執行緒，順序反了就會留下還在收音的孤兒程序。
            try { shutdown("destroy") } catch (_: Throwable) {}
            try { jarStore.remove() } catch (_: Throwable) {}
            System.exit(0)
            return true
        }
        if (code < IBinder.FIRST_CALL_TRANSACTION || code > HelperProtocol.T_STATUS) {
            return super.onTransact(code, data, reply, flags)
        }
        try {
            data.enforceInterface(HelperProtocol.DESCRIPTOR)
            val uid = Binder.getCallingUid()
            if (code == HelperProtocol.T_HELLO && ownerUid == -1) {
                // 還沒有主人：第一個 HELLO 要過關才能當主人。舊版誰先握手誰就是主人，
                // 而且握手之前 INSTALL／START／STOP／STATUS 誰呼叫都收。
                val why = HelperAuth.rejectNewOwner(uid, packagesOf(uid), expectedPackages())
                if (why != null) {
                    log("拒絕握手：$why")
                    reply?.writeException(SecurityException("呼叫端不符"))
                    return true
                }
                synchronized(ownerLock) { if (ownerUid == -1) ownerUid = uid }
            }
            val denied = HelperAuth.checkCall(code, uid, ownerUid)
            if (denied != null) {
                if (ownerUid == -1) log("拒絕交易 $code（uid=$uid）：$denied")
                reply?.writeException(SecurityException(denied))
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
            // Parcel.writeException 只支援 SecurityException、IllegalArgumentException、IllegalStateException 等幾種型別；
            // 其他型別（包括一般的 RuntimeException）會「先寫出 0（＝沒有例外）再把例外丟出去」，
            // 回覆裡只剩一個 0：客戶端當成沒有例外，讀到全零的內容（hello 被誤判成「版本不符」並解除綁定，
            // install／start 變成沒有原因說明的失敗）。所以一律轉成 IllegalStateException，
            // 並先清掉回覆中已寫的部分（框架自己處理例外時也是這樣做）。
            try {
                reply?.setDataSize(0)
                reply?.setDataPosition(0)
                reply?.writeException(if (t is SecurityException) t else IllegalStateException(t.toString()))
            } catch (_: Throwable) {}
            return true
        }
    }

    // ───────────────────────── 安裝 jar ─────────────────────────

    /** 呼叫端 uid 對應的套件名稱；查不到（沒有 Context、PackageManager 例外）回 null。 */
    private fun packagesOf(uid: Int): List<String>? {
        val ctx = appContext ?: return null
        return try { ctx.packageManager.getPackagesForUid(uid)?.toList() } catch (_: Throwable) { null }
    }

    /** 可接受的本 App 套件名稱：編譯期常數；若 Shizuku 給了套件 Context 也一併接受。 */
    private fun expectedPackages(): List<String> {
        val l = ArrayList<String>(2)
        l.add(HelperAuth.APP_PACKAGE)
        val n = try { appContext?.packageName } catch (_: Throwable) { null }
        if (n != null && n !in l) l.add(n)
        return l
    }

    /** APK 路徑要像個 APK 路徑，而且符號連結解開之後也是（見 [HelperAuth.isPlausibleApkPath]）。 */
    private fun apkUsable(p: String?): Boolean {
        if (!HelperAuth.isPlausibleApkPath(p)) return false
        return try { HelperAuth.isPlausibleApkPath(File(p!!).canonicalPath) } catch (_: Throwable) { false }
    }

    /** 從 APK 裡取出 assets 內的 jar；回傳的串流關閉時一併關掉 ZipFile。沒有這個項目回 null。 */
    private fun openApkEntry(apkPath: String): InputStream? {
        val zf = ZipFile(apkPath)
        return try {
            val e = zf.getEntry("assets/" + Scrcpy.JAR_ASSET)
            if (e == null) { zf.close(); null }
            else object : FilterInputStream(zf.getInputStream(e)) {
                override fun close() { try { super.close() } finally { try { zf.close() } catch (_: Throwable) {} } }
            }
        } catch (t: Throwable) {
            try { zf.close() } catch (_: Throwable) {}
            throw t
        }
    }

    /** @return (jar 路徑 or null, 說明) */
    private fun install(apkPath: String?): Pair<String?, String> {
        lastApkPath = null
        val sources = ArrayList<JarStore.Source>(2)
        if (apkUsable(apkPath)) {
            lastApkPath = apkPath
            sources.add(JarStore.Source("APK") { openApkEntry(apkPath!!) })
        } else if (!apkPath.isNullOrEmpty()) {
            log("忽略不合理的 APK 路徑: ${apkPath.take(120)}")
        }
        val ctx = appContext
        if (ctx != null) sources.add(JarStore.Source("assets") { ctx.assets.open(Scrcpy.JAR_ASSET) })
        val r = jarStore.install(sources)
        val f = r.file
        if (f == null) return null to r.message
        jarPath = f.absolutePath
        return f.absolutePath to r.message
    }

    // ───────────────────────── 工作階段 ─────────────────────────

    /** @return 錯誤訊息；null 表示成功。 */
    private fun start(sink: IBinder, sid: Int, originUs: Long, lanes: List<HelperLane>): String? {
        synchronized(lock) {
            stopLocked("新工作階段取代舊的")
            // jar 不見或壞了（被清理、或另一個 helper 結束時刪掉）：用上次給的 APK 路徑自己補回來
            val jar = jarPath?.takeIf { jarStore.isOk(File(it)) }
                ?: install(lastApkPath).first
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
        /** 子程序是本程序啟動的，身分相同（shell 或 root）；連上之後對端 uid 不符就不用。 */
        override val expectedPeerUid: Int = Process.myUid()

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
                    // Process.destroyForcibly() 是 API 26；helper 只在 Android 11 以上才會跑，舊版退回一般結束
                    override fun destroyForcibly() {
                        try { if (Build.VERSION.SDK_INT >= 26) p.destroyForcibly() else p.destroy() } catch (_: Throwable) {}
                    }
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
                // SO_PEERCRED：核心記下的對端 uid（對端無法偽造）。查不到就回 -1，不因此中斷錄音。
                val peer = try { s.peerCredentials?.uid ?: -1 } catch (_: Throwable) { -1 }
                object : StreamConn {
                    override val input: InputStream = s.inputStream
                    override val peerUid: Int = peer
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
