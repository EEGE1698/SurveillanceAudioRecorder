import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import com.surveillance.audio.storage.NameOrderModel
import com.surveillance.audio.storage.NameTemplate
import com.surveillance.audio.storage.RecordSort
import com.surveillance.audio.storage.RecordingEntry
import com.surveillance.audio.storage.RecordingLedger
import com.surveillance.audio.storage.RenameCoordinator
import com.surveillance.audio.storage.RenameRules
import com.surveillance.audio.storage.SortMode
import com.surveillance.audio.storage.sanitizeAacName
import java.io.File
import java.nio.file.Files
import java.util.Random

/**
 * 檔名順序、列表排序、列表改名的測試（第二十輪）。
 *
 * 前三組是純邏輯（NameTemplate／RecordSort／RenameRules）。第四組用「真的」帳本（RecordingLedger）與真的檔案，
 * 只把外界動作（儲存層、WorkManager）換成會記錄呼叫順序的替身，驗證改名流程的順序與狀態。
 *
 * 最重要的兩條性質：
 *  1. 預設設定下，新檔名與舊版逐字相同（升級後沒有任何人的檔名會變）。
 *  2. 不論使用者怎麼排順序，產生的檔名永遠合法、不重複，而且類型（通話／環境／重點）一定認得出來。
 */

private typealias Tok = NameTemplate.Token

private var total = 0
private val failures = mutableListOf<String>()
private fun check(name: String, ok: Boolean, detail: () -> String = { "" }) {
    total++
    if (!ok) failures.add(name + (detail().let { if (it.isEmpty()) "" else "  → $it" }))
}

// ───────────────────────── 1. 檔名順序範本 ─────────────────────────

private val TYPES = listOf("REC", "CALL", "BOOKMARK")
private fun kindFor(type: String) = when (type) {
    "CALL" -> NameTemplate.Kind.CALL
    "BOOKMARK" -> NameTemplate.Kind.BOOKMARK
    else -> NameTemplate.Kind.REC
}

private fun permutations(s: String): List<String> =
    if (s.length <= 1) listOf(s)
    else s.flatMap { c -> permutations(s.replaceFirst(c.toString(), "")).map { c + it } }

