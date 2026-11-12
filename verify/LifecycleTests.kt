/*
 * 錄音 session 生命週期的純 JVM 測試（不屬於 Gradle 建置）。
 *
 * 對應外部稽核的兩個問題：
 *   P0 開始→立刻停止：排隊中的 start() 在 stop() 之後才執行，錄音在服務已停止後冒出來。
 *   P1 停止→立刻再開始：舊 session 較晚執行的收尾，拆掉新 session 剛建好的東西。
 *
 * 做法：
 *   1. SessionLifecycle（真的類別）的契約測試。
 *   2. 「模型」：用真的 SessionLifecycle，照 ChunkedAudioRecorder／AudioRecorderService 的接線方式
 *      （要求時取號 → 單一執行緒 → 先 awaitIdle → 帶號碼 start；stop 與收尾的觸發者各一個）
 *      組成可在 JVM 跑的錄音器與服務，用多執行緒亂序壓力驗證不變式：
 *        - 同一時間最多一個存活的 session
 *        - 每個 session 的收尾只做一次，而且碰到的一定是自己的狀態（不會拆到別人的）
 *        - 最終狀態與使用者意圖一致：最後一個動作是停止 → 沒有任何 session 存活；是開始 → 恰好一個存活
 *   3. 負向對照：同一套測試跑在「舊版接線」的模型上，必須抓到違規，證明測試真的會失敗。
 *
 * 執行方式同 AllTests.kt（main 為 LifecycleTestsKt）。
 */
import com.surveillance.audio.recorder.SessionLifecycle
import java.util.Random
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

var checks = 0
var failures = 0
val failLog = ArrayList<String>()

fun check(cond: Boolean, msg: () -> String) {
    synchronized(failLog) {
        checks++
        if (!cond) {
            failures++
            if (failLog.size < 60) failLog.add(msg())
        }
    }
}

// ───────────────────────── 1. SessionLifecycle 契約 ─────────────────────────

fun contractTests() {
    // 1-1 一開始：沒有 session、號碼 0、可以開始
    run {
        val lc = SessionLifecycle()
        check(lc.ticket() == 0 && lc.generation == 0 && !lc.isBusy) { "初始狀態" }
        check(lc.awaitIdle(10)) { "沒有 session 時 awaitIdle 立刻成功" }
        val s = lc.tryBegin(0)
        check(s != null && lc.isBusy && s.gen == 0) { "號碼有效時可開始" }
        check(lc.tryBegin(0) == null && lc.tryBegin(null) == null) { "存活中不可再開第二個 session" }
        check(!lc.awaitIdle(30)) { "存活中 awaitIdle 逾時" }
        check(s!!.claimCleanup() && !s.claimCleanup() && !s.claimCleanup()) { "收尾權只給第一個人" }
        lc.finish(s)
        check(s.isFinished && !lc.isBusy && lc.awaitIdle(10)) { "收尾完成後閒置" }
        check(lc.tryBegin(0) != null) { "收尾完成後可再開始（同一世代）" }
    }
    // 1-2 稽核 P0：取號 → stop（此時沒有任何 session）→ 之後才執行的 start 必須被拒絕
    run {
        val lc = SessionLifecycle()
        val t = lc.ticket()
        val dead = lc.requestStop()
        check(dead == null) { "沒有存活 session 時 requestStop 回傳 null" }
        check(lc.tryBegin(t) == null) { "stop 之後，舊號碼不能再啟動" }
        check(lc.generation == t + 1) { "stop 即使沒有 session 也要作廢號碼" }
        val t2 = lc.ticket()
        check(lc.tryBegin(t2) != null) { "之後重新取的號碼可以啟動" }
    }
    // 1-3 稽核 P1：stop 回傳存活的 session；新啟動要等它 finish
    run {
        val lc = SessionLifecycle()
        val s1 = lc.tryBegin(lc.ticket())!!
        val live = lc.requestStop()
        check(live === s1) { "requestStop 回傳存活的 session" }
        val t = lc.ticket()
        check(lc.tryBegin(t) == null) { "舊 session 沒收尾完，不能開新的" }
        val done = AtomicBoolean(false)
        val th = thread { Thread.sleep(80); done.set(true); lc.finish(s1) }
        val t0 = System.nanoTime()
        check(lc.awaitIdle(3000)) { "awaitIdle 應在舊 session 收尾後成功" }
        val waited = (System.nanoTime() - t0) / 1_000_000
        check(done.get() && waited in 60..1500) { "awaitIdle 等到收尾完成才回來（${waited}ms）" }
        th.join()
        val s2 = lc.tryBegin(t)
        check(s2 != null && s2 !== s1 && s2.gen == s1.gen + 1) { "收尾完後新 session 取得新世代" }
        // 舊 session 的第二個收尾觸發者：不能再通過
        check(s1.claimCleanup()) { "第一個觸發者拿到收尾權" }
        check(!s1.claimCleanup()) { "第二個觸發者拿不到" }
        // 新 session 的收尾權獨立，不受舊 session 影響
        check(s2!!.claimCleanup()) { "新 session 的收尾權獨立" }
    }
    // 1-4 awaitIdle 被中斷：不丟例外
    run {
        val lc = SessionLifecycle()
        val s = lc.tryBegin(null)!!
        val res = AtomicInteger(-1)
        val th = thread { res.set(if (lc.awaitIdle(5000)) 1 else 0) }
        Thread.sleep(50); th.interrupt(); th.join(2000)
        check(res.get() == 0 && !th.isAlive) { "被中斷時回傳 false 且不丟例外：${res.get()}" }
        lc.finish(s)
    }
    // 1-5 多執行緒同時 tryBegin：只有一個成功
    run {
        val lc = SessionLifecycle()
        val wins = AtomicInteger(0)
        val t = lc.ticket()
        val ths = (1..8).map { thread { if (lc.tryBegin(t) != null) wins.incrementAndGet() } }
        ths.forEach { it.join() }
        check(wins.get() == 1) { "8 個執行緒搶同一個號碼，成功 ${wins.get()} 個" }
    }
}

