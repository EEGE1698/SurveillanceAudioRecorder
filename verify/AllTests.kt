/*
 * 純 JVM 單元測試（不屬於 Gradle 建置，Gradle 不會編譯此檔）。
 *
 * 涵蓋：CircularPcmBuffer、sanitizeAacName、PcmLevel／SilenceDetector、ADTS 標頭。
 * 以 main() 自帶斷言，不需 JUnit；結束碼 0＝全部通過。
 *
 * 執行方式（需要 kotlinc、android.jar、kotlinx-coroutines-core-jvm.jar，
 * 且 $OUT 為專案原始碼以 kotlinc 編出的 class 目錄）：
 *   kotlinc -cp "$OUT:android.jar:kotlinx-coroutines-core-jvm.jar" verify/AllTests.kt -d "$T"
 *   java -cp "$T:$OUT:android.jar:kotlin-stdlib.jar:kotlinx-coroutines-core-jvm.jar" AllTestsKt
 *
 * ADTS 測試以反射呼叫 AacAudioEncoder 的 private fillAdtsHeader；
 * 該類別只需能被載入與建構，不會呼叫任何 Android API。
 */
import com.surveillance.audio.CircularPcmBuffer
import com.surveillance.audio.encoder.AacAudioEncoder
import com.surveillance.audio.recorder.PcmLevel
import com.surveillance.audio.recorder.SilenceDetector
import com.surveillance.audio.storage.MAX_AAC_NAME_BYTES
import com.surveillance.audio.storage.sanitizeAacName
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport

var checks = 0
var failures = 0
val failLog = ArrayList<String>()

fun check(cond: Boolean, msg: () -> String) {
    synchronized(failLog) {
        checks++
        if (!cond) {
            failures++
            if (failLog.size < 40) failLog.add(msg())
        }
    }
}

// ───────────────────────── 1. CircularPcmBuffer：與參考模型逐步比對 ─────────────────────────

/** 參考模型：保留最後 cap 個位元組；written 只增不減（clear 不歸零）。 */
class Model(val cap: Int) {
    var content = ByteArray(0)
    var written = 0L
    fun write(data: ByteArray, length: Int) {
        if (length <= 0) return
        val take = minOf(length, cap)
        val chunk = data.copyOfRange(length - take, length)
        val merged = content + chunk
        content = if (merged.size > cap) merged.copyOfRange(merged.size - cap, merged.size) else merged
        written += length
    }
    fun clear() { content = ByteArray(0) }
    fun pending(mark: Long): Int {
        val d = written - mark
        return if (d <= 0) 0 else minOf(d, content.size.toLong()).toInt()
    }
    fun tail(len: Int): ByteArray = content.copyOfRange(content.size - len, content.size)
}

