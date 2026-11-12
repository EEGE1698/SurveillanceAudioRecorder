// 通話錄音「純邏輯」單元測試（純 JVM，不依賴 Android、不屬於 Gradle 建置）。
// 涵蓋：scrcpy 串流解析、PTS 對齊、混音、PCM 轉換、來源規劃、探測判定、防當機迴圈、診斷日誌。
// 執行方式見 BUILD_README 的「驗證」一節。
import com.surveillance.audio.callrec.*
import java.util.Random

var checks = 0
var failures = 0
val failLog = ArrayList<String>()

fun check(cond: Boolean, msg: () -> String) {
    synchronized(failLog) {
        checks++
        if (!cond) { failures++; if (failLog.size < 60) failLog.add(msg()) }
    }
}

// ───────────────────────── 工具 ─────────────────────────

fun pcm(vararg v: Int): ByteArray {
    val b = ByteArray(v.size * 2)
    for (i in v.indices) { b[2 * i] = v[i].toByte(); b[2 * i + 1] = (v[i] shr 8).toByte() }
    return b
}

fun shorts(b: ByteArray, off: Int = 0, len: Int = b.size): IntArray =
    IntArray(len / 2) { PcmConvertTestAccess.s16(b, off + 2 * it) }

object PcmConvertTestAccess { fun s16(b: ByteArray, i: Int) = PcmConvert.s16(b, i) }

fun be32(v: Int) = byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
fun be64(v: Long) = ByteArray(8) { (v ushr (56 - 8 * it)).toByte() }

fun frame(pts: Long, payload: ByteArray, config: Boolean = false, session: Boolean = false): ByteArray {
    var v = pts
    if (config) v = v or (1L shl 62)
    if (session) v = v or (1L shl 63)
    return be64(v) + be32(payload.size) + payload
}

fun deviceMeta(name: String): ByteArray {
    val out = ByteArray(64)
    val nb = name.toByteArray(Charsets.UTF_8)
    System.arraycopy(nb, 0, out, 0, minOf(nb.size, 63))
    return out
}

class Collected : ScrcpyStreamParser.Listener {
    var name: String? = null
    var header: Int? = null
    var disabled: Boolean? = null
    var error: String? = null
    class P(val pts: Long, val config: Boolean, val data: ByteArray)
    val packets = ArrayList<P>()
    override fun onDeviceName(name: String) { this.name = name }
    override fun onStreamHeader(codecId: Int) { header = codecId }
    override fun onStreamDisabled(error: Boolean) { disabled = error }
    override fun onPacket(ptsUs: Long, config: Boolean, data: ByteArray, off: Int, len: Int) {
        packets.add(P(ptsUs, config, data.copyOfRange(off, off + len)))
    }
    override fun onProtocolError(message: String) { error = message }
}

fun feedChunked(p: ScrcpyStreamParser, bytes: ByteArray, rnd: Random, maxChunk: Int) {
    var i = 0
    while (i < bytes.size) {
        val n = minOf(bytes.size - i, 1 + rnd.nextInt(maxChunk))
        // 刻意放進更大的陣列並帶非零 offset，確認解析器尊重 off/len
        val pad = ByteArray(n + 13)
        System.arraycopy(bytes, i, pad, 7, n)
        p.feed(pad, 7, n)
        i += n
    }
}

// ───────────────────────── 1. scrcpy 串流解析 ─────────────────────────

fun testParser() {
    val rnd = Random(42)
    for (seed in 0 until 60) {
        val r = Random(seed.toLong())
        val pkts = ArrayList<Triple<Long, Boolean, ByteArray>>()
        var pts = 1_000_000_000_000L + r.nextInt(1000)
        for (i in 0 until 40) {
            val size = if (r.nextInt(7) == 0) 4 * (1 + r.nextInt(5)) else 4096
            val data = ByteArray(size).also { r.nextBytes(it) }
            val cfg = r.nextInt(15) == 0
            pkts.add(Triple(pts, cfg, data))
            pts += 21_333
        }
        val sb = java.io.ByteArrayOutputStream()
        sb.write(byteArrayOf(0))
        sb.write(deviceMeta("Pixel 7 測試"))
        sb.write(be32(Scrcpy.CODEC_RAW))
        for ((p, c, d) in pkts) {
            sb.write(frame(p, d, config = c))
            if (r.nextInt(10) == 0) sb.write(frame(p, ByteArray(0)))   // 空封包
        }
        val bytes = sb.toByteArray()
        val col = Collected()
        val parser = ScrcpyStreamParser(listener = col)
        feedChunked(parser, bytes, rnd, if (seed % 3 == 0) 7 else if (seed % 3 == 1) 600 else 9000)
        check(col.error == null) { "seed $seed 不應有協定錯誤: ${col.error}" }
        check(col.name == "Pixel 7 測試") { "seed $seed 裝置名: ${col.name}" }
        check(col.header == Scrcpy.CODEC_RAW) { "seed $seed codec id" }
        check(col.packets.size == pkts.size) { "seed $seed 封包數 ${col.packets.size} != ${pkts.size}" }
        for (i in 0 until minOf(col.packets.size, pkts.size)) {
            val g = col.packets[i]; val e = pkts[i]
            check(g.pts == e.first && g.config == e.second && g.data.contentEquals(e.third)) {
                "seed $seed 第 $i 包內容不符 pts=${g.pts}/${e.first} cfg=${g.config}/${e.second}"
            }
        }
        check(parser.packets == pkts.size.toLong()) { "seed $seed 封包計數" }
        check(parser.payloadBytes == pkts.sumOf { it.third.size.toLong() }) { "seed $seed 位元組計數" }
    }

    // 逐位元組餵入
    run {
        val d = ByteArray(4096) { (it * 7).toByte() }
        val bytes = byteArrayOf(0) + deviceMeta("X") + be32(Scrcpy.CODEC_RAW) + frame(123456789L, d) + frame(123456789L + 21333, d)
        val col = Collected(); val p = ScrcpyStreamParser(listener = col)
        for (b in bytes) p.feed(byteArrayOf(b), 0, 1)
        check(col.packets.size == 2 && col.packets[1].pts == 123456789L + 21333 && col.packets[0].data.contentEquals(d)) { "逐位元組餵入失敗" }
    }

    // key frame 旗標（bit 61）不得污染 PTS
    run {
        val d = ByteArray(8) { it.toByte() }
        val bytes = byteArrayOf(0) + deviceMeta("X") + be32(Scrcpy.CODEC_RAW) +
            frame(777_000L or (1L shl 61), d) + frame(888_000L, d)
        val col = Collected(); val p = ScrcpyStreamParser(listener = col)
        p.feed(bytes, 0, bytes.size)
        check(col.packets.size == 2 && col.packets[0].pts == 777_000L && !col.packets[0].config && col.packets[1].pts == 888_000L) {
            "key frame 旗標污染 PTS: ${col.packets.map { it.pts }}"
        }
    }

    // 伺服器明確停用音訊（擷取失敗，例如 Android 11 螢幕鎖定）
    run {
        val col = Collected(); val p = ScrcpyStreamParser(listener = col)
        val bytes = byteArrayOf(0) + deviceMeta("X") + be32(0) + frame(1, ByteArray(8))
        p.feed(bytes, 0, bytes.size)
        check(col.disabled == false && p.disabled && col.packets.isEmpty()) { "codec id 0 應為停用且不再解析後續資料" }
        val col2 = Collected(); val p2 = ScrcpyStreamParser(listener = col2)
        val b2 = byteArrayOf(0) + deviceMeta("X") + be32(1)
        p2.feed(b2, 0, b2.size)
        check(col2.disabled == true) { "codec id 1 應為設定錯誤" }
    }

    // 協定錯誤
    run {
        val col = Collected(); val p = ScrcpyStreamParser(listener = col)
        val b = byteArrayOf(0) + deviceMeta("X") + be32(0x6f707573)   // opus
        p.feed(b, 0, b.size)
        check(p.failed && col.error != null) { "非 raw codec 應失敗" }
        p.feed(b, 0, b.size)    // 失敗後繼續餵不應拋例外
        val col2 = Collected(); val p2 = ScrcpyStreamParser(listener = col2)
        val b2 = byteArrayOf(0) + deviceMeta("X") + be32(Scrcpy.CODEC_RAW) + be64(5L) + be32(Scrcpy.MAX_PACKET_BYTES + 1)
        p2.feed(b2, 0, b2.size)
        check(p2.failed) { "過大封包應失敗" }
        val col3 = Collected(); val p3 = ScrcpyStreamParser(listener = col3)
        val b3 = byteArrayOf(0) + deviceMeta("X") + be32(Scrcpy.CODEC_RAW) + frame(5L, ByteArray(4), session = true)
        p3.feed(b3, 0, b3.size)
        check(p3.failed) { "音訊串流不應出現 session 封包" }
        val col4 = Collected(); val p4 = ScrcpyStreamParser(listener = col4)
        val b4 = byteArrayOf(0) + deviceMeta("X") + be32(Scrcpy.CODEC_RAW) + be64(5L) + be32(-5)
        p4.feed(b4, 0, b4.size)
        check(p4.failed) { "負的封包大小應失敗" }
    }

    // 各種「不送某段標頭」的組合
    run {
        val d = ByteArray(16) { it.toByte() }
        val col = Collected()
        val p = ScrcpyStreamParser(expectDummyByte = false, expectDeviceMeta = false, expectStreamMeta = false,
            expectFrameMeta = false, listener = col)
        p.feed(d, 0, 16); p.feed(d, 4, 8)
        check(col.packets.size == 2 && col.packets[0].pts == -1L && col.packets[1].data.size == 8) { "raw 模式應原樣交出" }
        val col2 = Collected()
        val p2 = ScrcpyStreamParser(expectDummyByte = false, expectDeviceMeta = false, listener = col2)
        val b = be32(Scrcpy.CODEC_RAW) + frame(77L, d)
        p2.feed(b, 0, b.size)
        check(col2.packets.size == 1 && col2.packets[0].pts == 77L) { "略過 dummy/device meta 的組合" }
    }

    // 裝置名不含結尾 0 的 64 位元組全滿
    run {
        val full = ByteArray(64) { 'A'.code.toByte() }
        val col = Collected(); val p = ScrcpyStreamParser(listener = col)
        val b = byteArrayOf(0) + full
        p.feed(b, 0, b.size)
        check(col.name == "A".repeat(64)) { "64 位元組全滿的裝置名" }
    }

    // socket 名稱與啟動參數
    check(Scrcpy.socketName(0x1a2b) == "scrcpy_00001a2b") { "socketName: ${Scrcpy.socketName(0x1a2b)}" }
    check(Scrcpy.socketName(-1) == "scrcpy") { "socketName(-1)" }
    check(Scrcpy.socketName(0x7fffffff) == "scrcpy_7fffffff") { "socketName(max)" }
    val args = Scrcpy.serverArgs(0x1a2b, "voice-call")
    check(args[0] == "5.0.1") { "第一個參數必須是版本" }
    for (must in listOf("scid=1a2b", "tunnel_forward=true", "video=false", "control=false", "audio=true",
        "audio_codec=raw", "audio_source=voice-call", "cleanup=false", "stay_awake=false", "power_on=false")) {
        check(must in args) { "缺少參數 $must：$args" }
    }
    check(args.none { it.startsWith("audio_dup") }) { "未指定 dup 時不應出現 audio_dup" }
    check("audio_dup=true" in Scrcpy.serverArgs(1, "playback", audioDup = true)) { "dup 參數" }
    check(args.none { it.startsWith("raw_stream") || it.startsWith("send_frame_meta=false") }) { "必須保留 frame meta（PTS）" }
    check(args.all { '=' in it || it == "5.0.1" }) { "每個參數都需 key=value：$args" }
}

// ───────────────────────── 2. PCM 轉換 ─────────────────────────

