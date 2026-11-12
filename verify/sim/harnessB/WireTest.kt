package wire

import android.net.LocalSocket
import android.os.Binder
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.SimProc
import android.os.TransactionTooLargeException
import com.surveillance.audio.callrec.CallCaptureService
import com.surveillance.audio.callrec.HelperClient
import com.surveillance.audio.callrec.HelperLane
import com.surveillance.audio.callrec.HelperProtocol
import com.surveillance.audio.callrec.Scrcpy
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 第 5 類測試：App ↔ helper 的整條路。
 * 真的程式：HelperClient、CallCaptureService（含 install／start／stop／死亡處理）、LaneRunner、ScrcpyStreamParser、
 * RealEnv 的 ProcessBuilder 與 LocalSocket 呼叫端、PcmConvert。
 * 替身：Binder／Parcel（記型別、重現真實的 writeException 行為）、LocalSocket（對應到 Unix socket 檔）、
 *       app_process（Python 腳本，照 scrcpy-server 的參數與串流格式回應）。
 */
class Checks {
    val failures = ArrayList<String>()
    val notes = ArrayList<String>()
    var total = 0
    fun check(name: String, ok: Boolean, detail: () -> String = { "" }) { total++; if (!ok) failures.add("$name ${detail()}") }
    fun note(s: String) { notes.add(s) }
}

class Fr(val sid: Int, val lane: Int, val pts: Long, val data: ByteArray)
class Ev(val sid: Int, val lane: Int, val code: Int, val msg: String)

class Rec : HelperClient.Listener {
    val frames = CopyOnWriteArrayList<Fr>()
    val events = CopyOnWriteArrayList<Ev>()
    val logs = CopyOnWriteArrayList<String>()
    override fun onFrames(sessionId: Int, lane: Int, ptsUs: Long, data: ByteArray) { frames.add(Fr(sessionId, lane, ptsUs, data)) }
    override fun onEvent(sessionId: Int, lane: Int, code: Int, msg: String) { events.add(Ev(sessionId, lane, code, msg)) }
    override fun onLog(msg: String) { logs.add(msg) }
    fun framesOf(lane: Int): List<Fr> = frames.toList().filter { it.lane == lane }
    fun evCodes(lane: Int): List<Int> = events.toList().filter { it.lane == lane }.map { it.code }
    fun ev(lane: Int, code: Int): Ev? = events.toList().firstOrNull { it.lane == lane && it.code == code }
}

object W {
    const val APP = SimProc.APP_UID
    const val SHELL = SimProc.SHELL_UID
    val jarSrc = File(System.getProperty("wire.jar") ?: error("需要 -Dwire.jar=scrcpy-server.jar 的路徑"))
    val sockDir = File(System.getenv("SIM_SOCKDIR") ?: error("需要環境變數 SIM_SOCKDIR"))
    val jarDir = File(HelperProtocol.JAR_DIR)
    /**
     * 假 APK 要放在「像 APK 該在的地方」：helper 只肯處理 /data/app 等目錄底下、副檔名 .apk 的路徑
     * （HelperAuth.isPlausibleApkPath，防止呼叫端叫 shell 去開任意檔案）。需要能建立 /data/app（root）。
     */
    val apkRoot = File("/data/app")
    private val apkRootExisted = apkRoot.exists()
    val apkDir: File = File(apkRoot, "wire-" + ProcessHandle.current().pid())
    fun prepareApkDir(): Boolean = try { apkDir.mkdirs() || apkDir.isDirectory } catch (_: Throwable) { false }
    fun cleanupApkDir() {
        try { apkDir.deleteRecursively(); if (!apkRootExisted) apkRoot.delete() } catch (_: Throwable) {}
    }
    val SEEDS = mapOf("mic" to 0, "voice-call" to 1111, "voice-call-downlink" to 2222, "voice-call-uplink" to 3333,
        "mic-voice-communication" to 4444, "mic-voice-recognition" to 5555, "playback" to 6666)

    fun newService(ctx: android.content.Context? = null): CallCaptureService {
        var s: CallCaptureService? = null
        val t = Thread { SimProc.hostUid.set(SHELL); s = if (ctx == null) CallCaptureService() else CallCaptureService(ctx) }
        t.start(); t.join()
        return s!!
    }

    fun client(rec: Rec, svc: IBinder?): HelperClient { val c = HelperClient(rec); c.attach(svc); return c }

    fun until(ms: Long, cond: () -> Boolean): Boolean {
        val end = System.currentTimeMillis() + ms
        while (System.currentTimeMillis() < end) { if (cond()) return true; Thread.sleep(10) }
        return cond()
    }

    fun makeApk(name: String, tamper: Boolean = false): File {
        val f = File(apkDir, name)
        java.util.zip.ZipOutputStream(f.outputStream()).use { z ->
            z.putNextEntry(java.util.zip.ZipEntry("assets/" + Scrcpy.JAR_ASSET))
            val b = jarSrc.readBytes()
            if (tamper) b[b.size / 2] = (b[b.size / 2].toInt() xor 1).toByte()
            z.write(b); z.closeEntry()
        }
        return f
    }

    fun jarFile() = File(jarDir, HelperProtocol.jarFileName())
    fun resetInstall() { jarFile().delete(); File(jarDir, HelperProtocol.jarFileName() + ".part").delete() }

    /** 通過所有檢查的「已安裝好、已握手」的組合。 */
    class Rig(val svc: CallCaptureService, val rec: Rec, val cl: HelperClient)
    fun rig(install: Boolean = true, ctx: android.content.Context? = null): Rig {
        jarDir.mkdirs()
        if (install) resetInstall()
        val svc = newService(ctx); val rec = Rec(); val cl = client(rec, svc)
        cl.hello()
        if (install) { val r = cl.install(makeApk("good.apk").absolutePath); check(r.first) { "前置：安裝失敗 $r" } }
        return Rig(svc, rec, cl)
    }

    fun children(): Int = ProcessHandle.current().children().filter { it.isAlive }.count().toInt()
    fun killChildren() {
        ProcessHandle.current().children().forEach { it.destroyForcibly() }
        until(2000) { children() == 0 }
        sockDir.listFiles()?.forEach { it.delete() }
    }

    fun expectedMono(src: String, g: Long): Int {
        val v = (((g * 37 + SEEDS[src]!!) % 20001) - 10000).toInt()
        return if (src == "voice-call") v + 50 else v     // 左＝v、右＝v+100 → 平均＝v+50
    }

    fun s16(b: ByteArray, i: Int): Int = (b[i].toInt() and 0xff) or (b[i + 1].toInt() shl 8)

    /** 某條通道收到的所有取樣是否正好等於預期序列（沒漏、沒重複、沒亂序、轉換正確）；回傳樣本總數與第一個錯誤位置。 */
    fun verifyLane(frames: List<Fr>, src: String): Pair<Long, Long> {
        var g = 0L; var bad = -1L
        for (f in frames) {
            var i = 0
            while (i + 1 < f.data.size) {
                if (bad < 0 && s16(f.data, i) != expectedMono(src, g)) bad = g
                g++; i += 2
            }
        }
        return g to bad
    }

    var checkSink: Checks? = null
    fun check(ok: Boolean, msg: () -> String) { if (!ok) throw AssertionError(msg()) }
}

val NOW get() = System.nanoTime() / 1000

/** 模擬 Shizuku 交給 helper 的 Context：套件管理員與 assets 的回答由測試決定。 */
class FakeCtx(private val pkg: String = "com.surveillance.audio") : android.content.Context() {
    val uidPackages = java.util.concurrent.ConcurrentHashMap<Int, Array<String>>()
    @Volatile var lookupThrows = false
    @Volatile var assetsBytes: ByteArray? = null
    @Volatile var assetsOpened = 0
    private val pm = object : android.content.pm.PackageManager() {
        override fun getPackagesForUid(uid: Int): Array<String>? {
            if (lookupThrows) throw RuntimeException("模擬：PackageManager 掛了")
            return uidPackages[uid]
        }
    }
    private val am = object : android.content.res.AssetManager() {
        override fun open(fileName: String): java.io.InputStream {
            assetsOpened++
            val b = assetsBytes ?: throw java.io.FileNotFoundException(fileName)
            return java.io.ByteArrayInputStream(b)
        }
    }
    override fun getPackageManager() = pm
    override fun getAssets() = am
    override fun getPackageName() = pkg
}