private fun templateTests() {
    val rnd = Random(2001)

    // T1：預設順序與舊版逐字相同（隨機輸入）
    run {
        var bad = 0
        repeat(5000) {
            val type = TYPES[rnd.nextInt(3)]
            val date = "20%02d%02d%02d".format(rnd.nextInt(60), 1 + rnd.nextInt(12), 1 + rnd.nextInt(28))
            val time = "%02d%02d%02d".format(rnd.nextInt(24), rnd.nextInt(60), rnd.nextInt(60))
            val ses = (1..6).map { "0123456789abcdef"[rnd.nextInt(16)] }.joinToString("")
            val seq = if (type == "BOOKMARK") null else rnd.nextInt(100000)
            val legacy = if (seq == null) "${type}_${date}_${time}_${ses}.aac" else "${type}_${date}_${time}_${ses}_$seq.aac"   // 舊版原樣
            if (NameTemplate.format(NameTemplate.DEFAULT_ORDER, "", false, type, date, time, ses, seq) != legacy) bad++
            if (NameTemplate.format(null, null, false, type, date, time, ses, seq) != legacy) bad++
        }
        check("T1 預設順序（含設定缺漏時）與舊版檔名逐字相同，5000 組隨機輸入", bad == 0, { "不同 $bad 組" })
    }

    // T2：normalizeOrder
    run {
        fun n(s: String?) = NameTemplate.normalizeOrder(s)
        check("T2 null／空字串／亂碼 → 預設", n(null) == "TDHSN" && n("") == "TDHSN" && n("xyz!") == "TDHSN")
        check("T2 合法順序原樣保留（不分大小寫）", n("NSHDT") == "NSHDT" && n("nshdt") == "NSHDT" && n("DHTSN") == "DHTSN")
        check("T2 重複項目只留第一個", n("TTDD") == "TDHSN" && n("DTDTHSN") == "DTHSN")
        check("T2 缺少的必備項目補在最後", n("L") == "LTDHSN" && n("DL") == "DLTHSN" && n("SN") == "SNTDH")
        check("T2 自訂名稱可放在任何位置", n("TDHSNL") == "TDHSNL" && n("LTDHSN") == "LTDHSN")
        var bad = 0
        val pool = "TDHSNLtdhsnlXYZ _-é中😀\u0000"
        repeat(5000) {
            val raw = (0 until rnd.nextInt(14)).map { pool[rnd.nextInt(pool.length)] }.joinToString("")
            val o = n(raw)
            val req = listOf('T', 'D', 'H', 'S', 'N')
            if (!req.all { c -> o.count { it == c } == 1 } || o.count { it == 'L' } > 1 || o.any { it !in "TDHSNL" } || n(o) != o) bad++
        }
        check("T2 隨機字串：必備項目各一個、L 至多一個、只含合法代號、冪等（5000 組）", bad == 0, { "壞 $bad" })
    }

    // T3：所有順序 × 三種類型：合法、完整、順序正確、類型認得出來
    run {
        var bad = 0
        var n = 0
        var firstBad = ""
        val perms = permutations("TDHSN")
        for (p in perms) {
            val orders = listOf(p) + (0..5).map { i -> p.substring(0, minOf(i, p.length)) + "L" + p.substring(minOf(i, p.length)) }
            for (o in orders) for (pad in listOf(false, true)) for (label in listOf("", "辦公室", "CALL")) for (type in TYPES) {
                n++
                val seq = if (type == "BOOKMARK") null else 7
                val name = NameTemplate.format(o, label, pad, type, "20261112", "153000", "ab12cd", seq)
                val lab = NameTemplate.sanitizeLabel(label)
                val expect = ArrayList<String>()
                for (c in o) when (c) {
                    'T' -> expect.add(type); 'D' -> expect.add("20261112"); 'H' -> expect.add("153000"); 'S' -> expect.add("ab12cd")
                    'N' -> if (seq != null) expect.add(if (pad) "007" else "7")
                    'L' -> if (lab.isNotEmpty()) expect.add(lab)
                }
                val ok = name.endsWith(".aac") && name.dropLast(4).split('_') == expect &&
                    sanitizeAacName(name.dropLast(4)) == name && name.toByteArray().size <= 200 &&
                    NameTemplate.kindOf(name) == kindFor(type)
                if (!ok) { bad++; if (firstBad.isEmpty()) firstBad = "order=$o pad=$pad label=$label type=$type → $name 期望項目=$expect kind=${NameTemplate.kindOf(name)}" }
            }
        }
        check("T3 全部 ${perms.size} 種順序（含自訂名稱各位置、補零、三種類型，共 $n 組）：項目完整且順序正確、合法、類型認得出", bad == 0, { "壞 $bad，例如 $firstBad" })
    }

    // T4：不重複
    run {
        var dup = 0
        repeat(40) {
            val o = NameTemplate.normalizeOrder((0 until 8).map { "TDHSNL"[rnd.nextInt(6)] }.joinToString(""))
            val seen = HashSet<String>()
            for (s in 0 until 20) for (q in 0 until 30) {
                val ses = "s%05d".format(s)
                if (!seen.add(NameTemplate.format(o, "x", rnd.nextBoolean().let { false }, "REC", "20261112", "153000", ses, q))) dup++
            }
        }
        check("T4 同一秒內 20 個場次 × 30 段，任何順序都不重複", dup == 0, { "重複 $dup" })
    }

    // T5：自訂名稱清洗
    run {
        fun l(s: String?) = NameTemplate.sanitizeLabel(s)
        check("T5 空白、底線改成「-」，連續的合併", l(" 辦 公 室 ") == "辦-公-室" && l("a_b") == "a-b" && l("a  _  b") == "a-b")
        check("T5 非法字元與控制字元被拿掉", l("a/b\\c:d*e?f\"g<h>i|j") == "abcdefghij" && l("a\u0000b\u001Fc") == "abc")
        check("T5 類型字樣會被避開（不分大小寫），避免被誤判成別的類型", l("CALL") == "CALL-" && l("rec") == "rec-" && l("BoOkMaRk") == "BoOkMaRk-")
        check("T5 開頭的「.」「-」去掉、全是符號就是空", l("..x") == "x" && l("---") == "" && l("...") == "" && l(null) == "" && l("") == "")
        check("T5 最長 20 字", l("x".repeat(100)).length == 20 && NameTemplate.LABEL_MAX_CHARS == 20)
        val emoji = l("a".repeat(NameTemplate.LABEL_MAX_CHARS - 1) + "😀😀")
        check("T5 截斷不會切在 emoji 中間（不留下孤立的代理字元）",
            emoji.none { Character.isSurrogate(it) } || (emoji.indices.all { i ->
                !Character.isHighSurrogate(emoji[i]) || (i + 1 < emoji.length && Character.isLowSurrogate(emoji[i + 1])) }), { emoji })
        check("T5 落單的代理字元（被截斷的表情符號）被丟掉，完整的表情符號保留",
            l("a\uD83Db") == "ab" && l("\uDE00x") == "x" && l("x\uD83D") == "x" && l("a😀b") == "a😀b" && l("😀") == "😀")
        check("T5 清洗結果一定是合法 UTF-16（能無損來回轉成 UTF-8）", listOf("a\uD83D", "\uDE00\uD83D", "😀😀😀", "x😀\uDE00y").all {
            val c = l(it); String(c.toByteArray(Charsets.UTF_8), Charsets.UTF_8) == c })
        check("T5 清洗是冪等的", listOf(" 辦 公 室 ", "CALL", "a_b", "x".repeat(40), "..a.").all { l(l(it)) == l(it) })
    }

    // T6：段號補零
    run {
        check("T6 補零：7 → 007、1234 → 1234",
            NameTemplate.format("TDHSN", "", true, "REC", "20261112", "153000", "ab12cd", 7).endsWith("_007.aac") &&
            NameTemplate.format("TDHSN", "", true, "REC", "20261112", "153000", "ab12cd", 1234).endsWith("_1234.aac"))
        check("T6 不補零：7 → 7", NameTemplate.format("TDHSN", "", false, "REC", "20261112", "153000", "ab12cd", 7).endsWith("_7.aac"))
    }

    // T7：異常輸入不丟例外、一定有 .aac
    run {
        check("T7 舊格式的樣子固定（退回時用）", NameTemplate.legacy("REC", "20261112", "153000", "ab12cd", 3) == "REC_20261112_153000_ab12cd_3.aac" &&
            NameTemplate.legacy("BOOKMARK", "20261112", "153000", "ab12cd", null) == "BOOKMARK_20261112_153000_ab12cd.aac")
        check("T7 預設順序常數是 TDHSN", NameTemplate.DEFAULT_ORDER == "TDHSN" && NameTemplate.normalizeOrder(NameTemplate.DEFAULT_ORDER) == "TDHSN")
        val huge = "x".repeat(300)
        for (o in listOf("TDHSN", "DHSNT", "SNHDT", "LTDHSN")) {
            val name = NameTemplate.format(o, "辦公室", false, "REC", "20261112", "153000", huge, 1)
            check("T7 組出來的名稱超過上限（場次碼異常過長，順序 $o）：退回舊格式、不丟例外", name == NameTemplate.legacy("REC", "20261112", "153000", huge, 1))
        }
    }

    // T8：由檔名判斷類型
    run {
        fun k(s: String) = NameTemplate.kindOf(s)
        val C = NameTemplate.Kind.CALL; val R = NameTemplate.Kind.REC; val B = NameTemplate.Kind.BOOKMARK; val O = NameTemplate.Kind.OTHER
        check("T8 舊格式", k("CALL_20261112_153000_ab12cd_0.aac") == C && k("REC_20261112_153000_ab12cd_3.aac") == R && k("BOOKMARK_20261112_153000_ab12cd.aac") == B)
        check("T8 新格式（任何順序）", k("20261112_153000_CALL_ab12cd_3.aac") == C && k("20261112_153000_ab12cd_3_REC.aac") == R && k("ab12cd_20261112_153000_BOOKMARK.aac") == B)
        check("T8 舊規則：以 CALL_ 開頭一律算通話（使用者改過名也一樣）", k("CALL_媽媽.aac") == C)
        check("T8 只是開頭長得像的名字不算通話", k("CALLER_notes.aac") == O && k("CALLS.aac") == O && k("RECORD_1.aac") == O && k("BOOKMARKS.aac") == O)
        check("T8 使用者自己取的名字不會被誤判（沒有日期＋時間）", k("客戶_CALL_備忘.aac") == O && k("我的會議.aac") == O && k("meeting_REC_notes.aac") == O)
        check("T8 日期與時間被拆開也認得出（場次碼夾在中間、自訂名稱在前）",
            k("20261112_ab12cd_153000_CALL_3.aac") == C && k("辦公室_REC_20261112_ab12cd_153000_7.aac") == R && k("ab12cd_20261112_BOOKMARK_153000.aac") == B)
        check("T8 只有日期、或只有時間，不算新格式（避免誤判使用者自己取的名字）",
            k("客戶_CALL_20261112.aac") == O && k("meeting_CALL_153000.aac") == O && k("20261112_REC_notes.aac") == O)
        check("T8 舊規則：以 REC_／BOOKMARK_ 開頭的算環境／重點", k("REC_notes.aac") == R && k("BOOKMARK_notes.aac") == B)
        check("T8 沒有 .aac 也能判斷", k("20261112_153000_CALL_ab12cd_3") == C)
    }

    // T9：模糊測試
    run {
        var bad = 0; var thrown = 0; var first = ""
        val pool = "TDHSNLtdhsnl_-./\\:*?\"<>| 中é😀\u0000\u0007ABC123"
        repeat(30000) {
            val order = (0 until rnd.nextInt(12)).map { pool[rnd.nextInt(pool.length)] }.joinToString("")
            val label = (0 until rnd.nextInt(30)).map { pool[rnd.nextInt(pool.length)] }.joinToString("")
            val type = TYPES[rnd.nextInt(3)]
            val seq = if (type == "BOOKMARK") null else rnd.nextInt(1000)
            try {
                val name = NameTemplate.format(order, label, rnd.nextBoolean(), type, "20261112", "153000", "ab12cd", seq)
                val ok = sanitizeAacName(name.dropLast(4)) == name && name.endsWith(".aac") && NameTemplate.kindOf(name) == kindFor(type)
                if (!ok) { bad++; if (first.isEmpty()) first = "order=${order.map { it.code }} label=${label.map { it.code }} → $name" }
            } catch (t: Throwable) { thrown++ }
        }
        check("T9 30000 組隨機（含非法字元、控制字元、emoji）：永遠合法、類型不變、不丟例外", bad == 0 && thrown == 0, { "不合法 $bad、例外 $thrown，例如 $first" })
    }
}