fun testPcmConvert() {
    // 立體聲 → 單聲道
    run {
        val src = pcm(1000, 3000, -2000, -4000, 32767, 32767)
        val dst = ByteArray(6)
        val n = PcmConvert.stereoToMono(src, 0, src.size, dst, 0)
        check(n == 6) { "輸出位元組數 $n" }
        check(shorts(dst).toList() == listOf(2000, -3000, 32767)) { "平均: ${shorts(dst).toList()}" }
    }
    // 一邊全零 → 取另一邊（不減半）
    run {
        val src = pcm(1000, 0, -2000, 0, 300, 0)
        val dst = ByteArray(6)
        PcmConvert.stereoToMono(src, 0, src.size, dst, 0)
        check(shorts(dst).toList() == listOf(1000, -2000, 300)) { "左聲道有聲: ${shorts(dst).toList()}" }
        val src2 = pcm(0, 1000, 0, -2000)
        val dst2 = ByteArray(4)
        PcmConvert.stereoToMono(src2, 0, src2.size, dst2, 0)
        check(shorts(dst2).toList() == listOf(1000, -2000)) { "右聲道有聲: ${shorts(dst2).toList()}" }
        // 兩邊都全零 → 全零
        val z = ByteArray(16); val zo = ByteArray(8)
        PcmConvert.stereoToMono(z, 0, 16, zo, 0)
        check(zo.all { it == 0.toByte() }) { "全零輸入" }
    }
    // 長度不是 4 的倍數：多餘位元組捨棄；帶 offset
    run {
        val src = ByteArray(3) + pcm(500, 700) + ByteArray(2)
        val dst = ByteArray(10)
        val n = PcmConvert.stereoToMono(src, 3, 6, dst, 2)
        check(n == 2 && shorts(dst, 2, 2)[0] == 600) { "offset／殘餘位元組: n=$n" }
        check(PcmConvert.stereoToMono(src, 0, 3, dst, 0) == 0) { "不足一框應輸出 0" }
    }

    // 取樣率轉換：正弦波頻率保持、長度比例正確
    fun sine(rate: Int, freq: Double, frames: Int, amp: Int = 10000): ByteArray {
        val b = ByteArray(frames * 2)
        for (i in 0 until frames) PcmConvert.put16(b, 2 * i, Math.round(amp * Math.sin(2 * Math.PI * freq * i / rate)).toInt())
        return b
    }
    for ((inR, outR) in listOf(16000 to 48000, 8000 to 44100, 44100 to 48000, 48000 to 16000, 48000 to 44100, 8000 to 16000)) {
        val src = sine(inR, 440.0, inR)          // 1 秒
        val cv = PcmFormatConverter(inR, 1, outR, 1)
        val dst = ByteArray(cv.maxOutBytes(src.size))
        val n = cv.convert(src, 0, src.size, dst)
        val outFrames = n / 2
        // 內插需要下一個輸入樣本，故固定少輸出約「一個輸入樣本」的量（= outR/inR 個輸出樣本）
        check(Math.abs(outFrames - outR) <= outR / inR + 3) { "$inR→$outR 輸出樣本數 $outFrames，期望約 $outR" }
        check(n <= dst.size) { "$inR→$outR 超出 maxOutBytes" }
        // 與理想正弦比較（降頻時線性內插會有些混疊，440Hz 遠低於奈奎斯特，誤差仍應很小）
        val ideal = sine(outR, 440.0, outFrames)
        var maxErr = 0
        val got = shorts(dst, 0, n); val exp = shorts(ideal)
        for (i in 1 until outFrames - 2) maxErr = maxOf(maxErr, Math.abs(got[i] - exp[i]))
        check(maxErr < 600) { "$inR→$outR 最大誤差 $maxErr（振幅 10000）" }
    }
    // 任意切分輸入 → 輸出與一次處理完全相同
    run {
        val src = sine(8000, 300.0, 8000 * 3)
        val whole = PcmFormatConverter(8000, 1, 44100, 1)
        val wd = ByteArray(whole.maxOutBytes(src.size)); val wn = whole.convert(src, 0, src.size, wd)
        for (seed in 0 until 25) {
            val r = Random(seed.toLong())
            val cv = PcmFormatConverter(8000, 1, 44100, 1)
            val out = java.io.ByteArrayOutputStream()
            var i = 0
            while (i < src.size) {
                val n = minOf(src.size - i, 2 * (1 + r.nextInt(900)))
                val d = ByteArray(cv.maxOutBytes(n)); val k = cv.convert(src, i, n, d); out.write(d, 0, k)
                i += n
            }
            check(out.toByteArray().contentEquals(wd.copyOf(wn))) { "seed $seed 切分後輸出不同（分塊交界會有雜音）" }
        }
    }
    // 聲道：單 → 雙（複製）、雙 → 單（平均）、同取樣率只換聲道
    run {
        val cv = PcmFormatConverter(16000, 1, 16000, 2)
        val src = pcm(100, -200, 300)
        val dst = ByteArray(cv.maxOutBytes(src.size)); val n = cv.convert(src, 0, src.size, dst)
        check(shorts(dst, 0, n).toList() == listOf(100, 100, -200, -200, 300, 300)) { "單轉雙: ${shorts(dst, 0, n).toList()}" }
        val cv2 = PcmFormatConverter(16000, 2, 16000, 1)
        val s2 = pcm(100, 300, -200, -400)
        val d2 = ByteArray(cv2.maxOutBytes(s2.size)); val n2 = cv2.convert(s2, 0, s2.size, d2)
        check(shorts(d2, 0, n2).toList() == listOf(200, -300)) { "雙轉單: ${shorts(d2, 0, n2).toList()}" }
        check(PcmFormatConverter(8000, 1, 8000, 1).isIdentity) { "isIdentity" }
    }
    // 空輸入／極短輸入不崩
    run {
        val cv = PcmFormatConverter(8000, 1, 44100, 1)
        val d = ByteArray(64)
        check(cv.convert(ByteArray(0), 0, 0, d) == 0) { "空輸入" }
        check(cv.convert(ByteArray(1), 0, 1, d) == 0) { "不足一個樣本" }
        check(cv.convert(pcm(5), 0, 2, d) == 0) { "第一個樣本只當起點，不輸出" }
        val n = cv.convert(pcm(5), 0, 2, d)
        check(n > 0) { "第二個樣本之後開始輸出" }
        cv.reset()
        check(cv.convert(pcm(5), 0, 2, d) == 0) { "reset 後重新開始" }
    }
    // 峰值：負值取絕對值；奇數長度不得讀超出範圍
    run {
        check(Math.abs(PcmConvert.peak(pcm(-20000, -100, 5), 0, 6) - 20000f / 32768f) < 1e-6f) { "負峰值要取絕對值" }
        check(PcmConvert.peak(pcm(-32768), 0, 2) == 1f) { "-32768 → 1.0" }
        check(PcmConvert.peak(ByteArray(5) { 1 }, 0, 5) > 0f) { "奇數長度只看完整的樣本，不得越界" }
        check(PcmConvert.peak(ByteArray(0), 0, 0) == 0f) { "空資料" }
    }
    // 非法參數
    run {
        var thrown = 0
        try { PcmFormatConverter(0, 1, 8000, 1) } catch (e: IllegalArgumentException) { thrown++ }
        try { PcmFormatConverter(8000, 3, 8000, 1) } catch (e: IllegalArgumentException) { thrown++ }
        check(thrown == 2) { "非法參數應丟 IllegalArgumentException" }
    }
}

// ───────────────────────── 3. PTS 對齊 ─────────────────────────

class Rec : PtsAligner.Sink {
    class Ev(val idx: Long, val frames: Int, val data: ByteArray)
    val evs = ArrayList<Ev>()
    override fun onFrames(frameIndex: Long, data: ByteArray, off: Int, len: Int) {
        evs.add(Ev(frameIndex, len / 4, data.copyOfRange(off, off + len)))
    }
}

fun stereoBlock(frames: Int, base: Int = 1): ByteArray {
    val b = ByteArray(frames * 4)
    for (i in 0 until frames) { PcmConvert.put16(b, 4 * i, base + i % 1000); PcmConvert.put16(b, 4 * i + 2, base + i % 1000) }
    return b
}

