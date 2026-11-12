package simrun

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.media.AudioManager
import android.os.Build
import com.surveillance.audio.RecordingStats
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.callrec.CallController
import com.surveillance.audio.callrec.CallMeta
import com.surveillance.audio.callrec.CallMetaCodec
import com.surveillance.audio.callrec.CallRec
import com.surveillance.audio.callrec.DiagLog
import com.surveillance.audio.recorder.ChunkedAudioRecorder
import simctl.Sim
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

/** 記憶體版 SharedPreferences。 */
class MemPrefs : SharedPreferences {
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

class FakeContext(private val dir: File) : Context() {
    private val prefs = HashMap<String, MemPrefs>()
    val audio = AudioManager()
    override fun getApplicationInfo(): ApplicationInfo = ApplicationInfo().also { it.sourceDir = "/fake/base.apk" }
    override fun getFilesDir(): File = dir
    override fun getPackageName(): String = "com.surveillance.audio"
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences =
        synchronized(prefs) { prefs.getOrPut(name) { MemPrefs() } }
    override fun getSystemService(name: String): Any? = if (name == "audio") audio else null
}

/** 一個情境用的環境：假手機＋控制器。 */
class Env(val name: String, sdk: Int) {
    val dir: File = Files.createTempDirectory("simcall_").toFile()
    val ctx = FakeContext(dir)
    val rec = ChunkedAudioRecorder()
    val settings = SettingsManager(ctx)
    lateinit var ctl: CallController
    val t0 = System.nanoTime()

    init {
        Sim.reset()
        DiagLog.clear()
        Build.VERSION.SDK_INT = sdk
        RecordingStats.inCall = false
        CallRec.callActive = false
        CallRec.callInfo = ""
    }

    fun create() { ctl = CallController(ctx, rec, dir) }

    fun sec(): Double = (System.nanoTime() - t0) / 1e9
    fun meta(): Map<String, CallMetaCodec.Meta> = CallMeta.all(ctx)
    fun log(): List<String> = DiagLog.snapshot()
    fun logHas(s: String): Boolean = log().any { it.contains(s) }
    fun files(): List<File> = dir.listFiles { f -> f.name.startsWith("CALL_") }?.sortedBy { it.name } ?: emptyList()
    fun waitUntil(timeoutMs: Long, cond: () -> Boolean): Boolean {
        val end = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < end) { if (cond()) return true; Thread.sleep(20) }
        return cond()
    }
    fun sleepMs(ms: Long) = Thread.sleep(ms)
}

/** 依「來源名稱＋通話已進行時間」決定有沒有聲音。 */
typealias Audible = (source: String, sinceMs: Long) -> Boolean

/** 模擬 helper：每 20ms 對目前有效的工作階段的每條通道送一包單聲道 48kHz PCM。 */
class Feeder(
    private val epochNs: Long,
    private val audible: Audible,
    private val silentSendsZeros: Boolean = true,
    private val amp: Int = 3000
) : Thread("sim-feeder") {
    @Volatile var running = true
    /** 在這個時間點（nanoTime）之前，封包先扣住（模擬 Binder 執行緒卡住），到點後一次補送，PTS 仍是原本的擷取時間。 */
    @Volatile var holdUntilNs = 0L
    val sent = AtomicInteger(0)
    private val phase = DoubleArray(4)
    private class Pk(val sid: Int, val lane: Int, val pts: Long, val data: ByteArray)
    private val held = ArrayList<Pk>()

    override fun run() {
        var next = System.nanoTime()
        while (running) {
            val sc = Sim.activeStart
            val cl = Sim.client
            val now0 = System.nanoTime()
            if (now0 >= holdUntilNs && held.isNotEmpty() && cl != null) {
                for (pk in held) { try { cl.listener.onFrames(pk.sid, pk.lane, pk.pts, pk.data); sent.incrementAndGet() } catch (_: Throwable) {} }
                held.clear()
            }
            if (sc != null && cl != null) {
                val ptsUs = now0 / 1000
                val since = (now0 - epochNs) / 1_000_000L
                for ((i, lane) in sc.lanes.withIndex()) {
                    val loud = audible(lane.source, since)
                    if (!loud && !silentSendsZeros) continue
                    val b = ByteArray(1920)
                    if (loud) {
                        for (s in 0 until 960) {
                            val v = (Math.sin(phase[i]) * amp).toInt()
                            phase[i] += 2 * Math.PI * 440.0 / 48000.0
                            b[2 * s] = (v and 0xff).toByte(); b[2 * s + 1] = ((v shr 8) and 0xff).toByte()
                        }
                    }
                    if (now0 < holdUntilNs) { held.add(Pk(sc.sid, i, ptsUs, b)); continue }
                    try { cl.listener.onFrames(sc.sid, i, ptsUs, b); sent.incrementAndGet() } catch (_: Throwable) {}
                }
            }
            next += 20_000_000L
            val d = (next - System.nanoTime()) / 1_000_000L
            if (d > 0) try { sleep(d) } catch (_: InterruptedException) { return }
            else next = System.nanoTime()
        }
    }

    fun stopFeeding() { running = false; interrupt(); try { join(1000) } catch (_: Throwable) {} }
}