/** 以指定 uid 直接送一筆交易（不經 HelperClient），回傳 helper 寫回的例外；沒有例外回 null。 */
fun rawCall(svc: IBinder, uid: Int, code: Int, w: (Parcel) -> Unit = {}): Throwable? = asUid(uid) {
    val data = Parcel.obtain(); val reply = Parcel.obtain()
    try {
        data.writeInterfaceToken(HelperProtocol.DESCRIPTOR)
        w(data)
        svc.transact(code, data, reply, 0)
        reply.setDataPosition(0)
        try { reply.readException(); null } catch (e: Throwable) { e }
    } finally { data.recycle(); reply.recycle() }
}

private fun perms(f: File): Set<PosixFilePermission> = try { Files.getPosixFilePermissions(f.toPath()) } catch (_: Throwable) { emptySet() }

// ───────────────────────── 情境 ─────────────────────────

/** W1 握手、uid 檢查、狀態文字 */
fun w1(c: Checks) {
    val rig = W.rig(install = false)
    val h = rig.cl.hello()
    c.check("W1 協定版本相符", h.protocol == HelperProtocol.PROTOCOL_VERSION, { "$h" })
    c.check("W1 helper 的 uid 是 shell", h.uid == W.SHELL, { "uid=${h.uid}" })
    c.check("W1 pid／sdk／裝置描述", h.pid == 4321 && h.sdk == android.os.Build.VERSION.SDK_INT && h.device == "SimCo SimPhone", { "$h" })
    c.check("W1 isAttached", rig.cl.isAttached)
    var err: Throwable? = null
    val t = Thread { SimProc.hostUid.set(10999); try { W.client(Rec(), rig.svc).hello() } catch (e: Throwable) { err = e } }
    t.start(); t.join()
    c.check("W1 其他 uid 的呼叫被拒（客戶端看到 SecurityException）", err is SecurityException, { "err=$err" })
    c.check("W1 被擋下之後原客戶端仍可用", rig.cl.hello().protocol == HelperProtocol.PROTOCOL_VERSION)
    val st = rig.cl.status()
    c.check("W1 status 文字", st.contains("helper pid=4321") && st.contains("uid=2000") && st.contains("工作階段：無") && st.contains("jar=未安裝"), { st })
    c.check("W1 detach 之後呼叫會明確失敗", run { rig.cl.detach(); try { rig.cl.hello(); false } catch (e: IllegalStateException) { true } })
    c.check("W1 detach 之後 isAttached 為 false", !rig.cl.isAttached)
}

/** W2 安裝 jar：各種壞狀況與雜湊驗證 */
fun w2(c: Checks) {
    val rig = W.rig(install = false)
    W.resetInstall()
    val cl = rig.cl
    val s0 = cl.start(1, NOW, listOf(HelperLane("mic", false)))
    c.check("W2 未安裝就啟動：被拒絕並說明原因", !s0.first && s0.second.contains("尚未安裝"), { "$s0" })
    val r1 = cl.install("/nonexistent/base.apk")
    c.check("W2 apk 不存在且沒有 Context：回報失敗", !r1.first && r1.second.contains("找不到"), { "$r1" })
    val notZip = File(W.apkDir, "notzip.apk").also { it.writeText("hello") }
    val r2 = cl.install(notZip.absolutePath)
    c.check("W2 apk 不是 zip：回報失敗、不丟例外", !r2.first && r2.second.contains("找不到"), { "$r2" })
    val r3 = cl.install(W.makeApk("bad.apk", tamper = true).absolutePath)
    c.check("W2 竄改過的 jar 被拒絕", !r3.first && r3.second.contains("雜湊不符"), { "$r3" })
    c.check("W2 竄改過的 jar 不留下任何檔案", !W.jarFile().exists() && !File(W.jarDir, W.jarFile().name + ".part").exists())
    val good = W.makeApk("good.apk")
    val r4 = cl.install(good.absolutePath)
    val dest = W.jarFile()
    c.check("W2 正確的 jar 安裝成功（大小、來源說明）", r4.first && dest.isFile && dest.length() == Scrcpy.JAR_SIZE && r4.second.contains("APK"), { "$r4" })
    // 子程序由 helper 自己啟動、身分相同，jar 不需要開給別人；只有擁有者讀寫（0600），任何人都沒有執行位元。
    // 測試以 umask 022 執行：若程式沒有主動收緊，檔案會是 0644，這裡就抓得到。
    val owner = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
    c.check("W2 安裝後 jar 只有擁有者可讀寫（0600）", perms(dest) == owner, { "${perms(dest)}" })
    val partPerms = try { Files.getPosixFilePermissions(File(W.jarDir, dest.name + ".part").toPath()) } catch (_: Throwable) { null }
    c.check("W2 安裝完成後沒有殘留 .part 檔", partPerms == null)
    // 既有檔案被別人放寬了權限：沿用之前要先收緊
    try { Files.setPosixFilePermissions(dest.toPath(), PosixFilePermission.values().filter { it.name != "OWNER_EXECUTE" }.toSet()) } catch (_: Throwable) {}
    val loose = perms(dest)
    val r5 = cl.install(good.absolutePath)
    c.check("W2 重複安裝：沿用既有檔案", r5.first && r5.second.contains("沿用"), { "$r5" })
    c.check("W2 沿用既有檔案時也把權限收回 0600（前置：確實先被放寬過）", loose.size > 2 && perms(dest) == owner, { "放寬後=$loose 之後=${perms(dest)}" })
    dest.writeBytes(byteArrayOf(1, 2, 3))
    val r6 = cl.install(good.absolutePath)
    c.check("W2 既有檔案大小不對：重新安裝", r6.first && dest.length() == Scrcpy.JAR_SIZE && r6.second.contains("已安裝"), { "$r6" })
    val b = dest.readBytes(); b[1000] = (b[1000].toInt() xor 0x20).toByte(); dest.writeBytes(b)
    val r7 = cl.install(good.absolutePath)
    c.check("W2 既有檔案大小對但內容被改：雜湊檢查抓到並重新安裝", r7.first && r7.second.contains("已安裝") && dest.readBytes().contentEquals(W.jarSrc.readBytes()), { "$r7" })
    val st = cl.status()
    c.check("W2 status 顯示 jar 路徑", st.contains(dest.absolutePath), { st })
}

/** W3 start 的參數檢查 */
fun w3(c: Checks) {
    val rig = W.rig()
    val cl = rig.cl
    val r1 = cl.start(1, NOW, listOf(HelperLane("rm -rf /", false)))
    c.check("W3 不認得的來源名稱被拒絕（helper 以 shell 身分執行，不能信任字串）", !r1.first && r1.second.contains("不認得的來源"), { "$r1" })
    c.check("W3 被拒絕時沒有啟動任何子程序", W.children() == 0)
    val r2 = cl.start(1, NOW, emptyList())
    c.check("W3 沒有通道：被拒絕", !r2.first && r2.second.contains("沒有通道"), { "$r2" })
    c.check("W3 stop 在沒有工作階段時是無害的", run { cl.stop(1); cl.stop(0); true })
    val st = cl.status()
    c.check("W3 沒有工作階段", st.contains("工作階段：無"), { st })
}