fun testAligner() {
    val rate = 48000
    val origin = 5_000_000_000L
    // 1) 有抖動但連續：所有封包的位置必須首尾相接，不能每包重新定位
    run {
        val r = Random(1)
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        var frameNo = 0L
        for (i in 0 until 400) {
            val jitter = if (i == 0) 0 else (r.nextInt(61) - 30) * 1000L        // ±30ms
            al.push(origin + 100_000 + frameNo * 1_000_000 / rate + jitter, stereoBlock(1024), 0, 4096)
            frameNo += 1024
        }
        check(al.gaps == 0 && al.resyncs == 0) { "抖動不應被當成缺口 gaps=${al.gaps} resyncs=${al.resyncs}" }
        var contiguous = true
        for (i in 1 until rec.evs.size) if (rec.evs[i].idx != rec.evs[i - 1].idx + rec.evs[i - 1].frames) contiguous = false
        check(contiguous) { "有抖動時位置必須連續" }
        check(rec.evs[0].idx == 4800L) { "第一包位置應為 100ms=4800 框，實際 ${rec.evs[0].idx}" }
    }
    // 2) 真缺口：跳 2 秒
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        var pts = origin
        for (i in 0 until 10) { al.push(pts, stereoBlock(1024), 0, 4096); pts += 1024L * 1_000_000 / rate }
        pts += 2_000_000
        for (i in 0 until 10) { al.push(pts, stereoBlock(1024), 0, 4096); pts += 1024L * 1_000_000 / rate }
        check(al.gaps == 1) { "應偵測到 1 個缺口，實際 ${al.gaps}" }
        val expectIdx = (10 * 1024) + 96000
        check(Math.abs(rec.evs[10].idx - expectIdx) <= 2) { "缺口後位置 ${rec.evs[10].idx}，期望約 $expectIdx" }
        check(Math.abs(al.skippedFrames - 96000) <= 2) { "跳過框數 ${al.skippedFrames}" }
    }
    // 3) 小於門檻的間隙不處理（100ms < 120ms）
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        al.push(origin, stereoBlock(1024), 0, 4096)
        al.push(origin + 21_333 + 100_000, stereoBlock(1024), 0, 4096)
        check(al.gaps == 0 && rec.evs[1].idx == 1024L) { "100ms 間隙應視為抖動" }
        al.push(origin + 21_333 * 2 + 100_000 + 130_000, stereoBlock(1024), 0, 4096)
        check(al.gaps == 1) { "130ms 以上應視為缺口" }
    }
    // 4) 原點之前的資料丟棄／跨越原點的封包被部分截掉
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        // 三包都在原點之前（共 3072 框 ≈ 64ms，結束於原點前 ~1ms）
        val startPts = origin - 65_000
        al.push(startPts, stereoBlock(1024, 1), 0, 4096)
        al.push(startPts + 21_333, stereoBlock(1024, 2), 0, 4096)
        al.push(startPts + 42_666, stereoBlock(1024, 3), 0, 4096)
        al.push(startPts + 63_999, stereoBlock(1024, 4), 0, 4096)   // 這一包跨越原點
        check(al.trimmedFrames > 3000 && al.trimmedFrames < 3300) { "截掉的框數 ${al.trimmedFrames}" }
        check(rec.evs.isNotEmpty() && rec.evs[0].idx == 0L) { "第一個輸出位置應為 0，實際 ${rec.evs.firstOrNull()?.idx}" }
        check(rec.evs.all { it.idx >= 0 }) { "不得輸出負位置" }
    }
    // 5) 第一包就在原點之後 500ms：位置 = 24000（前面是靜音，不實際配置）
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        al.push(origin + 500_000, stereoBlock(1024), 0, 4096)
        check(rec.evs[0].idx == 24000L) { "起點延遲位置 ${rec.evs[0].idx}" }
    }
    // 6) 時鐘大幅倒退：重設錨點，不丟資料、不崩
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        al.push(origin + 20_000_000, stereoBlock(1024), 0, 4096)
        al.push(origin + 20_021_333, stereoBlock(1024), 0, 4096)
        al.push(origin + 5_000_000, stereoBlock(1024), 0, 4096)   // 倒退 15 秒
        check(al.resyncs == 1 && rec.evs.size == 3) { "倒退應重設錨點 resyncs=${al.resyncs}" }
        check(rec.evs[2].idx == 240000L) { "重設後位置 ${rec.evs[2].idx}" }
    }
    // 7) 不足一框的資料、極端 PTS 不丟例外
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        al.push(origin, ByteArray(3), 0, 3)
        check(rec.evs.isEmpty()) { "不足一框不輸出" }
        al.push(Long.MAX_VALUE / 4, stereoBlock(16), 0, 64)
        al.push(Long.MIN_VALUE / 4, stereoBlock(16), 0, 64)
        check(true) { "" }
    }
    // 8) 帶 offset 的資料來源
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        val big = ByteArray(8 + 4096 + 8); val blk = stereoBlock(1024)
        System.arraycopy(blk, 0, big, 8, 4096)
        al.push(origin, big, 8, 4096)
        check(rec.evs[0].data.contentEquals(blk)) { "offset 資料內容" }
    }
    // 9) 缺口門檻的邊界：恰好 120ms（5760 樣本）算缺口，少一個樣本不算
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        al.push(origin, stereoBlock(480), 0, 480 * 4)                              // 位置 0..479，下一個 480
        al.push(origin + (480L + 5760L) * 1_000_000L / rate, stereoBlock(100), 0, 400)
        check(al.gaps == 1 && rec.evs.last().idx == 480L + 5760L) { "恰好 120ms 視為缺口 gaps=${al.gaps} idx=${rec.evs.last().idx}" }
        val al2 = PtsAligner(rate, 4, origin, Rec())
        al2.push(origin, stereoBlock(480), 0, 480 * 4)
        al2.push(origin + (480L + 5759L) * 1_000_000L / rate, stereoBlock(100), 0, 400)
        check(al2.gaps == 0) { "少一個樣本不算缺口 gaps=${al2.gaps}" }
    }
    // 10) 取樣位置四捨五入到最近的樣本（不是無條件捨去）
    run {
        val a = Rec(); val al = PtsAligner(rate, 4, origin, a)
        al.push(origin + 11, stereoBlock(4), 0, 16)           // 11µs = 0.528 樣本 → 1
        val b = Rec(); val bl = PtsAligner(rate, 4, origin, b)
        bl.push(origin + 10, stereoBlock(4), 0, 16)           // 10µs = 0.48 樣本 → 0
        check(a.evs[0].idx == 1L && b.evs[0].idx == 0L) { "四捨五入 ${a.evs[0].idx}/${b.evs[0].idx}" }
    }
    // 11) 離譜的 PTS（時鐘錯亂）：視為極大缺口、不得乘法溢位；正常 PTS 回來時重設錨點
    run {
        val rec = Rec(); val al = PtsAligner(rate, 4, origin, rec)
        al.push(origin + 10_000_000L, stereoBlock(480), 0, 480 * 4)
        al.push(origin + Long.MAX_VALUE / 4, stereoBlock(100), 0, 400)
        check(al.gaps == 1 && al.resyncs == 0) { "極大 PTS 應視為缺口 gaps=${al.gaps} resyncs=${al.resyncs}" }
        al.push(origin + 10_020_000L, stereoBlock(100), 0, 400)
        check(al.resyncs == 1 && rec.evs.last().idx == 480_960L) { "正常 PTS 回來應重設錨點 resyncs=${al.resyncs} idx=${rec.evs.last().idx}" }
    }
}

// ───────────────────────── 4. 混音器 ─────────────────────────

fun mono(vararg v: Int) = pcm(*v)

fun drainAll(m: LaneMixer, nowUs: Long, flush: Boolean): IntArray {
    val out = ArrayList<Int>()
    m.drain(nowUs, flush) { b, n -> for (i in 0 until n step 2) out.add(PcmConvert.s16(b, i)) }
    return out.toIntArray()
}

fun testMixer() {
    val rate = 48000
    val origin = 1_000_000L
    // 1) 單 lane：資料依位置輸出，沒寫的位置為 0
    run {
        val m = LaneMixer(rate, 1, origin, latencyUs = 0)
        val data = ByteArray(2000); for (i in 0 until 1000) PcmConvert.put16(data, 2 * i, 1000 + i)
        m.write(0, 1000, data, 0, 1000)
        val out = drainAll(m, origin + 3000L * 1_000_000 / rate, flush = false)
        check(out.size == 3000) { "輸出框數 ${out.size}" }
        check(out.take(1000).all { it == 0 }) { "前段應為靜音" }
        check((0 until 1000).all { out[1000 + it] == 1000 + it }) { "資料段內容／位置" }
        check(out.drop(2000).all { it == 0 }) { "後段應為靜音" }
    }
    // 2) 兩 lane 相加並限幅
    run {
        val m = LaneMixer(rate, 2, origin, latencyUs = 0)
        m.write(0, 0, mono(20000, -20000, 100, 5), 0, 4)
        m.write(1, 0, mono(20000, -20000, 200, -5), 0, 4)
        val out = drainAll(m, origin + 4L * 1_000_000 / rate + 100, flush = true)
        check(out.take(4).toList() == listOf(32767, -32768, 300, 0)) { "相加限幅: ${out.take(4)}" }
    }
    // 3) 晚到的資料被丟棄並計數，不會之後重播
    run {
        val m = LaneMixer(rate, 1, origin, latencyUs = 0)
        drainAll(m, origin + 5000L * 1_000_000 / rate, true)
        val late = ByteArray(1000); for (i in 0 until 500) PcmConvert.put16(late, 2 * i, 7777)
        m.write(0, 4000, late, 0, 500)           // 4000..4499，已輸出到 5000
        check(m.lateFrames[0] == 500L) { "晚到計數 ${m.lateFrames[0]}" }
        val out = drainAll(m, origin + 9000L * 1_000_000 / rate, true)
        check(out.all { it == 0 }) { "晚到資料不得被重播" }
        // 部分晚到：4900..5199 → 100 框晚到、200 框有效
        val part = ByteArray(600); for (i in 0 until 300) PcmConvert.put16(part, 2 * i, 4242)
        m.write(0, 8900, part, 0, 300)            // 已輸出到 9000：100 框晚到
        check(m.lateFrames[0] == 600L) { "部分晚到計數 ${m.lateFrames[0]}" }
    }
    // 4) 超出容量的過早資料被丟棄
    run {
        val m = LaneMixer(rate, 1, origin, latencyUs = 0, capacitySeconds = 2)
        val d = ByteArray(2000); for (i in 0 until 1000) PcmConvert.put16(d, 2 * i, 1)
        m.write(0, (2 * rate + 5).toLong(), d, 0, 1000)
        check(m.earlyFrames[0] == 1000L && m.writtenFrames[0] == 0L) { "過早資料 early=${m.earlyFrames[0]}" }
        m.write(0, (2 * rate - 500).toLong(), d, 0, 1000)    // 跨越上限：500 有效、500 過早
        check(m.writtenFrames[0] == 500L && m.earlyFrames[0] == 1500L) { "跨越上限 written=${m.writtenFrames[0]} early=${m.earlyFrames[0]}" }
    }
    // 5) 環繞：連續跑 20 秒（緩衝只有 2 秒），輸出必須與輸入完全一致；中途靜默段不得殘留舊資料
    run {
        val m = LaneMixer(rate, 1, origin, latencyUs = 200_000, capacitySeconds = 2)
        val total = 20 * rate
        val expected = IntArray(total)
        val out = ArrayList<Int>()
        var written = 0
        val r = Random(7)
        while (written < total) {
            val n = minOf(total - written, 100 + r.nextInt(2000))
            // 第 8～12 秒不寫（靜默）
            val silent = written in (8 * rate) until (12 * rate)
            if (!silent) {
                val b = ByteArray(2 * n)
                for (i in 0 until n) { val v = ((written + i) % 20000) - 10000; PcmConvert.put16(b, 2 * i, v); expected[written + i] = v }
                m.write(0, written.toLong(), b, 0, n)
            }
            written += n
            // 牆鐘跟著寫入進度（資料「剛好」在牆鐘到達它的位置時送達）
            val now = origin + written.toLong() * 1_000_000 / rate
            out.addAll(drainAll(m, now, false).toList())
        }
        out.addAll(drainAll(m, origin + total.toLong() * 1_000_000 / rate, true).toList())
        check(out.size == total) { "總輸出框數 ${out.size} != $total" }
        var bad = 0
        for (i in 0 until total) if (out[i] != expected[i]) bad++
        check(bad == 0) { "環繞後有 $bad 個樣本與輸入不同" }
        check(m.lateFrames[0] == 0L && m.earlyFrames[0] == 0L) { "不應有丟棄 late=${m.lateFrames[0]} early=${m.earlyFrames[0]}" }
    }
    // 6) 越界 lane／空資料不崩
    run {
        val m = LaneMixer(rate, 1, origin)
        m.write(5, 0, ByteArray(10), 0, 5); m.write(0, 0, ByteArray(10), 0, 0); m.write(-1, 0, ByteArray(10), 0, 5)
        check(drainAll(m, origin - 1000, true).isEmpty()) { "原點之前不輸出" }
    }
}

// ───────────────────────── 5. 端到端：scrcpy 位元組流 → 解析 → 對齊 → 單聲道 → 混音 ─────────────────────────

fun testEndToEnd() {
    val rate = 48000
    val origin = 9_000_000_000L
    val r = Random(99)
    // 訊號：雙聲道 1kHz 正弦 + 全程固定相位（以全域框號為準）。傳送區間：0～3s、6～9s（中間 3 秒對方沒說話、來源不送資料）
    fun sample(g: Int): Int = Math.round(8000 * Math.sin(2 * Math.PI * 1000.0 * g / rate)).toInt()
    val sending = listOf(0 until 3 * rate, 6 * rate until 9 * rate)
    val sb = java.io.ByteArrayOutputStream()
    sb.write(byteArrayOf(0)); sb.write(deviceMeta("e2e")); sb.write(be32(Scrcpy.CODEC_RAW))
    for (range in sending) {
        var g = range.first
        while (g < range.last + 1) {
            val n = minOf(1024, range.last + 1 - g)
            val b = ByteArray(n * 4)
            for (i in 0 until n) { val v = sample(g + i); PcmConvert.put16(b, 4 * i, v); PcmConvert.put16(b, 4 * i + 2, v) }
            // 每個區間的第一包 PTS 精確，其餘加 ±8ms 抖動
            val jitter = if (g == range.first) 0L else (r.nextInt(17) - 8) * 1000L
            sb.write(frame(origin + g.toLong() * 1_000_000 / rate + jitter, b))
            g += n
        }
    }
    val stream = sb.toByteArray()

    val mixer = LaneMixer(rate, 1, origin, latencyUs = 300_000)
    val monoBuf = ByteArray(8192)
    val aligner = PtsAligner(rate, 4, origin, object : PtsAligner.Sink {
        override fun onFrames(frameIndex: Long, data: ByteArray, off: Int, len: Int) {
            val n = PcmConvert.stereoToMono(data, off, len, monoBuf, 0)
            mixer.write(0, frameIndex, monoBuf, 0, n / 2)
        }
    })
    // 牆鐘模擬：以「已收到的最新封包 PTS ＋ 20ms 傳輸延遲」作為現在時刻（資料不會比牆鐘更晚到）
    val out = ArrayList<Int>()
    var lastPts = origin
    val tracker = object : ScrcpyStreamParser.Listener {
        override fun onPacket(ptsUs: Long, config: Boolean, data: ByteArray, off: Int, len: Int) {
            if (config) return
            lastPts = ptsUs
            aligner.push(ptsUs, data, off, len)
        }
    }
    val parser2 = ScrcpyStreamParser(listener = tracker)
    var fed = 0
    val total = stream.size
    while (fed < total) {
        val n = minOf(total - fed, 1 + r.nextInt(6000))
        parser2.feed(stream, fed, n)
        fed += n
        out.addAll(drainAll(mixer, lastPts + 20_000, false).toList())
    }
    out.addAll(drainAll(mixer, origin + 9L * 1_000_000, true).toList())
    val parser = parser2

    check(out.size == 9 * rate) { "輸出總長應為 9 秒（${9 * rate}），實際 ${out.size}" }
    check(!parser.failed) { "解析不應失敗" }
    // 靜默區（3.1～5.9 秒）必須是 0；有聲區必須與原訊號一致（容許對齊誤差：用位移 0 比對）
    var silentBad = 0
    for (g in (3 * rate + rate / 10) until (6 * rate - rate / 10)) if (out[g] != 0) silentBad++
    check(silentBad == 0) { "缺口區間應為靜音，有 $silentBad 個非零樣本" }
    var soundBad = 0
    for (g in 1000 until (3 * rate - 1000)) if (out[g] != sample(g)) soundBad++
    for (g in (6 * rate + 1000) until (9 * rate - 1000)) if (out[g] != sample(g)) soundBad++
    check(soundBad == 0) { "有聲區與原訊號不符的樣本數 $soundBad" }
    check(aligner.gaps == 1) { "應偵測到 1 個缺口，實際 ${aligner.gaps}" }
}

