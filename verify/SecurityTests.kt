import com.surveillance.audio.BootActions
import com.surveillance.audio.callrec.HelperAuth
import com.surveillance.audio.callrec.HelperLane
import com.surveillance.audio.callrec.HelperProtocol
import com.surveillance.audio.callrec.JarStore
import com.surveillance.audio.callrec.LaneEnv
import com.surveillance.audio.callrec.LaneListener
import com.surveillance.audio.callrec.LaneRunner
import com.surveillance.audio.callrec.PcmConvert
import com.surveillance.audio.callrec.PeerPolicy
import com.surveillance.audio.callrec.Scrcpy
import com.surveillance.audio.callrec.ServerProc
import com.surveillance.audio.callrec.StreamConn
import com.surveillance.audio.streaming.AudioStreamingServer
import com.surveillance.audio.streaming.PrivateNet
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.Inet6Address
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.security.MessageDigest
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * 第二份審查（v18）的修補測試：helper 的身分檢查、串流位址過濾、jar 安裝、LaneRunner 的對端確認與收尾、
 * 串流伺服器的檢查順序、開機動作。
 *
 * 多數是純函式（HelperAuth／PeerPolicy／PrivateNet／BootActions），直接窮舉與隨機測；
 * JarStore 用真的暫存目錄與真的檔案權限；LaneRunner 用假程序／假連線；
 * 串流伺服器用 verify/sim/shadowD 的 NanoHTTPD 替身（只記錄 serve() 回了什麼，不開 socket）。
 *
 * 做不到的事（寫在這裡，不假裝測過）：LocalSocket.getPeerCredentials、Binder.getCallingUid、
 * 真的 NanoHTTPD 對 remote-addr 的覆寫、Shizuku 傳進來的 Context——這些只有真機能驗。
 *
 * 執行：-Dproject.root=<專案根目錄>（用來取真正的 scrcpy-server.jar；不給就往上找，找不到就略過那一組並印出提示）。
 */

private typealias St = NanoHTTPD.Response.Status

private var total = 0
private val failures = mutableListOf<String>()
private fun check(name: String, ok: Boolean, detail: () -> String = { "" }) {
    total++
    if (!ok) failures.add(name + (detail().let { if (it.isEmpty()) "" else "  → $it" }))
}

// ───────────────────────── A. helper 的身分判斷（HelperAuth／PeerPolicy） ─────────────────────────

private fun authTests() {
    val H = HelperProtocol

    // T_DESTROY
    check("A1 helper 自己（Shizuku 伺服端是父程序）可以", HelperAuth.destroyAllowed(2000, 2000, -1))
    check("A2 root／system／shell 可以", listOf(0, 1000, 2000, 9999).all { HelperAuth.destroyAllowed(it, 2000, -1) })
    check("A3 沒握手過時，一般 App 不行", !HelperAuth.destroyAllowed(10123, 2000, -1))
    check("A4 已握手的主人可以", HelperAuth.destroyAllowed(10123, 2000, 10123))
    check("A5 別的一般 App 不行（即使已有主人）", !HelperAuth.destroyAllowed(10124, 2000, 10123))
    check("A6 10000 是一般 App 的起點", !HelperAuth.destroyAllowed(10000, 2000, -1) && HelperAuth.destroyAllowed(9999, 2000, -1))
    check("A7 負的 uid（查不到）不放行，連 owner=-1 也不會被當成「相符」",
        !HelperAuth.destroyAllowed(-1, 2000, -1) && !HelperAuth.destroyAllowed(-1, -1, -1) && !HelperAuth.destroyAllowed(-5, 2000, 10123))
    check("A8 helper 以 root 跑時，shell 也在系統層級內", HelperAuth.destroyAllowed(2000, 0, -1))
    check("A8b 「helper 自己的 uid」這一條與數值無關（即使假設它落在一般 App 範圍）", HelperAuth.destroyAllowed(10500, 10500, -1) && !HelperAuth.destroyAllowed(10501, 10500, -1))
    run {
        // 所有一般 App uid：只有主人過得了（helper 自己的 uid 一定在系統層級，不會落在這個範圍）
        var bad = 0
        for (u in 10000..40000) {
            if (HelperAuth.destroyAllowed(u, 2000, -1)) bad++
            if (HelperAuth.destroyAllowed(u, 0, 10555) != (u == 10555)) bad++
        }
        check("A9 10000..40000 的一般 App：沒有主人時全擋，有主人時只放行主人", bad == 0, { "$bad 個例外" })
    }

    // 一般交易
    val codes = listOf(H.T_HELLO, H.T_INSTALL, H.T_START, H.T_STOP, H.T_STATUS)
    check("B1 沒主人：HELLO 可以進", HelperAuth.checkCall(H.T_HELLO, 10123, -1) == null)
    for (c in codes.drop(1)) {
        check("B2 沒主人：交易 $c 被擋（握手之前不能安裝、啟動、停止、查狀態）", HelperAuth.checkCall(c, 10123, -1) == "尚未握手")
    }
    check("B3 沒主人：不認得的代碼也擋", HelperAuth.checkCall(99, 10123, -1) != null && HelperAuth.checkCall(0, 10123, -1) != null)
    check("B3b 沒主人時系統層級呼叫端一樣只能 HELLO", HelperAuth.checkCall(H.T_START, 2000, -1) != null)
    for (c in codes) {
        check("B4 有主人：主人可以呼叫 $c", HelperAuth.checkCall(c, 10123, 10123) == null)
        check("B5 有主人：別的 uid 不行 $c（包括 HELLO：不能搶、也不能探測）", HelperAuth.checkCall(c, 10124, 10123) == "呼叫端 uid 不符")
    }
    check("B6 有主人：shell／root 也不能代替主人呼叫一般交易（它們只能走 T_DESTROY）",
        HelperAuth.checkCall(H.T_START, 2000, 10123) != null && HelperAuth.checkCall(H.T_STOP, 0, 10123) != null)

    // 第一個 HELLO 能不能當主人
    val me = HelperAuth.APP_PACKAGE
    val exp = listOf(me)
    check("C1 系統層級身分不能當主人", listOf(0, 1000, 2000, 9999, -1).all { HelperAuth.rejectNewOwner(it, listOf(me), exp) != null })
    check("C1b 拒絕訊息指出 uid", HelperAuth.rejectNewOwner(2000, listOf(me), exp)!!.contains("2000"))
    check("C2 本 App 的一般 uid 通過", HelperAuth.rejectNewOwner(10123, listOf(me), exp) == null)
    check("C2b 一般 App 的起點 10000 通過、9999 不通過",
        HelperAuth.rejectNewOwner(10000, listOf(me), exp) == null && HelperAuth.rejectNewOwner(9999, listOf(me), exp) != null)
    run {
        val why = HelperAuth.rejectNewOwner(10123, listOf("com.evil.app"), exp)
        check("C3 套件對不上被擋，訊息含 uid 與套件名", why != null && why.contains("10123") && why.contains("com.evil.app"), { "$why" })
    }
    check("C4 查不到套件（null／空清單）維持舊行為放行（fail-open：不能因為檢查本身出錯而讓通話錄音失效）",
        HelperAuth.rejectNewOwner(10123, null, exp) == null && HelperAuth.rejectNewOwner(10123, emptyList(), exp) == null)
    check("C5 共用 uid：清單裡有本 App 就放行", HelperAuth.rejectNewOwner(10123, listOf("a.b.c", me), exp) == null)
    check("C6 沒有可比對的名稱就放行", HelperAuth.rejectNewOwner(10123, listOf("x.y"), emptyList()) == null)
    check("C7 多個可接受名稱（編譯期常數＋Context 給的）", HelperAuth.rejectNewOwner(10123, listOf("alt.name"), listOf(me, "alt.name")) == null)
    check("C8 套件名稱比對是逐字的（大小寫、前後綴都不算）",
        HelperAuth.rejectNewOwner(10123, listOf(me.uppercase()), exp) != null &&
            HelperAuth.rejectNewOwner(10123, listOf("$me.fake"), exp) != null &&
            HelperAuth.rejectNewOwner(10123, listOf("x$me"), exp) != null)

    // T_INSTALL 的 apk 路徑
    val good = listOf(
        "/data/app/~~abc123==/com.surveillance.audio-xyz789==/base.apk",
        "/data/app/com.surveillance.audio-1/base.apk",
        "/mnt/expand/1234-abcd/app/com.surveillance.audio-1/base.apk",
        "/system/app/Foo/Foo.apk", "/product/app/X/X.apk", "/vendor/app/X/X.apk", "/system_ext/app/X/X.apk",
        "/data/app/x/a..b/base.apk", "/data/app/x/..apk"
    )
    for (p in good) check("D1 合理的 APK 路徑通過：$p", HelperAuth.isPlausibleApkPath(p))
    val bad = listOf(
        "", "/a.apk", "/data/app/x.txt", "/data/app/x.apk.bak", "/data/local/tmp/evil.apk", "/sdcard/Download/evil.apk",
        "/data/data/com.x/files/evil.apk", "data/app/x/base.apk", "/data/app/../../data/local/tmp/evil.apk",
        "/data/app/x/../../../etc/passwd.apk", "/data/app/x/../base.apk", "/data/app/x\u0000/base.apk", "/data/app/x/base.apk\u0000",
        "/data/appx/base.apk", "/DATA/app/x/base.apk", " /data/app/x/base.apk", "/data/app/x/base.APK",
        "file:///data/app/x/base.apk", "/proc/self/root/data/app/x/base.apk", "/data/app", "/data/app/",
        "/data/app/x/..", "/data/app/x/../", "//data/app/x/base.apk"
    )
    for (p in bad) check("D2 不合理的路徑被擋：${p.replace("\u0000", "\\0")}", !HelperAuth.isPlausibleApkPath(p))
    check("D3 null 被擋", !HelperAuth.isPlausibleApkPath(null))
    run {
        val base = "/data/app/"
        val p512 = base + "a".repeat(512 - base.length - 4) + ".apk"
        val p513 = base + "a".repeat(513 - base.length - 4) + ".apk"
        check("D4 長度 512 通過、513 被擋", p512.length == 512 && p513.length == 513 && HelperAuth.isPlausibleApkPath(p512) && !HelperAuth.isPlausibleApkPath(p513))
    }

    // 抽象 socket 對端
    check("E1 不要求檢查（expected<0）一律放行", PeerPolicy.mismatch(10123, -1) == null && PeerPolicy.mismatch(0, -1) == null)
    check("E2 查不到對端（peer<0）放行（不因此中斷錄音）", PeerPolicy.mismatch(-1, 2000) == null)
    check("E3 uid 相同放行", PeerPolicy.mismatch(2000, 2000) == null && PeerPolicy.mismatch(0, 0) == null)
    run {
        val m = PeerPolicy.mismatch(10123, 2000)
        check("E4 uid 不同被擋，訊息含雙方 uid", m != null && m.contains("10123") && m.contains("2000"), { "$m" })
    }
    check("E5 root 預期、shell 對端也不行（身分必須逐字相同）", PeerPolicy.mismatch(2000, 0) != null && PeerPolicy.mismatch(0, 2000) != null)
    check("E6 預期 uid 0 與對端 -1：放行", PeerPolicy.mismatch(-1, 0) == null)
}