/** W4 完整工作階段：三條通道（含 dup），資料正確、事件順序、參數、停止 */
fun w4(c: Checks) {
    val rig = W.rig()
    val cl = rig.cl; val rec = rig.rec
    val lanes = listOf(HelperLane("voice-call-downlink", false), HelperLane("mic", false), HelperLane("voice-call", true))
    val t0 = NOW
    val r = cl.start(7, t0, lanes)
    c.check("W4 啟動成功", r.first && r.second == "ok", { "$r" })
    val ok = W.until(8000) { (0..2).all { rec.framesOf(it).size >= 120 } }
    c.check("W4 三條通道都有資料（至少約 1.2 秒）", ok, { (0..2).joinToString { "L$it=${rec.framesOf(it).size}" } })
    val st = cl.status()
    c.check("W4 status 列出工作階段與每條通道", st.contains("工作階段 7") && st.contains("L0 voice-call-downlink") && st.contains("L1 mic") && st.contains("L2 voice-call+dup"), { st })
    c.check("W4 啟動後有子程序（每條通道一個）", W.children() == 3, { "children=${W.children()}" })
    // 實際送到 shell 端 app_process 的參數：與 Scrcpy.serverArgs 逐字相同
    val argFiles = W.sockDir.listFiles { f -> f.name.startsWith("args_") }!!.toList()
    c.check("W4 三個子程序都留下了參數紀錄", argFiles.size == 3, { "files=${argFiles.map { it.name }}" })
    val scidHexes = ArrayList<String>()
    for (f in argFiles) {
        val txt = f.readText()
        val argv = Regex("\"argv\": \\[(.*?)\\]").find(txt)!!.groupValues[1].split(Regex("\",\\s*\"")).map { it.trim().trim('"') }
        val scidHex = argv.first { it.startsWith("scid=") }.removePrefix("scid=")
        scidHexes.add(scidHex)
        val scid = scidHex.toInt(16)
        val src = argv.first { it.startsWith("audio_source=") }.removePrefix("audio_source=")
        val dup = argv.any { it == "audio_dup=true" }
        val expect = listOf("/", Scrcpy.SERVER_MAIN_CLASS) + Scrcpy.serverArgs(scid, src, dup)
        c.check("W4 傳給 app_process 的參數與 serverArgs 完全一致（$src）", argv == expect, { "實際=$argv 預期=$expect" })
        c.check("W4 只有指定 dup 的通道帶 audio_dup（$src）", dup == (src == "voice-call"), { "dup=$dup" })
        c.check("W4 CLASSPATH 被覆寫成已安裝的 jar", txt.contains(W.jarFile().absolutePath.replace("/", "\\/")) || txt.contains(W.jarFile().absolutePath), { txt.take(300) })
    }
    // 事件順序：每條通道依序 STARTED → CONNECTED → FIRST_DATA，各一次
    for (i in 0..2) {
        val codes = rec.evCodes(i)
        c.check("W4 L$i 事件依序 STARTED→CONNECTED→FIRST_DATA", codes == listOf(HelperProtocol.EV_STARTED, HelperProtocol.EV_CONNECTED, HelperProtocol.EV_FIRST_DATA), { "$codes" })
        c.check("W4 L$i 事件的工作階段編號", rec.events.filter { it.lane == i }.all { it.sid == 7 })
    }
    c.check("W4 通道事件的說明文字帶來源名稱", rec.ev(1, HelperProtocol.EV_STARTED)?.msg?.contains("source=mic") == true, { "${rec.ev(1, HelperProtocol.EV_STARTED)?.msg}" })
    // 資料正確性：取一個瞬間的快照逐樣本比對
    cl.stop(7)
    c.check("W4 stop 後子程序全部結束", W.until(4000) { W.children() == 0 }, { "children=${W.children()}" })
    Thread.sleep(300)
    val srcs = listOf("voice-call-downlink", "mic", "voice-call")
    for (i in 0..2) {
        val fl = rec.framesOf(i)
        val (n, bad) = W.verifyLane(fl, srcs[i])
        c.check("W4 L$i（${srcs[i]}）每個取樣都正確：沒漏、沒重複、沒亂序、立體聲轉單聲道正確", bad < 0 && n == fl.sumOf { it.data.size / 2 }.toLong() && n >= 120 * 480, { "樣本=$n 第一個錯誤位置=$bad" })
        c.check("W4 L$i 所有批次的工作階段／通道欄位正確", fl.all { it.sid == 7 && it.lane == i })
        var mono = true; var prev = Long.MIN_VALUE
        for (f in fl) { if (f.pts <= prev) mono = false; prev = f.pts }
        c.check("W4 L$i 時間戳嚴格遞增", mono)
        val first = fl.first().pts
        c.check("W4 L$i 第一個時間戳落在合理範圍（與 App 同一個單調時鐘）", first in (t0 - 1_000_000)..(NOW), { "first=$first t0=$t0 now=$NOW" })
        val span = fl.last().pts - first
        val expectSpan = (fl.size - 1) * 10_000L
        c.check("W4 L$i 時間戳跨度與批次數吻合（每批 10ms，容許排程抖動）", Math.abs(span - expectSpan) < 400_000, { "span=$span 預期≈$expectSpan" })
    }
    val before = rec.frames.size
    Thread.sleep(400)
    c.check("W4 stop 之後不再有資料", rec.frames.size == before, { "之前 $before 之後 ${rec.frames.size}" })
    c.check("W4 helper 端的輸出（日誌）有傳回 App", rec.logs.any { it.contains("scrcpy 5.0.1 (simulated)") }, { "${rec.logs.take(5)}" })
    val st2 = cl.status()
    c.check("W4 stop 後 status 顯示沒有工作階段，且保留最近日誌", st2.contains("工作階段：無") && st2.contains("結束工作階段 7"), { st2 })
    // scid 就是抽象 socket 名稱的一部分（門牌號碼）：不能出現在回給 App 的事件、日誌，或 status 文字裡
    val everything = rec.logs.joinToString("\n") + "\n" + rec.events.joinToString("\n") { it.msg } + "\n" + st + "\n" + st2
    val leaked = scidHexes.filter { h -> everything.contains(String.format("%08x", h.toLong(16))) || (h.length >= 7 && everything.contains(h)) }
    c.check("W4 scid 不出現在事件／日誌／status（它是抽象 socket 名稱的一部分）", leaked.isEmpty() && !everything.contains("scrcpy_"), { "外洩=$leaked" })
    c.check("W4 三條通道的 scid 各不相同、不是連號", scidHexes.toSet().size == 3 &&
        scidHexes.map { it.toLong(16) }.sorted().let { v -> v[1] - v[0] != 1L && v[2] - v[1] != 1L }, { "$scidHexes" })
}

/** W5 各種失敗：停用、設定錯誤、程序提前死亡、串流結束 */
fun w5(c: Checks) {
    val rig = W.rig()
    val cl = rig.cl; val rec = rig.rec
    val lanes = listOf(
        HelperLane("voice-call-uplink", false),       // L0：capture-failed
        HelperLane("playback", false),                // L1：config-error
        HelperLane("mic-voice-recognition", false),   // L2：連線前就死亡
        HelperLane("mic-voice-communication", false)  // L3：送 20 包後結束
    )
    val r = cl.start(3, NOW, lanes)
    c.check("W5 啟動成功", r.first, { "$r" })
    c.check("W5 四條通道都有終止事件", W.until(8000) { (0..3).all { i -> rec.evCodes(i).any { it == HelperProtocol.EV_DISABLED || it == HelperProtocol.EV_ERROR || it == HelperProtocol.EV_ENDED } } },
        { (0..3).joinToString { "L$it=${rec.evCodes(it)}" } })
    c.check("W5 L0 擷取失敗：DISABLED(capture-failed)，沒有資料", rec.ev(0, HelperProtocol.EV_DISABLED)?.msg == "capture-failed" && rec.framesOf(0).isEmpty(), { "${rec.evCodes(0)} ${rec.ev(0, HelperProtocol.EV_DISABLED)?.msg}" })
    c.check("W5 L1 設定錯誤：DISABLED(config-error)", rec.ev(1, HelperProtocol.EV_DISABLED)?.msg == "config-error", { "${rec.ev(1, HelperProtocol.EV_DISABLED)?.msg}" })
    val e2 = rec.ev(2, HelperProtocol.EV_ERROR)
    c.check("W5 L2 程序提前死亡：ERROR 說明含 exit=3 與子程序最後輸出", e2 != null && e2.msg.contains("exit=3") && e2.msg.contains("simulated crash"), { "${e2?.msg}" })
    c.check("W5 L2 沒有 CONNECTED", HelperProtocol.EV_CONNECTED !in rec.evCodes(2), { "${rec.evCodes(2)}" })
    val e3 = rec.ev(3, HelperProtocol.EV_ENDED)
    c.check("W5 L3 串流結束：ENDED，且 20 批資料全部送達", e3 != null && rec.framesOf(3).size == 20 && e3.msg.contains("packets=20"), { "批數=${rec.framesOf(3).size} ${e3?.msg}" })
    val (n, bad) = W.verifyLane(rec.framesOf(3), "mic-voice-communication")
    c.check("W5 L3 資料正確（20×480 樣本）", n == 9600L && bad < 0, { "n=$n bad=$bad" })
    cl.stop(3)
    c.check("W5 全部結束後沒有殘留子程序", W.until(4000) { W.children() == 0 }, { "children=${W.children()}" })
}