// ───────────────────────── 6. 來源規劃／探測判定 ─────────────────────────

fun testPlanner() {
    fun ids(sdk: Int, a11y: Boolean) = SourcePlanner.appChain(sdk, a11y).map { AndroidSource.name(it.source) }
    check(ids(19, false) == listOf("VOICE_CALL", "MIC", "VOICE_RECOGNITION", "VOICE_COMMUNICATION")) { "API19: ${ids(19, false)}" }
    check(ids(27, false) == ids(19, false)) { "API27 與 19 相同" }
    check(ids(28, false) == listOf("MIC", "VOICE_RECOGNITION", "VOICE_COMMUNICATION")) { "API28 不含 VOICE_CALL、MIC 優先: ${ids(28, false)}" }
    check(SourcePlanner.appChain(19, false).drop(1).all { it.coverage == Coverage.USER }) { "VOICE_CALL 之後都只涵蓋本機端" }
    check(SourcePlanner.appChain(28, false).all { it.coverage == Coverage.USER }) { "API28 全是本機端" }
    check(SourcePlanner.appChain(19, false).any { it.id == SourcePlanner.APP_MIC_ID }) { "APP_MIC_ID 存在於來源鏈" }
    check(SourcePlanner.helperPlans(30).last().id == SourcePlanner.HELPER_MIC_ID) { "HELPER_MIC_ID 為最後方案" }
    check(ids(29, false).isEmpty()) { "API29 無障礙未啟用：無來源鏈" }
    check(ids(29, true) == listOf("VOICE_RECOGNITION")) { "API29 無障礙啟用: ${ids(29, true)}" }
    check(ids(34, true) == listOf("VOICE_RECOGNITION") && ids(34, false).isEmpty()) { "API34" }
    check(SourcePlanner.appChain(19, false).first().coverage == Coverage.BOTH) { "VOICE_CALL 涵蓋雙方" }
    check(SourcePlanner.appChain(29, true).first().coverage == Coverage.USER) { "VOICE_RECOGNITION 只有本機端" }
    check(SourcePlanner.appChain(21, false).map { it.id }.toSet().size == 4) { "id 不重複" }

    check(SourcePlanner.helperPlans(29).isEmpty()) { "Android 10 無 helper 方案" }
    val hp = SourcePlanner.helperPlans(30)
    check(hp.size == 4 && hp[0].id == "h:call" && hp.last().coverage == Coverage.USER) { "helper 方案: ${hp.map { it.id }}" }
    check(hp.map { it.id }.toSet().size == hp.size) { "方案 id 不重複" }
    check(hp.all { it.lanes.size in 1..2 && !it.experimental }) { "一般方案 1～2 條 lane 且非實驗性" }
    check(hp[1].lanes.map { it.source } == listOf("voice-call-downlink", "mic")) { "組合方案: ${hp[1].lanes}" }
    check(hp.flatMap { it.lanes }.none { it.dup }) { "一般方案不用 dup" }
    check(SourcePlanner.voipPlan(32) == null) { "Android 12 無 playback 擷取" }
    val vp = SourcePlanner.voipPlan(33)
    check(vp != null && vp.experimental && vp.lanes[0].source == "playback" && vp.lanes[0].dup) { "VoIP 方案必須 dup（否則會把對方聲音靜音）" }

    check(SourcePlanner.preferLearned(hp, "h:down+mic") { it.id }.map { it.id } == listOf("h:down+mic", "h:call", "h:down+up", "h:mic")) { "學到的排最前" }
    check(SourcePlanner.preferLearned(hp, "nope") { it.id }.map { it.id } == hp.map { it.id }) { "找不到時維持原序" }
    check(SourcePlanner.preferLearned(hp, null) { it.id } === hp) { "null 時原樣" }
    run {
        val (o1, ap1) = SourcePlanner.orderForLearned(hp, "h:down+up", SourcePlanner.HELPER_MIC_ID) { it.id }
        check(ap1 && o1.map { it.id } == listOf("h:down+up", "h:call", "h:down+mic", "h:mic")) { "學到的排最前: ${o1.map { it.id }}" }
        val (o2, ap2) = SourcePlanner.orderForLearned(hp, "h:mic", SourcePlanner.HELPER_MIC_ID) { it.id }
        check(ap2 && o2.map { it.id } == listOf("h:mic")) { "學到只剩麥克風：只留它，不再探測: ${o2.map { it.id }}" }
        val (o3, ap3) = SourcePlanner.orderForLearned(hp, "zzz", SourcePlanner.HELPER_MIC_ID) { it.id }
        check(!ap3 && o3 === hp) { "找不到：原樣且未生效" }
        val (o4, ap4) = SourcePlanner.orderForLearned(hp, null, SourcePlanner.HELPER_MIC_ID) { it.id }
        check(!ap4 && o4 === hp) { "null：原樣且未生效" }
    }

    val fc = SourcePlanner.formatCandidates(44100, true)
    check(fc.first() == (44100 to true) && fc.toSet().size == fc.size && (8000 to true) in fc) { "格式候選: $fc" }
    val fc2 = SourcePlanner.formatCandidates(16000, true)
    check(fc2.count { it == (16000 to true) } == 1) { "不重複: $fc2" }

    check(SourcePlanner.ambientInput(26, false) == AmbientInput.APP_CHAIN) { "舊機" }
    check(SourcePlanner.ambientInput(29, true) == AmbientInput.A11Y_RECOGNITION) { "29+ 有無障礙" }
    check(SourcePlanner.ambientInput(33, false) == AmbientInput.MIC) { "33 無無障礙" }
    check(SourcePlanner.ambientInput(28, false) == AmbientInput.APP_CHAIN && SourcePlanner.ambientInput(28, true) == AmbientInput.APP_CHAIN) { "Android 9 仍由來源鏈負責" }
    check(SourcePlanner.ambientInput(29, false) == AmbientInput.MIC) { "Android 10 無無障礙：MIC" }
    check(SourcePlanner.ambientInput(27, true) == AmbientInput.APP_CHAIN) { "Android 8.1" }
}

fun testProbe() {
    val j = ProbeJudge(rejectAfterMs = 4000)
    check(j.verdict(0) == ProbeJudge.Verdict.PENDING) { "起初待定" }
    j.onSound(0f); j.onSound(2f / 32768f)
    check(j.verdict(3999) == ProbeJudge.Verdict.PENDING) { "全零不算聲音，時間未到仍待定" }
    check(j.verdict(4000) == ProbeJudge.Verdict.REJECTED) { "時間到仍無聲 → 拒絕" }
    j.onSound(0.01f)
    check(j.verdict(4000) == ProbeJudge.Verdict.REJECTED) { "一次聲音不夠（防瞬間雜訊）" }
    j.onSound(0.01f)
    check(j.verdict(4000) == ProbeJudge.Verdict.ACCEPTED) { "兩次聲音 → 接受（即使時間已過）" }
    j.onSound(0f)
    check(j.verdict(999999) == ProbeJudge.Verdict.ACCEPTED && j.isAccepted()) { "接受後永久有效" }
    val j2 = ProbeJudge(1000, soundPeak = 0.1f, minSoundHits = 1)
    j2.onSound(0.09f)
    check(j2.verdict(500) == ProbeJudge.Verdict.PENDING) { "低於自訂門檻" }
    j2.onSound(0.1f)
    check(j2.verdict(500) == ProbeJudge.Verdict.ACCEPTED) { "達自訂門檻" }
}

// ───────────────────────── 7. 防當機迴圈 ─────────────────────────

class MemKv : KeyValueStore {
    val m = HashMap<String, String>()
    override fun getString(key: String, def: String?) = m[key] ?: def
    override fun putString(key: String, value: String?) { if (value == null) m.remove(key) else m[key] = value }
    override fun getLong(key: String, def: Long) = m[key]?.toLongOrNull() ?: def
    override fun putLong(key: String, value: Long) { m[key] = value.toString() }
    override fun remove(key: String) { m.remove(key) }
}