fun bufferModelTest() {
    var opsRun = 0
    for (seed in 1..400) {
        val rnd = Random(seed.toLong())
        val cap = when (seed % 5) { 0 -> 1; 1 -> 2; 2 -> 7; 3 -> 16; else -> 1 + rnd.nextInt(97) }
        val buf = CircularPcmBuffer(cap)
        val m = Model(cap)
        repeat(1500) { step ->
            opsRun++
            val tag = "seed=$seed cap=$cap step=$step"
            when (rnd.nextInt(10)) {
                0, 1, 2, 3 -> {                       // write：含 0、小於、等於、大於容量
                    val len = when (rnd.nextInt(6)) { 0 -> 0; 1 -> cap; 2 -> cap + 1; 3 -> cap * 3 + rnd.nextInt(5); else -> rnd.nextInt(cap + 1) }
                    val data = ByteArray(len + rnd.nextInt(4)); rnd.nextBytes(data)
                    var hooked = 0
                    buf.write(data, len) { hooked++ }
                    m.write(data, len)
                    check(hooked == (if (len > 0) 1 else 0)) { "$tag afterWrite 呼叫次數 $hooked (len=$len)" }
                }
                4 -> { buf.clear(); m.clear() }
                5 -> {                                 // snapshot
                    val s = buf.snapshot()
                    if (m.content.isEmpty()) check(s == null) { "$tag 空緩衝 snapshot 應為 null" }
                    else {
                        check(s != null) { "$tag snapshot 不應為 null" }
                        if (s != null) {
                            check(s.data.contentEquals(m.content)) { "$tag snapshot 內容不符" }
                            check(s.mark == m.written) { "$tag snapshot mark ${s.mark} != ${m.written}" }
                        }
                    }
                }
                6 -> {                                 // pendingSince
                    val mark = m.written - rnd.nextInt(cap * 3 + 3) + rnd.nextInt(3)
                    check(buf.pendingSince(mark) == m.pending(mark)) { "$tag pendingSince($mark)=${buf.pendingSince(mark)} 期望 ${m.pending(mark)}" }
                }
                7 -> {                                 // copySince
                    val mark = m.written - rnd.nextInt(cap * 3 + 3) + rnd.nextInt(3)
                    val c = buf.copySince(mark)
                    val p = m.pending(mark)
                    if (p == 0) check(c == null) { "$tag copySince 應為 null" }
                    else {
                        check(c != null) { "$tag copySince 不應為 null（p=$p）" }
                        if (c != null) {
                            check(c.data.contentEquals(m.tail(p))) { "$tag copySince 內容不符" }
                            check(c.mark == m.written) { "$tag copySince mark 不符" }
                        }
                    }
                }
                8 -> {                                 // handoffSince
                    val mark = m.written - rnd.nextInt(cap * 3 + 3)
                    val p = m.pending(mark)
                    val r = buf.handoffSince(mark) { snap -> snap }
                    if (p == 0) check(r == null) { "$tag handoffSince 應為 null" }
                    else check(r != null && r.data.contentEquals(m.tail(p)) && r.mark == m.written) { "$tag handoffSince 內容不符" }
                }
                else -> {
                    check(buf.currentSize() == m.content.size) { "$tag currentSize ${buf.currentSize()} != ${m.content.size}" }
                    check(buf.currentMark() == m.written) { "$tag currentMark 不符" }
                }
            }
        }
    }
    println("[緩衝-模型] 操作 $opsRun 次")
}

// ───────────────────────── 2. CircularPcmBuffer：並行壓力 + Bookmark 交接模擬 ─────────────────────────

/** 串流第 k 個位元組的值：k mod 251（質數，避免與 2 的冪次容量同步而掩蓋錯位）。 */
fun streamByte(pos: Long): Byte = (pos % 251).toInt().toByte()

fun verifyRun(data: ByteArray, endMark: Long, where: String) {
    val start = endMark - data.size
    var bad = -1
    for (k in data.indices) if (data[k] != streamByte(start + k)) { bad = k; break }
    check(bad < 0) { "$where：位置 $bad 的內容與串流不符（size=${data.size}, endMark=$endMark）" }
}

fun bufferConcurrentTest() {
    val cap = 1 shl 16
    val buf = CircularPcmBuffer(cap)
    val stop = AtomicBoolean(false)
    val published = java.util.concurrent.atomic.AtomicLong(0)   // 只在 afterWrite（鎖內）更新
    val rnd = Random(42)

    // 寫入者：以 256B 以內的小塊寫入並節流，模擬 AudioRecord 讀取節奏
    val writer = Thread {
        var pos = 0L
        val tmp = ByteArray(256)
        while (!stop.get()) {
            val len = 1 + rnd.nextInt(255)
            for (i in 0 until len) tmp[i] = streamByte(pos + i)
            val end = pos + len
            buf.write(tmp, len) { published.set(end) }
            pos = end
            LockSupport.parkNanos(20_000)
        }
    }

    val readers = (0 until 3).map { id ->
        Thread {
            val r = Random(1000L + id)
            while (!stop.get()) {
                val s = buf.snapshot()
                if (s != null) verifyRun(s.data, s.mark, "snapshot#$id")
                val m = (buf.currentMark() - r.nextInt(cap / 2)).coerceAtLeast(0)
                val c = buf.copySince(m)
                if (c != null) verifyRun(c.data, c.mark, "copySince#$id")
            }
        }
    }

    // Bookmark 交接模擬：snapshot → 多輪追趕 → 鎖內最後一次取出並「啟用」
    val handoffs = AtomicInteger(0)
    val bookmarker = Thread {
        while (!stop.get()) {
            val snap = buf.snapshot()
            if (snap == null) { Thread.sleep(1); continue }
            val out = ByteArrayOutputStream()
            out.write(snap.data)
            var mark = snap.mark
            var rounds = 0
            while (rounds++ < 20 && buf.pendingSince(mark) > 64) {
                val c = buf.copySince(mark) ?: break
                out.write(c.data); mark = c.mark
                Thread.sleep(1)                       // 模擬編碼耗時
            }
            var publishedAtHandoff = -1L
            buf.handoffSince(mark) { last ->
                if (last != null) { out.write(last.data); mark = last.mark }
                publishedAtHandoff = published.get() // 與寫入者同一把鎖：此刻不可能有新寫入
            }
            val all = out.toByteArray()
            // 串流必須連續、無缺漏、無重複，且交接點等於寫入者此刻的位置
            verifyRun(all, mark, "bookmark 交接")
            check(publishedAtHandoff == mark) { "交接點 $mark != 寫入者位置 $publishedAtHandoff（交接期間有資料漏掉）" }
            handoffs.incrementAndGet()
            Thread.sleep(2)
        }
    }

    writer.start(); readers.forEach { it.start() }; bookmarker.start()
    Thread.sleep(4000)
    stop.set(true)
    writer.join(); readers.forEach { it.join() }; bookmarker.join()
    println("[緩衝-並行] 寫入總量 ${published.get()} 位元組，完成 ${handoffs.get()} 次 bookmark 交接")
}

