package simctl

import android.os.IBinder
import com.surveillance.audio.callrec.HelperClient
import com.surveillance.audio.callrec.HelperLane
import com.surveillance.audio.callrec.HelperProtocol
import com.surveillance.audio.callrec.ShizukuBridge
import com.surveillance.audio.encoder.AacAudioEncoder
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

/** 測試替身共用的控制與記錄中心。每個情境開始前 reset()。 */
object Sim {
    class StartCall(val sid: Int, val originUs: Long, val lanes: List<HelperLane>, val atMs: Long)

    // ── 可配置 ──
    @Volatile var shizukuState: ShizukuBridge.State = ShizukuBridge.State.READY
    @Volatile var bindOk = true
    @Volatile var bindDelayMs = 0L
    @Volatile var hello = HelperClient.Hello(HelperProtocol.PROTOCOL_VERSION, 2000, 4321, 30, "SimCo SimPhone")
    @Volatile var helloThrows: Throwable? = null
    @Volatile var installResult: Pair<Boolean, String> = true to "ok"
    /** 回傳 (成功, 訊息)。預設一律成功。 */
    @Volatile var startHook: (StartCall) -> Pair<Boolean, String> = { true to "ok" }
    @Volatile var a11yEnabled = false
    @Volatile var encoderStartFails = false
    @Volatile var encodeHook: ((AacAudioEncoder) -> Unit)? = null

    // ── 記錄 ──
    val startCalls = CopyOnWriteArrayList<StartCall>()
    val stopCalls = CopyOnWriteArrayList<Int>()
    val recorderCalls = CopyOnWriteArrayList<String>()
    val notifications = CopyOnWriteArrayList<String>()
    val encoders = CopyOnWriteArrayList<AacAudioEncoder>()
    val published = CopyOnWriteArrayList<File>()
    val ledger = java.util.concurrent.ConcurrentHashMap<String, String>()
    val ledgerEvents = CopyOnWriteArrayList<String>()
    @Volatile var bridgeCreated = 0
    @Volatile var bridgeReleased = 0
    @Volatile var bindCalls = 0
    @Volatile var client: HelperClient? = null
    @Volatile var bridge: ShizukuBridge? = null
    @Volatile var recorderState = "RECORDING"

    val dummyBinder: IBinder = java.lang.reflect.Proxy.newProxyInstance(
        IBinder::class.java.classLoader, arrayOf(IBinder::class.java)
    ) { _, m, _ -> if (m.returnType == Boolean::class.javaPrimitiveType) true else null } as IBinder

    /** 目前有效（未被停止、未被後來者取代）的工作階段。 */
    val activeStart: StartCall?
        get() {
            val last = startCalls.lastOrNull() ?: return null
            return if (stopCalls.contains(last.sid)) null else last
        }

    fun onStart(sid: Int, originUs: Long, lanes: List<HelperLane>): Pair<Boolean, String> {
        val sc = StartCall(sid, originUs, lanes, System.nanoTime() / 1_000_000L)
        val r = startHook(sc)
        if (r.first) startCalls.add(sc) else startCalls.add(sc).also { stopCalls.add(sid) }
        return r
    }

    fun onStop(sid: Int) { stopCalls.add(sid) }

    fun reset() {
        shizukuState = ShizukuBridge.State.READY
        bindOk = true; bindDelayMs = 0
        hello = HelperClient.Hello(HelperProtocol.PROTOCOL_VERSION, 2000, 4321, 30, "SimCo SimPhone")
        helloThrows = null
        installResult = true to "ok"
        startHook = { true to "ok" }
        a11yEnabled = false
        encoderStartFails = false
        encodeHook = null
        startCalls.clear(); stopCalls.clear(); recorderCalls.clear(); notifications.clear()
        encoders.clear(); published.clear(); ledger.clear(); ledgerEvents.clear()
        bridgeCreated = 0; bridgeReleased = 0; bindCalls = 0
        client = null; bridge = null
        recorderState = "RECORDING"
    }
}