// ───────────────────────── 2. 列表排序 ─────────────────────────

private data class Item(val name: String, val size: Long, val time: Long)

private fun sortTests() {
    val rnd = Random(2002)
    fun cmp(m: SortMode) = RecordSort.comparator<Item>(m, { it.name }, { it.size }, { it.time })

    // S1：自然排序
    run {
        fun c(a: String, b: String) = RecordSort.naturalCompare(a, b)
        check("S1 數字依大小：seg2 < seg10、_9 < _10", c("seg2", "seg10") < 0 && c("REC_x_9.aac", "REC_x_10.aac") < 0 && c("seg10", "seg2") > 0)
        check("S1 不分大小寫", c("abc", "ABD") < 0 && c("ABC", "abc") == 0)
        check("S1 前導零：2 與 02 數值相等、不是 10 之後", c("a02", "a10") < 0 && c("a2", "a02") == 0)
        check("S1 前綴較短的在前", c("abc", "abcd") < 0 && c("", "a") < 0 && c("a", "a") == 0)
        check("S1 超長數字不溢位（用字串比、不轉整數）", c("a" + "9".repeat(40), "a1" + "0".repeat(40)) < 0)
        check("S1 中文與數字混合", c("錄音2", "錄音10") < 0 && c("錄音10", "錄音2") > 0)
    }

    // S2：每種模式的排序結果符合主要鍵；亂數資料不觸發「比較器不一致」例外（TimSort 的契約檢查）
    run {
        val names = listOf("REC_20261112_153000_ab12cd_%d.aac", "CALL_20261112_153000_ab12cd_%d.aac", "會議%d.aac", "Memo%d.aac", "memo%d.aac", "a%d.aac", "x_%d_y.aac")
        var bad = 0; var thrown = 0
        repeat(300) {
            val list = ArrayList<Item>()
            val used = HashSet<String>()
            repeat(150) {
                val nm = names[rnd.nextInt(names.size)].format(rnd.nextInt(120))
                if (used.add(nm)) list.add(Item(nm, rnd.nextInt(8).toLong() * 1000, rnd.nextInt(10).toLong()))
            }
            for (m in SortMode.values()) {
                try {
                    val s = list.shuffled(rnd).sortedWith(cmp(m))
                    for (i in 0 until s.size - 1) {
                        val a = s[i]; val b = s[i + 1]
                        val primary = when (m) {
                            SortMode.NEWEST -> b.time.compareTo(a.time)
                            SortMode.OLDEST -> a.time.compareTo(b.time)
                            SortMode.SIZE_DESC -> b.size.compareTo(a.size)
                            SortMode.SIZE_ASC -> a.size.compareTo(b.size)
                            SortMode.NAME_ASC -> RecordSort.naturalCompare(a.name, b.name)
                            SortMode.NAME_DESC -> RecordSort.naturalCompare(b.name, a.name)
                        }
                        if (primary > 0) { bad++; break }
                    }
                } catch (t: Throwable) { thrown++ }
            }
        }
        check("S2 六種模式 × 300 份隨機資料：主要鍵順序正確", bad == 0, { "錯 $bad" })
        check("S2 比較器通過 TimSort 的一致性檢查（沒有 Comparison method violates…）", thrown == 0, { "例外 $thrown" })
    }

    // S3：結果與輸入順序無關（名稱都不同時是全序）
    run {
        var bad = 0
        repeat(200) {
            val list = (0 until 60).map { Item("%s%d_%s.aac".format(if (rnd.nextBoolean()) "n" else "N", rnd.nextInt(30), "abc"[rnd.nextInt(3)]), rnd.nextInt(5) * 100L, rnd.nextInt(5).toLong()) }.distinctBy { it.name }
            for (m in SortMode.values()) {
                val a = list.shuffled(rnd).sortedWith(cmp(m)); val b = list.shuffled(rnd).sortedWith(cmp(m))
                if (a != b) bad++
            }
        }
        check("S3 輸入順序不同，排出來的結果完全一樣（確定性）", bad == 0, { "不同 $bad" })
    }

    // S4：設定值
    run {
        check("S4 讀不懂的設定值退回預設（最新在前）", SortMode.fromCode(null) == SortMode.NEWEST && SortMode.fromCode("???") == SortMode.NEWEST && SortMode.fromCode("") == SortMode.NEWEST)
        check("S4 每個代號都能來回轉換、代號不重複", SortMode.values().all { SortMode.fromCode(it.code) == it } && SortMode.values().map { it.code }.toSet().size == SortMode.values().size)
        check("S4 預設是最新在前（與舊版列表一致）", SortMode.DEFAULT == SortMode.NEWEST)
    }

    // S5：與舊版「依修改時間由新到舊」一致（時間不同時）
    run {
        val list = (0 until 100).map { Item("f$it.aac", 1, it.toLong()) }.shuffled(rnd)
        val legacy = list.sortedByDescending { it.time }
        check("S5 預設排序與舊版 sortedByDescending { lastModified } 結果相同", list.sortedWith(cmp(SortMode.NEWEST)) == legacy)
    }
}