/** 計 s16le 單聲道 PCM 在 [fromMs, toMs) 的最大振幅。 */
fun peakIn(pcm: ByteArray, fromMs: Long, toMs: Long, rate: Int = 48000): Int {
    var peak = 0
    val a = (fromMs * rate / 1000).toInt() * 2
    val b = minOf(pcm.size, (toMs * rate / 1000).toInt() * 2)
    var i = maxOf(0, a)
    while (i + 1 < b) {
        val v = (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
        peak = maxOf(peak, Math.abs(v.toShort().toInt()))
        i += 2
    }
    return peak
}

class Checks {
    var total = 0
    val failures = ArrayList<String>()
    val notes = ArrayList<String>()
    fun note(s: String) { notes.add(s) }
    fun check(name: String, ok: Boolean, detail: () -> String = { "" }) {
        total++
        if (!ok) failures.add("$name ${detail()}")
    }
    fun <T> eq(name: String, expected: T, actual: T) {
        total++
        if (expected != actual) failures.add("$name：預期 <$expected>，實際 <$actual>")
    }
}

/** 連續「幾乎全零」的最長一段（毫秒）。440Hz 正弦波過零點最多連續 1 個樣本，超過幾毫秒就是掉資料。 */
fun maxQuietRunMs(pcm: ByteArray, fromMs: Long, toMs: Long, thresh: Int = 5, rate: Int = 48000): Long {
    val a = (fromMs * rate / 1000).toInt() * 2
    val b = minOf(pcm.size, (toMs * rate / 1000).toInt() * 2)
    var i = maxOf(0, a)
    var run = 0; var best = 0
    while (i + 1 < b) {
        val v = (pcm[i].toInt() and 0xff) or (pcm[i + 1].toInt() shl 8)
        if (Math.abs(v.toShort().toInt()) <= thresh) { run++; if (run > best) best = run } else run = 0
        i += 2
    }
    return best * 1000L / rate
}

fun lenMs(pcm: ByteArray, rate: Int = 48000): Long = pcm.size / 2 * 1000L / rate

fun Env.pcmAll(): ByteArray {
    val bo = java.io.ByteArrayOutputStream()
    for (e in Sim.encoders.toList()) bo.write(e.pcmBytes())
    return bo.toByteArray()
}

/** 控制器執行緒上沒被接住的例外。 */
fun Env.uncaught(): List<Throwable> {
    val f = com.surveillance.audio.callrec.CallController::class.java.getDeclaredField("h")
    f.isAccessible = true
    val h = f.get(ctl) as android.os.Handler
    return h.getLooper().uncaught.toList()
}

/** 一次通話的操作封裝：起始時刻、餵聲音、結束。 */
class Run(val env: Env) {
    var feeder: Feeder? = null
    var tBegin = 0L
    var tEnd = 0L
    fun begin(incoming: Boolean, audible: Audible, zeros: Boolean = true, amp: Int = 3000): Feeder {
        tBegin = System.nanoTime()
        val f = Feeder(tBegin, audible, zeros, amp); f.start(); feeder = f
        env.ctl.onCallBegin(incoming)
        return f
    }
    fun sleepUntilSec(sec: Double) {
        val ms = (sec * 1000).toLong() - (System.nanoTime() - tBegin) / 1_000_000L
        if (ms > 0) Thread.sleep(ms)
    }
    fun end(waitMs: Long = 4000): Boolean {
        tEnd = System.nanoTime()
        env.ctl.onCallEnd()
        val ok = env.waitUntil(waitMs) { !env.ctl.isCallActive }
        feeder?.stopFeeding()
        return ok
    }
    val durMs: Long get() = (tEnd - tBegin) / 1_000_000L
}