fun testGuard() {
    var now = 1_000_000L
    val min = 60_000L
    // 正常進出：不計當機
    run {
        val g = CrashLoopGuard(MemKv(), { now })
        g.enterCallSection("a"); g.leaveCallSection()
        check(!g.onProcessStart() && !g.isSuspended()) { "正常離開不應計當機" }
    }
    // 第一次死在通話處理中：只記一次，不暫停；十分鐘內第二次 → 暫停
    run {
        val kv = MemKv()
        val g = CrashLoopGuard(kv, { now })
        g.enterCallSection("call-begin")
        check(!g.onProcessStart() && !g.isSuspended()) { "第一次不暫停" }
        check(kv.getString("cg_inflight", null) == null) { "標記應被清掉，避免同一次死亡被重複計算" }
        check(!g.onProcessStart()) { "沒有標記時不計" }
        now += 3 * min
        g.enterCallSection("call-begin")
        check(g.onProcessStart() && g.isSuspended()) { "十分鐘內第二次 → 暫停" }
        check(g.lastReason()!!.contains("call-begin")) { "原因應含 tag：${g.lastReason()}" }
        check(g.summary().contains("已暫停")) { "摘要：${g.summary()}" }
        now += 29 * min
        check(g.isSuspended()) { "冷卻期內仍暫停" }
        now += 2 * min
        check(!g.isSuspended() && g.summary() == "正常") { "冷卻期後自動恢復" }
    }
    // 兩次當機間隔超過視窗：不累計
    run {
        val g = CrashLoopGuard(MemKv(), { now })
        g.enterCallSection("x"); g.onProcessStart()
        now += 11 * min
        g.enterCallSection("x")
        check(!g.onProcessStart() && !g.isSuspended()) { "超過視窗不累計" }
    }
    // helper 連續失敗
    run {
        val g = CrashLoopGuard(MemKv(), { now })
        g.recordHelperFailure("a"); g.recordHelperFailure("b")
        check(!g.isSuspended()) { "兩次不暫停" }
        g.recordHelperSuccess()
        g.recordHelperFailure("c"); g.recordHelperFailure("d")
        check(!g.isSuspended()) { "成功會清空累計" }
        g.recordHelperFailure("e")
        check(g.isSuspended() && g.lastReason()!!.contains("e")) { "累計 3 次 → 暫停" }
        g.reset()
        check(!g.isSuspended() && g.lastReason() == null) { "手動重置" }
    }
    // 持久化：另一個 guard 實例讀到同樣狀態（模擬程序重啟）
    run {
        val kv = MemKv()
        val g1 = CrashLoopGuard(kv, { now })
        g1.enterCallSection("p"); g1.onProcessStart()
        now += min
        g1.enterCallSection("p")
        val g2 = CrashLoopGuard(kv, { now })
        check(g2.onProcessStart() && g2.isSuspended()) { "新實例應延續累計" }
        check(CrashLoopGuard(kv, { now }).isSuspended()) { "暫停狀態跨實例" }
    }
    // 正常離開必須真的清掉標記：連續兩次正常進出不得累計成當機
    run {
        val kv = MemKv()
        val g = CrashLoopGuard(kv, { now })
        for (i in 0 until 3) { g.enterCallSection("ok"); g.leaveCallSection(); check(!g.onProcessStart()) { "正常離開第 $i 次不計當機" } }
        check(!g.isSuspended() && kv.getString("cg_inflight", null) == null && kv.getString("cg_crashes", null) == null) { "沒有殘留標記或當機紀錄" }
    }
    // 暫停到期的邊界：到期當下即恢復
    run {
        var t = 10_000_000L
        val g = CrashLoopGuard(MemKv(), { t }, cooldownMs = min)
        g.enterCallSection("a"); g.onProcessStart()
        t += 1_000; g.enterCallSection("a")
        check(g.onProcessStart()) { "第二次觸發暫停" }
        val until = g.suspendedUntil()
        t = until - 1; check(g.isSuspended()) { "到期前一刻仍暫停" }
        t = until; check(!g.isSuspended()) { "到期當下即恢復" }
    }
    // 觸發暫停後重新計數：冷卻比視窗短時，暫停結束後的第一次當機不得立刻再暫停
    run {
        var t = 50_000_000L
        val g = CrashLoopGuard(MemKv(), { t }, crashThreshold = 2, crashWindowMs = 10 * min, cooldownMs = min)
        g.enterCallSection("a"); g.onProcessStart()
        t += 1_000; g.enterCallSection("a")
        check(g.onProcessStart() && g.isSuspended()) { "觸發暫停" }
        t += 2 * min
        check(!g.isSuspended()) { "冷卻結束" }
        g.enterCallSection("a")
        check(!g.onProcessStart() && !g.isSuspended()) { "暫停後重新計數：第一次當機不應立刻再暫停" }
    }
    // 摘要的剩餘分鐘數向上進位
    run {
        var t = 70_000_000L
        val g = CrashLoopGuard(MemKv(), { t }, cooldownMs = 61_000L)
        g.enterCallSection("a"); g.onProcessStart(); t += 10; g.enterCallSection("a"); g.onProcessStart()
        check(g.isSuspended() && g.summary().contains("約 2 分鐘")) { "進位: ${g.summary()}" }
    }
    // 壞資料不崩
    run {
        val kv = MemKv(); kv.putString("cg_crashes", "abc,,12x,-5,99999999999999999999"); kv.putString("cg_inflight", "garbage")
        val g = CrashLoopGuard(kv, { now })
        check(!g.onProcessStart()) { "壞資料應被忽略" }
    }
}

// ───────────────────────── 8. 診斷日誌 ─────────────────────────

fun testDiag() {
    DiagLog.clear()
    val persisted = ArrayList<String>()
    DiagLog.persist = { persisted.add(it) }
    for (i in 0 until 500) DiagLog.log("t", "line $i", now = 1_700_000_000_000L + i)
    val snap = DiagLog.snapshot()
    check(snap.size == 400) { "環形緩衝上限 400，實際 ${snap.size}" }
    check(snap.last().endsWith("line 499") && snap.first().endsWith("line 100")) { "保留最新的 400 筆" }
    check(persisted.size == 500) { "每筆都應呼叫 persist" }
    DiagLog.log("t", "x".repeat(1000))
    check(DiagLog.snapshot().last().length <= 321) { "過長行應截斷" }
    DiagLog.persist = { throw RuntimeException("disk full") }
    DiagLog.log("t", "persist 丟例外不應影響呼叫端")
    check(DiagLog.snapshot().last().contains("persist")) { "persist 例外被吞掉" }
    DiagLog.persist = null
    DiagLog.preload(listOf("a", "b"))
    check(DiagLog.snapshot() == listOf("a", "b")) { "preload" }
    DiagLog.preload((0 until 650).map { "old $it" })
    check(DiagLog.snapshot().size == 400 && DiagLog.snapshot().first() == "old 250" && DiagLog.snapshot().last() == "old 649") { "preload 只留最新 400 筆" }
    val rep = DiagReport.build(listOf("機型" to "X"), listOf("A" to "body\n"), listOf("l1"))
    check(rep.contains("機型: X") && rep.contains("--- A ---\nbody\n") && rep.contains("l1")) { "報告排版:\n$rep" }
    DiagLog.clear()
}

// ───────────────────────── 8. 探測窗口／學習紀錄／來源鏈 ─────────────────────────

fun testProbePolicy() {
    val P = ProbePolicy
    check(P.windowMs(3, true, true, false, false) == P.NEVER_MS) { "最後一個候選永不拒絕" }
    check(P.windowMs(0, true, false, true, true) == P.NEVER_MS) { "最後一個即使是學到的也不拒絕" }
    check(P.windowMs(0, false, true, true, true) == P.LEARNED_MS) { "學到的方案給長窗口" }
    check(P.windowMs(1, false, true, true, true) == P.LATER_FAR_END_MS) { "學到旗標只對第 0 個有效" }
    check(P.windowMs(0, false, true, false, false) == P.MIC_LIKE_MS) { "麥克風類：與方向無關（來電）" }
    check(P.windowMs(0, false, false, false, false) == P.MIC_LIKE_MS) { "麥克風類：與方向無關（撥出）" }
    check(P.windowMs(0, false, true, false, true) == P.INCOMING_FIRST_MS) { "來電第一個對方端來源" }
    check(P.windowMs(0, false, false, false, true) == P.OUTGOING_FIRST_MS) { "撥出第一個對方端來源（響鈴期間可能全零）" }
    check(P.windowMs(2, false, false, false, true) == P.LATER_FAR_END_MS) { "之後的對方端來源" }
    check(P.OUTGOING_FIRST_MS > P.INCOMING_FIRST_MS && P.LEARNED_MS > P.OUTGOING_FIRST_MS && P.MIC_LIKE_MS < P.INCOMING_FIRST_MS) { "窗口大小關係" }
}

fun testPlanLearner() {
    var now = 1_000_000L
    val kv = MemKv()
    val L = PlanLearner(kv, { now })
    val day = 24L * 3600 * 1000
    check(L.learnedId("helper") == null && L.learnedId("app") == null) { "起初沒有紀錄" }
    L.record("helper", null, "h:mic")
    check(L.learnedId("helper") == null) { "沒出聲不更動" }
    L.record("helper", "h:call", "h:mic")
    check(L.learnedId("helper") == "h:call") { "學到 h:call" }
    L.record("helper", null, "h:mic")
    check(L.learnedId("helper") == "h:call") { "沒有方案出聲時不得清掉既有紀錄" }
    check(L.learnedId("app") == null) { "scope 互相獨立" }
    // 只有麥克風出聲：第一次不鎖定，第二次才鎖定
    L.record("helper", "h:mic", "h:mic")
    check(L.learnedId("helper") == "h:call") { "麥克風第一次：維持原學習" }
    L.record("helper", "h:mic", "h:mic")
    check(L.learnedId("helper") == "h:mic") { "連續兩次只有麥克風：鎖定 h:mic" }
    // 有對方端方案出聲：解除鎖定並清掉計數
    now += 1000
    L.record("helper", "h:down+mic", "h:mic")
    check(L.learnedId("helper") == "h:down+mic") { "對方端方案出聲：改學它" }
    L.record("helper", "h:mic", "h:mic")
    check(L.learnedId("helper") == "h:down+mic") { "計數已清，再來一次麥克風不鎖定" }
    // 七天到期
    now += 8 * day
    check(L.learnedId("helper") == null) { "過期後失效" }
    check(kv.getString("pl_helper_id", null) == null) { "過期後清掉儲存" }
    // 鎖定期間不延長時間戳：鎖定後第 6 天再記一次，第 7.5 天仍應失效
    val kv2 = MemKv(); var t2 = 5_000_000L
    val L2 = PlanLearner(kv2, { t2 })
    L2.record("app", "app:MIC", "app:MIC"); L2.record("app", "app:MIC", "app:MIC")
    check(L2.learnedId("app") == "app:MIC") { "app scope 鎖定" }
    t2 += 6 * day
    L2.record("app", "app:MIC", "app:MIC")
    t2 += (1.5 * day).toLong()
    check(L2.learnedId("app") == null) { "鎖定期間不延長時間戳，七天後重新探測" }
    // clearAll／summary
    val L3 = PlanLearner(MemKv(), { 0L })
    L3.record("helper", "h:call", "h:mic"); L3.record("app", "app:VOICE_CALL", "app:MIC")
    check(L3.summary().contains("h:call") && L3.summary().contains("app:VOICE_CALL")) { "summary: ${L3.summary()}" }
    L3.clearAll()
    check(L3.learnedId("helper") == null && L3.learnedId("app") == null) { "clearAll" }
    // 時鐘倒退（使用者改系統時間）不得讓紀錄永久有效
    val kv4 = MemKv(); var t4 = 100 * day
    val L4 = PlanLearner(kv4, { t4 })
    L4.record("helper", "h:call", "h:mic")
    t4 -= 50 * day
    check(L4.learnedId("helper") == null) { "時鐘倒退視為無效" }
}

