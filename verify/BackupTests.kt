import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import com.surveillance.audio.storage.RecordingLedger
import com.surveillance.audio.storage.StagingJanitor
import com.surveillance.audio.upload.BackupRetryPolicy
import com.surveillance.audio.upload.BackupRetryPolicy.Verdict
import java.io.File
import java.nio.file.Files
import java.util.Random
import java.util.concurrent.atomic.AtomicInteger

/**
 * 雲端備份的重試記帳、帳本與清潔工的行為測試（第二十輪）。
 *
 * 要證明的事（對應稽核 P1）：
 *  1. 「延後」（非 WiFi、錄製中）不會燒掉失敗額度；舊版用 WorkManager 的 runAttemptCount，會。
 *  2. 重試耗盡放棄時，暫存檔不能被刪——雲端沒有副本，它是唯一來源；手動同步之後還補得回來。
 *  3. 備份成功之後暫存檔才會被刪（原本的清理行為不變）。
 *
 * 帳本與清潔工用的是「真的」專案類別，只有 Context／SharedPreferences／org.json／Log 是替身
 * （verify/sim/shadowC 與 verify/sim/shadow）。上傳 Worker 本身依賴 WorkManager／SAF，JVM 上跑不了，
 * 只能做原始碼層級的結構檢查（見 workerSourceChecks，是釘住不變量的護欄，不是行為測試）。
 */

private var total = 0
private val failures = mutableListOf<String>()
private fun check(name: String, ok: Boolean, detail: () -> String = { "" }) {
    total++
    if (!ok) failures.add(name + (detail().let { if (it.isEmpty()) "" else "  → $it" }))
}

// ── 替身 ──

private class MemStore : BackupRetryPolicy.Store {
    val m = HashMap<String, Int>()
    override fun get(key: String): Int = m[key] ?: 0
    override fun put(key: String, value: Int) { m[key] = value }
    override fun remove(key: String) { m.remove(key) }
}

private class MemPrefs : SharedPreferences {
    private val m = HashMap<String, Any?>()
    val writes = AtomicInteger()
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
            writes.incrementAndGet()
            if (clear) m.clear()
            for (k in removed) m.remove(k)
            for ((k, v) in pending) if (v == null) m.remove(k) else m[k] = v
        }
    }
}

private class FakeContext(private val dir: File) : Context() {
    val prefs = HashMap<String, MemPrefs>()
    override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo()
    override fun getFilesDir(): File = dir
    override fun getPackageName(): String = "com.surveillance.audio"
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = synchronized(prefs) { prefs.getOrPut(name) { MemPrefs() } }
    override fun getSystemService(name: String): Any? = null
}

private val tmp: File = Files.createTempDirectory("backup_t").toFile()
private var seq = 0
private fun newFile(name: String = "seg${seq++}.aac"): File = File(tmp, name).also { it.writeBytes(ByteArray(64) { 7 }) }
private val KEEP = RecordingLedger.BACKUP_FAILED_KEEP_MS

/** 一個檔案走到「已發布、等雲端備份」。published=false 代表目的地就是暫存區（無別處副本）。 */
private fun inBackupQueue(ctx: Context, f: File, published: Boolean = true) {
    val p = f.absolutePath
    RecordingLedger.markRecording(ctx, p, "s1")
    RecordingLedger.markClosed(ctx, p, needPublish = published, needBackup = true)
    if (published) RecordingLedger.markPublished(ctx, p) else RecordingLedger.markPublishNotNeeded(ctx, p)
}

// ── 1. 重試記帳 ──