// ───────────────────────── 3. 改名輸入檢查 ─────────────────────────

private fun renameRulesTests() {
    val rnd = Random(2003)
    fun ok(r: RenameRules.Check) = (r as? RenameRules.Check.Ok)?.fileName
    fun bad(r: RenameRules.Check) = (r as? RenameRules.Check.Bad)?.message

    check("R1 一般名稱：自動補 .aac", ok(RenameRules.check("我的會議", "REC_a.aac", emptyList())) == "我的會議.aac")
    check("R1 自己打了 .aac（不分大小寫）不會變成 .aac.aac", ok(RenameRules.check("x.aac", "o.aac", emptyList())) == "x.aac" && ok(RenameRules.check("x.AAC", "o.aac", emptyList())) == "x.aac")
    check("R1 頭尾空白被去掉", ok(RenameRules.check("  spaced  ", "o.aac", emptyList())) == "spaced.aac")
    check("R2 空白", bad(RenameRules.check("   ", "o.aac", emptyList()))?.contains("空白") == true && bad(RenameRules.check(".aac", "o.aac", emptyList())) != null)
    check("R2 以點開頭（隱藏檔）", bad(RenameRules.check(".hidden", "o.aac", emptyList()))?.contains("開頭") == true)
    for (ch in "/\\:*?\"<>|") check("R2 非法字元「$ch」會指出是哪一個", bad(RenameRules.check("a${ch}b", "o.aac", emptyList()))?.contains(ch.toString()) == true)
    check("R2 控制字元", bad(RenameRules.check("a\u0007b", "o.aac", emptyList()))?.contains("控制") == true)
    check("R2 落單的代理字元（被截斷的表情符號）", bad(RenameRules.check("a\uD83D", "o.aac", emptyList()))?.contains("不完整") == true &&
        bad(RenameRules.check("\uDE00a", "o.aac", emptyList())) != null)
    check("R2 完整的表情符號可以", ok(RenameRules.check("開會😀", "o.aac", emptyList())) == "開會😀.aac")
    check("R3 長度以 UTF-8 位元組計：65 個中文字可、66 個不行",
        ok(RenameRules.check("字".repeat(65), "o.aac", emptyList())) != null && bad(RenameRules.check("字".repeat(66), "o.aac", emptyList()))?.contains("太長") == true)
    check("R3 英數字：196 字可、197 字不行",
        ok(RenameRules.check("a".repeat(196), "o.aac", emptyList())) != null && bad(RenameRules.check("a".repeat(197), "o.aac", emptyList()))?.contains("太長") == true)
    check("R4 與現在相同 → 不需動作", RenameRules.check("o", "o.aac", emptyList()) is RenameRules.Check.Unchanged && RenameRules.check("o.aac", "o.aac", emptyList()) is RenameRules.Check.Unchanged)
    check("R5 同名（只差大小寫也算，因為共用儲存空間不分大小寫）", bad(RenameRules.check("foo", "o.aac", listOf("Foo.aac")))?.contains("同名") == true)
    check("R5 其他名稱不同就通過", ok(RenameRules.check("foo", "o.aac", listOf("bar.aac", "Foo2.aac"))) == "foo.aac")
    check("R5 只改大小寫（Foo → foo）：清單裡的自己不算撞名", ok(RenameRules.check("foo", "Foo.aac", listOf("Foo.aac", "bar.aac"))) == "foo.aac")
    check("R5 清單裡包含自己不算撞名", ok(RenameRules.check("new", "o.aac", listOf("o.aac", "other.aac"))) == "new.aac")

    // R6：與儲存層用同一套規則——通過就一定能被 sanitizeAacName 接受，而且結果完全相同
    var mismatch = 0
    val pool = "abcXYZ019 _-.中é😀/\\:*?\"<>|\u0000\u0007"
    repeat(30000) {
        val raw = (0 until rnd.nextInt(30)).map { pool[rnd.nextInt(pool.length)] }.joinToString("")
        val san = sanitizeAacName(raw)
        val r = RenameRules.check(raw, "zzz_current.aac", emptyList())
        val consistent = when (r) {
            is RenameRules.Check.Ok -> san == r.fileName
            is RenameRules.Check.Unchanged -> san == "zzz_current.aac"
            is RenameRules.Check.Bad -> san == null
        }
        if (!consistent) mismatch++
    }
    check("R6 30000 組隨機輸入：輸入檢查與儲存層的 sanitizeAacName 判斷完全一致（沒有一邊放行、一邊拒絕）", mismatch == 0, { "不一致 $mismatch" })
}