// ───────────────────────── 2. 模型 ─────────────────────────

/** 錄音器模型的共同介面與不變式紀錄。 */
abstract class RecorderModel {
    val violations = ConcurrentLinkedQueue<String>()
    val live = AtomicInteger(0)
    val begun = AtomicInteger(0)
    val cleaned = AtomicInteger(0)
    val nextId = AtomicInteger(1)
    /** 模擬 ChunkedAudioRecorder 的共用欄位（currentEncoder、commands…）：記錄它屬於哪個 session。 */
    @Volatile var sharedOwner = -1
    val rnd = ThreadLocal.withInitial { Random(System.nanoTime() xor Thread.currentThread().id) }
    fun jitter(maxMs: Int) { val n = rnd.get().nextInt(maxMs + 1); if (n > 0) Thread.sleep(n.toLong()) else Thread.yield() }

    abstract fun ticket(): Int
    abstract fun awaitIdle(ms: Long): Boolean
    abstract fun start(ticket: Int?): Boolean
    abstract fun stop()
    /** 目前有沒有 session 在跑。 */
    abstract val alive: Boolean

    fun violate(msg: String) { violations.add(msg) }
}

/** 照新版 ChunkedAudioRecorder 接線：真的 SessionLifecycle ＋ 同一套 start／stop／收尾結構。 */
class NewModel : RecorderModel() {
    private val lc = SessionLifecycle()
    private val isRunning = AtomicBoolean(false)
    private val cleanupMutex = Any()
    @Volatile private var job: Thread? = null

    override fun ticket() = lc.ticket()
    override fun awaitIdle(ms: Long) = lc.awaitIdle(ms)
    override val alive: Boolean get() = lc.isBusy

    override fun start(ticket: Int?): Boolean = lc.locked {
        val s = lc.tryBegin(ticket) ?: return@locked false
        isRunning.set(true)
        if (live.incrementAndGet() > 1) violate("同時有 ${live.get()} 個存活的 session")
        begun.incrementAndGet()
        val id = nextId.getAndIncrement()
        sharedOwner = id
        val myGen = s.gen
        job = thread {
            try {
                jitter(2)   // 錄音協程被排程的延遲
                if (myGen != lc.generation || !isRunning.get()) return@thread
                while (isRunning.get() && myGen == lc.generation) Thread.sleep(1)
            } finally {
                cleanup(s, id)
            }
        }
        true
    }

    override fun stop() {
        lc.locked {
            val s = lc.requestStop()
            if (!isRunning.getAndSet(false)) return@locked
            if (s != null) {
                val j = job
                val id = sharedOwner
                thread { try { j?.join() } catch (_: InterruptedException) {}; cleanup(s, id) }
            }
        }
    }