/** W6 新工作階段取代舊的；過期的 stop 不誤殺新的 */
fun w6(c: Checks) {
    val rig = W.rig()
    val cl = rig.cl; val rec = rig.rec
    c.check("W6 第一個工作階段啟動", cl.start(1, NOW, listOf(HelperLane("mic", false))).first)
    c.check("W6 第一個工作階段有資料", W.until(5000) { rec.frames.count { it.sid == 1 } >= 30 })
    val r2 = cl.start(2, NOW, listOf(HelperLane("voice-call-downlink", false)))
    c.check("W6 第二個工作階段啟動（舊的被取代）", r2.first, { "$r2" })
    c.check("W6 舊的子程序被結束，只剩一個", W.until(4000) { W.children() == 1 }, { "children=${W.children()}" })
    c.check("W6 第二個工作階段有資料", W.until(5000) { rec.frames.count { it.sid == 2 } >= 30 })
    val n1 = rec.frames.count { it.sid == 1 }
    cl.stop(1)       // 過期的 stop：不能誤殺 session 2
    Thread.sleep(500)
    c.check("W6 過期的 stop 不影響新工作階段", W.children() == 1 && rec.frames.count { it.sid == 2 } > 30, { "children=${W.children()}" })
    Thread.sleep(300)
    c.check("W6 舊工作階段不再送資料（結束後最多有少量在途）", rec.frames.count { it.sid == 1 } - n1 <= 3, { "新增 ${rec.frames.count { it.sid == 1 } - n1}" })
    cl.stop(0)       // sid=0 代表「不論哪個」
    c.check("W6 stop(0) 結束任何工作階段", W.until(4000) { W.children() == 0 }, { "children=${W.children()}" })
}

/** W7 App 死亡：helper 要自己清乾淨；App 重啟後可再連上 */
fun w7(c: Checks) {
    val rig = W.rig()
    val cl = rig.cl; val rec = rig.rec
    c.check("W7 啟動", cl.start(5, NOW, listOf(HelperLane("mic", false), HelperLane("voice-call-downlink", false))).first)
    c.check("W7 有資料", W.until(5000) { rec.frames.size >= 40 })
    Binder.killHost(W.APP)       // App 程序整個死掉：它的所有 Binder（含 sink）失效、死亡通知送出
    c.check("W7 App 死亡後 helper 在 3 秒內結束所有子程序", W.until(3000) { W.children() == 0 }, { "children=${W.children()}" })
    // App 重啟（新的客戶端與 sink，同一個 uid）：握手、再開一個工作階段
    val rec2 = Rec(); val cl2 = W.client(rec2, rig.svc)
    val h = try { cl2.hello() } catch (e: Throwable) { null }
    c.check("W7 App 重啟後可再握手", h != null && h.protocol == HelperProtocol.PROTOCOL_VERSION, { "h=$h" })
    c.check("W7 App 重啟後可再開工作階段並收到資料", cl2.start(6, NOW, listOf(HelperLane("mic", false))).first && W.until(5000) { rec2.frames.count { it.sid == 6 } >= 30 })
    val (n, bad) = W.verifyLane(rec2.framesOf(0), "mic")
    c.check("W7 重啟後的資料正確", bad < 0 && n >= 30 * 480, { "n=$n bad=$bad" })
    cl2.stop(6)
    c.check("W7 結束乾淨", W.until(4000) { W.children() == 0 })
}

/** W8 sink 端交易失敗：緩衝區吃緊只丟資料、不結束；對方已死才結束 */
fun w8(c: Checks) {
    val rig = W.rig()
    val cl = rig.cl; val rec = rig.rec
    c.check("W8 啟動", cl.start(9, NOW, listOf(HelperLane("mic", false))).first)
    c.check("W8 先有資料", W.until(5000) { rec.frames.size >= 30 })
    // 交易過大：丟棄那幾筆，工作階段繼續
    val faults = java.util.concurrent.atomic.AtomicInteger(40)
    Binder.oneWayFault = { if (faults.getAndDecrement() > 0) TransactionTooLargeException("模擬") else null }
    Thread.sleep(800)
    Binder.oneWayFault = null
    val n0 = rec.frames.size
    c.check("W8 交易失敗期間，工作階段沒有被結束", W.children() == 1, { "children=${W.children()}" })
    c.check("W8 交易恢復後資料繼續送達", W.until(3000) { rec.frames.size > n0 + 20 }, { "n0=$n0 now=${rec.frames.size}" })
    val st = cl.status()
    c.check("W8 helper 日誌記下了丟棄", st.contains("sink 交易失敗"), { st })
    // 對方已死：結束工作階段
    Binder.oneWayFault = { DeadObjectException("模擬") }
    c.check("W8 sink 已死：工作階段自行結束、子程序清乾淨", W.until(4000) { W.children() == 0 }, { "children=${W.children()}" })
    Binder.oneWayFault = null
    val st2 = cl.status()
    c.check("W8 結束原因有記錄", st2.contains("sink 已失效") || st2.contains("結束工作階段 9"), { st2 })
}

/** W9 helper 端例外必須讓客戶端看見（真實 Parcel.writeException 對未支援的例外型別會先寫 0 再丟出）。 */
fun w9(c: Checks) {
    val rig = W.rig(install = false)
    val data = Parcel.obtain(); val reply = Parcel.obtain()
    try {
        data.writeInterfaceToken("wrong.Descriptor")        // 觸發 enforceInterface 的 SecurityException
        rig.svc.transact(HelperProtocol.T_STATUS, data, reply, 0)
        val err = try { reply.readException(); null } catch (e: Throwable) { e }
        c.check("W9 helper 端內部例外：客戶端必須看到例外（不能只回一個 0）", err != null, { "reply 只有 0 ⇒ 客戶端當成沒有例外，讀到全零的內容（hello 會被誤判成版本不符）" })
        c.check("W9 例外訊息保留（客戶端才說得出哪裡錯了）", err?.message?.contains("incorrect interface") == true || err?.message?.contains("SecurityException") == true, { "${err?.message}" })
    } finally { data.recycle(); reply.recycle() }
}

/**
 * W11 helper 在「回覆已經寫了一部分」之後才失敗（例如寫入時記憶體不足）：
 * 半成品必須清掉，只留下例外；否則回覆開頭仍是「0＝沒有例外」，客戶端會把半成品當成功讀下去。
 * （故障注入：Binder.replyWriteFault = n，表示回覆寫了 n 項之後，下一次寫入失敗。）
 */
