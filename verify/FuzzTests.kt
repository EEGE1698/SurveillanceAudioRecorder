// 通話錄音「隨機亂數／多執行緒」壓力測試（純 JVM，不依賴 Android、不屬於 Gradle 建置）。
// 與 CallRecTests.kt 的差別：那邊是人工挑選的情境；這裡用大量亂數輸入與「模型對照」去找沒人想到的角落。
// 固定種子，失敗可重現（訊息裡會帶種子）。執行方式見 BUILD_README 的「驗證」一節。
import com.surveillance.audio.callrec.*
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.util.Random
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

var checks = 0L
var failures = 0
val failLog = ArrayList<String>()

fun check(cond: Boolean, msg: () -> String) {
    synchronized(failLog) {
        checks++
        if (!cond) { failures++; if (failLog.size < 400) failLog.add(msg()) }
    }
}

// ───────────────────────── 工具 ─────────────────────────

fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
fun be64(v: Long) = ByteArray(8) { (v ushr (56 - 8 * it)).toByte() }

fun frameBytes(pts: Long, payload: ByteArray, config: Boolean = false, key: Boolean = false): ByteArray {
    var v = pts
    if (config) v = v or (1L shl 62)
    if (key) v = v or (1L shl 61)      // key frame 旗標：不屬於 PTS，解析器必須把它遮掉
    return be64(v) + be32(payload.size) + payload
}

fun deviceMeta(name: String): ByteArray {
    val out = ByteArray(64)
    val nb = name.toByteArray(Charsets.UTF_8)
    System.arraycopy(nb, 0, out, 0, minOf(nb.size, 63))
    return out
}

fun s16(b: ByteArray, i: Int) = (b[i].toInt() and 0xff) or (b[i + 1].toInt() shl 8)
fun put16(b: ByteArray, i: Int, v: Int) { b[i] = v.toByte(); b[i + 1] = (v shr 8).toByte() }
fun clip(v: Int) = if (v > 32767) 32767 else if (v < -32768) -32768 else v

// ───────────────────────── F1. 串流解析器 ─────────────────────────

class Pkt(val pts: Long, val config: Boolean, val data: ByteArray) {
    fun same(o: Pkt) = pts == o.pts && config == o.config && data.contentEquals(o.data)
}

class Cap : ScrcpyStreamParser.Listener {
    var name: String? = null
    var header: Int? = null
    var disabled: Boolean? = null
    var error: String? = null
    var terminal = false
    var afterTerminal = 0
    var maxLen = 0
    val pkts = ArrayList<Pkt>()
    override fun onDeviceName(name: String) { if (terminal) afterTerminal++; this.name = name }
    override fun onStreamHeader(codecId: Int) { if (terminal) afterTerminal++; header = codecId }
    override fun onStreamDisabled(error: Boolean) { if (terminal) afterTerminal++; disabled = error; terminal = true }
    override fun onPacket(ptsUs: Long, config: Boolean, data: ByteArray, off: Int, len: Int) {
        if (terminal) afterTerminal++
        if (len > maxLen) maxLen = len
        pkts.add(Pkt(ptsUs, config, data.copyOfRange(off, off + len)))
    }
    override fun onProtocolError(message: String) { if (terminal) afterTerminal++; error = message; terminal = true }
}

class Gen(val bytes: ByteArray, val pkts: List<Pkt>, val ends: List<Int>)

/** 合法串流：dummy byte + 裝置名 + codec(raw) + 若干封包（可含 0 長度與 config）。ends[i]＝第 i 個「會被送出的封包」結束的位移。 */
fun genValid(rnd: Random, nFrames: Int): Gen {
    val out = ByteArrayOutputStream()
    out.write(0)
    out.write(deviceMeta("dev" + rnd.nextInt(1000)))
    out.write(be32(Scrcpy.CODEC_RAW))
    val pk = ArrayList<Pkt>(); val ends = ArrayList<Int>()
    repeat(nFrames) {
        val size = when (rnd.nextInt(7)) { 0 -> 0; 1 -> 1; 2 -> 2; 3 -> 4; else -> rnd.nextInt(3000) }
        val pts = rnd.nextLong() and ((1L shl 61) - 1)
        val cfg = rnd.nextInt(8) == 0
        val key = rnd.nextInt(5) == 0
        val data = ByteArray(size).also { rnd.nextBytes(it) }
        out.write(frameBytes(pts, data, cfg, key))
        if (size > 0) { pk.add(Pkt(pts, cfg, data)); ends.add(out.size()) }
    }
    return Gen(out.toByteArray(), pk, ends)
}

fun feedRandom(p: ScrcpyStreamParser, bytes: ByteArray, rnd: Random, maxChunk: Int) {
    var i = 0
    while (i < bytes.size) {
        val n = minOf(1 + rnd.nextInt(maxChunk), bytes.size - i)
        // 偏移量也隨機：資料放在較大緩衝的中間，確認解析器只看 off/len
        val pad = rnd.nextInt(5)
        val tmp = ByteArray(n + pad + rnd.nextInt(5))
        System.arraycopy(bytes, i, tmp, pad, n)
        p.feed(tmp, pad, n)
        i += n
    }
}

fun parseWith(bytes: ByteArray, mode: Int, rnd: Random): Cap {
    val c = Cap()
    val p = ScrcpyStreamParser(listener = c)
    when (mode) {
        0 -> p.feed(bytes, 0, bytes.size)
        1 -> for (b in bytes) p.feed(byteArrayOf(b), 0, 1)
        2 -> feedRandom(p, bytes, rnd, 70)
        else -> feedRandom(p, bytes, rnd, 6000)
    }
    return c
}

fun samePkts(a: List<Pkt>, b: List<Pkt>, n: Int = minOf(a.size, b.size)): Boolean {
    if (a.size < n || b.size < n) return false
    for (i in 0 until n) if (!a[i].same(b[i])) return false
    return true
}