// ───────────────────────── B. 串流位址過濾（PrivateNet） ─────────────────────────

private fun v4Ok(b: IntArray): Boolean {
    // 用 JDK 的分類當獨立的標準答案：loopback／site-local（10/8、172.16/12、192.168/16）／link-local（169.254/16），
    // 再加上 JDK 沒有的 100.64/10（共享位址，Tailscale 等 VPN 使用）
    val a = InetAddress.getByAddress(ByteArray(4) { b[it].toByte() })
    return a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress || (b[0] == 100 && b[1] in 64..127)
}

private fun v6Ok(by: ByteArray): Boolean {
    fun u(i: Int) = by[i].toInt() and 0xff
    val mapped = (0..9).all { u(it) == 0 } && u(10) == 0xff && u(11) == 0xff
    if (mapped) return v4Ok(intArrayOf(u(12), u(13), u(14), u(15)))
    val a = Inet6Address.getByAddress(null, by, 0)
    val ula = (u(0) and 0xFE) == 0xFC                                  // fc00::/7，JDK 沒有這個分類
    return a.isLoopbackAddress || a.isLinkLocalAddress || ula          // ::1、fe80::/10
}

private fun groups(by: ByteArray) = IntArray(8) { ((by[2 * it].toInt() and 0xff) shl 8) or (by[2 * it + 1].toInt() and 0xff) }

private fun fmtFull(g: IntArray, pad: Boolean, upper: Boolean): String {
    val s = g.joinToString(":") { if (pad) String.format("%04x", it) else Integer.toHexString(it) }
    return if (upper) s.uppercase() else s
}

private fun fmtCompressed(g: IntArray, upper: Boolean): String {
    var bestS = -1; var bestL = 0; var i = 0
    while (i < 8) {
        if (g[i] == 0) { var j = i; while (j < 8 && g[j] == 0) j++; if (j - i > bestL) { bestS = i; bestL = j - i }; i = j } else i++
    }
    val s = if (bestL == 0) g.joinToString(":") { Integer.toHexString(it) } else {
        val head = (0 until bestS).joinToString(":") { Integer.toHexString(g[it]) }
        val tail = (bestS + bestL until 8).joinToString(":") { Integer.toHexString(g[it]) }
        "$head::$tail"
    }
    return if (upper) s.uppercase() else s
}

private val OCT = intArrayOf(0, 1, 9, 10, 11, 99, 100, 101, 126, 127, 128, 168, 169, 170, 171, 172, 173, 191, 192, 193, 223, 224, 254, 255)
private val SEC = intArrayOf(0, 1, 15, 16, 17, 31, 32, 63, 64, 65, 127, 128, 167, 168, 169, 253, 254, 255)

private fun randV4(r: Random): IntArray {
    val a = if (r.nextInt(4) == 0) r.nextInt(256) else OCT[r.nextInt(OCT.size)]
    val b = if (r.nextInt(4) == 0) r.nextInt(256) else SEC[r.nextInt(SEC.size)]
    return intArrayOf(a, b, r.nextInt(256), r.nextInt(256))
}

private fun randV6(r: Random): ByteArray {
    val by = ByteArray(16)
    when (r.nextInt(10)) {
        0 -> r.nextBytes(by)
        1 -> { r.nextBytes(by); by[0] = (0xFC + r.nextInt(2)).toByte() }                                   // fc00::/7
        2 -> { r.nextBytes(by); by[0] = 0xFE.toByte(); by[1] = intArrayOf(0x00, 0x7f, 0x80, 0x81, 0xbf, 0xc0, 0xff, r.nextInt(256))[r.nextInt(8)].toByte() }
        3 -> { by[15] = 1; if (r.nextInt(2) == 0) by[r.nextInt(16)] = (1 + r.nextInt(255)).toByte() }      // ::1 與它的鄰居
        4 -> { val v = randV4(r); by[10] = -1; by[11] = -1; for (i in 0..3) by[12 + i] = v[i].toByte() }    // ::ffff:a.b.c.d
        5 -> { r.nextBytes(by); by[0] = intArrayOf(0xFB, 0xFC, 0xFD, 0xFE, 0xFF, 0x20, 0x00)[r.nextInt(7)].toByte() }
        6 -> { val v = randV4(r); for (i in 0..3) by[12 + i] = v[i].toByte() }                              // ::a.b.c.d（已廢止的相容位址）
        7 -> { by[1] = 0x64; by[2] = 0xff.toByte(); by[3] = 0x9b.toByte(); val v = randV4(r); for (i in 0..3) by[12 + i] = v[i].toByte() } // 64:ff9b::/96
        8 -> { val v = randV4(r); by[10] = -1; by[11] = -1; for (i in 0..3) by[12 + i] = v[i].toByte(); by[r.nextInt(10)] = (1 shl r.nextInt(8)).toByte() } // 幾乎是 mapped
        else -> { r.nextBytes(by); by[0] = 0x20; by[1] = 0x01 }
    }
    return by
}