// ───────────────────────── 3. sanitizeAacName ─────────────────────────

fun eq(raw: String, expected: String?) =
    check(sanitizeAacName(raw) == expected) { "sanitizeAacName(${raw.take(30).replace("\u0000", "\\0")}…) = ${sanitizeAacName(raw)} 期望 $expected" }

fun sanitizeTest() {
    eq("abc", "abc.aac")
    eq("abc.aac", "abc.aac")
    eq("ABC.AAC", "ABC.aac")
    eq("  a b  ", "a b.aac")
    eq("foo .aac", "foo.aac")
    eq("a.AAC ", "a.aac")
    eq("會議 2026-11-11", "會議 2026-11-11.aac")
    eq("name.aac.aac", "name.aac.aac")          // 只剝一層，保留使用者寫的
    // 拒絕
    for (bad in listOf("", "   ", ".aac", " .aac", "..aac", ".hidden", ".a", "a/b", "a\\b", "a:b", "a*b", "a?b", "a\"b",
        "a<b", "a>b", "a|b", "a\u0000b", "a\nb", "a\tb", "a\u007fb", "\u0001")) eq(bad, null)
    // 位元組長度邊界（含 .aac 共 200）
    eq("a".repeat(196), "a".repeat(196) + ".aac")
    eq("a".repeat(197), null)
    eq("鈴".repeat(65), "鈴".repeat(65) + ".aac")    // 195 + 4 = 199
    eq("鈴".repeat(66), null)                        // 198 + 4 = 202
    eq("😀".repeat(49), "😀".repeat(49) + ".aac")    // 196 + 4 = 200
    eq("😀".repeat(50), null)
    // 舊版「120 個字元」上限會放行 120 個中文字（360 位元組），現在必須拒絕
    eq("鈴".repeat(120), null)
    check(MAX_AAC_NAME_BYTES == 200) { "MAX_AAC_NAME_BYTES 應為 200" }
    // 任何非 null 結果都必須以 .aac 結尾且位元組數不超限
    val rnd = Random(7)
    val pool = "abcXYZ 012-_.會議錄音😀/:*"
    repeat(20000) {
        val sb = StringBuilder()
        repeat(rnd.nextInt(80)) { sb.append(pool[rnd.nextInt(pool.length)]) }
        val r = sanitizeAacName(sb.toString())
        if (r != null) {
            check(r.endsWith(".aac")) { "輸出不以 .aac 結尾：$r" }
            check(r.toByteArray(Charsets.UTF_8).size <= MAX_AAC_NAME_BYTES) { "輸出超過位元組上限：$r" }
            check(!r.startsWith(".") && r.none { it in "/\\:*?\"<>|" || it.isISOControl() }) { "輸出含非法字元：$r" }
        }
    }
    println("[檔名清洗] 完成")
}

// ───────────────────────── 4. PcmLevel / SilenceDetector ─────────────────────────

fun pcm(vararg samples: Int): ByteArray {
    val b = ByteArray(samples.size * 2)
    for ((i, s) in samples.withIndex()) { b[2 * i] = (s and 0xff).toByte(); b[2 * i + 1] = ((s shr 8) and 0xff).toByte() }
    return b
}