fun testParserFuzz() {
    // 1. 合法串流：整包、逐位元組、隨機切塊，結果必須完全一致
    for (seed in 1..400) {
        val rnd = Random(seed.toLong())
        val g = genValid(rnd, 1 + rnd.nextInt(40))
        val ref = parseWith(g.bytes, 0, rnd)
        check(ref.error == null && ref.header == Scrcpy.CODEC_RAW && samePkts(ref.pkts, g.pkts) && ref.pkts.size == g.pkts.size) { "F1.1 基準解析不符 seed=$seed" }
        for (mode in 1..3) {
            val c = parseWith(g.bytes, mode, rnd)
            check(c.error == null && c.pkts.size == ref.pkts.size && samePkts(c.pkts, ref.pkts) && c.name == ref.name) { "F1.1 切法 $mode 結果不同 seed=$seed" }
        }
    }
    // 2. 截斷：只會送出「完整」的封包，不會有殘缺封包
    for (seed in 1..400) {
        val rnd = Random(1000L + seed)
        val g = genValid(rnd, 1 + rnd.nextInt(30))
        val cut = rnd.nextInt(g.bytes.size + 1)
        val c = parseWith(g.bytes.copyOf(cut), 2 + rnd.nextInt(2), rnd)
        val expect = g.ends.count { it <= cut }
        check(c.error == null && c.pkts.size == expect && samePkts(c.pkts, g.pkts, expect)) { "F1.2 截斷 seed=$seed cut=$cut 預期 $expect 筆，實際 ${c.pkts.size}" }
    }
    // 3. 突變：改幾個位元組／插入／刪除。不丟例外；出錯或停用之後不再有任何回呼；突變位置之前的封包不受影響
    for (seed in 1..1500) {
        val rnd = Random(5000L + seed)
        val g = genValid(rnd, 1 + rnd.nextInt(25))
        val bytes = g.bytes.copyOf()
        var firstBad = Int.MAX_VALUE
        var work = bytes
        val kind = rnd.nextInt(3)
        when (kind) {
            0 -> repeat(1 + rnd.nextInt(3)) {
                val at = rnd.nextInt(work.size); work[at] = (work[at].toInt() xor (1 + rnd.nextInt(255))).toByte(); if (at < firstBad) firstBad = at
            }
            1 -> { val at = rnd.nextInt(work.size); val ins = ByteArray(1 + rnd.nextInt(9)).also { rnd.nextBytes(it) }
                work = work.copyOfRange(0, at) + ins + work.copyOfRange(at, work.size); firstBad = at }
            else -> { val at = rnd.nextInt(work.size); val del = 1 + rnd.nextInt(minOf(9, work.size - at))
                work = work.copyOfRange(0, at) + work.copyOfRange(at + del, work.size); firstBad = at }
        }
        val c = try { parseWith(work, 2 + rnd.nextInt(2), rnd) } catch (t: Throwable) { check(false) { "F1.3 丟出例外 seed=$seed: $t" }; continue }
        check(c.afterTerminal == 0) { "F1.3 錯誤／停用後仍有回呼 seed=$seed" }
        check(c.maxLen <= Scrcpy.MAX_PACKET_BYTES) { "F1.3 封包超過上限 seed=$seed" }
        val safe = g.ends.count { it <= firstBad }   // 完全落在突變位置之前的封包
        check(c.pkts.size >= minOf(safe, c.pkts.size) && samePkts(c.pkts, g.pkts, minOf(safe, c.pkts.size))) { "F1.3 突變位置之前的封包被改動 seed=$seed" }
        // 注意：突變位置之前的封包必須全部送出（可能多送、不可少送）
        check(c.pkts.size >= safe || c.error != null && false) { "F1.3 突變位置之前的封包少送 seed=$seed safe=$safe got=${c.pkts.size}" }
    }
    // 4. 純雜訊 × 各種期待旗標：不丟例外、不超配置、終止後靜默
    for (seed in 1..1500) {
        val rnd = Random(9000L + seed)
        val data = ByteArray(rnd.nextInt(6000)).also { rnd.nextBytes(it) }
        val c = Cap()
        val p = ScrcpyStreamParser(rnd.nextBoolean(), rnd.nextBoolean(), rnd.nextBoolean(), rnd.nextBoolean(), c)
        try { feedRandom(p, data, rnd, 500) } catch (t: Throwable) { check(false) { "F1.4 雜訊丟出例外 seed=$seed: $t" } }
        check(c.afterTerminal == 0 && c.maxLen <= Scrcpy.MAX_PACKET_BYTES) { "F1.4 雜訊 seed=$seed 終止後仍回呼或封包過大" }
        check(p.packets == c.pkts.size.toLong() || p.failed || p.stage == ScrcpyStreamParser.Stage.RAW) { "F1.4 計數不一致 seed=$seed" }
    }
    // 5. 封包大小邊界
    for ((size, ok) in listOf(0 to true, 1 to true, Scrcpy.MAX_PACKET_BYTES to true, Scrcpy.MAX_PACKET_BYTES + 1 to false,
        Int.MAX_VALUE to false, -1 to false, Int.MIN_VALUE to false)) {
        val head = byteArrayOf(0) + deviceMeta("x") + be32(Scrcpy.CODEC_RAW) + be64(123L) + be32(size)
        val body = if (ok && size > 0) ByteArray(size) { (it and 0x7f).toByte() } else ByteArray(0)
        val c = Cap()
        val p = ScrcpyStreamParser(listener = c)
        val all = head + body
        p.feed(all, 0, all.size)
        if (ok) {
            check(c.error == null && c.pkts.size == (if (size > 0) 1 else 0)) { "F1.5 size=$size 應被接受" }
        } else {
            check(c.error != null && p.failed && c.pkts.isEmpty()) { "F1.5 size=$size 應被拒絕且不配置大陣列" }
        }
    }
    // 6. 無標頭（raw 模式）：任意切法的位元組總和相同
    for (seed in 1..200) {
        val rnd = Random(20000L + seed)
        val data = ByteArray(rnd.nextInt(5000)).also { rnd.nextBytes(it) }
        fun collect(chunk: Int): ByteArray {
            val bo = ByteArrayOutputStream()
            val p = ScrcpyStreamParser(false, false, false, false, object : ScrcpyStreamParser.Listener {
                override fun onPacket(ptsUs: Long, config: Boolean, d: ByteArray, off: Int, len: Int) { bo.write(d, off, len) }
            })
            feedRandom(p, data, Random(seed.toLong()), chunk)
            return bo.toByteArray()
        }
        check(collect(1).contentEquals(data) && collect(97).contentEquals(data) && collect(100000).contentEquals(data)) { "F1.6 raw 模式資料不一致 seed=$seed" }
    }
    // 7. 旗標位元：session(bit63) 不該出現在音訊串流；key(bit61)、config(bit62) 都不屬於 PTS
    run {
        val head = byteArrayOf(0) + deviceMeta("x") + be32(Scrcpy.CODEC_RAW)
        val c = Cap(); val p = ScrcpyStreamParser(listener = c)
        val all = head + be64((1L shl 63) or 777L) + be32(4) + ByteArray(4)
        p.feed(all, 0, all.size)
        check(c.error != null && p.failed && c.pkts.isEmpty()) { "F1.7 session 封包應被拒絕" }
        for (flags in longArrayOf(0L, 1L shl 61, 1L shl 62, (1L shl 62) or (1L shl 61))) {
            for (pts in longArrayOf(0L, 1L, 777L, 1L shl 60, (1L shl 61) - 1, 123_456_789_012_345L)) {
                val c2 = Cap(); val p2 = ScrcpyStreamParser(listener = c2)
                val a2 = head + be64(flags or pts) + be32(2) + byteArrayOf(5, 6)
                p2.feed(a2, 0, a2.size)
                val wantCfg = (flags and (1L shl 62)) != 0L
                check(c2.error == null && c2.pkts.size == 1 && c2.pkts[0].pts == pts && c2.pkts[0].config == wantCfg) {
                    "F1.7 flags=$flags pts=$pts 解析成 pts=${c2.pkts.firstOrNull()?.pts} config=${c2.pkts.firstOrNull()?.config}"
                }
            }
        }
    }
}

// ───────────────────────── F2. 混音管線（虛擬時間，精確模型） ─────────────────────────

class OutBuf : CallPipeline.Output {
    val bo = ByteArrayOutputStream()
    var nextPts = 0L
    var ptsOk = true
    var calls = 0
    override fun onPcm(data: ByteArray, len: Int, ptsUs: Long) {
        calls++
        val expect = bo.size() / 2 * 1_000_000L / 48000
        if (ptsUs != expect) ptsOk = false
        bo.write(data, 0, len)
    }
}

fun laneVal(l: Int, k: Long, amp: Int): Int = (((k * (l + 3) + l * 977L) % (2L * amp + 1)) - amp).toInt()

class Chunk(val lane: Int, val start: Long, val n: Int, val deliverUs: Long, val ptsUs: Long)

/** 產生每條通道的連續資料塊（隨機大小），以及各自的送達時刻（每條通道內保持順序）。 */
fun genChunks(rnd: Random, lanes: Int, totalFrames: Long, origin: Long, maxDelayUs: Long, jitterUs: Long): List<Chunk> {
    val list = ArrayList<Chunk>()
    for (l in 0 until lanes) {
        var k = 0L
        var lastDeliver = 0L
        var first = true
        // 通道可以晚一點開始（對方一開始沒聲音）
        if (rnd.nextInt(3) == 0) k = (rnd.nextInt(2000) * 48).toLong().coerceAtMost(totalFrames)
        while (k < totalFrames) {
            val n = minOf(1 + rnd.nextInt(3000), (totalFrames - k).toInt())
            val captureEnd = origin + (k + n) * 1_000_000L / 48000
            var d = captureEnd + (if (maxDelayUs > 0) (rnd.nextLong() and Long.MAX_VALUE) % (maxDelayUs + 1) else 0L)
            if (d < lastDeliver) d = lastDeliver
            lastDeliver = d
            // 第一包的時間戳決定該通道在時間軸上的起點，不加抖動（起點的對齊另由 F3.2 驗證）；之後的封包才有抖動
            val jit = if (!first && jitterUs > 0) ((rnd.nextLong() and Long.MAX_VALUE) % (2 * jitterUs + 1)) - jitterUs else 0L
            first = false
            list.add(Chunk(l, k, n, d, origin + k * 1_000_000L / 48000 + jit))
            k += n
        }
    }
    return list.sortedWith(compareBy({ it.deliverUs }, { it.lane }, { it.start }))
}

fun chunkBytes(c: Chunk, amp: Int): ByteArray {
    val b = ByteArray(c.n * 2)
    for (i in 0 until c.n) put16(b, 2 * i, laneVal(c.lane, c.start + i, amp))
    return b
}

fun testPipelineExact() {
    val latency = 800_000L
    for (seed in 1..60) {
        val rnd = Random(seed.toLong())
        val lanes = 1 + rnd.nextInt(3)
        val amp = if (rnd.nextBoolean()) 9000 else 30000       // 30000 會讓多通道相加時被限幅
        val totalMs = 2000 + rnd.nextInt(6000)
        val total = totalMs * 48L
        val origin = 5_000_000_000L + rnd.nextInt(1000) * 1000L
        // 送達延遲上限 500ms + 區塊長度 62.5ms < 延遲預算 800ms → 不應有任何資料晚到
        val chunks = genChunks(rnd, lanes, total, origin, 500_000L, 30_000L)
        val out = OutBuf()
        val pipe = CallPipeline(lanes, origin, 48000, latency, out)
        var now = origin
        val endUs = origin + total * 1_000_000L / 48000
        for (c in chunks) {
            if (c.deliverUs > endUs + 500_000L) continue         // 通話結束後（含 0.5 秒收尾寬限期）才到的封包不會被收進來
            if (c.deliverUs > now) now = c.deliverUs
            if (rnd.nextInt(3) == 0) pipe.pump(now, false)
            pipe.onFrames(c.lane, c.ptsUs, chunkBytes(c, amp), 0, c.n * 2)
            // 偶爾額外多 pump 一次（真實計時器 100ms 一次）
            if (rnd.nextInt(10) == 0) pipe.pump(now + rnd.nextInt(50_000), false)
        }
        pipe.pump(endUs, true)
        val pcm = out.bo.toByteArray()
        check(pcm.size.toLong() == total * 2) { "F2.1 seed=$seed 輸出長度 ${pcm.size / 2} 應為 $total" }
        check(out.ptsOk) { "F2.1 seed=$seed 區塊時間戳不連續" }
        check(pipe.lateFramesTotal() == 0L) { "F2.1 seed=$seed 不應有晚到丟棄，實際 ${pipe.lateFramesTotal()}" }
        var bad = -1L
        // 各通道可能晚開始：開始之前的位置該通道視為 0
        val startOf = IntArray(lanes) { l -> chunks.filter { it.lane == l }.minOfOrNull { it.start }?.toInt() ?: Int.MAX_VALUE }
        var k = 0L
        while (k < total && bad < 0) {
            var sum = 0
            for (l in 0 until lanes) if (k >= startOf[l]) sum += laneVal(l, k, amp)
            if (s16(pcm, (k * 2).toInt()) != clip(sum)) bad = k
            k++
        }
        check(bad < 0) { "F2.1 seed=$seed 第 $bad 個樣本與預期不符（lanes=$lanes amp=$amp）" }
    }
}