fun testInputChain() {
    var now = 0L
    val formats = listOf(44100 to true, 16000 to true, 8000 to true)
    val cands = listOf(
        InputCandidate(AndroidSource.VOICE_CALL, Coverage.BOTH),
        InputCandidate(AndroidSource.MIC, Coverage.USER),
        InputCandidate(AndroidSource.VOICE_RECOGNITION, Coverage.USER),
        InputCandidate(AndroidSource.VOICE_COMMUNICATION, Coverage.USER)
    )
    // 1. 格式輪流、isLast 旗標、用盡回 null
    run {
        val ch = InputChain(ChainRequest(cands, incoming = true, learnedFirst = false), formats) { now }
        val seq = ArrayList<InputChain.Choice>()
        while (true) { seq.add(ch.nextChoice() ?: break) }
        check(seq.size == 12) { "4 個來源 × 3 個格式 = 12，實際 ${seq.size}" }
        check(seq.take(3).all { it.candidate.source == AndroidSource.VOICE_CALL && !it.isLast }) { "前三個是 VOICE_CALL 的三種格式" }
        check(seq.take(3).map { it.rate } == listOf(44100, 16000, 8000)) { "格式順序" }
        check(seq.takeLast(3).all { it.isLast && it.index == 3 }) { "最後三個是最後候選" }
        check(ch.nextChoice() == null) { "用盡後持續回 null" }
        check(ch.attempts == 12) { "attempts=${ch.attempts}" }
    }
    // 2. 無聲逐個拒絕：來電 VOICE_CALL 6 秒、麥克風類 4 秒、最後永不
    run {
        now = 0
        val ch = InputChain(ChainRequest(cands, incoming = true, learnedFirst = false), formats) { now }
        check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "未開啟時待定" }
        val c0 = ch.nextChoice()!!; ch.opened(c0)
        now = 5_999; check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "窗口內待定" }
        ch.onBatch(0f)
        now = 6_000; check(ch.verdict() == ProbeJudge.Verdict.REJECTED) { "來電 6 秒無聲：拒絕" }
        ch.skipCandidate()
        check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "換候選後判定重置" }
        val c1 = ch.nextChoice()!!
        check(c1.candidate.source == AndroidSource.MIC && c1.rate == 44100) { "跳過剩餘格式，直接換下一個來源: $c1" }
        ch.opened(c1); now = 6_000 + 3_999
        check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "麥克風窗口 4 秒（內）" }
        now = 6_000 + 4_000
        check(ch.verdict() == ProbeJudge.Verdict.REJECTED) { "麥克風 4 秒無聲：拒絕" }
        ch.skipCandidate()
        val c2 = ch.nextChoice()!!; ch.opened(c2)
        check(c2.candidate.source == AndroidSource.VOICE_RECOGNITION) { "第三個" }
        now += 4_000; ch.skipCandidate()
        val c3 = ch.nextChoice()!!; ch.opened(c3)
        check(c3.isLast && c3.candidate.source == AndroidSource.VOICE_COMMUNICATION) { "第四個為最後" }
        now += 10_000_000
        check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "最後候選永不拒絕" }
        check(ch.accepted == null) { "全程無聲：沒有接受的候選" }
    }
    // 3. 出聲即接受，之後不翻案
    run {
        now = 0
        val ch = InputChain(ChainRequest(cands, incoming = false, learnedFirst = false), formats) { now }
        val c = ch.nextChoice()!!; ch.opened(c)
        ch.onBatch(0.01f)
        check(ch.verdict() == ProbeJudge.Verdict.PENDING && ch.accepted == null) { "一次不算" }
        ch.onBatch(0.02f)
        check(ch.verdict() == ProbeJudge.Verdict.ACCEPTED && ch.accepted?.id == "app:VOICE_CALL") { "兩次出聲：接受" }
        now = 10_000_000
        ch.onBatch(0f)
        check(ch.verdict() == ProbeJudge.Verdict.ACCEPTED) { "接受後永久" }
    }
    // 4. 撥出：對方端來源給 30 秒
    run {
        now = 0
        val ch = InputChain(ChainRequest(cands, incoming = false, learnedFirst = false), formats) { now }
        ch.opened(ch.nextChoice()!!)
        now = 29_999; check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "撥出 29.999 秒仍待定" }
        now = 30_000; check(ch.verdict() == ProbeJudge.Verdict.REJECTED) { "撥出 30 秒拒絕" }
    }
    // 5. 學到的方案給 90 秒；旗標只對第 0 個有效
    run {
        now = 0
        val ch = InputChain(ChainRequest(cands, incoming = true, learnedFirst = true), formats) { now }
        ch.opened(ch.nextChoice()!!)
        now = 89_999; check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "學到的方案 90 秒窗口" }
        now = 90_000; check(ch.verdict() == ProbeJudge.Verdict.REJECTED) { "90 秒到" }
        ch.skipCandidate(); val c1 = ch.nextChoice()!!; ch.opened(c1)
        val t0 = now; now = t0 + 4_000
        check(ch.verdict() == ProbeJudge.Verdict.REJECTED) { "第二個仍是一般窗口" }
    }
    // 6. 單一候選（無障礙備援）永不拒絕
    run {
        now = 0
        val one = listOf(InputCandidate(AndroidSource.VOICE_RECOGNITION, Coverage.USER))
        val ch = InputChain(ChainRequest(one, incoming = true, learnedFirst = false), formats) { now }
        val c = ch.nextChoice()!!; ch.opened(c)
        check(c.isLast) { "單一候選即最後" }
        now = 1_000_000_000L
        check(ch.verdict() == ProbeJudge.Verdict.PENDING) { "永不拒絕" }
        check(ch.describe().contains("app:VOICE_RECOGNITION")) { "describe: ${ch.describe()}" }
    }
    // 7. 開啟失敗：不呼叫 opened，繼續 nextChoice 即可走到下一格式／來源
    run {
        now = 0
        val ch = InputChain(ChainRequest(cands.take(2), incoming = true, learnedFirst = false), listOf(16000 to true, 8000 to true)) { now }
        val a = ch.nextChoice()!!; val b = ch.nextChoice()!!; val c = ch.nextChoice()!!
        check(a.candidate.source == 4 && a.rate == 16000 && b.candidate.source == 4 && b.rate == 8000 && c.candidate.source == 1) { "失敗後依序換格式再換來源" }
        check(ch.current == null && ch.verdict() == ProbeJudge.Verdict.PENDING) { "從未打開過：待定" }
    }
    // 8. 接受後永久有效：之後重開別的候選（例如暫停恢復後）也不覆寫
    run {
        now = 0
        val ch = InputChain(ChainRequest(cands, incoming = false, learnedFirst = false), formats) { now }
        ch.opened(ch.nextChoice()!!)
        ch.onBatch(0.1f); ch.onBatch(0.1f)
        check(ch.accepted?.source == AndroidSource.VOICE_CALL) { "先接受 VOICE_CALL" }
        ch.skipCandidate()                       // 換到下一個來源（MIC）並開啟
        val next = ch.nextChoice()!!
        check(next.candidate.source == AndroidSource.MIC) { "確認真的換了來源: $next" }
        ch.opened(next)
        ch.onBatch(0.1f); ch.onBatch(0.1f)
        check(ch.accepted?.source == AndroidSource.VOICE_CALL) { "已確認出聲的候選不被覆寫: ${ch.accepted}" }
    }
}

// ───────────────────────── 9. 混音管線 ─────────────────────────

class PcmSink : CallPipeline.Output {
    val data = java.io.ByteArrayOutputStream()
    var expectedPts = 0L
    var ptsErrors = 0
    var blocks = 0
    override fun onPcm(data: ByteArray, len: Int, ptsUs: Long) {
        // PTS 必須等於「此區塊之前已輸出的樣本數」對應的時間
        val exp = (this.data.size() / 2) * 1_000_000L / 48000
        if (ptsUs != exp) ptsErrors++
        this.data.write(data, 0, len)
        blocks++
    }
    fun samples(): IntArray { val b = data.toByteArray(); return IntArray(b.size / 2) { PcmConvert.s16(b, 2 * it) } }
}

fun testCallPipeline() {
    val rate = 48000
    val origin = 7_000_000_000L
    fun ptsOf(g: Long) = origin + Math.round(g * 1_000_000.0 / rate)

    // 通道 0：0～3 秒有聲、3～6 秒整段沒有資料（HAL 沒聲音就不送）、6～10 秒有聲
    // 通道 1：1～9 秒固定值
    fun a(g: Long): Int = (((g * 7) % 20000) - 10000).toInt()
    val b = 500
    val total = 10L * rate
    fun l0(g: Long): Boolean = g < 3L * rate || g >= 6L * rate
    fun l1(g: Long): Boolean = g >= 1L * rate && g < 9L * rate

    val sink = PcmSink()
    val peaks = IntArray(2)
    val pipe = CallPipeline(2, origin, rate, 800_000L, sink) { lane, _ -> peaks[lane]++ }

    val pkt = 960   // 20ms；3／6／1／9 秒的邊界都落在封包邊界上
    var n0 = 0L; var n1 = 0L
    var wallUs = origin
    val step = 20_000L
    // 封包在「樣本時間 + 40ms」後到達；deliver 把到達時間 <= wall 的封包全部送進管線
    fun deliver(wall: Long) {
        while (n0 + pkt <= total && ptsOf(n0 + pkt) + 40_000 <= wall) {
            if (l0(n0) && l0(n0 + pkt - 1)) {
                val bytes = ByteArray(pkt * 2)
                for (i in 0 until pkt) PcmConvert.put16(bytes, 2 * i, a(n0 + i))
                pipe.onFrames(0, ptsOf(n0), bytes, 0, bytes.size)
            }
            n0 += pkt
        }
        while (n1 + pkt <= total && ptsOf(n1 + pkt) + 40_000 <= wall) {
            if (l1(n1) && l1(n1 + pkt - 1)) {
                val bytes = ByteArray(pkt * 2)
                for (i in 0 until pkt) PcmConvert.put16(bytes, 2 * i, b)
                pipe.onFrames(1, ptsOf(n1), bytes, 0, bytes.size)
            }
            n1 += pkt
        }
    }
    while (wallUs < origin + 10_000_000L) {
        wallUs += step
        deliver(wallUs)
        pipe.pump(wallUs, flush = false)
    }
    // 通話結束的瞬間，最後 40ms 內的封包還在路上：結束時 helper 會把它們送完，之後才 flush
    deliver(origin + 10_000_000L + 100_000L)
    pipe.pump(origin + 10_000_000L, flush = true)

    val out = sink.samples()
    check(out.size.toLong() == total) { "輸出長度應等於通話時間 ${total}，實際 ${out.size}" }
    check(sink.ptsErrors == 0) { "輸出區塊 PTS 錯誤 ${sink.ptsErrors} 次" }
    check(pipe.outputFrames == total && pipe.outputMs == 10_000L) { "outputFrames/outputMs" }
    check(pipe.lateFramesTotal() == 0L) { "不應有晚到丟棄 ${pipe.lateFramesTotal()}" }
    var bad = 0
    var firstBad = -1L
    for (g in 0 until total) {
        // 避開通道 0 在 3 秒前後與通道 1 邊界的整包粒度（封包是整段 1024 樣本，邊界以整包判定）
        val inL0 = l0(g) && l0((g / pkt) * pkt) && l0((g / pkt) * pkt + pkt - 1)
        val inL1 = l1(g) && l1((g / pkt) * pkt) && l1((g / pkt) * pkt + pkt - 1)
        val exp = (if (inL0) a(g) else 0) + (if (inL1) b else 0)
        if (out[g.toInt()] != exp) { bad++; if (firstBad < 0) firstBad = g }
    }
    check(bad == 0) { "與期望不符的樣本 $bad 個，第一個在 $firstBad" }
    // 缺口區段（3.1～5.9 秒）只有通道 1 的固定值；0～1 秒只有通道 0
    check(out[(4 * rate)] == b) { "缺口期間只剩通道 1：${out[4 * rate]}" }
    check(out[rate / 2] == a((rate / 2).toLong()) ) { "0.5 秒只有通道 0" }
    check(peaks[0] > 0 && peaks[1] > 0) { "峰值回呼有被呼叫 ${peaks.toList()}" }
    check(pipe.stats().contains("輸出 10000ms")) { "stats: ${pipe.stats()}" }
    check(pipe.receivedFrames[1] > 0 && pipe.receivedFrames[0] > 0) { "收到樣本計數" }
}

fun testCallPipelineLateAndGuards() {
    val rate = 48000
    val origin = 1_000_000_000L
    val sink = PcmSink()
    val pipe = CallPipeline(1, origin, rate, 800_000L, sink)
    // 資料整整晚 2 秒才到：位置早於已輸出位置，必須丟棄並計數，不可把舊資料塞到錯的位置
    val bytes = ByteArray(2048) { 1 }
    pipe.pump(origin + 3_000_000L, flush = false)          // 輸出到 2.2 秒
    pipe.onFrames(0, origin + 500_000L, bytes, 0, bytes.size)
    pipe.pump(origin + 4_000_000L, flush = true)
    check(pipe.lateFramesTotal() > 0) { "晚到資料應被計數" }
    check(sink.samples().all { it == 0 }) { "晚到的資料不得出現在輸出裡" }
    // 非法通道、過短資料：忽略，不拋例外
    pipe.onFrames(5, origin, bytes, 0, bytes.size)
    pipe.onFrames(-1, origin, bytes, 0, bytes.size)
    pipe.onFrames(0, origin, bytes, 0, 1)
    check(true) { "" }
    // 原點之前的資料被修剪
    val sink2 = PcmSink()
    val pipe2 = CallPipeline(1, origin, rate, 800_000L, sink2)
    val loud = ByteArray(4096) { 0x40 }
    pipe2.onFrames(0, origin - 30_000L, loud, 0, loud.size)   // 起點在原點前 30ms（1440 樣本）
    pipe2.pump(origin + 2_000_000L, flush = true)
    val s = sink2.samples()
    check(s.size == 2 * rate) { "長度" }
    val nonZero = s.indices.filter { s[it] != 0 }
    check(nonZero.isNotEmpty() && nonZero.first() == 0 && nonZero.size == 2048 - 1440) { "原點之前的 1440 個樣本被丟棄，其餘從 0 起算：${nonZero.size}" }
    // 收到的樣本數以樣本（不是位元組）計
    val pipe3 = CallPipeline(2, origin, rate, 800_000L, PcmSink())
    pipe3.onFrames(0, origin, ByteArray(960 * 2), 0, 960 * 2)
    pipe3.onFrames(1, origin, ByteArray(480 * 2), 0, 480 * 2)
    check(pipe3.receivedFrames[0] == 960L && pipe3.receivedFrames[1] == 480L) { "收到樣本數: ${pipe3.receivedFrames.toList()}" }
}