fun levelTest() {
    check(PcmLevel.peak(ByteArray(3200), 3200) == 0f) { "全零峰值應為 0" }
    check(PcmLevel.peak(ByteArray(0), 0) == 0f) { "空緩衝峰值應為 0" }
    check(PcmLevel.peak(pcm(0, 0, 0, 0), 8, 1) == 0f) { "全零（stride=1）" }
    check(PcmLevel.peak(pcm(32767), 2, 1) == 32767 / 32768f) { "正滿量程" }
    check(PcmLevel.peak(pcm(-32768), 2, 1) == 1f) { "負滿量程應為 1.0" }
    check(PcmLevel.peak(pcm(-1), 2, 1) == 1 / 32768f) { "-1" }
    check(PcmLevel.peak(pcm(0, 0, 5, 0), 8, 1) == 5 / 32768f) { "stride=1 取最大值" }
    // 預設 stride=16：只有第 0、16、32… 個樣本被取到
    val buf = ByteArray(2 * 64)
    buf[2 * 5] = 100                                    // 第 5 個樣本不會被抽到
    check(PcmLevel.peak(buf, buf.size) == 0f) { "第 5 個樣本不在抽樣點上" }
    buf[2 * 16] = 100
    check(PcmLevel.peak(buf, buf.size) == 100 / 32768f) { "第 16 個樣本在抽樣點上" }
    // len 小於陣列：不得讀超出 len 的部分
    val b2 = pcm(0, 0, 9000, 0); check(PcmLevel.peak(b2, 4, 1) == 0f) { "len 之外不應被讀取" }
    // len 大於陣列：不得越界
    check(PcmLevel.peak(pcm(1, 2), 100, 1) == 2 / 32768f) { "len 超出陣列不應越界" }
    // 奇數 len：最後半個樣本忽略
    check(PcmLevel.peak(pcm(7, 3), 3, 1) == 7 / 32768f) { "奇數 len" }
    // stride <= 0 視為 1
    check(PcmLevel.peak(pcm(0, 11), 4, 0) == 11 / 32768f) { "stride=0 應退化為 1" }
}

fun silenceTest() {
    val thr = 4f / 32768f
    // 全零 100ms 一批：第 30 批（累計 3000ms）進入靜音，之後不重複通知
    var d = SilenceDetector(thr, 3000)
    var events = ArrayList<Pair<Int, Boolean?>>()
    for (i in 1..60) { val r = d.onFrame(0f, 100); if (r != null) events.add(i to r) }
    check(events == listOf(30 to true)) { "全零事件序列應為 [(30,true)]，實際 $events" }
    check(d.silenced) { "應處於靜音狀態" }
    // 聲音恢復：立即解除一次，再來全零要重新累計 3 秒
    check(d.onFrame(0.2f, 100) == false) { "恢復應回傳 false" }
    check(!d.silenced) { "解除後 silenced 應為 false" }
    check(d.onFrame(0.2f, 100) == null) { "持續有聲應回傳 null" }
    events = ArrayList()
    for (i in 1..40) { val r = d.onFrame(0f, 100); if (r != null) events.add(i to r) }
    check(events == listOf(30 to true)) { "恢復後再靜音應重新累計：$events" }
    // 安靜房間的底噪（峰值遠大於 4/32768）不得誤判
    d = SilenceDetector(thr, 3000)
    var any = false
    repeat(10000) { if (d.onFrame(PcmLevel.peak(pcm(10, -12, 8, -9), 8, 1), 100) != null) any = true }
    check(!any) { "底噪不應觸發靜音" }
    // 門檻邊界：峰值恰等於門檻視為有聲；比門檻小 1 視為靜音
    d = SilenceDetector(thr, 1000)
    check(PcmLevel.peak(pcm(4), 2, 1) == thr) { "峰值 4 應恰等於門檻" }
    repeat(100) { check(d.onFrame(PcmLevel.peak(pcm(4), 2, 1), 100) == null) { "峰值=門檻不應靜音" } }
    d = SilenceDetector(thr, 1000)
    var got: Boolean? = null
    repeat(10) { got = d.onFrame(PcmLevel.peak(pcm(3), 2, 1), 100) ?: got }
    check(got == true) { "峰值 3 < 門檻 應判為靜音" }
    // 間歇有聲會重置計時（只有「連續」靜音才算）
    d = SilenceDetector(thr, 3000)
    any = false
    repeat(50) { i -> if (d.onFrame(if (i % 20 == 19) 0.1f else 0f, 100) != null) any = true }
    check(!any) { "每 2 秒就有一次聲音，不應判為靜音" }
    // reset
    d = SilenceDetector(thr, 300)
    repeat(5) { d.onFrame(0f, 100) }
    check(d.silenced) { "reset 前應為靜音" }
    d.reset()
    check(!d.silenced) { "reset 後應解除" }
    check(d.onFrame(0f, 100) == null) { "reset 後重新累計，第 1 批不應觸發" }
    // 並行：不得拋例外、狀態一致
    d = SilenceDetector(thr, 500)
    val errors = AtomicInteger(0)
    val t1 = Thread { try { repeat(200000) { d.onFrame(if (it % 7 == 0) 0.5f else 0f, 10) } } catch (e: Throwable) { errors.incrementAndGet() } }
    val t2 = Thread { try { repeat(200000) { if (it % 50 == 0) d.reset(); d.silenced } } catch (e: Throwable) { errors.incrementAndGet() } }
    t1.start(); t2.start(); t1.join(); t2.join()
    check(errors.get() == 0) { "並行呼叫拋出例外" }
    println("[峰值/靜音] 完成")
}