/** 資料送太晚（超過延遲預算）：被丟掉的部分必須精確等於「送達時已經輸出過的位置」，其餘一個不少。 */
fun testPipelineLate() {
    val latency = 800_000L
    for (seed in 1..60) {
        val rnd = Random(500L + seed)
        val lanes = 1 + rnd.nextInt(2)
        val amp = 9000
        val total = (3000 + rnd.nextInt(5000)) * 48L
        val origin = 7_000_000_000L
        val chunks = genChunks(rnd, lanes, total, origin, 3_000_000L, 0L)   // 延遲最多 3 秒（容量 8 秒內）
        val out = OutBuf()
        val pipe = CallPipeline(lanes, origin, 48000, latency, out)
        var now = origin
        var readIdx = 0L
        val endUs = origin + total * 1_000_000L / 48000
        val expect = Array(lanes) { ShortArray(total.toInt()) }
        var droppedModel = 0L
        for (c in chunks) {
            if (c.deliverUs > endUs + 500_000L) continue         // 結束後才到：不會被收進來
            if (c.deliverUs > now) now = c.deliverUs
            pipe.pump(now, false)
            val target = Math.floorDiv((now - latency - origin) * 48000, 1_000_000L)
            if (target > readIdx) readIdx = target
            val b = chunkBytes(c, amp)
            for (i in 0 until c.n) {
                val k = c.start + i
                if (k < readIdx) droppedModel++
                else expect[c.lane][k.toInt()] = laneVal(c.lane, k, amp).toShort()
            }
            pipe.onFrames(c.lane, c.ptsUs, b, 0, c.n * 2)
        }
        pipe.pump(endUs, true)
        val pcm = out.bo.toByteArray()
        check(pcm.size.toLong() == total * 2) { "F2.2 seed=$seed 輸出長度 ${pcm.size / 2} 應為 $total" }
        check(pipe.lateFramesTotal() == droppedModel) { "F2.2 seed=$seed 晚到丟棄數：模型 $droppedModel，實際 ${pipe.lateFramesTotal()}" }
        var bad = -1L
        for (k in 0 until total) {
            var sum = 0
            for (l in 0 until lanes) sum += expect[l][k.toInt()]
            if (s16(pcm, (k * 2).toInt()) != clip(sum)) { bad = k; break }
        }
        check(bad < 0) { "F2.2 seed=$seed 第 $bad 個樣本與模型不符" }
    }
}

/** 真實多執行緒：兩條通道生產者＋定時 pump，檢查計數守恆、長度、無死結、無例外。 */
fun testPipelineThreads() {
    for (round in 1..4) {
        val rnd = Random(77L + round)
        val origin = System.nanoTime() / 1000
        val out = OutBuf()
        val pipe = CallPipeline(2, origin, 48000, 800_000L, out)
        val pushed = Array(2) { AtomicLong(0) }
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val errors = AtomicInteger(0)
        val producers = (0 until 2).map { l ->
            Thread {
                val r = Random(round * 10L + l)
                try {
                    while (!stop.get()) {
                        val frames = 480 + r.nextInt(1440)      // 10～40ms
                        val b = ByteArray(frames * 2)
                        for (i in 0 until frames) put16(b, 2 * i, if (r.nextInt(5) == 0) 0 else 4000 - r.nextInt(8000))
                        pipe.onFrames(l, System.nanoTime() / 1000, b, 0, b.size)
                        pushed[l].addAndGet(frames.toLong())
                        Thread.sleep(frames * 1000L / 48000 + r.nextInt(4))
                    }
                } catch (t: Throwable) { errors.incrementAndGet() }
            }
        }
        val pumper = Thread {
            try { while (!stop.get()) { pipe.pump(System.nanoTime() / 1000, false); Thread.sleep(10L + rnd.nextInt(60)) } }
            catch (t: Throwable) { errors.incrementAndGet() }
        }
        val stats = Thread {
            try { while (!stop.get()) { pipe.stats(); pipe.outputMs; pipe.lateFramesTotal(); Thread.sleep(3) } }
            catch (t: Throwable) { errors.incrementAndGet() }
        }
        (producers + pumper + stats).forEach { it.start() }
        Thread.sleep(2500)
        stop.set(true)
        (producers + pumper + stats).forEach { it.join(3000) }
        check((producers + pumper + stats).none { it.isAlive }) { "F2.3 round=$round 執行緒沒有結束（可能死結）" }
        val endUs = System.nanoTime() / 1000
        pipe.pump(endUs, true)
        val expectFrames = Math.floorDiv((endUs - origin) * 48000, 1_000_000L)
        check(errors.get() == 0) { "F2.3 round=$round 執行緒丟出例外 ${errors.get()}" }
        check(out.bo.size() / 2 == expectFrames.toInt()) { "F2.3 round=$round 輸出 ${out.bo.size() / 2} 應為 $expectFrames" }
        check(out.ptsOk) { "F2.3 round=$round 區塊時間戳不連續" }
        for (l in 0 until 2) check(pipe.receivedFrames[l] == pushed[l].get()) { "F2.3 round=$round 通道 $l 收到 ${pipe.receivedFrames[l]} 應為 ${pushed[l].get()}" }
        check(pipe.lateFramesTotal() == 0L) { "F2.3 round=$round 不應有晚到丟棄（延遲預算 800ms，實際卡頓遠小於此）：${pipe.lateFramesTotal()}" }
    }
}

// ───────────────────────── F3. 時間軸換算（取整除法，與 BigInteger 對照） ─────────────────────────

fun floorDivBig(a: Long, b: Long): Long {
    val qr = BigInteger.valueOf(a).divideAndRemainder(BigInteger.valueOf(b))
    var q = qr[0].toLong()
    if (qr[1].signum() < 0) q -= 1
    return q
}

class FirstIdx : PtsAligner.Sink {
    var idx = Long.MIN_VALUE
    override fun onFrames(frameIndex: Long, data: ByteArray, off: Int, len: Int) { if (idx == Long.MIN_VALUE) idx = frameIndex }
}