private fun isMapped(by: ByteArray): Boolean = (0..9).all { by[it].toInt() == 0 } && by[10].toInt() == -1 && by[11].toInt() == -1

private fun strip(raw: String): String {
    var s = raw.trim()
    val slash = s.lastIndexOf('/'); if (slash >= 0) s = s.substring(slash + 1)
    if (s.length >= 2 && s[0] == '[' && s[s.length - 1] == ']') s = s.substring(1, s.length - 1)
    val pct = s.indexOf('%'); if (pct >= 0) s = s.substring(0, pct)
    return s
}

private val V4_RE = Regex("^(0|[1-9][0-9]{0,2})(\\.(0|[1-9][0-9]{0,2})){3}$")
private val CORE_RE = Regex("^[0-9A-Fa-f:.]+$")

/** PrivateNet 說「放行」的字串，必須真的是一個合法的、而且屬於私有範圍的位址（獨立於實作的標準答案）。null＝符合。 */
private fun allowedButWrong(s: String): String? {
    val core = strip(s)
    if (!CORE_RE.matches(core)) return "放行了含奇怪字元的字串: $core"
    if (core.indexOf(':') >= 0) {
        val addr = try { InetAddress.getByName(core) } catch (t: Throwable) { return "JDK 不認得這個 IPv6 字串: $core" }
        val by = addr.address
        val ok = if (by.size == 4) v4Ok(IntArray(4) { by[it].toInt() and 0xff }) else v6Ok(by)
        return if (ok) null else "解析後不是私有位址: ${addr.hostAddress}"
    }
    if (!V4_RE.matches(core)) return "不是嚴格的點分十進位: $core"
    val p = core.split('.').map { it.toInt() }
    if (p.any { it > 255 }) return "超過 255: $core"
    return if (v4Ok(p.toIntArray())) null else "不是私有位址: $core"
}