private fun policyTests() {
    val F = BackupRetryPolicy.MAX_FAILS
    val D = BackupRetryPolicy.MAX_DEFERRALS

    run {
        val p = BackupRetryPolicy(MemStore())
        val vs = (1..F).map { p.onFailure("/a") }
        check("P1 前 ${F - 1} 次失敗都繼續重試", vs.dropLast(1).all { it == Verdict.RETRY }, { "$vs" })
        check("P1 第 $F 次失敗就放棄（不再空跑一次才發現）", vs.last() == Verdict.GIVE_UP, { "$vs" })
    }
    run {
        val p = BackupRetryPolicy(MemStore())
        val ds = (1 until D).map { p.onDeferral("/a") }
        check("P2 延後 ${D - 1} 次都繼續等", ds.all { it == Verdict.RETRY })
        check("P2 延後不計入失敗額度", p.failures("/a") == 0 && p.deferrals("/a") == D - 1)
        val fs = (1..F).map { p.onFailure("/a") }
        check("P2 延後之後失敗額度仍是完整的 $F 次", fs.dropLast(1).all { it == Verdict.RETRY } && fs.last() == Verdict.GIVE_UP, { "$fs" })
    }
    run {
        val p = BackupRetryPolicy(MemStore())
        val ds = (1..D).map { p.onDeferral("/a") }
        check("P3 延後到第 $D 次放棄（避免永遠每隔數小時喚醒一次）", ds.dropLast(1).all { it == Verdict.RETRY } && ds.last() == Verdict.GIVE_UP)
    }
    run {
        val p = BackupRetryPolicy(MemStore())
        repeat(F - 1) { p.onFailure("/a") }
        check("P4 不同檔案各算各的", p.onFailure("/b") == Verdict.RETRY && p.failures("/b") == 1 && p.failures("/a") == F - 1)
    }
    run {
        val p = BackupRetryPolicy(MemStore())
        repeat(F - 1) { p.onFailure("/a") }; repeat(D - 1) { p.onDeferral("/a") }
        p.reset("/a")
        check("P5 重新排入（手動同步）時歸零", p.failures("/a") == 0 && p.deferrals("/a") == 0)
        check("P5 歸零後又有完整額度", (1 until F).all { p.onFailure("/a") == Verdict.RETRY })
    }
    run {
        // 負向對照：舊版的記法（WorkManager runAttemptCount：每次 retry 都 +1，上限 8）
        fun legacyGivesUp(events: List<Char>): Int {      // 回傳放棄發生在第幾個事件（1 起算），沒放棄回 -1
            var runAttemptCount = 0
            for ((i, _) in events.withIndex()) {
                if (runAttemptCount >= 8) return i + 1
                runAttemptCount++     // 每個 retry 都算
            }
            return -1
        }
        val wifiLessNights = List(9) { 'D' }          // 連著 9 次喚醒都不是 WiFi（乙太網路／沒通網的 WiFi／被判定不計量的行動網路）
        check("P6 舊記法在連續 9 次延後後放棄（這個情境確實有鑑別力）", legacyGivesUp(wifiLessNights) == 9)
        val p = BackupRetryPolicy(MemStore())
        check("P6 新記法同樣 9 次延後都還在等", wifiLessNights.all { p.onDeferral("/a") == Verdict.RETRY })
    }
    run {
        // 隨機事件序列對照參考模型
        val rnd = Random(20)
        var bad = 0
        repeat(3000) {
            val p = BackupRetryPolicy(MemStore())
            var f = 0; var d = 0
            var guard = 0
            while (guard++ < 200) {
                val isFail = rnd.nextInt(100) < 25
                val v = if (isFail) p.onFailure("/x") else p.onDeferral("/x")
                if (isFail) f++ else d++
                val expectGiveUp = f >= F || d >= D
                if ((v == Verdict.GIVE_UP) != expectGiveUp) { bad++; break }
                if (expectGiveUp) break
            }
        }
        check("P7 3000 個隨機事件序列都與參考模型一致", bad == 0, { "不一致 $bad 個" })
    }
}

// ── 2. 帳本＋清潔工（真的類別） ──