// ───────────────────────── 10. 通道執行器（假程序／假 socket） ─────────────────────────

class FakeProc(val out: String, private val aliveChecks: Int = Int.MAX_VALUE, val exit: Int = 1) : ServerProc {
    @Volatile var destroyed = false
    private var calls = 0
    override val stdout: java.io.InputStream = java.io.ByteArrayInputStream(out.toByteArray(Charsets.UTF_8))
    override fun isAlive(): Boolean { calls++; return !destroyed && calls <= aliveChecks }
    override fun exitValue(): Int = if (destroyed || calls > aliveChecks) exit else -1
    override fun destroy() { destroyed = true }
}

class FakeConn(private val stream: java.io.InputStream) : StreamConn {
    @Volatile var closed = false
    override val input: java.io.InputStream = stream
    override fun close() { closed = true; try { stream.close() } catch (_: Exception) {} }
}

class ChunkStream(private val bytes: ByteArray, private val chunk: Int) : java.io.InputStream() {
    private var pos = 0
    override fun read(): Int = if (pos >= bytes.size) -1 else bytes[pos++].toInt() and 0xff
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (pos >= bytes.size) return -1
        val n = minOf(len, chunk, bytes.size - pos)
        System.arraycopy(bytes, pos, b, off, n); pos += n
        return n
    }
}

/** 永不結束、close() 後才回 -1 的串流（模擬還在收音的 socket）。 */
class BlockingStream : java.io.InputStream() {
    private val latch = java.util.concurrent.CountDownLatch(1)
    override fun read(): Int { latch.await(); return -1 }
    override fun read(b: ByteArray, off: Int, len: Int): Int { latch.await(); return -1 }
    override fun close() { latch.countDown() }
}

class FakeEnv(
    var proc: ServerProc?,
    var conn: StreamConn?,
    var connectFailures: Int = 0
) : LaneEnv {
    val connectNames = ArrayList<String>()
    val spawnedArgs = ArrayList<List<String>>()
    override fun spawn(args: List<String>): ServerProc? { spawnedArgs.add(args); return proc }
    override fun connect(socketName: String): StreamConn? {
        synchronized(connectNames) { connectNames.add(socketName) }
        if (connectFailures > 0) { connectFailures--; return null }
        return conn
    }
    override fun nowMs(): Long = System.currentTimeMillis()
    override fun sleep(ms: Long) { Thread.sleep(ms) }
}

class ListenerRec : LaneListener {
    class F(val lane: Int, val pts: Long, val data: ByteArray)
    val frames = java.util.Collections.synchronizedList(ArrayList<F>())
    val events = java.util.Collections.synchronizedList(ArrayList<Pair<Int, String>>())
    val logs = java.util.Collections.synchronizedList(ArrayList<String>())
    override fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int) { frames.add(F(lane, ptsUs, mono.copyOfRange(off, off + len))) }
    override fun onEvent(lane: Int, code: Int, msg: String) { events.add(code to msg) }
    override fun onLog(msg: String) { logs.add(msg) }
    fun codes() = synchronized(events) { events.map { it.first } }
}

fun stereoPacket(frames: Int, l: (Int) -> Int, r: (Int) -> Int): ByteArray {
    val b = ByteArray(frames * 4)
    for (i in 0 until frames) { PcmConvert.put16(b, 4 * i, l(i)); PcmConvert.put16(b, 4 * i + 2, r(i)) }
    return b
}

fun waitDone(r: LaneRunner, ms: Long = 5000): Boolean {
    val end = System.currentTimeMillis() + ms
    while (!r.done && System.currentTimeMillis() < end) Thread.sleep(5)
    return r.done
}

fun testLaneRunner() {
    val H = HelperProtocol
    val scid = 0x1a2b3c4d
    val spec = HelperLane(Scrcpy.SRC_VOICE_CALL)

    // 1. 正常：連線重試 3 次後成功，兩種聲道樣態，串流被切成很小的片段
    run {
        val p1 = stereoPacket(1024, { 1000 }, { 3000 })        // 左右平均 → 2000
        val p2 = stereoPacket(512, { 0 }, { 4000 })            // 左聲道全零 → 取右聲道 4000
        val cfgPkt = ByteArray(16)
        val stream = byteArrayOf(0) + deviceMeta("Pixel") + be32(Scrcpy.CODEC_RAW) +
            frame(5_000_000L, p1) + frame(5_021_333L, cfgPkt, config = true) + frame(5_042_666L, p2)
        val env = FakeEnv(FakeProc("[server] INFO: Device: Pixel\n[server] INFO: raw audio\n"), FakeConn(ChunkStream(stream, 5)), connectFailures = 3)
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 3000, connectRetryMs = 5)
        r.start()
        check(waitDone(r)) { "串流結束後執行緒應結束" }
        check(env.connectNames.size == 4 && env.connectNames.all { it == "scrcpy_1a2b3c4d" }) { "連線嘗試: ${env.connectNames}" }
        check(env.spawnedArgs.size == 1 && env.spawnedArgs[0].contains("audio_source=voice-call") && env.spawnedArgs[0].contains("scid=1a2b3c4d")) { "啟動參數: ${env.spawnedArgs}" }
        check(lis.frames.size == 2) { "config 封包不輸出；應有 2 筆，實際 ${lis.frames.size}" }
        if (lis.frames.size == 2) {
            check(lis.frames[0].pts == 5_000_000L && lis.frames[0].data.size == 2048 && PcmConvert.s16(lis.frames[0].data, 0) == 2000) { "第一包：平均 2000" }
            check(lis.frames[1].pts == 5_042_666L && lis.frames[1].data.size == 1024 && PcmConvert.s16(lis.frames[1].data, 100) == 4000) { "第二包：單聲道有聲時取另一邊（不減半）" }
        }
        check(lis.codes() == listOf(H.EV_STARTED, H.EV_CONNECTED, H.EV_FIRST_DATA, H.EV_ENDED)) { "事件序列: ${lis.codes()}" }
        check(r.packets == 2L && r.frames == 1536L) { "計數 packets=${r.packets} frames=${r.frames}" }
        check(lis.logs.any { it.contains("[L0]") && it.contains("Device: Pixel") }) { "子程序輸出被轉成日誌: ${lis.logs}" }
        check(lis.logs.any { it.contains("裝置名稱=Pixel") }) { "裝置名稱日誌" }
        check(env.proc is FakeProc && (env.proc as FakeProc).destroyed) { "結束後子程序被清理" }
        check((env.conn as FakeConn).closed) { "結束後連線被關閉" }
    }
    // 2. 無法啟動子程序
    run {
        val env = FakeEnv(null, null)
        val lis = ListenerRec()
        val r = LaneRunner(1, spec, scid, env, lis)
        r.start(); check(waitDone(r)) { "spawn 失敗應結束" }
        check(lis.codes() == listOf(H.EV_ERROR) && lis.events[0].second.contains("無法啟動")) { "事件: ${lis.events}" }
    }
    // 3. 子程序在連線前就死了：帶出最後幾行輸出與結束碼
    run {
        val env = FakeEnv(FakeProc("ERROR: Exception on thread main\nERROR: Could not create audio capture\n", aliveChecks = 2, exit = 7), null, connectFailures = 1000)
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 3000, connectRetryMs = 5)
        r.start(); check(waitDone(r)) { "子程序死亡應結束" }
        val err = lis.events.firstOrNull { it.first == H.EV_ERROR }?.second ?: ""
        check(err.contains("連線前就結束") && err.contains("exit=7") && err.contains("Could not create audio capture")) { "錯誤訊息應含結束碼與最後輸出: $err" }
        check(lis.frames.isEmpty()) { "沒有資料" }
    }
    // 4. 連線逾時（子程序還活著）
    run {
        val env = FakeEnv(FakeProc("starting\n"), null, connectFailures = 1_000_000)
        val lis = ListenerRec()
        val t0 = System.currentTimeMillis()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 250, connectRetryMs = 10)
        r.start(); check(waitDone(r)) { "逾時應結束" }
        val dt = System.currentTimeMillis() - t0
        check(lis.events.any { it.first == H.EV_ERROR && it.second.contains("連線逾時") }) { "事件: ${lis.events}" }
        check(dt in 200..2500) { "逾時時間合理 ${dt}ms" }
    }
    // 5. 伺服器停用音訊（Android 11 螢幕鎖定）
    run {
        val stream = byteArrayOf(0) + deviceMeta("Pixel") + be32(0) + frame(1, ByteArray(8))
        val env = FakeEnv(FakeProc(""), FakeConn(ChunkStream(stream, 64)))
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 1000, connectRetryMs = 5)
        r.start(); check(waitDone(r)) { "停用後應結束" }
        check(lis.codes() == listOf(H.EV_STARTED, H.EV_CONNECTED, H.EV_DISABLED) && lis.events.last().second == "capture-failed") { "事件: ${lis.events}" }
        check(lis.frames.isEmpty()) { "停用後不輸出資料" }
        check(r.endReason?.contains("停用") == true) { "endReason=${r.endReason}" }
    }
    // 6. 協定錯誤（未知 codec）
    run {
        val stream = byteArrayOf(0) + deviceMeta("Pixel") + be32(0x11223344)
        val env = FakeEnv(FakeProc(""), FakeConn(ChunkStream(stream, 64)))
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 1000, connectRetryMs = 5)
        r.start(); check(waitDone(r)) { "協定錯誤應結束" }
        check(lis.events.any { it.first == H.EV_ERROR && it.second.contains("協定錯誤") }) { "事件: ${lis.events}" }
    }
    // 7. 中途 stop()：關閉連線、結束子程序，不再發 ENDED／ERROR 事件
    run {
        val stream = byteArrayOf(0) + deviceMeta("Pixel") + be32(Scrcpy.CODEC_RAW) + frame(100L, stereoPacket(256, { 10 }, { 10 }))
        val blocking = object : java.io.InputStream() {
            private val head = java.io.ByteArrayInputStream(stream)
            private val latch = java.util.concurrent.CountDownLatch(1)
            override fun read(): Int { val v = head.read(); if (v >= 0) return v; latch.await(); return -1 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { val n = head.read(b, off, len); if (n >= 0) return n; latch.await(); return -1 }
            override fun close() { latch.countDown() }
        }
        val conn = FakeConn(blocking)
        val proc = FakeProc("")
        val env = FakeEnv(proc, conn)
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 1000, connectRetryMs = 5)
        r.start()
        val end = System.currentTimeMillis() + 3000
        while (lis.frames.isEmpty() && System.currentTimeMillis() < end) Thread.sleep(5)
        check(lis.frames.size == 1) { "應先收到一包" }
        r.stop()
        check(r.done) { "stop() 後執行緒已結束" }
        check(conn.closed && proc.destroyed) { "連線已關、子程序已結束" }
        check(!lis.codes().contains(H.EV_ENDED) && !lis.codes().contains(H.EV_ERROR)) { "主動停止不應回報結束／錯誤: ${lis.codes()}" }
        r.stop()   // 可重複呼叫
        check(r.describe().contains("已結束")) { "describe=${r.describe()}" }
    }
    // 8. 子程序輸出的日誌節流：前 25 行全留，之後只留 ERROR／WARN／Exception
    run {
        val sb = StringBuilder()
        for (i in 0 until 100) sb.append("noise line $i\n")
        sb.append("WARN: something\n")
        val stream = byteArrayOf(0) + deviceMeta("X") + be32(Scrcpy.CODEC_RAW)
        val env = FakeEnv(FakeProc(sb.toString()), FakeConn(ChunkStream(stream, 64)))
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 1000, connectRetryMs = 5)
        r.start(); check(waitDone(r)) { "結束" }
        Thread.sleep(50)
        val noise = lis.logs.count { it.contains("noise line") }
        check(noise == 25) { "前 25 行保留，實際 $noise" }
        check(lis.logs.any { it.contains("WARN: something") }) { "WARN 行保留" }
        check(r.recentLog().size <= 30) { "近期日誌上限" }
    }
    // 9. 在回呼裡呼叫 stop()：同一批讀取內的後續封包不得再交付，後續的協定錯誤也不得再回報
    run {
        val pk = stereoPacket(256, { 500 }, { 500 })
        val stream = byteArrayOf(0) + deviceMeta("P") + be32(Scrcpy.CODEC_RAW) +
            frame(1_000_000L, pk) + frame(1_005_333L, pk) + be64(1_010_666L) + be32(Int.MAX_VALUE)
        val env = FakeEnv(FakeProc(""), FakeConn(ChunkStream(stream, 1 shl 20)))
        var runner: LaneRunner? = null
        var delivered = 0
        val evs = java.util.Collections.synchronizedList(ArrayList<Int>())
        val lis = object : LaneListener {
            override fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int) { delivered++; runner?.stop() }
            override fun onEvent(lane: Int, code: Int, msg: String) { evs.add(code) }
            override fun onLog(msg: String) {}
        }
        runner = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 3000, connectRetryMs = 5)
        runner.start()
        check(waitDone(runner)) { "停止後執行緒應結束" }
        check(delivered == 1) { "stop() 之後不得再交付，實際 $delivered" }
        check(!evs.contains(H.EV_ERROR)) { "stop() 之後的協定錯誤不得回報: $evs" }
    }
    // 10. 連線逾時邊界：到期當下那一次嘗試失敗就放棄，不多試一輪（虛擬時鐘）
    run {
        class VEnv : LaneEnv {
            var t = 0L; var attempts = 0
            override fun spawn(args: List<String>): ServerProc? = FakeProc("")
            override fun connect(socketName: String): StreamConn? { attempts++; return null }
            override fun nowMs() = t
            override fun sleep(ms: Long) { t += ms }
        }
        val env = VEnv()
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 1000, connectRetryMs = 100)
        r.start(); check(waitDone(r)) { "逾時應結束" }
        check(env.attempts == 11) { "t=0,100,…,1000 共 11 次，實際 ${env.attempts}" }
        check(lis.events.any { it.first == H.EV_ERROR && it.second.contains("連線逾時") }) { "事件: ${lis.events}" }
    }
    // 11. 讀到 0 位元組不是串流結束
    run {
        class ZeroOnce(private val inner: java.io.InputStream) : java.io.InputStream() {
            private var zeroed = false
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (!zeroed) { zeroed = true; return 0 }
                return inner.read(b, off, len)
            }
        }
        val stream = byteArrayOf(0) + deviceMeta("Z") + be32(Scrcpy.CODEC_RAW) + frame(100L, stereoPacket(256, { 10 }, { 10 }))
        val env = FakeEnv(FakeProc(""), FakeConn(ZeroOnce(ChunkStream(stream, 64))))
        val lis = ListenerRec()
        val r = LaneRunner(0, spec, scid, env, lis, connectTimeoutMs = 1000, connectRetryMs = 5)
        r.start(); check(waitDone(r)) { "結束" }
        check(lis.frames.size == 1) { "0 位元組讀取後應繼續讀，實際收到 ${lis.frames.size} 包" }
    }
}