private fun netTests() {
    val allow = listOf(
        "127.0.0.1", "/127.0.0.1", "localhost/127.0.0.1", "127.255.255.254", "10.0.0.1", "10.255.255.255", "172.16.0.1", "172.31.255.255",
        "192.168.0.1", "192.168.255.255", "169.254.1.1", "100.64.0.1", "100.127.255.255",
        "::1", "/0:0:0:0:0:0:0:1", "[::1]", "fe80::1", "fe80::1%wlan0", "fe80:0:0:0:abcd:1234:5678:9abc%2", "febf::1", "fc00::1", "fd12:3456:789a::1", "fdff:ffff::",
        "::ffff:192.168.1.5", "::ffff:c0a8:105", "0:0:0:0:0:ffff:10.1.2.3", "::FFFF:127.0.0.1", "a/b/10.0.0.1", "  192.168.0.9  ", "192.168.0.9\n", "\t10.0.0.1\r\n", "[fe80::1%eth0]"
    )
    for (a in allow) check("N1 放行：$a", PrivateNet.isAllowed(a))
    val deny = listOf(
        "8.8.8.8", "1.1.1.1", "172.15.255.255", "172.32.0.1", "100.63.255.255", "100.128.0.1", "169.253.0.1", "169.255.0.1",
        "192.167.1.1", "192.169.1.1", "11.0.0.1", "9.255.255.255", "126.0.0.1", "128.0.0.1", "0.0.0.0", "255.255.255.255", "224.0.0.1",
        "2001:4860:4860::8888", "2606:4700::1111", "2001:db8::1", "::", "::ffff:8.8.8.8", "::ffff:808:808", "::ffff:172.32.0.1", "::ffff:0.0.0.1",
        "fec0::1", "fe00::1", "fec0:0:0:1::1", "ff02::1", "fb00::1", "::127.0.0.1", "::10.0.0.1", "64:ff9b::7f00:1", "64:ff9b::a00:1", "::2", "::1:0", "1::1",
        "0:0:0:0:0:fffe:7f00:1", "0:0:0:0:1:ffff:7f00:1", "::1:1", "0:0:0:0:0:1:0:1", "fc00:1:2:3:4:5:6::7"
    )
    for (a in deny) check("N2 擋下：$a", !PrivateNet.isAllowed(a))
    val garbage = listOf(
        null, "", " ", "\t", "example.com", "localhost", "evil.com", "192.168.1", "192.168.1.1.1", "01.2.3.4", "192.168.01.1", "192.168.1.256",
        "192.168.1.-1", "192.168.1.1a", "192.168.1.", ".192.168.1.1", "192..168.1", "１９２.168.1.1", "0x7f.0.0.1", "2130706433", "127.1", "1e2.0.0.1",
        "::1::", ":::", "1::2::3", "12345::1", "1fc00::1", "0fc00::1", "g::1", ":1", "1:", "fe80:::1", "fe80::1::", "1:2:3:4:5:6:7", "1:2:3:4:5:6:7:8:9", "1:2:3:4:5:6:7:8::",
        "::ffff:1.2.3", "::ffff:1.2.3.4.5", "::ffff:1.2.3.4:5", "1.2.3.4::", ":1.2.3.4", "[::1", "::1]", "[[::1]]", "127.0.0.1\u0000", "\u0000", "127 .0.0.1", "127.0. 0.1", "1 27.0.0.1",
        "a".repeat(100), "1".repeat(81), "10.0.0.1/", "/", "//", "host/", "%", "%eth0", "[]", "[", "]"
    )
    for (a in garbage) check("N3 不認得的格式一律不放行：${a?.replace("\u0000", "\\0")?.replace("\n", "\\n")}", !PrivateNet.isAllowed(a))
    check("N3b 長度上限：80 字元內的合法位址不受影響", PrivateNet.isAllowed("fe80:0000:0000:0000:0000:0000:0000:0001%12345678901234567890123456789012345678"))
    check("N3c 超過 80 字元一律不放行", !PrivateNet.isAllowed("127.0.0.1" + " ".repeat(10) + "x".repeat(70)) && !PrivateNet.isAllowed("[::1%" + "x".repeat(80) + "]"))

    val rnd = Random(20261112)
    // 隨機 IPv4：邊界值加隨機值，對照 JDK 的分類
    run {
        var wrong = 0; var first = ""
        repeat(30000) {
            val v = randV4(rnd)
            val s = "${v[0]}.${v[1]}.${v[2]}.${v[3]}"
            val exp = v4Ok(v)
            for (variant in listOf(s, "/$s", "host/$s", " $s ", "[$s]")) {
                if (PrivateNet.isAllowed(variant) != exp) { wrong++; if (first.isEmpty()) first = "$variant 預期 $exp" }
            }
        }
        check("N4 隨機 IPv4（邊界值為主）與 JDK 分類一致", wrong == 0, { "$wrong 筆不一致，例：$first" })
    }
    // 隨機 IPv6：同一個位址的多種寫法（完整、補零、大寫、「::」壓縮、內嵌 IPv4、括號、區域識別碼）結論必須相同
    run {
        var wrong = 0; var first = ""; var allowedN = 0; var deniedN = 0
        repeat(30000) {
            val by = randV6(rnd)
            val g = groups(by)
            val exp = v6Ok(by)
            if (exp) allowedN++ else deniedN++
            val forms = ArrayList<String>()
            forms.add(fmtFull(g, false, false)); forms.add(fmtFull(g, true, true)); forms.add(fmtCompressed(g, false)); forms.add(fmtCompressed(g, true))
            if (isMapped(by)) {
                val d = "${by[12].toInt() and 0xff}.${by[13].toInt() and 0xff}.${by[14].toInt() and 0xff}.${by[15].toInt() and 0xff}"
                forms.add("::ffff:$d"); forms.add("0:0:0:0:0:ffff:$d"); forms.add("::FFFF:$d")
            }
            for (f in forms) for (variant in listOf(f, "[$f]", "/$f", "host.example/$f", "$f%eth0", "[$f%wlan0]", "  $f  ", "$f%12")) {
                if (PrivateNet.isAllowed(variant) != exp) { wrong++; if (first.isEmpty()) first = "$variant 預期 $exp" }
            }
        }
        check("N5 隨機 IPv6 的各種寫法與 JDK 分類（加 fc00::/7）一致", wrong == 0, { "$wrong 筆不一致，例：$first" })
        check("N5b 隨機分布有涵蓋放行與擋下兩邊", allowedN > 3000 && deniedN > 3000, { "放行 $allowedN／擋下 $deniedN" })
    }
    // 變形測試：好的字串動手腳（插入、刪除、替換、交換、複製片段），不能丟例外；放行的就必須真的合法
    run {
        val alphabet = "0123456789abcdefABCDEF:.%/[] gx-\u0000"
        var thrown = 0; var wrong = 0; var first = ""; var hits = 0
        val seeds = ArrayList<String>()
        fun privV4(): IntArray = when (rnd.nextInt(6)) {
            0 -> intArrayOf(10, rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
            1 -> intArrayOf(172, 16 + rnd.nextInt(16), rnd.nextInt(256), rnd.nextInt(256))
            2 -> intArrayOf(192, 168, rnd.nextInt(256), rnd.nextInt(256))
            3 -> intArrayOf(169, 254, rnd.nextInt(256), rnd.nextInt(256))
            4 -> intArrayOf(127, rnd.nextInt(256), rnd.nextInt(256), rnd.nextInt(256))
            else -> intArrayOf(100, 64 + rnd.nextInt(64), rnd.nextInt(256), rnd.nextInt(256))
        }
        fun privV6(): ByteArray { var by = randV6(rnd); var tries = 0; while (!v6Ok(by) && tries++ < 100) by = randV6(rnd); return by }
        repeat(3000) {
            val v4 = if (rnd.nextBoolean()) privV4() else randV4(rnd)
            seeds.add("${v4[0]}.${v4[1]}.${v4[2]}.${v4[3]}")
            val by = if (rnd.nextBoolean()) privV6() else randV6(rnd)
            seeds.add(if (rnd.nextBoolean()) fmtCompressed(groups(by), rnd.nextBoolean()) else fmtFull(groups(by), rnd.nextBoolean(), false))
        }
        repeat(200000) {
            var s = seeds[rnd.nextInt(seeds.size)]
            repeat(1 + rnd.nextInt(3)) {
                val sb = StringBuilder(s)
                when (rnd.nextInt(5)) {
                    0 -> sb.insert(rnd.nextInt(sb.length + 1), alphabet[rnd.nextInt(alphabet.length)])
                    1 -> if (sb.isNotEmpty()) sb.deleteCharAt(rnd.nextInt(sb.length))
                    2 -> if (sb.isNotEmpty()) sb.setCharAt(rnd.nextInt(sb.length), alphabet[rnd.nextInt(alphabet.length)])
                    3 -> if (sb.length >= 2) { val i = rnd.nextInt(sb.length - 1); val c = sb[i]; sb.setCharAt(i, sb[i + 1]); sb.setCharAt(i + 1, c) }
                    else -> if (sb.isNotEmpty()) { val i = rnd.nextInt(sb.length); val j = minOf(sb.length, i + 1 + rnd.nextInt(6)); sb.insert(rnd.nextInt(sb.length + 1), sb.substring(i, j)) }
                }
                s = sb.toString()
            }
            val r = try { PrivateNet.isAllowed(s) } catch (t: Throwable) { thrown++; false }
            if (r) {
                hits++
                val why = allowedButWrong(s)
                if (why != null) { wrong++; if (first.isEmpty()) first = "「$s」$why" }
            }
        }
        check("N6 變形字串：不丟例外", thrown == 0, { "$thrown 次例外" })
        check("N6b 變形字串：被放行的都是合法的私有位址（對照 JDK 與嚴格的 IPv4 格式）", wrong == 0, { "$wrong 筆，例：$first" })
        check("N6c 變形測試有打到放行的案例（不是空轉）", hits > 8000, { "只有 $hits 筆放行" })
    }
    // 純亂數：不丟例外
    run {
        val alphabet = "0123456789abcdefABCDEF:.%/[] gx-\u0000\n"
        var thrown = 0
        repeat(100000) {
            val n = rnd.nextInt(100)
            val sb = StringBuilder()
            repeat(n) { sb.append(alphabet[rnd.nextInt(alphabet.length)]) }
            try { PrivateNet.isAllowed(sb.toString()) } catch (t: Throwable) { thrown++ }
        }
        check("N7 純亂數字串不丟例外", thrown == 0, { "$thrown 次" })
    }
}

// ───────────────────────── C. jar 存放（JarStore） ─────────────────────────

private fun sha(b: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { String.format("%02x", it) }

private class FailingStream(private val good: Int) : InputStream() {
    private var n = 0
    override fun read(): Int { if (n >= good) throw IOException("disk full"); n++; return 0x55 }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (n >= good) throw IOException("disk full")
        val k = minOf(len, good - n)
        for (i in 0 until k) b[off + i] = 0x55
        n += k
        return k
    }
}

private val OWNER_RW = setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)
private fun perms(f: File): Set<PosixFilePermission> = Files.getPosixFilePermissions(f.toPath())
private fun tmpDir(): File = Files.createTempDirectory("sec-jarstore").toFile()