private fun ledgerTests() {
    // L1：完整的「放棄→保留→手動同步→成功→才刪」流程
    run {
        val ctx = FakeContext(tmp); val f = newFile(); val p = f.absolutePath
        inBackupQueue(ctx, f)
        check("L1 備份進行中受保護", p in RecordingLedger.protectedPaths(ctx))
        StagingJanitor.sweepOne(ctx, f)
        check("L1 備份進行中清潔工不動", f.exists())

        RecordingLedger.markBackupGaveUp(ctx, p)
        val e = RecordingLedger.entry(ctx, p)
        check("L1 放棄後記成「備份失敗」且不再算進行中", e != null && e.backupFailed && !e.backupPending && !e.inFlight, { "$e" })
        check("L1 放棄後不再卡住保留政策", p !in RecordingLedger.protectedPaths(ctx))
        StagingJanitor.sweepOne(ctx, f)
        check("L1 放棄後暫存檔還在（雲端沒有副本，它是唯一來源）", f.exists())
        check("L1 放棄後帳本還記著它", RecordingLedger.entry(ctx, p) != null)

        RecordingLedger.markBackupRetry(ctx, p)
        val e2 = RecordingLedger.entry(ctx, p)
        check("L1 手動同步重新排入：回到備份中、受保護、失敗標記清掉",
            e2 != null && e2.backupPending && !e2.backupFailed && p in RecordingLedger.protectedPaths(ctx), { "$e2" })

        RecordingLedger.markBackedUp(ctx, p)
        StagingJanitor.sweepOne(ctx, f)
        check("L1 備份成功之後暫存檔才刪（原本的清理行為不變）", !f.exists() && RecordingLedger.entry(ctx, p) == null)
    }
    // L2：負向對照——舊版的放棄動作（markBackedUp＋sweepOne）會把唯一的副本刪掉
    run {
        val ctx = FakeContext(tmp); val f = newFile(); val p = f.absolutePath
        inBackupQueue(ctx, f)
        RecordingLedger.markBackedUp(ctx, p); StagingJanitor.sweepOne(ctx, f)
        check("L2 負向對照：舊版放棄動作確實會刪掉暫存檔（所以新版不能這樣做）", !f.exists())
    }
    // L3：保留期
    run {
        val ctx = FakeContext(tmp); val f = newFile(); val p = f.absolutePath
        inBackupQueue(ctx, f)
        RecordingLedger.markBackupGaveUp(ctx, p, now = System.currentTimeMillis() - KEEP + 60_000)
        StagingJanitor.sweepOne(ctx, f)
        check("L3 保留期還剩 1 分鐘：留著", f.exists())
        RecordingLedger.markBackupGaveUp(ctx, p, now = System.currentTimeMillis() - KEEP - 1_000)
        StagingJanitor.sweepExpiredBackupFailures(ctx)
        check("L3 保留期已過：清掉（目的地已有副本）", !f.exists() && RecordingLedger.entry(ctx, p) == null)
    }
    // L4：目的地就是暫存區（無別處副本）——失敗標記不能讓檔案被刪，過期只停止追蹤
    run {
        val ctx = FakeContext(tmp); val f = newFile(); val p = f.absolutePath
        inBackupQueue(ctx, f, published = false)
        RecordingLedger.markBackupGaveUp(ctx, p, now = System.currentTimeMillis() - KEEP - 1_000)
        StagingJanitor.sweepOne(ctx, f)
        check("L4 沒有別處副本的檔案：過期也只停止追蹤、檔案保留", f.exists() && RecordingLedger.entry(ctx, p) == null)
    }
    // L5：markBackupRetry 對沒失敗過的檔案／未知檔案什麼都不做、不寫盤（同步整批時在主執行緒連續呼叫）
    run {
        val ctx = FakeContext(tmp); val f = newFile(); val p = f.absolutePath
        inBackupQueue(ctx, f)
        val before = RecordingLedger.entry(ctx, p)
        val w0 = ctx.prefs.values.sumOf { it.writes.get() }
        RecordingLedger.markBackupRetry(ctx, p)
        RecordingLedger.markBackupRetry(ctx, "/no/such/file.aac")
        check("L5 沒失敗過的檔案：帳本不變、沒有寫盤", RecordingLedger.entry(ctx, p) == before && ctx.prefs.values.sumOf { it.writes.get() } == w0)
        check("L5 未知檔案：不憑空建立記錄", RecordingLedger.entry(ctx, "/no/such/file.aac") == null)
    }
    // L6：JSON 來回；舊格式（沒有 f 欄位）可讀
    run {
        val ctx = FakeContext(tmp)
        val sp = ctx.getSharedPreferences("recording_ledger", 0)
        sp.edit().putString("entries", """{"\/x\/old.aac":{"s":"t","r":false,"p":false,"b":true,"u":true}}""").commit()
        val old = RecordingLedger.entry(ctx, "/x/old.aac")
        check("L6 舊版帳本（沒有 f 欄位）照常讀得進來", old != null && old.backupPending && old.published && !old.backupFailed && old.backupFailedAt == 0L, { "$old" })
        val t = 1_794_000_000_123L
        RecordingLedger.markBackupGaveUp(ctx, "/x/old.aac", now = t)
        val e = RecordingLedger.entry(ctx, "/x/old.aac")
        check("L6 失敗時間存了又讀回來一樣（毫秒）", e?.backupFailedAt == t && e.backupFailed && !e.backupPending, { "$e" })
        check("L6 失敗清單", RecordingLedger.backupFailedPaths(ctx) == listOf("/x/old.aac"))
    }
    // L7：更名保留失敗標記
    run {
        val ctx = FakeContext(tmp); val f = newFile(); val p = f.absolutePath
        inBackupQueue(ctx, f)
        RecordingLedger.markBackupGaveUp(ctx, p, now = 12345L)
        RecordingLedger.rename(ctx, p, p + ".renamed")
        val e = RecordingLedger.entry(ctx, p + ".renamed")
        check("L7 更名之後失敗標記還在", e != null && e.backupFailedAt == 12345L && RecordingLedger.entry(ctx, p) == null, { "$e" })
    }
    // L8：真值表：janitorDeletable 與參考公式一致
    run {
        val now = 1_800_000_000_000L
        var bad = 0
        for (rec in listOf(false, true)) for (pp in listOf(false, true)) for (bp in listOf(false, true)) for (pub in listOf(false, true))
            for (fa in listOf(0L, now - 1, now - KEEP + 1, now - KEEP, now - KEEP - 1)) {
                val e = RecordingLedger.Entry("/p", "t", rec, pp, bp, pub, fa)
                val inFlight = rec || pp || bp
                val keepOk = fa == 0L || now - fa >= KEEP
                val expect = !inFlight && pub && keepOk
                if (e.janitorDeletable(now) != expect) bad++
            }
        check("L8 janitorDeletable 真值表（160 種組合）與公式一致", bad == 0, { "不一致 $bad" })
    }
    // L10：放棄之後才傳來的成功（例如放棄前已在途中的上傳最後完成了）：雲端確實有副本，
    //      失敗標記必須清掉，否則暫存檔白白多留一個保留期
    run {
        val ctx = FakeContext(tmp); val f = newFile(); val p = f.absolutePath
        inBackupQueue(ctx, f)
        RecordingLedger.markBackupGaveUp(ctx, p)
        RecordingLedger.markBackedUp(ctx, p)
        val e = RecordingLedger.entry(ctx, p)
        check("L10 放棄後又成功：失敗標記清掉、可立刻被清潔工處理",
            e != null && !e.backupFailed && e.janitorDeletable(System.currentTimeMillis()), { "$e" })
        StagingJanitor.sweepOne(ctx, f)
        check("L10 清潔工已刪除暫存檔", !f.exists())
    }
    // L9：預設值保持相容（舊呼叫端用 6 個參數建構）
    run {
        val e = RecordingLedger.Entry("/p", "t", false, false, false, true)
        check("L9 六參數建構仍可用、預設沒有失敗", !e.backupFailed && e.janitorDeletable(System.currentTimeMillis()))
    }
}