    private fun cleanup(s: SessionLifecycle.Session, id: Int) {
        synchronized(cleanupMutex) {
            if (!s.claimCleanup()) return
            if (sharedOwner != id) violate("收尾碰到別的 session 的狀態：自己=$id 目前=$sharedOwner")
            jitter(3)   // 關檔、停編碼器要花的時間
            sharedOwner = -1
            cleaned.incrementAndGet()
            live.decrementAndGet()
            isRunning.set(false)
            lc.finish(s)
        }
    }
}

/**
 * 舊版接線（第十九輪以前）：在 start() 內才取世代號、共用的 cleanedUp 旗標由 start() 重置、
 * stop() 的收尾協程事後才去讀 recordJob、沒有「等舊 session 收尾」這一步。
 * 只用來證明測試抓得到稽核指出的問題。
 */
class LegacyModel : RecorderModel() {
    private val isRunning = AtomicBoolean(false)
    private val generation = AtomicInteger(0)
    private val cleanedUp = AtomicBoolean(false)
    private val cleanupMutex = Any()
    @Volatile private var job: Thread? = null
    @Volatile private var curId = -1

    override fun ticket() = generation.get()
    override fun awaitIdle(ms: Long) = true
    override val alive: Boolean get() = isRunning.get() || live.get() > 0

    override fun start(ticket: Int?): Boolean {
        if (isRunning.getAndSet(true)) return false
        val myGen = generation.get()           // ← 稽核 P0：在 start() 內才取號
        if (live.incrementAndGet() > 1) violate("同時有 ${live.get()} 個存活的 session")
        begun.incrementAndGet()
        val id = nextId.getAndIncrement()
        curId = id
        sharedOwner = id
        cleanedUp.set(false)                   // ← 稽核 P1：共用旗標由新 session 重置
        job = thread {
            try {
                jitter(2)
                if (myGen != generation.get() || !isRunning.get()) { isRunning.set(false); return@thread }
                while (isRunning.get() && myGen == generation.get()) Thread.sleep(1)
            } finally {
                cleanup(id)
            }
        }
        return true
    }

    override fun stop() {
        generation.incrementAndGet()
        if (!isRunning.getAndSet(false)) return
        val id = curId
        thread { try { job?.join() } catch (_: InterruptedException) {}; cleanup(id) }   // ← 事後才讀 job
    }

    private fun cleanup(triggerId: Int) {
        synchronized(cleanupMutex) {
            if (!cleanedUp.compareAndSet(false, true)) return
            if (sharedOwner != triggerId) violate("收尾碰到別的 session 的狀態：觸發者=$triggerId 目前=$sharedOwner")
            jitter(3)
            sharedOwner = -1
            cleaned.incrementAndGet()
            live.decrementAndGet()
        }
    }
}

/** 照 AudioRecorderService 的接線：要求時取號、單一執行緒、先 awaitIdle 再帶號碼 start、stop 直接呼叫。 */
class ServiceModel(val rec: RecorderModel) {
    private val exec = Executors.newSingleThreadExecutor { r -> Thread(r, "rec-lifecycle").also { it.isDaemon = true } }
    @Volatile var isRecording = false
    /** 啟動失敗時要在「主執行緒」處理的事（測試裡由驅動者執行緒代為執行）。 */
    val mainQueue = ConcurrentLinkedQueue<Runnable>()
    val unexpectedAborts = AtomicInteger(0)
    val pendingStarts = AtomicInteger(0)

    /** 主執行緒：按下開始。 */
    fun onStart(delayStartMs: Int = 0) {
        if (isRecording) return
        isRecording = true
        val t = rec.ticket()
        pendingStarts.incrementAndGet()
        exec.execute {
            try {
                if (delayStartMs > 0) Thread.sleep(delayStartMs.toLong())   // 排隊中的啟動被延後執行
                if (!rec.awaitIdle(5000)) { abort(t); return@execute }
                if (!rec.start(t)) { abort(t); return@execute }
            } finally { pendingStarts.decrementAndGet() }
        }
    }

    /** 主執行緒：按下停止。 */
    fun onStop() {
        if (!isRecording) return
        isRecording = false
        rec.stop()
    }