// ───────────────────────── 3b. 設定畫面的狀態（上移／下移／儲存字串） ─────────────────────────

private fun modelTests() {
    val rnd = Random(2004)
    // M1 預設
    run {
        val m = NameOrderModel(null, null, false)
        check("M1 預設：六列、順序 類型 日期 時間 場次碼 段號 自訂名稱", m.tokens() == listOf(Tok.TYPE, Tok.DATE, Tok.TIME, Tok.SESSION, Tok.SEQ, Tok.LABEL))
        check("M1 預設存回 TDHSN（沒動過設定就不會改變）", m.order() == "TDHSN" && m.isDefault())
        check("M1 預覽跟舊版檔名一樣", m.preview("REC", "20261112", "153000") == "REC_20261112_153000_ab12cd_3.aac" &&
            m.preview("BOOKMARK", "20261112", "153000") == "BOOKMARK_20261112_153000_ab12cd.aac")
    }
    // M2 移動
    run {
        val m = NameOrderModel("TDHSN", "", false)
        check("M2 第一列不能上移、最後一列不能下移", !m.canMoveUp(0) && !m.canMoveDown(5) && m.canMoveUp(1) && m.canMoveDown(0))
        check("M2 不能移時維持原位", m.moveUp(0) == 0 && m.moveDown(5) == 5 && m.order() == "TDHSN")
        check("M2 上移回傳新位置並與上一列交換", m.moveUp(1) == 0 && m.order() == "DTHSN" && m.tokenAt(0) == Tok.DATE)
        check("M2 下移回傳新位置並與下一列交換", m.moveDown(0) == 1 && m.order() == "TDHSN")
        check("M2 越界索引不會丟例外", !m.canMoveUp(-1) && !m.canMoveDown(99) && m.moveUp(99) == 99 && m.moveDown(-3) == -3)
    }
    // M3 任意操作後的不變量
    run {
        var bad = 0; var first = ""
        repeat(3000) {
            val m = NameOrderModel(if (rnd.nextBoolean()) null else listOf("TDHSN", "NSHDT", "LTDHSN", "DLTHSN", "x", "")[rnd.nextInt(6)],
                if (rnd.nextBoolean()) "" else listOf("辦公室", "a b", "CALL", "\uD83D", "x".repeat(50))[rnd.nextInt(5)], rnd.nextBoolean())
            repeat(rnd.nextInt(30)) {
                val i = rnd.nextInt(m.size)
                if (rnd.nextBoolean()) m.moveUp(i) else m.moveDown(i)
                if (rnd.nextInt(10) == 0) m.label = listOf("", "家", "會議 1", "CALL")[rnd.nextInt(4)]
                if (rnd.nextInt(10) == 0) m.padSeq = !m.padSeq
            }
            val o = m.order()
            val again = NameOrderModel(o, m.label, m.padSeq)
            val ok = NameTemplate.normalizeOrder(o) == o &&
                listOf('T', 'D', 'H', 'S', 'N').all { c -> o.count { it == c } == 1 } &&
                again.tokens() == m.tokens() && again.order() == o &&
                m.tokens().toSet().size == 6 &&
                TYPES.all { t ->
                    val n = m.preview(t, "20261112", "153000")
                    sanitizeAacName(n.dropLast(4)) == n && NameTemplate.kindOf(n) == kindFor(t)
                }
            if (!ok) { bad++; if (first.isEmpty()) first = "order=$o label=${m.label} pad=${m.padSeq}" }
        }
        check("M3 隨機上移／下移／改名稱／補零 3000 輪：存下去的順序一定合法、重新載入後畫面不變、預覽檔名合法且類型認得出", bad == 0, { "壞 $bad，例如 $first" })
    }
    // M4 還原預設
    run {
        val m = NameOrderModel("NSHDT", "辦公室", true)
        check("M4 設定過的不是預設", !m.isDefault())
        m.reset()
        check("M4 還原預設：順序、名稱、補零都回到出廠", m.order() == "TDHSN" && m.label == "" && !m.padSeq && m.isDefault())
    }
    // M5 isDefault 與預覽
    run {
        val m = NameOrderModel(null, "", false)
        m.moveUp(5)   // 自訂名稱移到段號前，但沒有名稱 → 檔名沒變
        check("M5 沒有自訂名稱時，單純移動「自訂名稱」那一列不影響檔名，所以仍算預設", m.isDefault() && m.preview("REC", "20261112", "153000") == "REC_20261112_153000_ab12cd_3.aac")
        check("M5 但位置有被記住（存的字串帶 L）", m.order() == "TDHSLN")
        m.label = "辦公室"
        check("M5 填了名稱就不是預設，名稱出現在剛才的位置", !m.isDefault() && m.preview("REC", "20261112", "153000") == "REC_20261112_153000_ab12cd_辦公室_3.aac")
        m.label = "   "
        check("M5 名稱只有空白＝沒有名稱", m.cleanLabel() == "" && m.isDefault())
        val p = NameOrderModel(null, "", true)
        check("M5 補零不是預設，預覽有補零", !p.isDefault() && p.preview("REC", "20261112", "153000").endsWith("_003.aac"))
        // 順序本身變了（沒有名稱、沒補零）：檔名跟舊版不同，必須不算預設
        val o = NameOrderModel("DTHSN", "", false)
        check("M5 日期排在類型前面：檔名跟舊版不同，不算預設", !o.isDefault() && o.preview("REC", "20261112", "153000") == "20261112_REC_153000_ab12cd_3.aac", { o.preview("REC", "20261112", "153000") })
        val o2 = NameOrderModel("TDHNS", "", false)
        check("M5 場次碼與段號對調也不算預設", !o2.isDefault() && o2.preview("REC", "20261112", "153000") == "REC_20261112_153000_3_ab12cd.aac", { o2.preview("REC", "20261112", "153000") })
        val o3 = NameOrderModel("TDHSN", "", false)
        o3.moveDown(0); o3.moveUp(1)         // 往下再往上：回到原位
        check("M5 移動後又移回原位就又是預設", o3.isDefault() && o3.order() == "TDHSN")
    }
    // M7 設定頁摘要用的一行描述
    run {
        val m = NameOrderModel(null, "", false)
        check("M7 預設的描述：沒有自訂名稱就不列那一項", m.describe() == "類型 → 日期 → 時間 → 場次碼 → 段號", { m.describe() })
        m.label = "辦公室"
        check("M7 有自訂名稱時用「」列在它的位置（預設放最後）", m.describe() == "類型 → 日期 → 時間 → 場次碼 → 段號 → 「辦公室」", { m.describe() })
        m.padSeq = true
        check("M7 補零會加註", m.describe() == "類型 → 日期 → 時間 → 場次碼 → 段號 → 「辦公室」（段號補零）", { m.describe() })
        m.moveUp(5); m.moveUp(4)
        check("M7 描述跟著順序走", m.describe() == "類型 → 日期 → 時間 → 「辦公室」 → 場次碼 → 段號（段號補零）", { m.describe() })
        m.label = "  "
        check("M7 名稱只有空白＝不列", !m.describe().contains("「") && m.describe() == "類型 → 日期 → 時間 → 場次碼 → 段號（段號補零）", { m.describe() })
        m.label = "a b"
        check("M7 描述裡的名稱是清洗過的（與實際檔名一致）", m.describe().contains("「a-b」"), { m.describe() })
        val r = NameOrderModel("NSHDT", "", false)
        check("M7 順序整個反過來", r.describe() == "段號 → 場次碼 → 時間 → 日期 → 類型", { r.describe() })
    }
    // M6 自訂名稱排最前面
    run {
        val m = NameOrderModel("LDHTSN", "辦公室", false)
        check("M6 自訂名稱排最前面", m.preview("CALL", "20261112", "153000") == "辦公室_20261112_153000_CALL_ab12cd_3.aac")
        check("M6 這種名稱仍認得出是通話", NameTemplate.isCall(m.preview("CALL", "20261112", "153000")))
    }
}