// ───────────────────────── 5. ADTS 標頭：以 ISO 14496-3 欄位逐位元解析 ─────────────────────────

fun adtsTest() {
    val table = mapOf(96000 to 0, 88200 to 1, 64000 to 2, 48000 to 3, 44100 to 4, 32000 to 5, 24000 to 6,
        22050 to 7, 16000 to 8, 12000 to 9, 11025 to 10, 8000 to 11, 7350 to 12)
    val m = AacAudioEncoder::class.java.getDeclaredMethod("fillAdtsHeader", ByteArray::class.java, Int::class.javaPrimitiveType)
    m.isAccessible = true
    var n = 0
    for ((sr, idx) in table) for (mono in listOf(true, false)) {
        val enc = AacAudioEncoder(sr, 64000, mono, File("/nonexistent/x.aac"))
        for (fl in intArrayOf(8, 207, 774, 1023, 2047, 2048, 4095, 4096, 8191)) {
            val h = ByteArray(7)
            m.invoke(enc, h, fl)
            val u = IntArray(7) { h[it].toInt() and 0xff }
            val sync = (u[0] shl 4) or (u[1] ushr 4)
            val id = (u[1] ushr 3) and 1
            val layer = (u[1] ushr 1) and 3
            val protectionAbsent = u[1] and 1
            val profile = (u[2] ushr 6) and 3
            val freq = (u[2] ushr 2) and 0xF
            val priv = (u[2] ushr 1) and 1
            val chan = ((u[2] and 1) shl 2) or (u[3] ushr 6)
            val origHomeCopy = (u[3] ushr 2) and 0xF
            val frameLen = ((u[3] and 3) shl 11) or (u[4] shl 3) or (u[5] ushr 5)
            val fullness = ((u[5] and 0x1F) shl 6) or (u[6] ushr 2)
            val blocks = u[6] and 3
            val tag = "sr=$sr mono=$mono fl=$fl"
            check(sync == 0xFFF) { "$tag syncword=0x${sync.toString(16)}" }
            check(layer == 0) { "$tag layer=$layer" }
            check(protectionAbsent == 1) { "$tag protection_absent" }
            check(id == 1 || id == 0) { "$tag id" }
            check(profile == 1) { "$tag profile=$profile（AAC-LC 的 ADTS profile 應為 1）" }
            check(freq == idx) { "$tag 取樣率索引=$freq 期望 $idx" }
            check(priv == 0 && origHomeCopy == 0) { "$tag 保留位元應為 0" }
            check(chan == (if (mono) 1 else 2)) { "$tag 聲道配置=$chan" }
            check(frameLen == fl) { "$tag 影格長度=$frameLen" }
            check(fullness == 0x7FF) { "$tag buffer fullness=0x${fullness.toString(16)}（VBR 應為 0x7FF）" }
            check(blocks == 0) { "$tag raw data blocks=$blocks" }
            n++
        }
    }
    println("[ADTS] 檢查 $n 組標頭")
}

fun main() {
    val t0 = System.currentTimeMillis()
    val steps = listOf<Pair<String, () -> Unit>>(
        "緩衝-模型" to ::bufferModelTest,
        "緩衝-並行" to ::bufferConcurrentTest,
        "檔名清洗" to ::sanitizeTest,
        "峰值" to ::levelTest,
        "靜音" to ::silenceTest,
        "ADTS" to ::adtsTest,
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