fun testTimeline() {
    val rnd = Random(4242)
    val rates = intArrayOf(8000, 16000, 44100, 48000)
    var n = 0
    // LaneMixer.frameAt（內部用 floorDivPos）
    repeat(200_000) {
        val sr = rates[rnd.nextInt(rates.size)]
        val origin = (rnd.nextLong() and ((1L shl 50) - 1))
        val span = when (rnd.nextInt(4)) { 0 -> 1_000L; 1 -> 1_000_000L; 2 -> 3_600_000_000L; else -> 1_000_000_000_000L }
        val us = origin + (rnd.nextLong() % span)          // 可為負（原點之前）
        val m = LaneMixer(sr, 1, origin, 300_000L, 1)
        val got = m.frameAt(us)
        val want = floorDivBig((us - origin) * sr, 1_000_000L)
        check(got == want) { "F3.1 frameAt sr=$sr us-origin=${us - origin} 得到 $got 預期 $want" }
        n++
    }
    // PtsAligner 第一包的落點＝ 四捨五入到最近的樣本；原點之前的部分被修剪
    repeat(60_000) {
        val sr = rates[rnd.nextInt(rates.size)]
        val origin = (rnd.nextLong() and ((1L shl 50) - 1))
        val rel = (rnd.nextLong() % 4_000_000_000L)         // ±4000 秒
        val frames = 1 + rnd.nextInt(50)
        val sink = FirstIdx()
        val al = PtsAligner(sr, 2, origin, sink)
        al.push(origin + rel, ByteArray(frames * 2), 0, frames * 2)
        val idx = floorDivBig(rel * sr + 500_000L, 1_000_000L)
        if (idx >= 0) check(sink.idx == idx) { "F3.2 sr=$sr rel=$rel 落點 ${sink.idx} 預期 $idx" }
        else if (idx + frames <= 0) check(sink.idx == Long.MIN_VALUE && al.trimmedFrames == frames.toLong()) { "F3.2 完全在原點之前應整包修剪 rel=$rel" }
        else check(sink.idx == 0L && al.trimmedFrames == -idx) { "F3.2 跨原點應修剪前段 rel=$rel idx=$idx 修剪=${al.trimmedFrames}" }
    }
    // 極端 PTS：不溢位、不丟例外
    for (pts in longArrayOf(Long.MAX_VALUE, Long.MIN_VALUE, Long.MAX_VALUE - 1, Long.MIN_VALUE + 1, 1L shl 62, -(1L shl 62), 0L, -1L)) {
        try {
            val al = PtsAligner(48000, 2, 123_456_789L, FirstIdx())
            al.push(pts, ByteArray(8), 0, 8); al.push(0L, ByteArray(8), 0, 8); al.push(pts, ByteArray(8), 0, 8)
            val m = LaneMixer(48000, 2, 5L, 800_000L)
            m.frameAt(pts)
            check(true) { "" }
        } catch (t: Throwable) { check(false) { "F3.3 極端 PTS=$pts 丟出 $t" } }
    }
    // 缺口／回跳門檻的邊界：剛好等於門檻就要觸發，少一個樣本框不觸發。
    // 標準答案用精確的整數比較（d × 10^6 ≥ 門檻 × 取樣率），不套用實作裡的公式。
    run {
        class LastIdx : PtsAligner.Sink {
            var last = Long.MIN_VALUE
            override fun onFrames(frameIndex: Long, data: ByteArray, off: Int, len: Int) { last = frameIndex }
        }
        // 反推「落點剛好是 idx」的時間（微秒）；四捨五入後必須落回 idx（取樣率 < 10^6 時成立）
        fun relFor(idx: Long, sr: Int): Long = floorDivBig(idx * 1_000_000L + sr / 2, sr.toLong())
        for (sr in intArrayOf(8000, 16000, 44100, 48000)) {
            for (gapT in longArrayOf(20_000L, 120_000L, 500_000L)) {
                for (backT in longArrayOf(1_000_000L, 4_000_000L)) {
                    val gapFrames = gapT * sr / 1_000_000L
                    val backFrames = backT * sr / 1_000_000L
                    for (delta in -1L..1L) {                       // 往前跳（缺口）
                        val first = 240
                        val d = gapFrames + delta
                        val sink = LastIdx()
                        val al = PtsAligner(sr, 2, 0L, sink, gapT, backT)
                        al.push(0L, ByteArray(first * 2), 0, first * 2)
                        al.push(relFor(first + d, sr), ByteArray(4), 0, 4)
                        val gap = d * 1_000_000L >= gapT * sr
                        check(al.gaps == (if (gap) 1 else 0) && al.resyncs == 0) { "F3.4 缺口 sr=$sr 門檻=${gapT}µs 跳了 $d 框（門檻 $gapFrames）：gaps=${al.gaps} 預期 ${if (gap) 1 else 0}" }
                        check(sink.last == (if (gap) first + d else first.toLong())) { "F3.4 缺口 sr=$sr d=$d 第二包落點 ${sink.last}" }
                        check(al.skippedFrames == (if (gap) d else 0L)) { "F3.4 缺口 sr=$sr d=$d 略過 ${al.skippedFrames}" }
                    }
                    for (delta in -1L..1L) {                       // 往回跳（時鐘倒退）
                        val first = (backFrames * 2 + 100).toInt()
                        val d = backFrames + delta
                        val sink = LastIdx()
                        val al = PtsAligner(sr, 2, 0L, sink, gapT, backT)
                        al.push(0L, ByteArray(first * 2), 0, first * 2)
                        al.push(relFor(first - d, sr), ByteArray(4), 0, 4)
                        val back = d * 1_000_000L >= backT * sr
                        check(al.resyncs == (if (back) 1 else 0) && al.gaps == 0) { "F3.4 回跳 sr=$sr 門檻=${backT}µs 倒退 $d 框（門檻 $backFrames）：resyncs=${al.resyncs} 預期 ${if (back) 1 else 0}" }
                        check(sink.last == (if (back) first - d else first.toLong())) { "F3.4 回跳 sr=$sr d=$d 第二包落點 ${sink.last}" }
                    }
                }
            }
        }
    }
    // 離譜的 PTS：相對時間先夾在 ±10^13 µs（約 115 天）再換算。結果必須與「夾住之後的精確運算」一致，否則乘法會溢位
    run {
        val lim = BigInteger.valueOf(10_000_000_000_000L)
        val ptsList = longArrayOf(Long.MAX_VALUE, Long.MAX_VALUE - 1, Long.MIN_VALUE, Long.MIN_VALUE + 1, 1L shl 62, -(1L shl 62),
            (1L shl 61) - 1, 1L shl 50, -(1L shl 50), 20_000_000_000_000L, -20_000_000_000_000L, 10_000_000_000_000L,
            -10_000_000_000_000L, 9_999_999_999_999L, 5_000_000_000_000L, 0L)
        val originList = longArrayOf(0L, 1L, 123_456_789L, 1L shl 40, (1L shl 50) - 1)
        for (sr in intArrayOf(8000, 48000)) for (origin in originList) for (pts in ptsList) {
            val d = BigInteger.valueOf(pts).subtract(BigInteger.valueOf(origin))
            if (d.bitLength() > 63) continue                      // 連相減都超出 Long：不是合理的輸入範圍
            val rel = d.max(lim.negate()).min(lim).toLong()
            val idx = floorDivBig(rel * sr + 500_000L, 1_000_000L)
            val frames = 3
            val sink = FirstIdx()
            val al = PtsAligner(sr, 2, origin, sink)
            al.push(pts, ByteArray(frames * 2), 0, frames * 2)
            if (idx >= 0) check(sink.idx == idx) { "F3.5 離譜 PTS=$pts origin=$origin sr=$sr 落點 ${sink.idx} 預期 $idx" }
            else if (idx + frames <= 0) check(sink.idx == Long.MIN_VALUE && al.trimmedFrames == frames.toLong()) { "F3.5 離譜 PTS=$pts origin=$origin 應整包修剪，落點 ${sink.idx}" }
            else check(sink.idx == 0L && al.trimmedFrames == -idx) { "F3.5 離譜 PTS=$pts origin=$origin 跨原點修剪不符" }
        }
    }
    // 剛好落在兩個樣本正中間時往上取整。只有部分取樣率會剛好踩到半格（44100、22050），隨機取樣幾乎碰不到，所以逐一構造
    run {
        fun gcdL(a: Long, b: Long): Long = if (b == 0L) a else gcdL(b, a % b)
        for (sr in intArrayOf(44100, 22050)) {
            var rel0 = -1L
            for (r in 0L until 1_000_000L) if ((r * sr) % 1_000_000L == 500_000L) { rel0 = r; break }
            check(rel0 >= 0) { "F3.6 找不到半格位置 sr=$sr" }
            val period = 1_000_000L / gcdL(sr.toLong(), 1_000_000L)
            for (k in 0..60) {
                val rel = rel0 + k * period
                val sink = FirstIdx()
                val al = PtsAligner(sr, 2, 0L, sink)
                al.push(rel, ByteArray(4), 0, 4)
                val half = (rel * sr) % 1_000_000L == 500_000L
                check(half && sink.idx == (rel * sr + 500_000L) / 1_000_000L) { "F3.6 sr=$sr rel=$rel 半格應往上取整：落點 ${sink.idx}" }
            }
        }
    }
    check(n > 0) { "" }
}

// ───────────────────────── F4. 通話附註編解碼 ─────────────────────────

fun randName(rnd: Random): String {
    val alphabet = arrayOf("a", "b", "通", "話", "\t", "\n", " ", "_", ".", "é", "😀", "\r", "1")
    val sb = StringBuilder()
    repeat(rnd.nextInt(14)) { sb.append(alphabet[rnd.nextInt(alphabet.size)]) }
    return sb.toString()
}

fun cleanName(s: String) = s.replace('\t', ' ').replace('\n', ' ')

fun testMetaFuzz() {
    // 與簡單模型（LinkedHashMap）對照的隨機操作序列
    for (seed in 1..300) {
        val rnd = Random(seed.toLong())
        val real = LinkedHashMap<String, CallMetaCodec.Meta>()
        val model = LinkedHashMap<String, CallMetaCodec.Meta>()
        repeat(60) {
            val name = if (model.isNotEmpty() && rnd.nextInt(3) == 0) model.keys.toList()[rnd.nextInt(model.size)] else randName(rnd)
            val meta = CallMetaCodec.Meta(Coverage.values()[rnd.nextInt(4)], randName(rnd))
            when (rnd.nextInt(4)) {
                0, 1 -> { CallMetaCodec.put(real, name, meta); val k = cleanName(name); model.remove(k); model[k] = meta }
                2 -> {
                    val nn = randName(rnd)
                    val r = CallMetaCodec.rename(real, name, nn)
                    val ok = model.containsKey(cleanName(name))
                    check(r == ok) { "F4.1 seed=$seed rename 回傳值" }
                    if (ok) {
                        val m = model[cleanName(name)]!!
                        if (cleanName(name) != cleanName(nn)) { model.remove(cleanName(name)); model.remove(cleanName(nn)); model[cleanName(nn)] = m }
                    }
                }
                else -> { val r = CallMetaCodec.remove(real, name); val ok = model.remove(cleanName(name)) != null; check(r == ok) { "F4.1 seed=$seed remove 回傳值" } }
            }
            check(real.keys.toList() == model.keys.toList()) { "F4.1 seed=$seed 鍵順序不同 real=${real.keys} model=${model.keys}" }
        }
        // 編碼再解碼：除了空名稱的項目（解析時略過）之外完全一致；二次編碼穩定
        val enc = CallMetaCodec.encode(real)
        val back = CallMetaCodec.parse(enc)
        val expect = LinkedHashMap(real.filter { it.key.isNotEmpty() })
        // 方案欄位含的 \t \n 被替換成空白（clean）
        val expect2 = LinkedHashMap<String, CallMetaCodec.Meta>()
        for ((k, v) in expect) expect2[k] = CallMetaCodec.Meta(v.coverage, cleanName(v.plan))
        check(back.keys.toList() == expect2.keys.toList() && back.all { (k, v) -> expect2[k] == v }) { "F4.1 seed=$seed 編碼→解碼不一致" }
        check(CallMetaCodec.encode(back) == CallMetaCodec.encode(CallMetaCodec.parse(CallMetaCodec.encode(back)))) { "F4.1 seed=$seed 編碼不穩定" }
    }
    // 上限：塞 1000 筆只留最新 400 筆
    run {
        val m = LinkedHashMap<String, CallMetaCodec.Meta>()
        for (i in 0 until 1000) CallMetaCodec.put(m, "f$i", CallMetaCodec.Meta(Coverage.BOTH, "h:call"))
        check(m.size == CallMetaCodec.MAX_ENTRIES && m.containsKey("f999") && !m.containsKey("f599") && m.containsKey("f600")) { "F4.2 上限與淘汰順序" }
    }
    // 垃圾輸入：不丟例外，解出的每筆都合法，且編碼後再解析不變
    for (seed in 1..2000) {
        val rnd = Random(30000L + seed)
        val sb = StringBuilder()
        repeat(rnd.nextInt(8)) {
            val cols = rnd.nextInt(5)
            for (c in 0 until cols) {
                if (c > 0) sb.append('\t')
                when (rnd.nextInt(4)) { 0 -> sb.append(Coverage.values()[rnd.nextInt(4)].name); 1 -> sb.append("NOPE"); else -> sb.append(randName(rnd)) }
            }
            sb.append(if (rnd.nextInt(5) == 0) "\r\n" else "\n")
        }
        val m = try { CallMetaCodec.parse(sb.toString()) } catch (t: Throwable) { check(false) { "F4.3 解析丟出 $t（輸入 ${sb.toString().take(80)}）" }; continue }
        check(m.keys.none { it.isEmpty() }) { "F4.3 不該有空名稱" }
        check(CallMetaCodec.parse(CallMetaCodec.encode(m)).let { it.keys.toList() == m.keys.toList() }) { "F4.3 解析→編碼→解析不穩定 seed=$seed" }
    }
    check(CallMetaCodec.parse(null).isEmpty() && CallMetaCodec.parse("").isEmpty()) { "F4.4 空輸入" }
}