fun w11(c: Checks) {
    val rig = W.rig(install = false)
    // (a) 直接交易：T_HELLO 依序寫 無例外(0)、協定版本、uid、pid、sdk、裝置；在第 3 次寫入（uid）失敗
    val data = Parcel.obtain(); val reply = Parcel.obtain()
    try {
        data.writeInterfaceToken(HelperProtocol.DESCRIPTOR); data.writeInt(HelperProtocol.PROTOCOL_VERSION)
        Binder.replyWriteFault = 2
        rig.svc.transact(HelperProtocol.T_HELLO, data, reply, 0)
        c.check("W11 故障注入有觸發（用掉了）", Binder.replyWriteFault == -1, { "fault=${Binder.replyWriteFault}" })
        val size = reply.dataSize()
        val err = try { reply.readException(); null } catch (e: Throwable) { e }
        c.check("W11 回覆寫到一半失敗：客戶端必須看到例外（不能把半成品當成正常回覆）", err is IllegalStateException, { "err=$err 回覆項數=$size" })
        c.check("W11 例外訊息保留", err?.message?.contains("注入") == true, { "${err?.message}" })
        c.check("W11 回覆裡沒有殘留的半成品（只剩例外碼與訊息）", size == 2, { "回覆項數=$size" })
    } finally { data.recycle(); reply.recycle() }
    // (b) 經 HelperClient：任何位置失敗都一樣
    for (n in intArrayOf(0, 1, 3, 5)) {
        Binder.replyWriteFault = n
        val e = try { rig.cl.hello(); null } catch (t: Throwable) { t }
        c.check("W11 經 HelperClient：回覆第 ${n + 1} 次寫入失敗 ⇒ hello() 丟出例外", e != null, { "hello() 沒丟例外，把半成品當成正常回覆" })
    }
    Binder.replyWriteFault = -1
    val ok = try { rig.cl.hello().uid == W.SHELL } catch (_: Throwable) { false }
    c.check("W11 失敗之後 helper 仍正常（下一次交易成功）", ok)
    // (c) 寫入失敗發生在 install 的回覆
    Binder.replyWriteFault = 1
    val e2 = try { rig.cl.install(W.makeApk("good.apk").absolutePath); null } catch (t: Throwable) { t }
    c.check("W11 install 的回覆寫到一半失敗 ⇒ 客戶端必須看到例外", e2 != null, { "沒有例外，把半成品當成正常回覆" })
    Binder.replyWriteFault = -1
    val r = rig.cl.install(W.makeApk("good.apk").absolutePath)
    c.check("W11 之後重試 install 成功", r.first, { "$r" })
}

/** 回傳值是否為「被拒絕」：SecurityException，且訊息帶有指定字樣。 */
private fun denied(e: Throwable?, why: String) = e is SecurityException && e.message?.contains(why) == true

/** W1b 握手之前什麼都不能做；握手的身分要對；主人一旦定下就不能被換掉。 */
fun w1b(c: Checks) {
    W.jarDir.mkdirs(); W.resetInstall()
    val svc = W.newService()
    val apk = W.makeApk("good.apk").absolutePath
    val sink = asUid(W.APP) { object : Binder() {} }
    val hello = { p: Parcel -> p.writeInt(HelperProtocol.PROTOCOL_VERSION) }

    // (a) 握手之前：連「之後的合法主人」送任何非 HELLO 的交易都被拒絕，而且什麼事都沒發生
    val pre = listOf(
        "STATUS" to rawCall(svc, W.APP, HelperProtocol.T_STATUS),
        "INSTALL" to rawCall(svc, W.APP, HelperProtocol.T_INSTALL) { it.writeString(apk) },
        "START" to rawCall(svc, W.APP, HelperProtocol.T_START) { p ->
            p.writeStrongBinder(sink); p.writeInt(1); p.writeLong(0L); p.writeInt(1); p.writeString("mic"); p.writeInt(0) },
        "STOP" to rawCall(svc, W.APP, HelperProtocol.T_STOP) { it.writeInt(0) },
        "DESTROY（App）" to rawCall(svc, W.APP, HelperProtocol.T_DESTROY),
        "DESTROY（其他 App）" to rawCall(svc, 10999, HelperProtocol.T_DESTROY)
    )
    for ((n, e) in pre) c.check("W1b 握手前的 $n 被拒", denied(e, "尚未握手") || denied(e, "uid 不符"), { "e=$e" })
    c.check("W1b 握手前的 INSTALL 沒有裝出任何檔案", !W.jarFile().exists() && !File(W.jarDir, W.jarFile().name + ".part").exists())
    c.check("W1b 握手前的 START 沒有啟動任何子程序", W.children() == 0, { "children=${W.children()}" })

    // (b) 系統層級的身分（root／system／shell）不能握手成為主人；被拒的握手不會留下主人
    for (uid in intArrayOf(0, 1000, W.SHELL)) {
        c.check("W1b uid=$uid（系統層級）不能握手成為主人", denied(rawCall(svc, uid, HelperProtocol.T_HELLO, hello), "呼叫端不符"))
    }
    val still = rawCall(svc, W.APP, HelperProtocol.T_STATUS)
    c.check("W1b 被拒的握手沒有留下主人（仍是『尚未握手』，不是『uid 不符』）", denied(still, "尚未握手"), { "e=$still" })

    // (c) 本 App 的 uid 握手成功
    val rec = Rec(); val cl = W.client(rec, svc)
    val h = try { cl.hello() } catch (t: Throwable) { null }
    c.check("W1b 本 App 的 uid 握手成功", h != null && h.protocol == HelperProtocol.PROTOCOL_VERSION, { "$h" })

    // (d) 主人定下之後：其他任何身分（包含 root、shell、別的 App）的任何交易都被拒，連 HELLO 也一樣
    for (uid in intArrayOf(0, W.SHELL, 10999)) {
        for ((n, code) in listOf("HELLO" to HelperProtocol.T_HELLO, "STATUS" to HelperProtocol.T_STATUS,
                                 "INSTALL" to HelperProtocol.T_INSTALL, "STOP" to HelperProtocol.T_STOP)) {
            val e = rawCall(svc, uid, code) { p ->
                when (code) {
                    HelperProtocol.T_HELLO -> p.writeInt(HelperProtocol.PROTOCOL_VERSION)
                    HelperProtocol.T_INSTALL -> p.writeString(apk)
                    HelperProtocol.T_STOP -> p.writeInt(0)
                }
            }
            c.check("W1b 主人定了之後 uid=$uid 的 $n 被拒（uid 不符）", denied(e, "uid 不符"), { "e=$e" })
        }
    }
    c.check("W1b 被拒的 INSTALL 沒有裝出檔案", !W.jarFile().exists())
    val st = cl.status()
    c.check("W1b helper 日誌記下被拒的握手與握手前的交易", st.contains("拒絕握手") && st.contains("拒絕交易"), { st })
    c.check("W1b 主人照常使用（INSTALL 成功）", cl.install(apk).first)
}

/** W1c 握手者的套件比對（PackageManager 依 uid 查套件名）：明確不符才拒絕，查不到一律放行。 */
fun w1c(c: Checks) {
    W.jarDir.mkdirs(); W.resetInstall()
    val uidX = 10777
    val hello = { p: Parcel -> p.writeInt(HelperProtocol.PROTOCOL_VERSION) }
    fun helloAs(ctx: FakeCtx, pkgs: Array<String>?): Throwable? {
        if (pkgs != null) ctx.uidPackages[uidX] = pkgs
        return rawCall(W.newService(ctx), uidX, HelperProtocol.T_HELLO, hello)
    }
    // 明確不符 → 拒絕；被拒之後沒有主人，真正的 App 仍可握手（同一個 helper）
    run {
        val ctx = FakeCtx(); ctx.uidPackages[uidX] = arrayOf("com.evil.app")
        val svc = W.newService(ctx)
        val e = rawCall(svc, uidX, HelperProtocol.T_HELLO, hello)
        c.check("W1c 該 uid 的套件都不是本 App：握手被拒", denied(e, "呼叫端不符"), { "e=$e" })
        val e2 = rawCall(svc, uidX, HelperProtocol.T_STATUS)
        c.check("W1c 被拒之後沒有主人", denied(e2, "尚未握手"), { "e=$e2" })
        ctx.uidPackages[W.APP] = arrayOf("com.surveillance.audio")
        val e3 = rawCall(svc, W.APP, HelperProtocol.T_HELLO, hello)
        c.check("W1c 之後真正的 App 仍可握手", e3 == null, { "e=$e3" })
        c.check("W1c 主人是那個真正的 App", rawCall(svc, W.APP, HelperProtocol.T_STATUS) == null && denied(rawCall(svc, uidX, HelperProtocol.T_STATUS), "uid 不符"))
    }
    c.check("W1c 套件清單含本 App：接受", helloAs(FakeCtx(), arrayOf("com.surveillance.audio")) == null)
    c.check("W1c 共用 uid（多個套件，其中一個是本 App）：接受", helloAs(FakeCtx(), arrayOf("com.other.app", "com.surveillance.audio")) == null)
    c.check("W1c 共用 uid 的其他套件都不是本 App：拒絕", denied(helloAs(FakeCtx(), arrayOf("com.other.app", "com.another.app")), "呼叫端不符"))
    // 套件名稱要完全相同：前綴、後綴、大小寫不同都不算
    for (n in listOf("com.surveillance.audio.evil", "com.surveillance", "Com.Surveillance.Audio", "xcom.surveillance.audio")) {
        c.check("W1c 套件名稱 $n 不是本 App：拒絕", denied(helloAs(FakeCtx(), arrayOf(n)), "呼叫端不符"))
    }
    // Shizuku 交給 helper 的 Context 若是另一個套件名稱（例如 debug 版），也接受它自己的名字
    c.check("W1c Context 的套件名稱（debug 版）也被接受", helloAs(FakeCtx("com.surveillance.audio.debug"), arrayOf("com.surveillance.audio.debug")) == null)
    c.check("W1c 有 Context 時，編譯期固定的套件名稱也接受", helloAs(FakeCtx("com.surveillance.audio.debug"), arrayOf("com.surveillance.audio")) == null)
    c.check("W1c 有 Context 時仍會擋下別的套件", denied(helloAs(FakeCtx("com.surveillance.audio.debug"), arrayOf("com.evil.app")), "呼叫端不符"))
    // 查不到：維持舊行為（放行），不能因為檢查本身出錯讓通話錄音失效
    c.check("W1c 查不到該 uid 的套件（回 null）：放行", helloAs(FakeCtx(), null) == null)
    c.check("W1c 套件清單是空的：放行", helloAs(FakeCtx(), emptyArray()) == null)
    run {
        val ctx = FakeCtx(); ctx.lookupThrows = true
        c.check("W1c PackageManager 丟例外：放行", helloAs(ctx, null) == null)
    }
}