    private fun abort(t: Int) {
        mainQueue.add(Runnable {
            if (!isRecording || t != rec.ticket()) return@Runnable    // 過期的要求：本來就該被忽略
            unexpectedAborts.incrementAndGet()                        // 號碼仍有效卻被拒絕：不該發生
            isRecording = false
            rec.stop()
        })
    }

    fun drainMain() { while (true) { (mainQueue.poll() ?: return).run() } }

    /** 等排隊中的啟動全部處理完。 */
    fun barrier(): Boolean {
        val end = System.nanoTime() + 5_000_000_000L
        while (pendingStarts.get() > 0 && System.nanoTime() < end) Thread.sleep(2)
        return pendingStarts.get() == 0
    }

    fun shutdown() { exec.shutdownNow() }
}

/** 等到「錄音器狀態」符合意圖（開始＝恰好一個存活；停止＝沒有存活）。 */
fun settle(rec: RecorderModel, wantAlive: Boolean, timeoutMs: Long = 6000): Boolean {
    val end = System.nanoTime() + timeoutMs * 1_000_000L
    var stableSince = 0L
    while (System.nanoTime() < end) {
        val ok = if (wantAlive) rec.live.get() == 1 && rec.alive else rec.live.get() == 0 && !rec.alive
        if (ok) {
            if (stableSince == 0L) stableSince = System.nanoTime()
            if (System.nanoTime() - stableSince > 25_000_000L) return true   // 穩定 25ms 才算數（抓得到「晚一步才冒出來」）
        } else stableSince = 0L
        Thread.sleep(3)
    }
    return false
}

// ───────────────────────── 3. 情境 ─────────────────────────

/** @return 違規訊息（空＝沒有）。 */
fun scenarioStartThenImmediateStop(mk: () -> RecorderModel, rounds: Int): List<String> {
    val bad = ArrayList<String>()
    val rec = mk(); val svc = ServiceModel(rec)
    for (i in 0 until rounds) {
        svc.onStart(delayStartMs = (i % 4))          // 啟動被延後 0～3ms 執行
        if (i % 3 == 0) Thread.sleep(0, 200_000) else Thread.yield()
        svc.onStop()
        svc.barrier(); svc.drainMain()
        if (!settle(rec, wantAlive = false, timeoutMs = 3000)) {
            bad.add("第 $i 輪：開始→立刻停止之後仍有 session 存活 live=${rec.live.get()}")
            // 收乾淨再繼續
            rec.stop(); settle(rec, false, 3000)
            if (bad.size >= 1) break
        }
    }
    bad.addAll(rec.violations.toList().take(5))
    svc.shutdown()
    return bad
}

fun scenarioStopThenImmediateRestart(mk: () -> RecorderModel, rounds: Int): List<String> {
    val bad = ArrayList<String>()
    val rec = mk(); val svc = ServiceModel(rec)
    svc.onStart()
    if (!settle(rec, true)) bad.add("初次開始失敗")
    for (i in 0 until rounds) {
        svc.onStop()
        if (i % 2 == 0) Thread.yield()
        svc.onStart()
        svc.barrier(); svc.drainMain()
        if (!settle(rec, wantAlive = true, timeoutMs = 4000)) {
            bad.add("第 $i 輪：停止→立刻再開始之後沒有恰好一個存活 live=${rec.live.get()} alive=${rec.alive}")
            if (bad.size >= 1) break
        }
        if (rec.violations.isNotEmpty()) { bad.addAll(rec.violations.toList().take(5)); break }
    }
    svc.onStop(); svc.barrier(); svc.drainMain()
    if (!settle(rec, false, 4000)) bad.add("最後停止後仍有存活 session")
    bad.addAll(rec.violations.toList().take(5))
    if (rec.begun.get() != rec.cleaned.get()) bad.add("開始 ${rec.begun.get()} 個 session、收尾 ${rec.cleaned.get()} 次")
    svc.shutdown()
    return bad
}