private fun jarTests(root: File?) {
    val rnd = Random(77)
    val payload = ByteArray(100_000).also { rnd.nextBytes(it) }
    val goodSha = sha(payload)
    val size = payload.size.toLong()
    fun src(name: String, data: ByteArray?) = JarStore.Source(name) { data?.let { ByteArrayInputStream(it) } }

    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        var partPermsAtFirstRead: Set<PosixFilePermission>? = null
        val watching = JarStore.Source("A") {
            object : ByteArrayInputStream(payload) {
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (partPermsAtFirstRead == null) { val pf = File(d, "x.jar.part"); if (pf.exists()) partPermsAtFirstRead = perms(pf) }
                    return super.read(b, off, len)
                }
            }
        }
        val r = js.install(listOf(watching))
        check("J1a 內容開始寫入之前，.part 的權限就已經收緊（不留「已寫入、權限還是預設值」的空窗）", partPermsAtFirstRead == OWNER_RW, { "$partPermsAtFirstRead" })
        check("J1 安裝成功", r.file != null && r.file == js.dest && js.isOk(), { r.message })
        check("J1b 訊息說明來源", r.message.contains("A") && r.message.contains("已安裝"), { r.message })
        check("J1c 內容與原始完全一致", r.file != null && r.file!!.readBytes().contentEquals(payload))
        check("J1d 沒有留下 .part", !File(d, "x.jar.part").exists())
        check("J1e 只有擁有者讀寫（不是全域可讀、不可執行）", perms(js.dest) == OWNER_RW, { perms(js.dest).toString() })
        val again = js.install(listOf(src("A", ByteArray(1))))
        check("J1f 再裝一次沿用既有檔案", again.file != null && again.message.contains("已就緒"), { again.message })
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        val t = payload.clone(); t[t.size / 2] = (t[t.size / 2].toInt() xor 1).toByte()
        val r = js.install(listOf(src("A", t)))
        check("J2 竄改一個位元就被拒絕", r.file == null && r.message.contains("雜湊不符"), { r.message })
        check("J2b 拒絕後沒有留下 jar 或 .part", !js.dest.exists() && !File(d, "x.jar.part").exists())
        val r2 = js.install(listOf(src("A", payload.copyOf(payload.size - 1))))
        check("J3 大小不對（被截斷）被拒絕", r2.file == null && r2.message.contains("雜湊不符") && !js.dest.exists() && !File(d, "x.jar.part").exists(), { r2.message })
        val r3 = js.install(listOf(src("A", payload + byteArrayOf(0))))
        check("J3b 大小不對（多一個位元組）被拒絕", r3.file == null && !js.dest.exists())
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val logs = ArrayList<String>(); val js = JarStore(d, "x.jar", size, goodSha) { logs.add(it) }
        val r = js.install(listOf(src("A", null), src("B", payload)))
        check("J4 第一個來源沒有，改用第二個", r.file != null && r.message.contains("B"), { r.message })
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val logs = ArrayList<String>(); val js = JarStore(d, "x.jar", size, goodSha) { logs.add(it) }
        val r = js.install(listOf(JarStore.Source("A") { throw IOException("no permission") }, src("B", payload)))
        check("J5 第一個來源丟例外：記錄下來、改用第二個", r.file != null && r.message.contains("B") && logs.any { it.contains("A") && it.contains("no permission") }, { "${r.message} $logs" })
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        val r = js.install(listOf(JarStore.Source("A") { FailingStream(1000) }, src("B", payload)))
        check("J6 第一個來源寫到一半失敗：不留 .part、改用第二個、內容正確",
            r.file != null && r.file!!.readBytes().contentEquals(payload) && !File(d, "x.jar.part").exists(), { r.message })
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val logs = ArrayList<String>(); val js = JarStore(d, "x.jar", size, goodSha) { logs.add(it) }
        val wrong = payload.clone(); wrong[0] = (wrong[0].toInt() xor 0x7f).toByte()
        val r = js.install(listOf(src("APK", wrong), src("assets", payload)))
        check("J7 第一個來源的內容雜湊不符（例如 APK 更新到一半）：丟掉、改試下一個，最後仍成功",
            r.file != null && r.message.contains("assets") && r.file!!.readBytes().contentEquals(payload) && logs.any { it.contains("APK") && it.contains("雜湊不符") }, { "${r.message} $logs" })
        val d2 = tmpDir(); val js2 = JarStore(d2, "x.jar", size, goodSha)
        val r2 = js2.install(listOf(src("APK", wrong), src("assets", wrong)))
        check("J7b 每個來源都不吻合：整體失敗，訊息是雜湊不符", r2.file == null && r2.message.contains("雜湊不符") && !js2.dest.exists() && !File(d2, "x.jar.part").exists(), { r2.message })
        d.deleteRecursively(); d2.deleteRecursively()
    }
    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        val r = js.install(listOf(src("甲", null), src("乙", null)))
        check("J8 沒有任何來源：訊息列出試過的來源", r.file == null && r.message.contains("找不到") && r.message.contains("甲") && r.message.contains("乙"), { r.message })
        val r2 = js.install(emptyList())
        check("J8b 來源清單是空的也不丟例外", r2.file == null && r2.message.contains("找不到"), { r2.message })
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        js.install(listOf(src("A", payload)))
        // 模擬舊版留下的「全域可讀」檔案，或被別人改過權限
        js.dest.setReadable(true, false); js.dest.setWritable(true, false); js.dest.setExecutable(true, false)
        val before = perms(js.dest)
        var opened = 0
        val r = js.install(listOf(JarStore.Source("A") { opened++; ByteArrayInputStream(payload) }))
        check("J9 沿用既有檔案時不會重新讀來源", r.file != null && opened == 0 && r.message.contains("已就緒"), { "opened=$opened ${r.message}" })
        check("J9b 沿用時順便把權限收回只有擁有者", before.size > 2 && perms(js.dest) == OWNER_RW, { "before=$before after=${perms(js.dest)}" })
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        val corrupt = payload.clone(); corrupt[5] = (corrupt[5].toInt() xor 1).toByte()
        js.dest.writeBytes(corrupt)
        check("J10 既有檔案大小對、內容被改：isOk 抓得到", !js.isOk())
        val r = js.install(listOf(src("A", payload)))
        check("J10b 重新安裝成功、內容正確、權限正確", r.file != null && r.message.contains("已安裝") && js.dest.readBytes().contentEquals(payload) && perms(js.dest) == OWNER_RW, { r.message })
        js.dest.writeBytes(ByteArray(10))
        val r2 = js.install(listOf(src("A", payload)))
        check("J11 既有檔案大小不對：重新安裝", r2.file != null && js.dest.length() == size, { r2.message })
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        File(d, "x.jar.part").writeBytes(ByteArray(7) { 9 })             // 上次當掉留下的半成品
        val r = js.install(listOf(src("A", payload)))
        check("J12 殘留的 .part 會被清掉、不影響安裝", r.file != null && js.isOk() && !File(d, "x.jar.part").exists(), { r.message })
        js.install(listOf(src("A", payload)))
        File(d, "x.jar.part").writeBytes(ByteArray(3))
        js.remove()
        check("J13 remove：jar 與 .part 都清掉", !js.dest.exists() && !File(d, "x.jar.part").exists())
        var threw = false
        try { js.remove(); JarStore(File(d, "不存在的資料夾"), "y.jar", 1, "00").remove() } catch (t: Throwable) { threw = true }
        check("J13b remove 對不存在的檔案／資料夾不丟例外", !threw)
        d.deleteRecursively()
    }
    run {
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha.uppercase())
        val r = js.install(listOf(src("A", payload)))
        check("J14 預期雜湊用大寫寫也認得", r.file != null && js.isOk(), { r.message })
        check("J14b 目錄或不存在的檔案不算 isOk", !js.isOk(d) && !js.isOk(File(d, "nope")))
        d.deleteRecursively()
    }
    run {
        // 寫不進去的位置：父層是一個普通檔案（以 root 跑也擋得住）
        val d = tmpDir(); val blocker = File(d, "blocker"); blocker.writeText("x")
        val js = JarStore(File(blocker, "sub"), "x.jar", size, goodSha)
        var threw = false
        val r = try { js.install(listOf(src("A", payload))) } catch (t: Throwable) { threw = true; null }
        check("J15 目的地寫不進去：回失敗、不丟例外", !threw && r != null && r.file == null, { "${r?.message}" })
        d.deleteRecursively()
    }
    run {
        // 外層保險：連「走訪來源清單」本身都丟例外，install 也不能把例外傳出去（呼叫端是通話錄音的啟動流程）
        val d = tmpDir(); val js = JarStore(d, "x.jar", size, goodSha)
        val boom = object : AbstractList<JarStore.Source>() {
            override val size: Int get() = 1
            override fun get(index: Int): JarStore.Source = throw IllegalStateException("來源清單壞了")
        }
        var threw = false
        val r = try { js.install(boom) } catch (t: Throwable) { threw = true; null }
        check("J15b 來源清單本身丟例外：回失敗、不把例外傳出去", !threw && r != null && r.file == null && r.message.contains("安裝例外"), { "${r?.message}" })
        check("J15c 那次失敗沒有留下 jar 或 .part", !js.dest.exists() && !File(d, "x.jar.part").exists())
        d.deleteRecursively()
    }
    run {
        val d = tmpDir()
        val js = JarStore(d, "../escape.jar", size, goodSha)
        check("J16 檔名固定來自編譯期常數（HelperProtocol.jarFileName 不含路徑分隔）",
            !HelperProtocol.jarFileName().contains('/') && !HelperProtocol.jarFileName().contains("..") && HelperProtocol.jarFileName().endsWith(".jar"))
        check("J16b （附帶）JarStore 本身不處理檔名；呼叫端只給常數", js.dest.name == "escape.jar")
        d.deleteRecursively()
    }

    // 專案裡真正的 jar 要通過 App 內寫死的大小與雜湊
    val jar = root?.let { File(it, "app/src/main/assets/${Scrcpy.JAR_ASSET}") }
    if (jar != null && jar.isFile) {
        val d = tmpDir()
        val js = JarStore(d, HelperProtocol.jarFileName(), Scrcpy.JAR_SIZE, Scrcpy.JAR_SHA256)
        val r = js.install(listOf(JarStore.Source("assets") { jar.inputStream() }))
        check("R1 專案裡真正的 scrcpy-server.jar 符合 App 內寫死的大小與 SHA-256", r.file != null && perms(js.dest) == OWNER_RW, { r.message })
        val bytes = jar.readBytes(); bytes[bytes.size / 3] = (bytes[bytes.size / 3].toInt() xor 1).toByte()
        val d2 = tmpDir()
        val js2 = JarStore(d2, HelperProtocol.jarFileName(), Scrcpy.JAR_SIZE, Scrcpy.JAR_SHA256)
        val r2 = js2.install(listOf(src("tampered", bytes)))
        check("R2 同一支 jar 改一個位元就被拒絕", r2.file == null && r2.message.contains("雜湊不符"), { r2.message })
        d.deleteRecursively(); d2.deleteRecursively()
    } else {
        println("  （略過 R1／R2：找不到專案裡的 scrcpy-server.jar；請以 -Dproject.root=<專案根目錄> 執行）")
    }
}