// ───────────────────────── 4. 改名流程（真帳本＋真檔案＋替身外界） ─────────────────────────

private class NMemPrefs : SharedPreferences {
    private val m = HashMap<String, Any?>()
    override fun getAll(): MutableMap<String, *> = synchronized(m) { HashMap(m) }
    override fun getString(key: String?, defValue: String?): String? = synchronized(m) { if (m.containsKey(key)) m[key] as String? else defValue }
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(m) { if (m.containsKey(key)) m[key] as MutableSet<String>? else defValues }
    override fun getInt(key: String?, defValue: Int): Int = synchronized(m) { (m[key] as? Int) ?: defValue }
    override fun getLong(key: String?, defValue: Long): Long = synchronized(m) { (m[key] as? Long) ?: defValue }
    override fun getFloat(key: String?, defValue: Float): Float = synchronized(m) { (m[key] as? Float) ?: defValue }
    override fun getBoolean(key: String?, defValue: Boolean): Boolean = synchronized(m) { (m[key] as? Boolean) ?: defValue }
    override fun contains(key: String?): Boolean = synchronized(m) { m.containsKey(key) }
    override fun registerOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun unregisterOnSharedPreferenceChangeListener(l: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = HashMap<String, Any?>()
        private val removed = HashSet<String>()
        private var clear = false
        override fun putString(key: String?, value: String?) = apply { pending[key!!] = value }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { pending[key!!] = values }
        override fun putInt(key: String?, value: Int) = apply { pending[key!!] = value }
        override fun putLong(key: String?, value: Long) = apply { pending[key!!] = value }
        override fun putFloat(key: String?, value: Float) = apply { pending[key!!] = value }
        override fun putBoolean(key: String?, value: Boolean) = apply { pending[key!!] = value }
        override fun remove(key: String?) = apply { removed.add(key!!) }
        override fun clear() = apply { clear = true }
        override fun commit(): Boolean { flush(); return true }
        override fun apply() { flush() }
        private fun flush() = synchronized(m) {
            if (clear) m.clear()
            for (k in removed) m.remove(k)
            for ((k, v) in pending) if (v == null) m.remove(k) else m[k] = v
        }
    }
}

private class NFakeContext(private val dir: File) : Context() {
    val prefs = HashMap<String, NMemPrefs>()
    override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo()
    override fun getFilesDir(): File = dir
    override fun getPackageName(): String = "com.surveillance.audio"
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = synchronized(prefs) { prefs.getOrPut(name) { NMemPrefs() } }
    override fun getSystemService(name: String): Any? = null
}

private val tmp: File = Files.createTempDirectory("naming_t").toFile()
private var seqNo = 0

/** 替身：記錄呼叫順序。content＝存放位置是內容式（MediaStore／SAF，entry.file 為 null）。 */
private class FakePorts(val ctx: Context, override val stagingDir: File, val content: Boolean) : RenameCoordinator.Ports {
    val calls = ArrayList<String>()
    val contentNames = HashSet<String>()
    var failVisible = false
    var throwVisible = false
    var throwEnqueue = false
    override fun ledgerEntry(path: String): RecordingLedger.Entry? = RecordingLedger.entry(ctx, path)
    override fun ledgerRename(oldPath: String, newPath: String) {
        calls.add("ledger:${File(oldPath).name}->${File(newPath).name}"); RecordingLedger.rename(ctx, oldPath, newPath)
    }
    override fun renameVisible(entry: RecordingEntry, target: String): RecordingEntry? {
        calls.add("visible:${entry.name}->$target")
        if (throwVisible) throw IllegalStateException("儲存層爆炸")
        if (failVisible) return null
        val src = entry.file
        if (src != null) {
            val dst = File(src.parentFile, target)
            if (dst.exists() || !src.renameTo(dst)) return null
            return entry.copy(name = target, file = dst)
        }
        if (target in contentNames) return null
        contentNames.remove(entry.name); contentNames.add(target)
        return entry.copy(name = target)
    }
    override fun callMetaRename(oldName: String, newName: String) { calls.add("meta:$oldName->$newName") }
    override fun cancelBackup(file: File) { calls.add("cancel:${file.name}") }
    override fun enqueueBackup(file: File) { calls.add("enqueue:${file.name}"); if (throwEnqueue) throw IllegalStateException("WorkManager 爆炸") }
}