// ── 3. Worker 原始碼結構護欄（釘住不變量；不是行為測試） ──

private fun findRoot(): File? {
    System.getProperty("project.root")?.let { File(it).takeIf { f -> File(f, "app/src/main/java").isDirectory }?.let { return it } }
    var d: File? = File(System.getProperty("user.dir")).absoluteFile
    repeat(8) { if (d != null && File(d, "app/src/main/java").isDirectory) return d; d = d?.parentFile }
    return null
}

private fun stripComments(src: String): String {
    val noBlock = Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL).replace(src, "")
    return noBlock.lines().joinToString("\n") { line ->
        // 只處理行尾的 // 註解（程式碼字串裡的 :// 不存在於此檔）
        val i = line.indexOf("//")
        if (i >= 0) line.substring(0, i) else line
    }
}

private fun workerSourceChecks() {
    val root = findRoot()
    if (root == null) { println("[Worker 結構護欄] 略過：找不到專案根目錄（可用 -Dproject.root 指定）"); return }
    val f = File(root, "app/src/main/java/com/surveillance/audio/upload/AudioUploadWorker.kt")
    val code = stripComments(f.readText())
    fun count(s: String) = Regex(Regex.escape(s)).findAll(code).count()

    check("S1 每個 Result.retry() 都經過記帳（只出現在 failed／deferred 兩處）", count("Result.retry()") == 2, { "實際 ${count("Result.retry()")}" })
    check("S2 舊的 MAX_ATTEMPTS／直接比 runAttemptCount 的上限已移除", count("MAX_ATTEMPTS") == 0 && count("runAttemptCount >= BackupRetryPolicy.HARD_CAP") == 1)
    check("S3 markBackedUp 只在 finishStaging 裡呼叫（放棄路徑不得假裝已備份）", count("RecordingLedger.markBackedUp(") == 1, { "實際 ${count("RecordingLedger.markBackedUp(")}" })
    check("S4 放棄只有一個出口 giveUp，而且記成備份失敗", count("RecordingLedger.markBackupGaveUp(") == 1)
    check("S5 giveUp 裡沒有清潔工（放棄時不得刪暫存檔）",
        Regex("private fun giveUp\\(.*?\\n    }", RegexOption.DOT_MATCHES_ALL).find(code)?.value?.contains("StagingJanitor") == false)
    for (ex in listOf("SecurityException", "IllegalArgumentException")) {
        var i = code.indexOf("catch (e: $ex)")
        var n = 0
        while (i >= 0) {
            n++
            val end = listOf(code.indexOf("catch (", i + 10), code.indexOf("private fun", i)).filter { it > 0 }.minOrNull() ?: code.length
            val seg = code.substring(i, end)
            check("S6 $ex 的處理不得走 finishStaging／markBackedUp（授權壞掉時雲端沒有副本）", !seg.contains("finishStaging(") && !seg.contains("markBackedUp("), { seg.take(120) })
            i = code.indexOf("catch (e: $ex)", i + 10)
        }
        check("S6 找得到 $ex 的處理區塊", n >= 1)
    }
    check("S7 工作被取消時不記帳（CancellationException 先於 Exception 被重新丟出）",
        code.indexOf("catch (e: kotlinx.coroutines.CancellationException)") in 1 until code.indexOf("failed(file, \"備份一直出錯"))
    check("S8 enqueue 會歸零計數並把備份失敗的檔案排回（且包在 try 裡不影響排入）",
        code.contains("BackupRetryPolicy(PrefsAttemptStore(context)).reset(") && code.contains("RecordingLedger.markBackupRetry(context, file.absolutePath)"))

    val j = stripComments(File(root, "app/src/main/java/com/surveillance/audio/storage/StagingJanitor.kt").readText())
    check("S9 清潔工刪檔之前先看備份失敗的保留期", j.indexOf("backupKeepExpired") in 1 until j.indexOf("file.delete()"))

    // S10：失敗與延後各走自己的記帳——兩者混用就是舊版「延後燒光失敗額度」的成因
    fun body(name: String) = Regex("private fun $name\\(.*?\\n    }", RegexOption.DOT_MATCHES_ALL).find(code)?.value ?: ""
    val fb = body("failed"); val db = body("deferred")
    check("S10 failed() 只走 onFailure、deferred() 只走 onDeferral",
        fb.contains("policy.onFailure(") && !fb.contains("onDeferral") && db.contains("policy.onDeferral(") && !db.contains("onFailure"),
        { "failed=${fb.take(80)} | deferred=${db.take(80)}" })
    // S11：Result.failure() 只有兩個出口（缺輸入參數、giveUp），不會繞過放棄時的記帳
    check("S11 Result.failure() 只有兩處（缺輸入參數、giveUp）", count("Result.failure()") == 2, { "實際 ${count("Result.failure()")}" })
}

fun main() {
    policyTests()
    ledgerTests()
    workerSourceChecks()
    println("檢查 $total 項，失敗 ${failures.size} 項")
    failures.forEach { println("  ✗ $it") }
    tmp.deleteRecursively()
    kotlin.system.exitProcess(if (failures.isEmpty()) 0 else 1)
}