// ───────────────────────── D. 開機動作 ─────────────────────────

private fun bootTests() {
    check("K1 標準開機完成", BootActions.isBoot("android.intent.action.BOOT_COMPLETED"))
    check("K2 一般快速開機", BootActions.isBoot("android.intent.action.QUICKBOOT_POWERON"))
    check("K3 HTC 快速開機", BootActions.isBoot("com.htc.intent.action.QUICKBOOT_POWERON"))
    check("K4 常數與字串一致", BootActions.QUICKBOOT == "android.intent.action.QUICKBOOT_POWERON" && BootActions.HTC_QUICKBOOT == "com.htc.intent.action.QUICKBOOT_POWERON")
    val no = listOf(null, "", " ", "android.intent.action.BOOT_COMPLETED ", "android.intent.action.boot_completed", "android.intent.action.LOCKED_BOOT_COMPLETED",
        "android.intent.action.USER_PRESENT", "android.intent.action.MY_PACKAGE_REPLACED", "android.intent.action.QUICKBOOT_POWEROFF",
        "com.htc.intent.action.QUICKBOOT_POWEROFF", "com.surveillance.audio.START", "android.intent.action.REBOOT")
    for (a in no) check("K5 不是開機動作：$a", !BootActions.isBoot(a))
}

// ───────────────────────── E. LaneRunner 的對端確認與收尾 ─────────────────────────

private fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
private fun be64(v: Long) = ByteArray(8) { (v ushr (56 - 8 * it)).toByte() }
private fun frame(pts: Long, payload: ByteArray): ByteArray = be64(pts) + be32(payload.size) + payload
private fun deviceMeta(name: String): ByteArray {
    val out = ByteArray(64); val nb = name.toByteArray(Charsets.UTF_8)
    System.arraycopy(nb, 0, out, 0, minOf(nb.size, 63)); return out
}
private fun stereo(frames: Int, l: Int, r: Int): ByteArray {
    val b = ByteArray(frames * 4)
    for (i in 0 until frames) { PcmConvert.put16(b, 4 * i, l); PcmConvert.put16(b, 4 * i + 2, r) }
    return b
}
private fun goodStream(): ByteArray = byteArrayOf(0) + deviceMeta("Pixel") + be32(Scrcpy.CODEC_RAW) + frame(5_000_000L, stereo(1024, 1000, 3000))

private class SConn(private val stream: InputStream, override val peerUid: Int = -1) : StreamConn {
    @Volatile var closed = false
    override val input: InputStream = stream
    override fun close() { closed = true; try { stream.close() } catch (_: Exception) {} }
}

/** 先吐出給定的位元組，之後一直卡住，直到 close()。 */
private class HoldingStream(data: ByteArray) : InputStream() {
    private val head = ByteArrayInputStream(data)
    private val latch = CountDownLatch(1)
    override fun read(): Int { val v = head.read(); if (v >= 0) return v; latch.await(); return -1 }
    override fun read(b: ByteArray, off: Int, len: Int): Int { val n = head.read(b, off, len); if (n >= 0) return n; latch.await(); return -1 }
    override fun close() { latch.countDown() }
}

private enum class Term { IMMEDIATE, AFTER_POLLS, NEVER }

/** 假子程序：destroy() 只是「送 SIGTERM」，是否真的結束由模式決定；destroyForcibly() 才一定結束。 */
private class SProc(
    private val mode: Term,
    pollsAfterTerm: Int = 0,
    private val killThrows: Boolean = false,
    private val aliveThrows: Boolean = false
) : ServerProc {
    val termCalls = AtomicInteger()
    val killCalls = AtomicInteger()
    @Volatile private var termed = false
    @Volatile private var dead = false
    private val pollsLeft = AtomicInteger(pollsAfterTerm)
    override val stdout: InputStream = ByteArrayInputStream(ByteArray(0))
    override fun isAlive(): Boolean {
        if (aliveThrows && termed) throw IllegalStateException("isAlive boom")
        if (dead) return false
        if (!termed) return true
        return when (mode) {
            Term.IMMEDIATE -> { dead = true; false }
            Term.AFTER_POLLS -> if (pollsLeft.getAndDecrement() > 0) true else { dead = true; false }
            Term.NEVER -> true
        }
    }
    override fun exitValue(): Int = if (dead) 143 else -1
    override fun destroy() { termCalls.incrementAndGet(); termed = true }
    override fun destroyForcibly() { killCalls.incrementAndGet(); if (killThrows) throw IllegalStateException("kill boom"); dead = true }
}

private class SEnv(var proc: ServerProc?, var conn: StreamConn?, expected: Int = -1, private val connectFails: Int = 0) : LaneEnv {
    val sleeps = AtomicInteger()
    val connects = AtomicInteger()
    override val expectedPeerUid: Int = expected
    override fun spawn(args: List<String>): ServerProc? = proc
    override fun connect(socketName: String): StreamConn? = if (connects.getAndIncrement() < connectFails) null else conn
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun sleep(ms: Long) { sleeps.incrementAndGet(); try { Thread.sleep(1) } catch (_: InterruptedException) {} }
}