private fun newStaged(dir: File, name: String = "seg${seqNo++}.aac"): File = File(dir, name).also { it.parentFile.mkdirs(); it.writeBytes(ByteArray(32) { 5 }) }

/** 讓暫存檔走到指定狀態。 */
private fun stage(ctx: Context, f: File, publishPending: Boolean = false, backupPending: Boolean = true, published: Boolean = true) {
    val p = f.absolutePath
    RecordingLedger.markRecording(ctx, p, "s1")
    RecordingLedger.markClosed(ctx, p, needPublish = publishPending || published, needBackup = backupPending)
    if (!publishPending) { if (published) RecordingLedger.markPublished(ctx, p) else RecordingLedger.markPublishNotNeeded(ctx, p) }
}

private fun coordinatorTests() {
    // C1：App 私有目錄（可見的檔案就是暫存檔）＋備份排隊中：改名、帳本搬家、備份先排新的再取消舊的
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c1"); val f = newStaged(st, "old1.aac"); stage(ctx, f)
        val ports = FakePorts(ctx, st, content = false)
        val r = RenameCoordinator(ports).rename(RecordingEntry("old1.aac", 32, 0, file = f), "new1.aac")
        check("C1 回報完成與新名稱", r is RenameCoordinator.Outcome.Done && r.newName == "new1.aac" && r.note == null, { "$r" })
        check("C1 檔案真的改名了", !f.exists() && File(st, "new1.aac").exists())
        val e = RecordingLedger.entry(ctx, File(st, "new1.aac").absolutePath)
        check("C1 帳本跟著搬到新路徑、仍是備份排隊中（保留政策不會誤刪）", e != null && e.backupPending && RecordingLedger.entry(ctx, f.absolutePath) == null, { "$e" })
        val i1 = ports.calls.indexOf("enqueue:new1.aac"); val i2 = ports.calls.indexOf("cancel:old1.aac")
        check("C1 備份：先排入新名稱、再取消舊名稱（中途被砍也不會沒人備份）", i1 >= 0 && i2 > i1, { "${ports.calls}" })
        check("C1 通話附註也改了", ports.calls.contains("meta:old1.aac->new1.aac"))
    }
    // C2：改名被儲存層拒絕（撞名）→ 什麼都沒動、也沒碰備份
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c2"); val f = newStaged(st, "old2.aac"); newStaged(st, "taken.aac"); stage(ctx, f)
        val ports = FakePorts(ctx, st, content = false)
        val r = RenameCoordinator(ports).rename(RecordingEntry("old2.aac", 32, 0, file = f), "taken.aac")
        check("C2 撞名：回報失敗", r is RenameCoordinator.Outcome.Failed, { "$r" })
        check("C2 檔案與帳本原封不動", f.exists() && RecordingLedger.entry(ctx, f.absolutePath)?.backupPending == true)
        check("C2 沒有碰備份工作、沒有改通話附註", ports.calls.none { it.startsWith("enqueue") || it.startsWith("cancel") || it.startsWith("meta") || it.startsWith("ledger") }, { "${ports.calls}" })
    }
    // C3：內容式存放位置（MediaStore／SAF）＋暫存區那份備份排隊中：兩份都改名，雲端會是新檔名
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c3"); val f = newStaged(st, "old3.aac"); stage(ctx, f)
        val ports = FakePorts(ctx, st, content = true).also { it.contentNames.add("old3.aac") }
        val r = RenameCoordinator(ports).rename(RecordingEntry("old3.aac", 32, 0), "new3.aac")
        check("C3 完成、沒有附帶說明", r is RenameCoordinator.Outcome.Done && r.note == null, { "$r" })
        check("C3 暫存區那份也改名、帳本搬家", !f.exists() && File(st, "new3.aac").exists() &&
            RecordingLedger.entry(ctx, File(st, "new3.aac").absolutePath)?.backupPending == true && RecordingLedger.entry(ctx, f.absolutePath) == null)
        val i1 = ports.calls.indexOf("enqueue:new3.aac"); val i2 = ports.calls.indexOf("cancel:old3.aac")
        check("C3 備份先排新的、再取消舊的", i1 >= 0 && i2 > i1, { "${ports.calls}" })
    }
    // C4：內容式，但暫存區的新名字已被占用 → 主要檔案仍改名，附帶說明備份沿用舊名，備份工作不動
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c4"); val f = newStaged(st, "old4.aac"); newStaged(st, "new4.aac"); stage(ctx, f)
        val ports = FakePorts(ctx, st, content = true).also { it.contentNames.add("old4.aac") }
        val r = RenameCoordinator(ports).rename(RecordingEntry("old4.aac", 32, 0), "new4.aac")
        check("C4 主要結果成功、附帶說明備份沿用舊檔名", r is RenameCoordinator.Outcome.Done && r.note != null && r.note!!.contains("舊檔名"), { "$r" })
        check("C4 暫存區那份與它的備份都沒動", f.exists() && RecordingLedger.entry(ctx, f.absolutePath)?.backupPending == true &&
            ports.calls.none { it.startsWith("enqueue") || it.startsWith("cancel") }, { "${ports.calls}" })
    }
    // C5：錄製中 → 拒絕，什麼都不動（檔案式、內容式各一次）
    run {
        for (content in listOf(false, true)) {
            val ctx = NFakeContext(tmp); val st = File(tmp, "c5$content"); val f = newStaged(st, "rec.aac")
            RecordingLedger.markRecording(ctx, f.absolutePath, "s1")
            val ports = FakePorts(ctx, st, content)
            val r = RenameCoordinator(ports).rename(if (content) RecordingEntry("rec.aac", 32, 0) else RecordingEntry("rec.aac", 32, 0, file = f), "x.aac")
            check("C5 錄製中拒絕（content=$content）", r is RenameCoordinator.Outcome.Refused && ports.calls.isEmpty() && f.exists(), { "$r ${ports.calls}" })
        }
    }
    // C6：還在發布（目的地尚無副本）→ 拒絕
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c6"); val f = newStaged(st, "pp.aac")
        RecordingLedger.markRecording(ctx, f.absolutePath, "s1"); RecordingLedger.markClosed(ctx, f.absolutePath, needPublish = true, needBackup = true)
        val ports = FakePorts(ctx, st, false)
        val r = RenameCoordinator(ports).rename(RecordingEntry("pp.aac", 32, 0, file = f), "x.aac")
        check("C6 還在發布：拒絕、沒動任何東西", r is RenameCoordinator.Outcome.Refused && ports.calls.isEmpty() && f.exists(), { "$r ${ports.calls}" })
    }
    // C7：列表上標示「待發布」的項目 → 拒絕
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c7"); val f = newStaged(st, "pend.aac")
        val ports = FakePorts(ctx, st, false)
        val r = RenameCoordinator(ports).rename(RecordingEntry("pend.aac", 32, 0, file = f, pending = true), "x.aac")
        check("C7 待發布項目：拒絕", r is RenameCoordinator.Outcome.Refused && ports.calls.isEmpty(), { "$r" })
    }
    // C8：帳本沒有它（備份已完成、清潔工已清掉暫存、或舊檔）→ 單純改名，不碰備份
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c8"); val f = newStaged(st, "plain.aac")
        val ports = FakePorts(ctx, st, false)
        val r = RenameCoordinator(ports).rename(RecordingEntry("plain.aac", 32, 0, file = f), "plain2.aac")
        check("C8 單純改名成功", r is RenameCoordinator.Outcome.Done && File(st, "plain2.aac").exists() && !f.exists(), { "$r" })
        check("C8 沒有排入或取消備份", ports.calls.none { it.startsWith("enqueue") || it.startsWith("cancel") }, { "${ports.calls}" })
    }
    // C9：備份曾放棄（失敗標記）→ 改名後失敗標記跟著走，不重新排入（使用者按同步才會）
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c9"); val f = newStaged(st, "failed.aac"); stage(ctx, f)
        RecordingLedger.markBackupGaveUp(ctx, f.absolutePath, now = 777L)
        val ports = FakePorts(ctx, st, false)
        val r = RenameCoordinator(ports).rename(RecordingEntry("failed.aac", 32, 0, file = f), "failed2.aac")
        val e = RecordingLedger.entry(ctx, File(st, "failed2.aac").absolutePath)
        check("C9 改名成功、失敗標記與時間保留", r is RenameCoordinator.Outcome.Done && e != null && e.backupFailedAt == 777L && !e.backupPending, { "$r $e" })
        check("C9 沒有自動重新排入備份", ports.calls.none { it.startsWith("enqueue") || it.startsWith("cancel") }, { "${ports.calls}" })
    }
    // C10：舊系統直寫 Music（檔案在別的資料夾，不是暫存區）＋暫存區那份備份排隊中
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c10s"); val music = File(tmp, "c10m")
        val staged = newStaged(st, "old10.aac"); stage(ctx, staged); val vis = newStaged(music, "old10.aac")
        val ports = FakePorts(ctx, st, content = false)
        val r = RenameCoordinator(ports).rename(RecordingEntry("old10.aac", 32, 0, file = vis), "new10.aac")
        check("C10 Music 那份與暫存區那份都改名", r is RenameCoordinator.Outcome.Done && File(music, "new10.aac").exists() && File(st, "new10.aac").exists() && !staged.exists(), { "$r" })
        check("C10 備份先排新的、再取消舊的", ports.calls.indexOf("enqueue:new10.aac") in 0 until ports.calls.indexOf("cancel:old10.aac"), { "${ports.calls}" })
    }
    // C11：儲存層丟例外 → 回報失敗，不崩潰、不留下半套
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c11"); val f = newStaged(st, "boom.aac"); stage(ctx, f)
        val ports = FakePorts(ctx, st, false).also { it.throwVisible = true }
        val r = RenameCoordinator(ports).rename(RecordingEntry("boom.aac", 32, 0, file = f), "x.aac")
        check("C11 儲存層例外：回報失敗、檔案與帳本不變", r is RenameCoordinator.Outcome.Failed && f.exists() && RecordingLedger.entry(ctx, f.absolutePath)?.backupPending == true, { "$r" })
    }
    // C12：排入備份丟例外（WorkManager 異常）→ 改名本身仍算成功，後續步驟照做
    run {
        val ctx = NFakeContext(tmp); val st = File(tmp, "c12"); val f = newStaged(st, "wm.aac"); stage(ctx, f)
        val ports = FakePorts(ctx, st, false).also { it.throwEnqueue = true }
        val r = RenameCoordinator(ports).rename(RecordingEntry("wm.aac", 32, 0, file = f), "wm2.aac")
        check("C12 排入備份失敗不影響改名結果與通話附註", r is RenameCoordinator.Outcome.Done && ports.calls.contains("meta:wm.aac->wm2.aac") && File(st, "wm2.aac").exists(), { "$r ${ports.calls}" })
    }
}

fun main() {
    templateTests()
    sortTests()
    renameRulesTests()
    modelTests()
    coordinatorTests()
    println("檢查 $total 項，失敗 ${failures.size} 項")
    failures.forEach { println("  ✗ $it") }
    tmp.deleteRecursively()
    kotlin.system.exitProcess(if (failures.isEmpty()) 0 else 1)
}