/** W2b 安裝的來源順序與自我修復：APK 不行就改用 App 的 assets；jar 被刪或被改，start 前自己補回來。 */
fun w2b(c: Checks) {
    val jarBytes = W.jarSrc.readBytes()
    val flipped = jarBytes.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 1).toByte() }
    // (a) APK 路徑不合規、有 Context：改從 assets 安裝
    run {
        val ctx = FakeCtx(); ctx.assetsBytes = jarBytes
        val rig = W.rig(install = false, ctx = ctx)
        W.resetInstall()
        val r = rig.cl.install("/nonexistent/base.apk")
        c.check("W2b APK 路徑不合規、有 Context：改從 assets 安裝", r.first && r.second.contains("assets") && ctx.assetsOpened == 1 && W.jarFile().isFile, { "$r opened=${ctx.assetsOpened}" })
        c.check("W2b 從 assets 裝出來的內容就是那個 jar", W.jarFile().readBytes().contentEquals(jarBytes))
    }
    // (b) APK 裡的 jar 被竄改、assets 是好的：改用 assets
    run {
        val ctx = FakeCtx(); ctx.assetsBytes = jarBytes
        val rig = W.rig(install = false, ctx = ctx)
        W.resetInstall()
        val r = rig.cl.install(W.makeApk("bad.apk", tamper = true).absolutePath)
        c.check("W2b APK 的 jar 被竄改、assets 是好的：改用 assets 安裝成功", r.first && r.second.contains("assets"), { "$r" })
        c.check("W2b 日誌記下 APK 來源雜湊不符", rig.cl.status().contains("雜湊不符"), { rig.cl.status() })
        c.check("W2b 裝出來的是好的 jar", W.jarFile().readBytes().contentEquals(jarBytes))
    }
    // (c) 兩個來源都壞：拒絕、不留檔案
    run {
        val ctx = FakeCtx(); ctx.assetsBytes = flipped
        val rig = W.rig(install = false, ctx = ctx)
        W.resetInstall()
        val r = rig.cl.install(W.makeApk("bad.apk", tamper = true).absolutePath)
        c.check("W2b 兩個來源的雜湊都不符：拒絕使用", !r.first && r.second.contains("雜湊不符"), { "$r" })
        c.check("W2b 拒絕之後沒有留下 jar 或 .part", !W.jarFile().exists() && !File(W.jarDir, W.jarFile().name + ".part").exists())
        val s0 = rig.cl.start(50, NOW, listOf(HelperLane("mic", false)))
        c.check("W2b 沒有可用的 jar：不啟動任何子程序", !s0.first && W.children() == 0, { "$s0 children=${W.children()}" })
    }
    // (d)(e)(f) 自我修復
    run {
        val rig = W.rig()      // 以 good.apk 安裝
        val cl = rig.cl; val rec = rig.rec
        W.jarFile().delete()
        val r1 = cl.start(51, NOW, listOf(HelperLane("mic", false)))
        c.check("W2b jar 被刪：start 前自己補回並成功啟動", r1.first && W.jarFile().isFile, { "$r1" })
        c.check("W2b 補回之後有資料", W.until(5000) { rec.frames.count { it.sid == 51 } >= 30 })
        cl.stop(51); W.until(4000) { W.children() == 0 }
        val b = W.jarFile().readBytes(); b[2000] = (b[2000].toInt() xor 0x10).toByte(); W.jarFile().writeBytes(b)
        val r2 = cl.start(52, NOW, listOf(HelperLane("mic", false)))
        c.check("W2b jar 被改動（大小相同）：start 前雜湊檢查抓到並補回", r2.first && W.jarFile().readBytes().contentEquals(jarBytes), { "$r2" })
        // 假的 app_process 會核對 CLASSPATH 的雜湊：若啟動時用到壞檔，這條通道會直接 ERROR
        c.check("W2b 補回之後有資料、通道沒有出錯", W.until(5000) { rec.frames.count { it.sid == 52 } >= 30 } && rec.events.none { it.sid == 52 && it.code == HelperProtocol.EV_ERROR },
            { "${rec.events.filter { it.sid == 52 }.map { "${it.code}:${it.msg}" }}" })
        cl.stop(52); W.until(4000) { W.children() == 0 }
        W.jarFile().delete(); File(W.apkDir, "good.apk").delete()
        val r3 = cl.start(53, NOW, listOf(HelperLane("mic", false)))
        c.check("W2b jar 與 APK 都不在：補不回來，明確回報、不啟動", !r3.first && r3.second.contains("尚未安裝或已失效") && W.children() == 0, { "$r3 children=${W.children()}" })
    }
}

/** W2c install 的 APK 路徑限制：helper 以 shell 身分去開這個路徑，不像 APK 該在的地方就不開。 */
fun w2c(c: Checks) {
    val rig = W.rig(install = false)
    W.resetInstall()
    val cl = rig.cl
    val good = W.makeApk("good.apk")
    val pid = ProcessHandle.current().pid()
    val outside = File(W.jarDir, "wire-good-$pid.apk"); good.copyTo(outside, overwrite = true)
    val link = File(W.apkDir, "link.apk")
    try { Files.deleteIfExists(link.toPath()); Files.createSymbolicLink(link.toPath(), outside.toPath()) } catch (_: Throwable) {}
    val notApk = File(W.apkDir, "good.zip"); good.copyTo(notApk, overwrite = true)
    val deep = File(W.apkDir, "d".repeat(200) + "/" + "e".repeat(200) + "/" + "f".repeat(200)); deep.mkdirs()
    val longApk = File(deep, "good.apk"); good.copyTo(longApk, overwrite = true)
    val cases = listOf(
        "放在 /data/local/tmp（不是 APK 該在的地方）" to outside.absolutePath,
        "路徑含 ..（正規化後會落在合規位置）" to (W.apkDir.absolutePath + "/../" + W.apkDir.name + "/good.apk"),
        "符號連結（原始路徑合規、解開後跑到外面）" to link.absolutePath,
        "副檔名不是 .apk" to notApk.absolutePath,
        "含 NUL 字元" to (good.absolutePath + "\u0000.apk"),
        "路徑超過 512 字元" to longApk.absolutePath
    )
    c.check("W2c 前置：符號連結確實建立、長路徑確實超過 512", link.exists() && Files.isSymbolicLink(link.toPath()) && longApk.absolutePath.length > 512, { "link=${link.exists()} len=${longApk.absolutePath.length}" })
    for ((n, path) in cases) {
        val r = cl.install(path)
        c.check("W2c $n：被拒絕", !r.first && r.second.contains("找不到"), { "$r" })
        c.check("W2c $n：沒有裝出任何檔案", !W.jarFile().exists() && !File(W.jarDir, W.jarFile().name + ".part").exists())
    }
    c.check("W2c helper 日誌記下忽略的路徑", cl.status().contains("忽略不合理的 APK 路徑"))
    // 對照：同一個 APK 放在合規位置就能安裝（確認上面的拒絕確實是路徑造成的，不是檔案本身壞了）
    val ok = cl.install(good.absolutePath)
    c.check("W2c 對照：合規路徑的同一個 APK 安裝成功", ok.first, { "$ok" })
    outside.delete(); link.delete(); notApk.delete()
    File(W.apkDir, "d".repeat(200)).deleteRecursively()
}