private class SLis : LaneListener {
    val frames = AtomicInteger()
    val events = java.util.Collections.synchronizedList(ArrayList<Pair<Int, String>>())
    val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    override fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int) { frames.incrementAndGet() }
    override fun onEvent(lane: Int, code: Int, msg: String) { events.add(code to msg) }
    override fun onLog(msg: String) { logs.add(msg) }
    fun codes(): List<Int> = synchronized(events) { events.map { it.first } }
    fun everything(): String = synchronized(events) { events.joinToString("\n") { it.second } } + "\n" + synchronized(logs) { logs.joinToString("\n") }
}

private fun waitDone(r: LaneRunner, ms: Long = 5000): Boolean {
    val end = System.currentTimeMillis() + ms
    while (!r.done && System.currentTimeMillis() < end) Thread.sleep(2)
    return r.done
}

private fun laneTests() {
    val H = HelperProtocol
    val scid = 0x1a2b3c4d
    val scidHex = "1a2b3c4d"
    val spec = HelperLane(Scrcpy.SRC_VOICE_CALL)
    val normal = listOf(H.EV_STARTED, H.EV_CONNECTED, H.EV_FIRST_DATA, H.EV_ENDED)

    class Res(val r: LaneRunner, val lis: SLis, val env: SEnv, val conn: SConn, val proc: SProc)
    fun oneRun(peer: Int, expected: Int, lane: HelperLane = spec): Res {
        val proc = SProc(Term.IMMEDIATE)
        val conn = SConn(ByteArrayInputStream(goodStream()), peer)
        val env = SEnv(proc, conn, expected)
        val lis = SLis()
        val r = LaneRunner(0, lane, scid, env, lis, connectTimeoutMs = 2000, connectRetryMs = 2)
        r.start(); waitDone(r)
        return Res(r, lis, env, conn, proc)
    }

    // 對端身分
    run {
        val x = oneRun(peer = 10123, expected = 2000)
        val err = x.lis.events.firstOrNull { it.first == H.EV_ERROR }?.second ?: ""
        check("L1 對端 uid 不符：只有 STARTED 與 ERROR，沒有 CONNECTED", x.lis.codes() == listOf(H.EV_STARTED, H.EV_ERROR), { "${x.lis.codes()}" })
        check("L1b 錯誤訊息指出雙方 uid（對端 10123、預期 2000，不是反過來）", err.contains("對端身分不符") && err.contains("uid=10123") && err.contains("預期 2000"), { err })
        check("L1c 不採用這條連線：沒有任何資料、連線被關閉", x.lis.frames.get() == 0 && x.r.packets == 0L && x.conn.closed)
        check("L1d endReason 記下原因、子程序被要求結束", (x.r.endReason ?: "").contains("對端身分不符") && x.proc.termCalls.get() >= 1, { "${x.r.endReason} term=${x.proc.termCalls.get()}" })
        check("L1e 錯誤訊息不含 scid（它是抽象 socket 名稱的一部分）", !x.lis.everything().contains(scidHex), { x.lis.everything() })
    }
    for ((peer, exp, why) in listOf(
        Triple(2000, 2000, "uid 相符"), Triple(0, 0, "root 對 root"), Triple(-1, 2000, "查不到對端（維持舊行為）"),
        Triple(10123, -1, "沒有要求檢查"), Triple(-1, -1, "兩邊都沒有")
    )) {
        val x = oneRun(peer, exp)
        check("L2 $why：照常運作", x.lis.codes() == normal && x.lis.frames.get() == 1, { "${x.lis.codes()} frames=${x.lis.frames.get()}" })
    }
    // scid 不外洩
    run {
        val x = oneRun(2000, 2000)
        val started = x.lis.events.first { it.first == H.EV_STARTED }.second
        check("L3 STARTED 只說明來源，不帶 scid", started == "source=${Scrcpy.SRC_VOICE_CALL}", { started })
        check("L3b 正常流程的事件與日誌都不含 scid", !x.lis.everything().contains(scidHex) && !x.lis.everything().contains("scrcpy_"), { x.lis.everything() })
        val y = oneRun(2000, 2000, HelperLane(Scrcpy.SRC_VOICE_CALL, dup = true))
        val s2 = y.lis.events.first { it.first == H.EV_STARTED }.second
        check("L3c 雙通道（dup）的說明也不帶 scid", s2 == "source=${Scrcpy.SRC_VOICE_CALL} dup", { s2 })
        val env = SEnv(SProc(Term.IMMEDIATE), null, -1, connectFails = 1_000_000)
        val lis = SLis()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 60, connectRetryMs = 2)
        r.start(); waitDone(r)
        check("L3d 連線逾時的錯誤訊息不含 scid", lis.events.any { it.second.contains("逾時") } && !lis.everything().contains(scidHex), { lis.everything() })
    }

    // stop() 的收尾
    class StopRes(val proc: SProc, val env: SEnv, val dtMs: Long, val r: LaneRunner, val threw: Boolean)
    fun stopCase(mode: Term, polls: Int = 0, killThrows: Boolean = false, aliveThrows: Boolean = false): StopRes {
        val proc = SProc(mode, polls, killThrows, aliveThrows)
        val conn = SConn(HoldingStream(goodStream()), 2000)
        val env = SEnv(proc, conn, 2000)
        val lis = SLis()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 2000, connectRetryMs = 2)
        r.start()
        val end = System.currentTimeMillis() + 3000
        while (lis.frames.get() == 0 && System.currentTimeMillis() < end) Thread.sleep(2)
        val t0 = System.currentTimeMillis()
        val threw = try { r.stop(); false } catch (t: Throwable) { true }
        return StopRes(proc, env, System.currentTimeMillis() - t0, r, threw)
    }
    run {
        val s = stopCase(Term.IMMEDIATE)
        check("L4 子程序收到 SIGTERM 就結束：不補 SIGKILL、不等待", s.proc.killCalls.get() == 0 && s.env.sleeps.get() == 0 && !s.threw && s.r.done, { "kill=${s.proc.killCalls.get()} sleeps=${s.env.sleeps.get()}" })
    }
    run {
        val s = stopCase(Term.AFTER_POLLS, polls = 5)
        check("L5 子程序慢一點才結束（5 次輪詢）：等它，不補 SIGKILL", s.proc.killCalls.get() == 0 && s.env.sleeps.get() == 5 && !s.threw, { "kill=${s.proc.killCalls.get()} sleeps=${s.env.sleeps.get()}" })
    }
    run {
        val s = stopCase(Term.NEVER)
        check("L6 子程序不理 SIGTERM：stop() 補一次 SIGKILL，而且不會無止境地等", s.proc.killCalls.get() == 1 && s.env.sleeps.get() in 10..40 && s.dtMs < 3000 && !s.threw,
            { "kill=${s.proc.killCalls.get()} sleeps=${s.env.sleeps.get()} dt=${s.dtMs}ms" })
        s.r.stop()
        check("L6b 再呼叫一次 stop()：已經死了，不會再補刀", s.proc.killCalls.get() == 1 && !s.threw)
    }
    run {
        val s = stopCase(Term.NEVER, killThrows = true)
        check("L7 SIGKILL 本身丟例外：stop() 不傳出例外", !s.threw && s.proc.killCalls.get() == 1)
    }
    run {
        val s = stopCase(Term.NEVER, aliveThrows = true)
        check("L8 isAlive() 丟例外：stop() 不傳出例外", !s.threw && s.r.done)
    }
    run {
        val env = SEnv(null, null)
        val lis = SLis()
        val r = LaneRunner(0, spec, scid, env, lis)
        r.start(); waitDone(r)
        val threw = try { r.stop(); r.stop(); false } catch (t: Throwable) { true }
        check("L9 子程序根本沒起來：stop() 沒事", !threw && (r.endReason ?: "").contains("無法啟動"), { "${r.endReason}" })
        val r2 = LaneRunner(0, spec, scid, SEnv(SProc(Term.NEVER), null), SLis())
        val threw2 = try { r2.stop(); false } catch (t: Throwable) { true }
        check("L9b 還沒 start() 就 stop()：沒事", !threw2)
    }
    run {
        // 串流自己結束後（子程序已被 destroy 一次），之後才 stop()：照樣確認
        val proc = SProc(Term.NEVER)
        val env = SEnv(proc, SConn(ByteArrayInputStream(goodStream()), 2000), 2000)
        val lis = SLis()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 2000, connectRetryMs = 2)
        r.start(); waitDone(r)
        check("L10 串流自己結束時先送 SIGTERM", lis.codes() == normal && proc.termCalls.get() >= 1 && proc.killCalls.get() == 0)
        r.stop()
        check("L10b 之後 stop() 發現它還活著就補刀", proc.killCalls.get() == 1)
    }
}