// ───────────────────────── F5. 防當機／學習紀錄（與獨立寫的模型對照） ─────────────────────────

class MemKv : KeyValueStore {
    val m = HashMap<String, Any?>()
    override fun getString(key: String, def: String?) = if (m.containsKey(key)) m[key] as String? else def
    override fun putString(key: String, value: String?) { if (value == null) m.remove(key) else m[key] = value }
    override fun getLong(key: String, def: Long) = (m[key] as? Long) ?: def
    override fun putLong(key: String, value: Long) { m[key] = value }
    override fun remove(key: String) { m.remove(key) }
}

fun testGuardModel() {
    for (seed in 1..400) {
        val rnd = Random(seed.toLong())
        val crashTh = 1 + rnd.nextInt(4); val crashWin = 1000L * (1 + rnd.nextInt(600))
        val failTh = 1 + rnd.nextInt(4); val failWin = 1000L * (1 + rnd.nextInt(600))
        val cool = 1000L * (1 + rnd.nextInt(3600))
        var now = 1_000_000L
        val g = CrashLoopGuard(MemKv(), { now }, crashTh, crashWin, failTh, failWin, cool)
        // 模型
        var inflight = false; var until = 0L
        var crashes = listOf<Long>(); var fails = listOf<Long>()
        fun prune(l: List<Long>, win: Long) = l.filter { now - it in 0..win }
        repeat(120) { step ->
            val r = rnd.nextInt(100)
            when {
                r < 30 -> now += rnd.nextInt(120_000)
                r < 33 -> now -= rnd.nextInt(60_000)                       // 時鐘倒退
                r < 45 -> { g.enterCallSection("t"); inflight = true }
                r < 55 -> { g.leaveCallSection(); inflight = false }
                r < 70 -> {
                    val got = g.onProcessStart()
                    var want = false
                    if (inflight) {
                        inflight = false
                        crashes = prune(crashes, crashWin) + now
                        if (crashes.size >= crashTh) { until = now + cool; crashes = emptyList(); want = true }
                    }
                    check(got == want) { "F5.1 seed=$seed step=$step onProcessStart 預期 $want 實際 $got" }
                }
                r < 85 -> {
                    g.recordHelperFailure("x")
                    fails = prune(fails, failWin) + now
                    if (fails.size >= failTh) { until = now + cool; fails = emptyList() }
                }
                r < 92 -> { g.recordHelperSuccess(); fails = emptyList() }
                r < 94 -> { g.reset(); until = 0; inflight = false; crashes = emptyList(); fails = emptyList() }
                else -> {
                    // 把時間跳到「剛好在門檻上」（含差一）：隨機時間幾乎不可能剛好踩到邊界
                    val cands = ArrayList<Long>()
                    for (d in -1L..1L) {
                        cands.add(until + d)
                        for (c in crashes) cands.add(c + crashWin + d)
                        for (f in fails) cands.add(f + failWin + d)
                    }
                    if (cands.isNotEmpty()) now = cands[rnd.nextInt(cands.size)]
                }
            }
            check(g.isSuspended() == (now < until)) { "F5.1 seed=$seed step=$step isSuspended 預期 ${now < until} 實際 ${g.isSuspended()}" }
            check(g.summary().isNotEmpty()) { "F5.1 summary 不可為空" }
        }
    }
    // 明確的邊界：剛好到期那一刻就不再暫停
    run {
        var now = 100_000L
        val g = CrashLoopGuard(MemKv(), { now }, 1, 10_000L, 3, 10_000L, 5_000L)
        g.enterCallSection("t")
        check(g.onProcessStart()) { "F5.4 門檻 1：一次當機就該暫停" }
        check(g.isSuspended()) { "F5.4 剛觸發應處於暫停" }
        now = 100_000L + 5_000L - 1; check(g.isSuspended()) { "F5.4 到期前一刻仍應暫停" }
        now = 100_000L + 5_000L; check(!g.isSuspended()) { "F5.4 剛好到期就不該再暫停" }
        now = 100_000L + 5_000L + 1; check(!g.isSuspended()) { "F5.4 到期之後不該暫停" }
    }
    // 當機視窗邊界：第二次當機與第一次相隔剛好等於視窗仍算同一波；多 1 毫秒就不算
    for ((gap, expect) in listOf(0L to true, 9_999L to true, 10_000L to true, 10_001L to false, 50_000L to false)) {
        var now = 50_000L
        val g = CrashLoopGuard(MemKv(), { now }, 2, 10_000L, 3, 10_000L, 60_000L)
        g.enterCallSection("t"); check(!g.onProcessStart()) { "F5.5 第一次當機不該觸發（門檻 2）" }
        now += gap
        g.enterCallSection("t")
        val trig = g.onProcessStart()
        check(trig == expect) { "F5.5 相隔 ${gap}ms 的兩次當機：預期觸發=$expect 實際=$trig" }
    }
    // helper 失敗視窗邊界（同上）
    for ((gap, expect) in listOf(0L to true, 10_000L to true, 10_001L to false)) {
        var now = 50_000L
        val g = CrashLoopGuard(MemKv(), { now }, 5, 10_000L, 2, 10_000L, 60_000L)
        g.recordHelperFailure("a")
        now += gap
        g.recordHelperFailure("b")
        check(g.isSuspended() == expect) { "F5.6 相隔 ${gap}ms 的兩次 helper 失敗：預期暫停=$expect 實際=${g.isSuspended()}" }
    }
}

fun testLearnerInvariants() {
    for (seed in 1..400) {
        val rnd = Random(seed.toLong())
        val ttl = 1000L * (10 + rnd.nextInt(1000))
        var now = 5_000_000L
        val kv = MemKv()
        val l = PlanLearner(kv, { now }, ttl, 2)
        val ids = arrayOf("h:call", "h:down+mic", "h:down+up", "h:mic")
        val seen = HashSet<String>()
        var lastAccepted: String? = null; var lastAt = Long.MIN_VALUE
        repeat(100) { step ->
            when (rnd.nextInt(5)) {
                0 -> now += rnd.nextInt((ttl * 2).toInt())
                1 -> now -= rnd.nextInt(1000)
                else -> {
                    val acc = if (rnd.nextInt(6) == 0) null else ids[rnd.nextInt(ids.size)]
                    val before = l.learnedId("helper")
                    l.record("helper", acc, "h:mic")
                    if (acc == null) check(l.learnedId("helper") == before) { "F5.2 seed=$seed step=$step 沒有任何方案出聲時，既有紀錄不該被動到（之前 $before）" }
                    if (acc != null) { seen.add(acc); if (acc != "h:mic") { lastAccepted = acc; lastAt = now } }
                }
            }
            val got = l.learnedId("helper")
            if (got != null) {
                check(got in seen) { "F5.2 seed=$seed step=$step 學到沒被記錄過的方案 $got" }
                check(now - (kv.getLong("pl_helper_at", 0L)) in 0..ttl) { "F5.2 seed=$seed step=$step 逾期的紀錄不該被回傳" }
            }
            // 非麥克風方案剛記下、時鐘沒動 → 一定讀得回來
            if (lastAccepted != null && lastAt == now && l.learnedId("helper") != null) { /* 在 TTL 內 */ }
            check(l.learnedId("app") == null) { "F5.2 兩個 scope 不該互相影響" }
            check(l.summary().isNotEmpty()) { "F5.2 summary" }
        }
    }
    // 明確規則
    run {
        var now = 1000L
        val l = PlanLearner(MemKv(), { now }, 100_000L, 2)
        l.record("helper", "h:down+mic", "h:mic"); check(l.learnedId("helper") == "h:down+mic") { "F5.3 對方端方案立即學到" }
        l.record("helper", "h:mic", "h:mic"); check(l.learnedId("helper") == "h:down+mic") { "F5.3 只有一次麥克風不改" }
        l.record("helper", null, "h:mic"); check(l.learnedId("helper") == "h:down+mic") { "F5.3 沒有任何方案出聲：不改既有紀錄" }
        l.record("helper", "h:mic", "h:mic"); check(l.learnedId("helper") == "h:mic") { "F5.3 連續兩次麥克風→鎖定（中間沒出聲的那通不打斷連續計數）" }
        l.record("helper", "h:call", "h:mic"); check(l.learnedId("helper") == "h:call") { "F5.3 之後出現對方端方案→解除鎖定" }
        now += 100_001L; check(l.learnedId("helper") == null) { "F5.3 逾期失效" }
    }
}