/** W14 子程序連上之後，用 SO_PEERCRED 確認對面是自己人；查不到時維持舊行為。 */
fun w14(c: Checks) {
    val rig = W.rig()
    val cl = rig.cl; val rec = rig.rec
    try {
        // (a) 對端 uid 不符：別的程序先佔了這個 socket 名稱 → 這條通道中斷，不收任何資料
        LocalSocket.peerUidOverride = 10555
        val r = cl.start(31, NOW, listOf(HelperLane("mic", false)))
        c.check("W14 啟動交易本身成功（是連線之後才發現對端不符）", r.first, { "$r" })
        c.check("W14 對端 uid 不符：該通道以 ERROR 結束", W.until(6000) { rec.ev(0, HelperProtocol.EV_ERROR) != null }, { "${rec.evCodes(0)}" })
        val e = rec.ev(0, HelperProtocol.EV_ERROR)
        c.check("W14 說明文字帶出對端與預期的 uid", e != null && e.msg.contains("對端身分不符") && e.msg.contains("10555") && e.msg.contains("${W.SHELL}"), { "${e?.msg}" })
        c.check("W14 沒有 CONNECTED、沒有任何資料", HelperProtocol.EV_CONNECTED !in rec.evCodes(0) && rec.framesOf(0).isEmpty(), { "${rec.evCodes(0)} 批數=${rec.framesOf(0).size}" })
        c.check("W14 中斷之後子程序收乾淨", W.until(4000) { W.children() == 0 }, { "children=${W.children()}" })
        cl.stop(31)
    } finally { LocalSocket.peerUidOverride = null }
    // (b) 查不到對端：不因此中斷錄音
    val variants = listOf<Pair<String, (Boolean) -> Unit>>(
        "getPeerCredentials 回 null" to { on -> LocalSocket.peerCredsNull = on },
        "getPeerCredentials 丟例外" to { on -> LocalSocket.peerCredsThrows = on }
    )
    var sid = 32
    for ((label, set) in variants) {
        val id = sid++
        try {
            set(true)
            val r = cl.start(id, NOW, listOf(HelperLane("mic", false)))
            c.check("W14 $label：啟動成功", r.first, { "$r" })
            c.check("W14 $label：照常連上、照常收到資料", W.until(5000) { rec.frames.count { it.sid == id } >= 30 } && rec.events.any { it.sid == id && it.code == HelperProtocol.EV_CONNECTED }, { "${rec.events.filter { it.sid == id }.map { "${it.code}:${it.msg}" }}" })
            c.check("W14 $label：沒有 ERROR", rec.events.none { it.sid == id && it.code == HelperProtocol.EV_ERROR })
            cl.stop(id); W.until(4000) { W.children() == 0 }
        } finally { set(false) }
    }
}

/** W15 子程序卡住、不理會一般的結束要求：helper 停止時必須升級成強制結束，不能留下還在收音的孤兒程序。 */
fun w15(c: Checks) {
    val flag = File(W.sockDir, "ignore_term")
    try {
        flag.writeText("1")      // 之後啟動的假子程序：忽略 SIGTERM、連線斷了也不結束
        val rig = W.rig()
        val cl = rig.cl; val rec = rig.rec
        c.check("W15 啟動", cl.start(41, NOW, listOf(HelperLane("mic", false), HelperLane("voice-call-downlink", false))).first)
        c.check("W15 有資料", W.until(5000) { rec.frames.size >= 40 })
        c.check("W15 前置：兩個子程序都在", W.children() == 2, { "children=${W.children()}" })
        val t0 = System.nanoTime()
        cl.stop(41)
        val gone = W.until(6000) { W.children() == 0 }
        val ms = (System.nanoTime() - t0) / 1_000_000
        c.check("W15 子程序不理會 SIGTERM：升級成強制結束後全部收乾淨", gone, { "children=${W.children()}" })
        c.check("W15 在 3 秒內收乾淨", ms < 3000, { "用了 ${ms}ms" })
        // 被新工作階段取代時也一樣（舊的先結束、不留孤兒）
        c.check("W15 再啟動一個", cl.start(42, NOW, listOf(HelperLane("mic", false))).first)
        c.check("W15 新工作階段有資料", W.until(5000) { rec.frames.count { it.sid == 42 } >= 30 })
        val r2 = cl.start(43, NOW, listOf(HelperLane("voice-call-downlink", false)))
        c.check("W15 被取代的舊工作階段：卡住的子程序也被強制結束（只剩新的一個）", r2.first && W.until(6000) { W.children() == 1 }, { "$r2 children=${W.children()}" })
        cl.stop(43)
        c.check("W15 全部停止後沒有殘留", W.until(6000) { W.children() == 0 }, { "children=${W.children()}" })
    } finally { flag.delete(); W.killChildren() }
}

/** W10 全部結束後的衛生檢查 */
fun w10(c: Checks) {
    Thread.sleep(300)
    c.check("W10 沒有未歸還的 Parcel（每個 obtain 都有 recycle）", Parcel.liveCount.get() == 0, { "live=${Parcel.liveCount.get()}" })
    c.check("W10 沒有型別不符的讀取", Parcel.mismatches.isEmpty(), { "${Parcel.mismatches.take(3)}" })
    c.check("W10 沒有讀過頭（真實 Parcel 會回 0／null 而不報錯，是最難發現的錯誤）", Parcel.underflows.get() == 0, { "underflows=${Parcel.underflows.get()}" })
    c.check("W10 沒有被框架吞掉的例外", Binder.uncaught.isEmpty(), { "${Binder.uncaught.take(3)}" })
    c.check("W10 沒有殘留子程序", W.children() == 0, { "children=${W.children()}" })
}

/** 在「另一個模擬程序（指定 uid）」上執行 [f]，傳回結果。 */
fun <T> asUid(uid: Int, f: () -> T): T {
    var r: Result<T>? = null
    val t = Thread { SimProc.hostUid.set(uid); r = runCatching(f) }
    t.start(); t.join()
    return r!!.getOrThrow()
}

/** W12：T_DESTROY 要驗呼叫端身分——一般 App（非握手的那個）送來必須被忽略，helper 與收音都要照常。 */
fun w12(c: Checks) {
    val rig = W.rig()
    c.check("W12 啟動兩條通道", rig.cl.start(4, NOW, listOf(HelperLane("mic", false), HelperLane("voice-call-downlink", false))).first)
    c.check("W12 有資料", W.until(5000) { rig.rec.frames.size >= 40 })

    // 第三方 App（uid 10999）送 T_DESTROY：不帶描述子（Shizuku 的實際送法），不能讓 helper 結束
    val data = Parcel.obtain(); val reply = Parcel.obtain()
    val ok = asUid(10999) { rig.svc.transact(HelperProtocol.T_DESTROY, data, reply, 0) }
    reply.setDataPosition(0)
    val code = try { reply.readInt() } catch (_: Throwable) { -1 }
    c.check("W12 第三方的 T_DESTROY 有被處理（回 true 並以例外拒絕，沒有 System.exit）", ok && code != 0, { "ok=$ok code=$code" })
    data.recycle(); reply.recycle()
    val before = rig.rec.frames.size
    c.check("W12 被拒絕後收音照常進行", W.until(3000) { rig.rec.frames.size >= before + 20 }, { "before=$before now=${rig.rec.frames.size}" })
    c.check("W12 被拒絕的 T_DESTROY 沒有刪掉 jar", W.jarFile().isFile)
    rig.cl.stop(4)
    c.check("W12 被拒絕後仍可正常停止（子程序都收乾淨）", W.until(4000) { W.children() == 0 }, { "children=${W.children()}" })

    // 一般 App 在握手前（還沒有 owner）送也一樣被忽略
    val rig2 = W.rig()
    val d2 = Parcel.obtain(); val r2 = Parcel.obtain()
    val ok2 = asUid(10999) { rig2.svc.transact(HelperProtocol.T_DESTROY, d2, r2, 0) }
    r2.setDataPosition(0)
    val code2 = try { r2.readInt() } catch (_: Throwable) { -1 }
    c.check("W12 握手後、第三方 uid 同樣被拒", ok2 && code2 != 0, { "ok=$ok2 code=$code2" })
    d2.recycle(); r2.recycle()
}