// ───────────────────────── 11. 通話附註編解碼 ─────────────────────────

fun testCallMeta() {
    val m = LinkedHashMap<String, CallMetaCodec.Meta>()
    CallMetaCodec.put(m, "CALL_a.aac", CallMetaCodec.Meta(Coverage.BOTH, "h:call"))
    CallMetaCodec.put(m, "CALL_b.aac", CallMetaCodec.Meta(Coverage.USER, "h:mic"))
    val back = CallMetaCodec.parse(CallMetaCodec.encode(m))
    check(back.size == 2 && back["CALL_a.aac"]?.coverage == Coverage.BOTH && back["CALL_b.aac"]?.plan == "h:mic") { "往返: $back" }
    check(CallMetaCodec.parse(null).isEmpty() && CallMetaCodec.parse("").isEmpty()) { "空輸入" }
    val bad = CallMetaCodec.parse("x\tNOPE\tp\n\tBOTH\tp\nonly-two\tBOTH\nok.aac\tREMOTE\tq")
    check(bad.size == 1 && bad["ok.aac"]?.coverage == Coverage.REMOTE) { "壞行被略過: $bad" }
    // 同名重放視為最新；超過上限擠掉最舊
    val big = LinkedHashMap<String, CallMetaCodec.Meta>()
    for (i in 0 until CallMetaCodec.MAX_ENTRIES + 25) CallMetaCodec.put(big, "f$i.aac", CallMetaCodec.Meta(Coverage.BOTH, "p"))
    check(big.size == CallMetaCodec.MAX_ENTRIES && !big.containsKey("f0.aac") && big.containsKey("f${CallMetaCodec.MAX_ENTRIES + 24}.aac")) { "上限 ${big.size}" }
    CallMetaCodec.put(big, "f30.aac", CallMetaCodec.Meta(Coverage.USER, "q"))
    check(big.keys.last() == "f30.aac") { "重放移到最新" }
    // 含 Tab／換行的名稱不得破壞格式
    val weird = LinkedHashMap<String, CallMetaCodec.Meta>()
    CallMetaCodec.put(weird, "a\tb\nc.aac", CallMetaCodec.Meta(Coverage.BOTH, "p\tq"))
    val w = CallMetaCodec.parse(CallMetaCodec.encode(weird))
    check(w.size == 1 && w.containsKey("a b c.aac") && w["a b c.aac"]?.plan == "p q") { "清理分隔字元: $w" }
    check(CallMetaCodec.label(Coverage.BOTH) == "雙方" && CallMetaCodec.label(Coverage.USER) == "僅本機端" &&
          CallMetaCodec.label(Coverage.REMOTE) == "僅對方" && CallMetaCodec.label(Coverage.UNKNOWN) == "") { "標籤" }

    // 改名：附註跟著新名稱走；舊名稱消失；順序保持（改名不是「重放」，但搬到新鍵視為最新）
    val r = LinkedHashMap<String, CallMetaCodec.Meta>()
    CallMetaCodec.put(r, "CALL_1.aac", CallMetaCodec.Meta(Coverage.BOTH, "h:call"))
    CallMetaCodec.put(r, "CALL_2.aac", CallMetaCodec.Meta(Coverage.USER, "h:mic"))
    check(CallMetaCodec.rename(r, "CALL_1.aac", "媽媽來電.aac")) { "改名成功回傳 true" }
    check(!r.containsKey("CALL_1.aac") && r["媽媽來電.aac"]?.coverage == Coverage.BOTH && r["媽媽來電.aac"]?.plan == "h:call") { "附註搬到新名稱: $r" }
    check(r["CALL_2.aac"]?.coverage == Coverage.USER && r.size == 2) { "其他筆不受影響: $r" }
    check(CallMetaCodec.parse(CallMetaCodec.encode(r))["媽媽來電.aac"]?.coverage == Coverage.BOTH) { "改名後可往返" }
    // 舊名稱沒有附註 → false 且不動
    val before = LinkedHashMap(r)
    check(!CallMetaCodec.rename(r, "不存在.aac", "x.aac") && r == before) { "無附註不動: $r" }
    // 新名稱已存在（過期附註）→ 被覆蓋，總數不增
    CallMetaCodec.put(r, "stale.aac", CallMetaCodec.Meta(Coverage.REMOTE, "old"))
    check(CallMetaCodec.rename(r, "CALL_2.aac", "stale.aac") && r["stale.aac"]?.coverage == Coverage.USER && !r.containsKey("CALL_2.aac")) { "覆蓋過期附註: $r" }
    // 同名（清理後相同）→ 原地不動、順序不變
    val same = LinkedHashMap<String, CallMetaCodec.Meta>()
    CallMetaCodec.put(same, "a.aac", CallMetaCodec.Meta(Coverage.BOTH, "p"))
    CallMetaCodec.put(same, "b.aac", CallMetaCodec.Meta(Coverage.USER, "q"))
    check(CallMetaCodec.rename(same, "a.aac", "a.aac") && same.keys.toList() == listOf("a.aac", "b.aac")) { "同名不變: ${same.keys}" }
    // 含分隔字元的名稱以清理後的鍵比對
    val tabbed = LinkedHashMap<String, CallMetaCodec.Meta>()
    CallMetaCodec.put(tabbed, "x\ty.aac", CallMetaCodec.Meta(Coverage.BOTH, "p"))
    check(CallMetaCodec.rename(tabbed, "x\ty.aac", "z.aac") && tabbed.containsKey("z.aac") && tabbed.size == 1) { "分隔字元鍵: $tabbed" }
    // 上限：改名不會讓總數增加
    val cap = LinkedHashMap<String, CallMetaCodec.Meta>()
    for (i in 0 until CallMetaCodec.MAX_ENTRIES) CallMetaCodec.put(cap, "g$i.aac", CallMetaCodec.Meta(Coverage.BOTH, "p"))
    check(CallMetaCodec.rename(cap, "g100.aac", "renamed.aac") && cap.size == CallMetaCodec.MAX_ENTRIES && cap.containsKey("g0.aac") && cap.containsKey("renamed.aac")) { "改名不擠掉別筆 ${cap.size}" }
    // 刪除
    check(CallMetaCodec.remove(cap, "renamed.aac") && !cap.containsKey("renamed.aac") && !CallMetaCodec.remove(cap, "renamed.aac")) { "移除附註" }
    val rm = LinkedHashMap<String, CallMetaCodec.Meta>()
    CallMetaCodec.put(rm, "x\ty.aac", CallMetaCodec.Meta(Coverage.BOTH, "p"))
    check(CallMetaCodec.remove(rm, "x\ty.aac") && rm.isEmpty()) { "含分隔字元的名稱也要能移除: $rm" }
}

fun main() {
    val tests = listOf<Pair<String, () -> Unit>>(
        "parser" to ::testParser, "pcm" to ::testPcmConvert, "aligner" to ::testAligner,
        "mixer" to ::testMixer, "e2e" to ::testEndToEnd, "planner" to ::testPlanner,
        "probe" to ::testProbe, "guard" to ::testGuard, "diag" to ::testDiag,
        "probePolicy" to ::testProbePolicy, "planLearner" to ::testPlanLearner, "inputChain" to ::testInputChain,
        "pipeline" to ::testCallPipeline, "pipelineEdge" to ::testCallPipelineLateAndGuards,
        "laneRunner" to ::testLaneRunner, "callMeta" to ::testCallMeta
    )
    for ((name, t) in tests) {
        val before = failures
        try { t() } catch (e: Throwable) { failures++; failLog.add("[$name] 例外: $e\n" + e.stackTrace.take(6).joinToString("\n")) }
        println("[$name] " + if (failures == before) "OK" else "FAIL")
    }
    failLog.forEach { println("FAIL: $it") }
    println("checks=$checks failures=$failures")
    System.exit(if (failures == 0) 0 else 1)
}