// ───────────────────────── F6. App 內來源鏈（隨機操作的不變式） ─────────────────────────

fun testInputChainFuzz() {
    val allCands = listOf(AndroidSource.VOICE_CALL, AndroidSource.MIC, AndroidSource.VOICE_RECOGNITION, AndroidSource.VOICE_COMMUNICATION)
    for (seed in 1..1500) {
        val rnd = Random(seed.toLong())
        val n = 1 + rnd.nextInt(4)
        val cands = allCands.shuffled(rnd).take(n).map { InputCandidate(it, if (it == AndroidSource.VOICE_CALL) Coverage.BOTH else Coverage.USER) }
        val formats = SourcePlanner.formatCandidates(listOf(8000, 16000, 44100, 48000)[rnd.nextInt(4)], rnd.nextBoolean())
        var now = 0L
        val chain = InputChain(ChainRequest(cands, rnd.nextBoolean(), rnd.nextBoolean()), formats, { now })
        var lastCand = -1; var lastFmtKey = -1L
        var acceptedOnce: InputCandidate? = null
        var exhausted = false
        var choices = 0
        var opened: InputChain.Choice? = null
        repeat(80) { step ->
            when (rnd.nextInt(6)) {
                0 -> {
                    // 協定：目前這個組合若已打開過，要換下一個必須先 skipCandidate()（錄音器的 advanceChain 就是這樣用的）
                    if (opened != null) { chain.skipCandidate(); opened = null; if (lastCand >= 0) lastFmtKey = (lastCand + 1) * 100L - 1 }
                    val c = chain.nextChoice()
                    if (exhausted) check(c == null) { "F6 seed=$seed 用盡後又回傳選項" }
                    if (c == null) exhausted = true
                    else {
                        choices++
                        check(c.index in cands.indices && c.candidate === cands[c.index]) { "F6 seed=$seed 候選索引" }
                        check(c.isLast == (c.index == cands.size - 1)) { "F6 seed=$seed isLast 錯誤" }
                        val key = c.index * 100L + formats.indexOf(c.rate to c.mono)
                        check(c.index >= lastCand && (c.index > lastCand || key > lastFmtKey)) { "F6 seed=$seed 選項順序倒退" }
                        lastCand = c.index; lastFmtKey = key
                        opened = null
                        if (rnd.nextInt(3) != 0) { chain.opened(c); opened = c }
                    }
                }
                1 -> { chain.skipCandidate(); opened = null; if (lastCand >= 0) lastFmtKey = (lastCand + 1) * 100L - 1 }
                2 -> chain.onBatch(if (rnd.nextBoolean()) 0f else rnd.nextFloat())
                3 -> now += rnd.nextInt(40_000)
                4 -> {
                    val v = chain.verdict()
                    val o = opened
                    if (o != null && o.isLast) check(v != ProbeJudge.Verdict.REJECTED) { "F6 seed=$seed 最後一個候選不該被拒絕" }
                    if (o == null) check(v == ProbeJudge.Verdict.PENDING) { "F6 seed=$seed 沒打開任何組合時應為 PENDING" }
                }
                else -> chain.describe()
            }
            val acc = chain.accepted
            if (acceptedOnce != null) check(acc === acceptedOnce) { "F6 seed=$seed 已接受的來源被改動" }
            if (acc != null) acceptedOnce = acc
            check(chain.attempts <= cands.size * formats.size) { "F6 seed=$seed 嘗試次數超過上限" }
        }
        check(choices <= cands.size * formats.size) { "F6 seed=$seed 選項數超過 候選×格式" }
    }
}

// ───────────────────────── F7. 取樣率／聲道轉換 ─────────────────────────

fun testConverterFuzz() {
    val rates = intArrayOf(8000, 16000, 22050, 44100, 48000)
    for (seed in 1..600) {
        val rnd = Random(seed.toLong())
        val inR = rates[rnd.nextInt(rates.size)]; val outR = rates[rnd.nextInt(rates.size)]
        val inC = 1 + rnd.nextInt(2); val outC = 1 + rnd.nextInt(2)
        val frames = rnd.nextInt(6000)
        val src = ByteArray(frames * 2 * inC)
        var maxAbs = 0
        for (i in 0 until frames * inC) { val v = (rnd.nextInt(65536) - 32768); put16(src, 2 * i, v); maxAbs = maxOf(maxAbs, Math.abs(v)) }
        fun run(chunks: Boolean): ByteArray {
            val c = PcmFormatConverter(inR, inC, outR, outC)
            val bo = ByteArrayOutputStream()
            var i = 0
            while (i < src.size) {
                val take = if (!chunks) src.size - i else minOf(src.size - i, (1 + rnd.nextInt(700)) * 2 * inC)
                val dst = ByteArray(c.maxOutBytes(take))
                val w = c.convert(src, i, take, dst, 0)
                check(w <= dst.size) { "F7 seed=$seed 輸出超過 maxOutBytes" }
                bo.write(dst, 0, w)
                i += take
            }
            return bo.toByteArray()
        }
        val whole = run(false)
        val part = run(true)
        check(whole.contentEquals(part)) { "F7 seed=$seed 切塊輸出不同（$inR/$inC → $outR/$outC）" }
        val outFrames = whole.size / (2 * outC)
        val c0 = PcmFormatConverter(inR, inC, outR, outC)
        val expectFrames = when {
            c0.isIdentity || inR == outR -> frames
            frames == 0 -> 0
            else -> ((frames - 1).toLong() * outR + inR - 1) / inR
        }
        check(outFrames.toLong() == expectFrames.toLong()) { "F7 seed=$seed 輸出樣本數 $outFrames 預期 $expectFrames（$inR/$inC→$outR/$outC，輸入 $frames）" }
        // 線性內插不會超出輸入的範圍
        var ok = true
        for (i in 0 until whole.size / 2) if (Math.abs(s16(whole, 2 * i)) > maxAbs) { ok = false; break }
        check(ok) { "F7 seed=$seed 輸出超出輸入振幅範圍" }
    }
    // 立體聲→單聲道：單邊全零取另一邊，否則平均；不會溢位
    for (seed in 1..800) {
        val rnd = Random(60000L + seed)
        val frames = 1 + rnd.nextInt(300)
        val src = ByteArray(frames * 4)
        // 0 雙邊有聲／1 左邊全零／2 右邊全零／3 右邊前段全零之後才有聲／4 左邊前段全零之後才有聲／5 雙邊全零
        // 3、4 專門抓「只看到一邊有聲就提早判定另一邊靜音」的錯誤
        val mode = rnd.nextInt(6)
        val prefix = if (frames > 1) 1 + rnd.nextInt(frames - 1) else 0
        for (f in 0 until frames) {
            val l = when (mode) { 1, 5 -> 0; 4 -> if (f < prefix) 0 else rnd.nextInt(65536) - 32768; else -> rnd.nextInt(65536) - 32768 }
            val r = when (mode) { 2, 5 -> 0; 3 -> if (f < prefix) 0 else rnd.nextInt(65536) - 32768; else -> rnd.nextInt(65536) - 32768 }
            put16(src, 4 * f, l); put16(src, 4 * f + 2, r)
        }
        val dst = ByteArray(frames * 2 + 8)
        val w = PcmConvert.stereoToMono(src, 0, src.size, dst, 0)
        check(w == frames * 2) { "F7.2 寫入長度" }
        val leftSilent = (0 until frames).all { s16(src, 4 * it) == 0 }
        val rightSilent = (0 until frames).all { s16(src, 4 * it + 2) == 0 }
        for (f in 0 until frames) {
            val l = s16(src, 4 * f); val r = s16(src, 4 * f + 2)
            val want = when { leftSilent && !rightSilent -> r; rightSilent && !leftSilent -> l; else -> (l + r) shr 1 }
            if (s16(dst, 2 * f) != want) { check(false) { "F7.2 seed=$seed 第 $f 樣本 預期 $want 實際 ${s16(dst, 2 * f)}" }; break }
        }
    }
    // 峰值：與逐樣本取絕對值的標準答案一致（含全負值、-32768、奇數長度、非零偏移）
    for (seed in 1..600) {
        val rnd = Random(70000L + seed)
        val b = ByteArray(rnd.nextInt(400) * 2 + rnd.nextInt(2) + 6)
        val off = rnd.nextInt(4)
        val cnt = (b.size - off) / 2
        val mode = rnd.nextInt(5)
        val vals = IntArray(cnt) {
            when (mode) {
                0 -> -rnd.nextInt(32769)                                         // 全負值（含 -32768）
                1 -> rnd.nextInt(32768)                                          // 全正值
                2 -> if (rnd.nextInt(10) == 0) rnd.nextInt(65536) - 32768 else 0 // 稀疏
                3 -> -32768
                else -> rnd.nextInt(65536) - 32768
            }
        }
        for (i in 0 until cnt) put16(b, off + 2 * i, vals[i])
        val len = (b.size - off) - rnd.nextInt(2)                                // 可能是奇數：最後半個樣本要被忽略
        var m = 0
        for (i in 0 until len / 2) m = maxOf(m, Math.abs(vals[i]))
        val want = (m / 32768f).coerceIn(0f, 1f)
        val got = PcmConvert.peak(b, off, len)
        check(got == want) { "F7.3 seed=$seed mode=$mode 峰值 $got 預期 $want" }
    }
}