fun scenarioChaos(mk: () -> RecorderModel, seed: Long, ops: Int): List<String> {
    val bad = ArrayList<String>()
    val rnd = Random(seed)
    val rec = mk(); val svc = ServiceModel(rec)
    var lastWantsRecording = false
    for (i in 0 until ops) {
        when (rnd.nextInt(10)) {
            in 0..3 -> svc.onStart(delayStartMs = if (rnd.nextInt(3) == 0) rnd.nextInt(4) else 0)
            in 4..7 -> svc.onStop()
            8 -> { svc.onStop(); svc.onStart() }
            else -> { svc.onStart(); svc.onStop() }
        }
        svc.drainMain()
        lastWantsRecording = svc.isRecording
        when (rnd.nextInt(4)) { 0 -> Thread.sleep(0, 300_000); 1 -> Thread.yield(); 2 -> Thread.sleep(1); else -> {} }
        if (rec.violations.isNotEmpty()) break
    }
    svc.barrier(); svc.drainMain()
    val want = svc.isRecording
    if (want != lastWantsRecording) bad.add("內部：意圖在排空佇列後改變")
    if (!settle(rec, want, 8000)) bad.add("seed=$seed：最終意圖=${if (want) "錄音" else "停止"}，但 live=${rec.live.get()} alive=${rec.alive}")
    svc.onStop(); svc.barrier(); svc.drainMain()
    if (!settle(rec, false, 6000)) bad.add("seed=$seed：收尾後仍有存活 session")
    if (svc.unexpectedAborts.get() != 0) bad.add("seed=$seed：有效號碼被拒絕 ${svc.unexpectedAborts.get()} 次")
    bad.addAll(rec.violations.toList().take(5))
    if (rec.begun.get() != rec.cleaned.get()) bad.add("seed=$seed：開始 ${rec.begun.get()}、收尾 ${rec.cleaned.get()}")
    svc.shutdown()
    return bad
}

fun newVersionTests() {
    val a = scenarioStartThenImmediateStop({ NewModel() }, 600)
    if (a.isNotEmpty()) { check(false) { "新版 開始→立刻停止：${a.take(3)}" }; return }
    check(a.isEmpty()) { "新版 開始→立刻停止：${a.take(3)}" }
    println("[新版] 開始→立刻停止 600 輪：${if (a.isEmpty()) "全部符合" else a.take(2).toString()}")

    val b = scenarioStopThenImmediateRestart({ NewModel() }, 300)
    check(b.isEmpty()) { "新版 停止→立刻再開始：${b.take(3)}" }
    if (b.isNotEmpty()) return
    println("[新版] 停止→立刻再開始 300 輪：${if (b.isEmpty()) "全部符合" else b.take(2).toString()}")

    var chaosBad = 0
    for (seed in 1L..30L) {
        if (failures > 0) break          // 已經有失敗：不必再花時間跑完（改壞驗證時也靠這個快速收場）
        val r = scenarioChaos({ NewModel() }, seed, 150)
        if (r.isNotEmpty()) { chaosBad++; check(false) { "新版 亂序 seed=$seed：${r.take(3)}" } } else check(true) { "" }
    }
    println("[新版] 亂序壓力 30 組（每組 150 個動作）：違規 $chaosBad 組")
}

fun negativeControl() {
    if (failures > 0) return
    // 同樣的測試跑在舊版接線上，必須抓得到違規；抓不到就代表測試太弱。
    val a = scenarioStartThenImmediateStop({ LegacyModel() }, 150)
    check(a.isNotEmpty()) { "負向對照：舊版『開始→立刻停止』應被抓到" }
    println("[舊版對照] 開始→立刻停止：${if (a.isNotEmpty()) "抓到（符合預期）：${a.first()}" else "沒抓到（測試太弱）"}")

    var caught = 0
    for (round in 1..4) {
        val b = scenarioStopThenImmediateRestart({ LegacyModel() }, 80)
        if (b.isNotEmpty()) { caught++; if (caught == 1) println("[舊版對照] 停止→立刻再開始：抓到（符合預期）：${b.first()}") }
    }
    check(caught > 0) { "負向對照：舊版『停止→立刻再開始』應至少有一次被抓到" }
    if (caught == 0) println("[舊版對照] 停止→立刻再開始：沒抓到（測試太弱）")
}

fun main() {
    val t0 = System.currentTimeMillis()
    val steps = listOf<Pair<String, () -> Unit>>(
        "契約" to ::contractTests,
        "新版情境" to ::newVersionTests,
        "舊版負向對照" to ::negativeControl,
    )
    for ((name, fn) in steps) {
        try { fn() } catch (e: Throwable) {
            check(false) { "$name 拋出例外：$e" }
            e.printStackTrace()
        }
    }
    println("檢查 $checks 項，失敗 $failures 項，耗時 ${System.currentTimeMillis() - t0} ms")
    failLog.forEach { println("  FAIL: $it") }
    System.exit(if (failures == 0) 0 else 1)
}