/**
 * destroy 系列預期「被測程式自己呼叫 System.exit(0)」。成敗在 shutdown hook 裡判定、並用 halt 決定結束碼：
 * 若只看結束碼，提早 exit(0) 或「該結束卻沒結束」都可能被當成通過（第二十輪補的洞）。
 * hook 判定：helper 子程序已清乾淨、而且 exit 之前沒有任何失敗的檢查。
 */
private fun installDestroyHook(c: Checks, tag: String) {
    Runtime.getRuntime().addShutdownHook(Thread {
        val gone = W.until(2000) { W.children() == 0 }
        val jarGone = !W.jarFile().exists() && !File(W.jarDir, W.jarFile().name + ".part").exists()
        println("DESTROY-HOOK exit 時子程序已清乾淨=$gone  jar 已刪除=$jarGone")
        for (f in c.failures) println("  ✗ $f")
        val ok = gone && jarGone && c.failures.isEmpty()
        println((if (ok) "PASS " else "FAIL ") + tag + "  檢查=" + c.total)
        System.out.flush()
        W.cleanupApkDir()
        Runtime.getRuntime().halt(if (ok) 0 else 1)
    })
}

/** destroy 要單獨一個 JVM 跑（會呼叫 System.exit(0)）。 */
fun wDestroy(c: Checks) {
    val rig = W.rig()
    c.check("D1 啟動兩條通道", rig.cl.start(4, NOW, listOf(HelperLane("mic", false), HelperLane("voice-call-downlink", false))).first)
    c.check("D1 有資料", W.until(5000) { rig.rec.frames.size >= 40 })
    installDestroyHook(c, "destroy")
    println("DESTROY 檢查數=${c.total} 失敗=${c.failures.size}")
    val data = Parcel.obtain()
    data.writeInterfaceToken(HelperProtocol.DESCRIPTOR)
    rig.svc.transact(HelperProtocol.T_DESTROY, data, null, 0)    // 應該呼叫 System.exit(0)
    println("DESTROY-NOT-EXITED")
    c.failures.add("D1 helper 沒有因 T_DESTROY 結束（System.exit 沒被呼叫）")
}

/**
 * destroy-shell：Shizuku 伺服端（與 helper 同為 shell uid、不帶描述子）送 T_DESTROY，必須讓 helper 結束。
 * 單獨一個 JVM（System.exit(0)）。
 */
fun wDestroyShell(c: Checks) {
    val rig = W.rig()
    c.check("D2 啟動兩條通道", rig.cl.start(4, NOW, listOf(HelperLane("mic", false), HelperLane("voice-call-downlink", false))).first)
    c.check("D2 有資料", W.until(5000) { rig.rec.frames.size >= 40 })
    installDestroyHook(c, "destroy-shell")
    println("DESTROY-SHELL 檢查數=${c.total} 失敗=${c.failures.size}")
    asUid(W.SHELL) { rig.svc.transact(HelperProtocol.T_DESTROY, Parcel.obtain(), null, 0) }     // 應該呼叫 System.exit(0)
    println("DESTROY-NOT-EXITED")
    c.failures.add("D2 helper 沒有因 shell uid 的 T_DESTROY 結束（身分檢查把該信任的擋掉了）")
}

/**
 * destroy-root：root（uid 0）送 T_DESTROY，而 helper 是 shell uid——兩者 uid 不同，
 * 只有「系統層級 uid 一律信任」這一條規則能放行（實際上 root 本來就能殺掉任何程序，拒絕沒有意義）。
 */
fun wDestroyRoot(c: Checks) {
    val rig = W.rig()
    c.check("D3 啟動兩條通道", rig.cl.start(4, NOW, listOf(HelperLane("mic", false), HelperLane("voice-call-downlink", false))).first)
    c.check("D3 有資料", W.until(5000) { rig.rec.frames.size >= 40 })
    installDestroyHook(c, "destroy-root")
    println("DESTROY-ROOT 檢查數=${c.total} 失敗=${c.failures.size}")
    asUid(0) { rig.svc.transact(HelperProtocol.T_DESTROY, Parcel.obtain(), null, 0) }     // 應該呼叫 System.exit(0)
    println("DESTROY-NOT-EXITED")
    c.failures.add("D3 helper 沒有因 root 的 T_DESTROY 結束（系統層級 uid 該被信任）")
}

val ALL: List<Pair<String, (Checks) -> Unit>> = listOf(
    "w1" to ::w1, "w1b" to ::w1b, "w1c" to ::w1c, "w2" to ::w2, "w2b" to ::w2b, "w2c" to ::w2c, "w3" to ::w3, "w4" to ::w4, "w5" to ::w5,
    "w6" to ::w6, "w7" to ::w7, "w8" to ::w8, "w9" to ::w9, "w11" to ::w11, "w12" to ::w12, "w14" to ::w14, "w15" to ::w15, "w10" to ::w10
)

fun main(args: Array<String>) {
    // 需要：helper 固定的 jar 目錄（/data/local/tmp）可寫，以及能建立放假 APK 的 /data/app/…（helper 只肯處理這類路徑）。
    // 沒有權限就略過（結束碼 77），不算失敗。
    val canRun = try { W.jarDir.mkdirs(); W.jarDir.isDirectory && W.jarDir.canWrite() && W.prepareApkDir() } catch (_: Throwable) { false }
    if (!canRun) {
        println("SKIP 無法寫入 ${W.jarDir}，或無法建立 ${W.apkDir}（需要 root，或讓這兩個位置可寫）")
        kotlin.system.exitProcess(77)
    }
    val names = if (args.isEmpty()) ALL.map { it.first } else args.toList()
    var failed = 0
    // 一般情境不該有人呼叫 System.exit：若被測程式在途中結束（例如 T_DESTROY 的身分檢查失效），
    // JVM 會以 0 結束、後面的輸出全部消失，看起來像通過。用 halt(98) 把它變成明確的失敗。
    val finished = java.util.concurrent.atomic.AtomicBoolean(false)
    if (names.none { it == "destroy" || it == "destroy-shell" || it == "destroy-root" }) {
        Runtime.getRuntime().addShutdownHook(Thread {
            if (!finished.get()) {
                println("FAIL UNEXPECTED-EXIT  被測程式在測試途中呼叫了 System.exit（例如 T_DESTROY 的身分檢查失效）")
                System.out.flush()
                W.cleanupApkDir()
                Runtime.getRuntime().halt(98)
            }
        })
    }
    for (nm in names) {
        val c = Checks()
        val t0 = System.nanoTime()
        try {
            if (nm == "destroy") wDestroy(c) else if (nm == "destroy-shell") wDestroyShell(c) else if (nm == "destroy-root") wDestroyRoot(c) else (ALL.firstOrNull { it.first == nm }?.second ?: error("未知情境 $nm"))(c)
        } catch (t: Throwable) {
            c.failures.add("$nm 腳本例外: $t\n    " + t.stackTrace.take(8).joinToString("\n    "))
        }
        val el = (System.nanoTime() - t0) / 1e9
        println((if (c.failures.isEmpty()) "PASS " else "FAIL ") + nm + "  檢查=" + c.total + "  用時=" + String.format("%.1f", el) + "s")
        for (x in c.notes) println("  note: $x")
        for (f in c.failures) println("  ✗ $f")
        if (c.failures.isNotEmpty()) failed++
        System.out.flush()
        W.killChildren()
        Binder.oneWayFault = null
    }
    W.resetInstall()
    W.cleanupApkDir()
    finished.set(true)
    kotlin.system.exitProcess(if (failed == 0) 0 else 1)
}