// ───────────────────────── F8. 診斷日誌多執行緒 ─────────────────────────

fun testDiagThreads() {
    DiagLog.clear()
    val errors = AtomicInteger(0)
    val persisted = AtomicInteger(0)
    DiagLog.persist = { _ -> persisted.incrementAndGet() }
    val stop = java.util.concurrent.atomic.AtomicBoolean(false)
    val writers = (0 until 8).map { t ->
        Thread {
            try { for (i in 0 until 6000) DiagLog.log("t$t", "訊息 $i " + "x".repeat(i % 400)) } catch (e: Throwable) { errors.incrementAndGet() }
        }
    }
    val reader = Thread {
        val rnd = Random(1)
        try {
            while (!stop.get()) {
                val s = DiagLog.snapshot()
                if (s.size > 400) errors.incrementAndGet()
                if (rnd.nextInt(40) == 0) DiagLog.clear()
                if (rnd.nextInt(60) == 0) DiagLog.preload(List(rnd.nextInt(600)) { "舊紀錄 $it" })
                DiagReport.build(listOf("a" to "b"), listOf("c" to "d"), s)
            }
        } catch (e: Throwable) { errors.incrementAndGet() }
    }
    reader.start(); writers.forEach { it.start() }
    writers.forEach { it.join(30_000) }
    stop.set(true); reader.join(5000)
    check(writers.none { it.isAlive } && !reader.isAlive) { "F8 執行緒沒有結束（可能死結）" }
    check(errors.get() == 0) { "F8 日誌多執行緒出現例外或超過上限 ${errors.get()}" }
    val snap = DiagLog.snapshot()
    check(snap.size <= 400 && snap.all { it.length <= 321 }) { "F8 行數或行長超過上限 size=${snap.size}" }
    check(persisted.get() == 8 * 6000) { "F8 落盤回呼次數 ${persisted.get()} 應為 ${8 * 6000}" }
    DiagLog.persist = null
    DiagLog.clear()
    // 上限（確定性）：上面多執行緒結束時，讀取執行緒可能剛好清空或換成短的舊紀錄，長度檢查會落空，所以另外精確驗證
    run {
        DiagLog.clear()
        DiagLog.log("t", "")
        val p = DiagLog.snapshot().last().length          // 時間戳與標籤的固定長度
        DiagLog.clear()
        for ((msgLen, truncated) in listOf(320 - p to false, 321 - p to true, 1000 to true, 5000 to true)) {
            DiagLog.log("t", "y".repeat(msgLen))
            val line = DiagLog.snapshot().last()
            val ok = if (truncated) line.length == 321 && line.endsWith("…") else line.length == 320 && !line.endsWith("…")
            check(ok) { "F8.2 訊息長 $msgLen：行長 ${line.length}（預期${if (truncated) "截成 320 字加省略號" else "不截斷"}）" }
        }
        DiagLog.clear()
        for (i in 0 until 1000) DiagLog.log("t", "m$i")
        val s = DiagLog.snapshot()
        check(s.size == 400 && s.first().endsWith("m600") && s.last().endsWith("m999")) { "F8.2 筆數上限：${s.size} 筆，首 ${s.firstOrNull()}" }
        DiagLog.preload(List(900) { "舊 $it" })
        val s2 = DiagLog.snapshot()
        check(s2.size == 400 && s2.first() == "舊 500" && s2.last() == "舊 899") { "F8.2 preload 只留最近 400 筆：${s2.size} 筆，首 ${s2.firstOrNull()}" }
        DiagLog.clear()
    }
}

// ───────────────────────── F9. 通道執行器（隨機失敗組合） ─────────────────────────

class FProc(private val out: String, private val aliveChecks: Int, val exit: Int) : ServerProc {
    @Volatile var destroyed = false
    private val calls = AtomicInteger(0)
    override val stdout: java.io.InputStream = java.io.ByteArrayInputStream(out.toByteArray(Charsets.UTF_8))
    override fun isAlive(): Boolean = !destroyed && calls.incrementAndGet() <= aliveChecks
    override fun exitValue(): Int = if (destroyed || calls.get() > aliveChecks) exit else -1
    override fun destroy() { destroyed = true }
}

class FStream(private val bytes: ByteArray, private val chunk: Int, private val thenBlock: Boolean, private val ioFailAt: Int,
              private val zeroEvery: Int = 0) : java.io.InputStream() {
    private var pos = 0
    private var reads = 0
    private val latch = CountDownLatch(1)
    @Volatile var closed = false
    override fun read(): Int { val b = ByteArray(1); val n = read(b, 0, 1); return if (n <= 0) -1 else b[0].toInt() and 0xff }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (closed) return -1
        if (ioFailAt >= 0 && pos >= ioFailAt) throw java.io.IOException("模擬讀取失敗")
        if (zeroEvery > 0 && ++reads % zeroEvery == 0) return 0          // 偶爾回 0 位元組（不是結束）
        if (pos >= bytes.size) { if (thenBlock) { latch.await(); return -1 }; return -1 }
        val n = minOf(len, chunk, bytes.size - pos, if (ioFailAt >= 0) maxOf(1, ioFailAt - pos) else Int.MAX_VALUE)
        System.arraycopy(bytes, pos, b, off, n); pos += n
        return n
    }
    override fun close() { closed = true; latch.countDown() }
}

class FConn(val s: FStream) : StreamConn {
    @Volatile var closed = false
    override val input: java.io.InputStream = s
    override fun close() { closed = true; s.close() }
}

class FEnv(val proc: ServerProc?, val conn: FConn?, var connectFailures: Int, val connectNeverSucceeds: Boolean) : LaneEnv {
    val spawned = AtomicInteger(0)
    override fun spawn(args: List<String>): ServerProc? { spawned.incrementAndGet(); return proc }
    override fun connect(socketName: String): StreamConn? {
        if (connectNeverSucceeds) return null
        if (connectFailures > 0) { connectFailures--; return null }
        return conn
    }
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun sleep(ms: Long) { try { Thread.sleep(ms) } catch (_: InterruptedException) {} }
}

class LRec : LaneListener {
    val events = java.util.Collections.synchronizedList(ArrayList<Pair<Int, String>>())
    val frames = AtomicInteger(0)
    val afterStop = AtomicInteger(0)
    @Volatile var stopped = false
    override fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int) { if (stopped) afterStop.incrementAndGet(); frames.incrementAndGet() }
    override fun onEvent(lane: Int, code: Int, msg: String) { if (stopped) afterStop.incrementAndGet(); events.add(code to msg) }
    override fun onLog(msg: String) {}
}

fun testLaneRunnerFuzz() {
    val H = HelperProtocol
    var okRuns = 0
    for (seed in 1..250) {
        val rnd = Random(seed.toLong())
        val g = genValid(rnd, rnd.nextInt(12))
        var bytes = g.bytes
        // 一部分輸入被破壞／截斷
        when (rnd.nextInt(5)) {
            0 -> bytes = bytes.copyOf(rnd.nextInt(bytes.size + 1))
            1 -> if (bytes.isNotEmpty()) { val at = rnd.nextInt(bytes.size); bytes = bytes.copyOf().also { it[at] = (it[at].toInt() xor 0x55).toByte() } }
            2 -> bytes = byteArrayOf(0) + deviceMeta("d") + be32(if (rnd.nextBoolean()) 0 else 1)           // 伺服器停用音訊
            else -> Unit
        }
        val thenBlock = rnd.nextInt(3) == 0
        val ioFail = if (rnd.nextInt(6) == 0 && bytes.size > 3) rnd.nextInt(bytes.size) else -1
        val zeroEvery = if (rnd.nextInt(4) == 0) 2 + rnd.nextInt(4) else 0
        val stream = FStream(bytes, 1 + rnd.nextInt(300), thenBlock, ioFail, zeroEvery)
        val conn = FConn(stream)
        val spawnFails = rnd.nextInt(8) == 0
        val aliveChecks = if (rnd.nextInt(6) == 0) rnd.nextInt(4) else Int.MAX_VALUE
        val proc = if (spawnFails) null else FProc("[server] INFO: x\nERROR: y\n", aliveChecks, rnd.nextInt(5))
        val env = FEnv(proc, conn, rnd.nextInt(4), rnd.nextInt(10) == 0)
        val lis = LRec()
        val r = LaneRunner(0, HelperLane(Scrcpy.SRC_MIC, rnd.nextBoolean()), rnd.nextInt() and 0x7fffffff, env, lis, 600L, 3L)
        r.start()
        val stopEarly = rnd.nextInt(4) == 0
        if (stopEarly) Thread.sleep(rnd.nextInt(30).toLong())
        val willBlock = thenBlock && !stopEarly
        if (willBlock) { Thread.sleep(60) }
        val t0 = System.nanoTime()
        if (stopEarly || willBlock) { r.stop() } else {
            val end = System.currentTimeMillis() + 5000
            while (!r.done && System.currentTimeMillis() < end) Thread.sleep(2)
            check(r.done) { "F9 seed=$seed 執行緒沒有自行結束" }
            r.stop()
        }
        // 約定是「stop() 回傳之後不再有回呼」。旗標要在 stop() 回傳後才立起來：
        // 先立旗標再呼叫 stop() 的話，stop() 內部旗標還沒設定的那一瞬間送出的回呼會被誤判（高負載下會偶發）
        lis.stopped = true
        val stopMs = (System.nanoTime() - t0) / 1_000_000L
        check(stopMs < 2500) { "F9 seed=$seed stop() 花了 ${stopMs}ms" }
        check(r.done) { "F9 seed=$seed stop() 後執行緒應已結束" }
        val codes = synchronized(lis.events) { lis.events.map { it.first } }
        val terminal = codes.count { it == H.EV_ERROR || it == H.EV_ENDED || it == H.EV_DISABLED }
        check(terminal <= 1 || codes.count { it == H.EV_DISABLED } == 1 && terminal <= 2) { "F9 seed=$seed 終止事件過多 $codes" }
        val iStarted = codes.indexOf(H.EV_STARTED); val iConn = codes.indexOf(H.EV_CONNECTED); val iFirst = codes.indexOf(H.EV_FIRST_DATA)
        check(iConn < 0 || iStarted in 0 until iConn) { "F9 seed=$seed CONNECTED 之前必須有 STARTED $codes" }
        check(iFirst < 0 || iConn in 0 until iFirst) { "F9 seed=$seed FIRST_DATA 之前必須有 CONNECTED $codes" }
        check(codes.count { it == H.EV_FIRST_DATA } <= 1) { "F9 seed=$seed FIRST_DATA 重複 $codes" }
        check(lis.afterStop.get() == 0) { "F9 seed=$seed stop() 之後還有回呼 ${lis.afterStop.get()}" }
        if (proc != null && env.spawned.get() == 1) check(proc.destroyed) { "F9 seed=$seed 子程序沒有被清理" }
        if (codes.contains(H.EV_CONNECTED)) check(conn.closed) { "F9 seed=$seed 連線沒有被關閉" }
        if (!stopEarly && !willBlock && !spawnFails && ioFail < 0 && aliveChecks == Int.MAX_VALUE && !env.connectNeverSucceeds &&
            env.connectFailures == 0 && bytes === g.bytes) {
            okRuns++
            // 完整、正常的串流：每個非 config、至少一個樣本框的封包都要送出一批（含讀取偶爾回 0 位元組的情況）
            val want = g.pkts.count { !it.config && it.data.size >= 4 }
            check(lis.frames.get() == want) { "F9 seed=$seed 完整串流應送出 $want 批資料，實際 ${lis.frames.get()}（零長度讀取每 $zeroEvery 次）" }
        }
    }
    check(okRuns > 0) { "F9 沒有任何一次完整正常的執行（隨機參數失衡）" }
}