// ───────────────────────── F. 串流伺服器的檢查順序（以 NanoHTTPD 替身） ─────────────────────────

private class FakeSession(
    override val uri: String,
    token: String?,
    private val hdrs: Map<String, String>,
    private val headersThrow: Boolean = false
) : NanoHTTPD.IHTTPSession {
    override val parameters: Map<String, List<String>> = if (token == null) emptyMap() else mapOf("token" to listOf(token))
    override val headers: Map<String, String> get() = if (headersThrow) throw IllegalStateException("boom") else hdrs
}

private fun serverTests() {
    fun <T> withServer(block: (AudioStreamingServer) -> T): T {
        val srv = AudioStreamingServer.create(intArrayOf(0))
        try { return block(srv) } finally { try { srv.shutdown() } catch (_: Throwable) {} }
    }
    fun ask(srv: AudioStreamingServer, uri: String = "/live.aac", token: String? = srv.token, hdrs: Map<String, String> = emptyMap(), throwing: Boolean = false) =
        srv.serve(FakeSession(uri, token, hdrs, throwing))

    withServer { srv ->
        check("S0 token 是 32 個十六進位字元", Regex("^[0-9a-f]{32}$").matches(srv.token), { srv.token })
    }
    withServer { srv ->
        val r = ask(srv, hdrs = mapOf("remote-addr" to "192.168.1.5"))
        check("S1 區網位址＋正確 token：放行", r.status == St.OK && r.chunked && r.mime == "audio/aac", { "${r.status}" })
        check("S1b 回應帶 Referrer-Policy／Cache-Control／nosniff",
            r.headers["Referrer-Policy"] == "no-referrer" && r.headers["Cache-Control"] == "no-store" && r.headers["X-Content-Type-Options"] == "nosniff", { "${r.headers}" })
    }
    withServer { srv ->
        check("S2 公開位址＋正確 token：403（位址檢查在 token 之前）", ask(srv, hdrs = mapOf("remote-addr" to "8.8.8.8")).status == St.FORBIDDEN)
        check("S2b 公開位址＋錯的 token：還是 403（不透露 token 對不對）", ask(srv, token = "wrong", hdrs = mapOf("remote-addr" to "8.8.8.8")).status == St.FORBIDDEN)
        check("S2c 公開位址＋沒給 token：403", ask(srv, token = null, hdrs = mapOf("remote-addr" to "2001:4860:4860::8888")).status == St.FORBIDDEN)
        check("S2d 公開位址＋不存在的路徑：403（位址先於路徑）", ask(srv, uri = "/other", hdrs = mapOf("remote-addr" to "8.8.8.8")).status == St.FORBIDDEN)
    }
    withServer { srv ->
        check("S3 區網位址＋錯的 token：401", ask(srv, token = "wrong", hdrs = mapOf("remote-addr" to "10.1.2.3")).status == St.UNAUTHORIZED)
        check("S3b 區網位址＋沒給 token：401", ask(srv, token = null, hdrs = mapOf("remote-addr" to "10.1.2.3")).status == St.UNAUTHORIZED)
        check("S3c 區網位址＋長度不同的 token：401", ask(srv, token = srv.token + "0", hdrs = mapOf("remote-addr" to "10.1.2.3")).status == St.UNAUTHORIZED)
        check("S3d 區網位址＋不存在的路徑：404", ask(srv, uri = "/other", hdrs = mapOf("remote-addr" to "10.1.2.3")).status == St.NOT_FOUND)
    }
    withServer { srv ->
        check("S4 沒有 remote-addr 時改看 http-client-ip：公開位址 403", ask(srv, hdrs = mapOf("http-client-ip" to "8.8.8.8")).status == St.FORBIDDEN)
        check("S4b 只有 http-client-ip 且是區網位址：放行", ask(srv, hdrs = mapOf("http-client-ip" to "192.168.0.7")).status == St.OK)
    }
    withServer { srv ->
        check("S5 兩個標頭都沒有（查不到位址）：維持舊行為，只靠 token——對的放行", ask(srv).status == St.OK)
    }
    withServer { srv ->
        check("S5b 兩個標頭都沒有：錯的 token 401", ask(srv, token = "x").status == St.UNAUTHORIZED)
        check("S5c 位址是空白字串：視同沒有，只靠 token", ask(srv, hdrs = mapOf("remote-addr" to "  ")).status == St.OK)
    }
    withServer { srv ->
        check("S6 讀標頭時丟例外：視同沒有位址（不讓伺服器因此炸掉）", ask(srv, throwing = true).status == St.OK)
        check("S6b 讀標頭時丟例外＋錯的 token：401", ask(srv, token = "x", throwing = true).status == St.UNAUTHORIZED)
    }
    withServer { srv ->
        check("S7 remote-addr 優先於 http-client-ip（兩者在真實伺服器上永遠相同，這裡只確認取用順序）",
            ask(srv, hdrs = mapOf("remote-addr" to "10.0.0.1", "http-client-ip" to "8.8.8.8")).status == St.OK)
    }
    withServer { srv ->
        check("S8 無法辨識的位址字串：擋下（不是放行）", ask(srv, hdrs = mapOf("remote-addr" to "not-an-ip")).status == St.FORBIDDEN)
        check("S8b IPv6 區網位址（含區域識別碼）放行", ask(srv, hdrs = mapOf("remote-addr" to "fe80::1%wlan0")).status == St.OK)
    }
    withServer { srv ->
        // 被擋下的請求不佔名額；名額用完之後第 5 個才是 503
        repeat(20) { ask(srv, hdrs = mapOf("remote-addr" to "8.8.8.8")) }
        val ok = (1..4).map { ask(srv, hdrs = mapOf("remote-addr" to "192.168.1.5")).status }
        val fifth = ask(srv, hdrs = mapOf("remote-addr" to "192.168.1.5")).status
        check("S9 被擋下的請求不佔名額：前 4 個放行", ok.all { it == St.OK }, { "$ok" })
        check("S9b 第 5 個 503（上限不變）", fifth == St.SERVICE_UNAVAILABLE, { "$fifth" })
    }
}

// ───────────────────────── 執行 ─────────────────────────

private fun findRoot(): File? {
    System.getProperty("project.root")?.let { val f = File(it); if (File(f, "app/src/main/assets/scrcpy-server.jar").isFile) return f }
    var d: File? = File("").absoluteFile
    while (d != null) { if (File(d, "app/src/main/assets/scrcpy-server.jar").isFile) return d; d = d.parentFile }
    return null
}

fun main() {
    val root = findRoot()
    authTests()
    netTests()
    jarTests(root)
    bootTests()
    laneTests()
    serverTests()
    println("檢查 $total 項，失敗 ${failures.size} 項")
    failures.forEach { println("  ✗ $it") }
    kotlin.system.exitProcess(if (failures.isEmpty()) 0 else 1)
}