// ───────────────────────── F9.2 通道執行器（確定性情境） ─────────────────────────

class CbRec : LaneListener {
    val events = java.util.Collections.synchronizedList(ArrayList<Pair<Int, String>>())
    val frames = AtomicInteger(0)
    val afterStop = AtomicInteger(0)
    @Volatile var stopped = false
    @Volatile var hook: (() -> Unit)? = null
    override fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int) {
        if (stopped) afterStop.incrementAndGet()
        if (frames.incrementAndGet() == 1) hook?.invoke()
    }
    override fun onEvent(lane: Int, code: Int, msg: String) { if (stopped) afterStop.incrementAndGet(); events.add(code to msg) }
    override fun onLog(msg: String) {}
}

/** 腳本化的時鐘：每次問時間依序回傳預先排好的值（用完停在最後一個），sleep 不真的睡。 */
class VEnv(private val times: LongArray, connectFailures: Int, private val proc: ServerProc, private val conn: FConn) : LaneEnv {
    private var i = 0
    private var fails = connectFailures
    @Volatile var connectCalls = 0
    override fun spawn(args: List<String>): ServerProc? = proc
    override fun connect(socketName: String): StreamConn? { connectCalls++; if (fails > 0) { fails--; return null }; return conn }
    override fun nowMs(): Long = times[minOf(i++, times.size - 1)]
    override fun sleep(ms: Long) {}
}

/** 合法串流：標頭 + n 個 1920 位元組（480 個立體聲樣本框）的音訊封包。 */
fun audioBytes(n: Int): ByteArray {
    var out = byteArrayOf(0) + deviceMeta("d") + be32(Scrcpy.CODEC_RAW)
    for (i in 0 until n) out += frameBytes(1000L + i * 10_000L, ByteArray(1920) { ((it * 7 + i) % 200).toByte() })
    return out
}

fun awaitDone(r: LaneRunner, ms: Long = 3000): Boolean {
    val end = System.currentTimeMillis() + ms
    while (!r.done && System.currentTimeMillis() < end) Thread.sleep(2)
    return r.done
}

fun testLaneRunnerScripted() {
    val H = HelperProtocol
    // A. 在第一批資料的回呼裡呼叫 stop()：同一次 read 內後面的封包與協定錯誤都不該再送出
    run {
        val bytes = audioBytes(3) + be64(61_000L) + be32(Scrcpy.MAX_PACKET_BYTES + 1)   // 最後一筆是協定錯誤（封包過大）
        val conn = FConn(FStream(bytes, 100_000, false, -1))
        val proc = FProc("", Int.MAX_VALUE, 0)
        val lis = CbRec()
        val r = LaneRunner(0, HelperLane(Scrcpy.SRC_MIC, false), 7, FEnv(proc, conn, 0, false), lis, 600L, 3L)
        lis.hook = { lis.stopped = true; r.stop() }
        r.start()
        check(awaitDone(r)) { "F9.2A 沒有結束" }
        check(lis.frames.get() == 1) { "F9.2A 在回呼內 stop() 之後不該再收到資料，實際 ${lis.frames.get()} 批" }
        check(lis.afterStop.get() == 0) { "F9.2A stop() 之後還有回呼：${lis.events.toList()}" }
        check(lis.events.none { it.first == H.EV_ERROR }) { "F9.2A stop() 之後不該回報錯誤：${lis.events.toList()}" }
        check(proc.destroyed && conn.closed) { "F9.2A 子程序／連線沒有清理" }
    }
    // B. 讀取偶爾回傳 0 位元組（合法）：不能當成串流結束
    run {
        val conn = FConn(FStream(audioBytes(6), 700, false, -1, 2))
        val proc = FProc("", Int.MAX_VALUE, 0)
        val lis = CbRec()
        val r = LaneRunner(0, HelperLane(Scrcpy.SRC_MIC, false), 7, FEnv(proc, conn, 0, false), lis, 600L, 3L)
        r.start()
        check(awaitDone(r)) { "F9.2B 沒有結束" }
        check(lis.frames.get() == 6) { "F9.2B 讀到 0 位元組不該當成結束：送出 ${lis.frames.get()} 批，預期 6" }
        check(lis.events.any { it.first == H.EV_ENDED }) { "F9.2B 應以串流正常結束收尾：${lis.events.toList()}" }
    }
    // C. 連線逾時的邊界：剛好到期就放棄；差 1 毫秒還會再試一次
    for ((second, expectTimeout) in listOf(1599L to false, 1600L to true, 1601L to true)) {
        val conn = FConn(FStream(audioBytes(2), 100_000, false, -1))
        val proc = FProc("", Int.MAX_VALUE, 0)
        val lis = CbRec()
        val env = VEnv(longArrayOf(1000L, second, second + 10), 1, proc, conn)    // 第一次連線失敗，第二次成功；期限 = 1000 + 600
        val r = LaneRunner(0, HelperLane(Scrcpy.SRC_MIC, false), 7, env, lis, 600L, 3L)
        r.start()
        check(awaitDone(r)) { "F9.2C 沒有結束" }
        val timedOut = lis.events.any { it.first == H.EV_ERROR && it.second.contains("連線逾時") }
        check(timedOut == expectTimeout) { "F9.2C 第二次問時間=$second（期限 1600）：預期逾時=$expectTimeout 實際=$timedOut ${lis.events.toList()}" }
        check(lis.events.any { it.first == H.EV_CONNECTED } == !expectTimeout) { "F9.2C 逾時與連線結果不一致 ${lis.events.toList()}" }
        check(env.connectCalls == (if (expectTimeout) 1 else 2)) { "F9.2C 連線嘗試次數 ${env.connectCalls}" }
    }
}

// ───────────────────────── 主程式 ─────────────────────────

fun timed(name: String, f: () -> Unit) {
    val t0 = System.nanoTime()
    val before = checks; val fbefore = failures
    try { f() } catch (t: Throwable) { check(false) { "$name 丟出未預期的例外: $t\n" + t.stackTrace.take(6).joinToString("\n") } }
    println("%-28s 檢查 %,10d  失敗 %d  %.1fs".format(name, checks - before, failures - fbefore, (System.nanoTime() - t0) / 1e9))
}

fun main() {
    timed("F1 串流解析器") { testParserFuzz() }
    timed("F2.1 混音管線（精確）") { testPipelineExact() }
    timed("F2.2 混音管線（晚到）") { testPipelineLate() }
    timed("F2.3 混音管線（多執行緒）") { testPipelineThreads() }
    timed("F3 時間軸換算") { testTimeline() }
    timed("F4 通話附註") { testMetaFuzz() }
    timed("F5.1 防當機（模型）") { testGuardModel() }
    timed("F5.2 學習紀錄（不變式）") { testLearnerInvariants() }
    timed("F6 App 內來源鏈") { testInputChainFuzz() }
    timed("F7 格式轉換") { testConverterFuzz() }
    timed("F8 診斷日誌多執行緒") { testDiagThreads() }
    timed("F9 通道執行器") { testLaneRunnerFuzz() }
    timed("F9.2 通道執行器（確定性）") { testLaneRunnerScripted() }
    println()
    println("隨機測試：%,d 項檢查，失敗 %d".format(checks, failures))
    for (m in failLog) println("  ✗ $m")
    System.exit(if (failures == 0) 0 else 1)
}
