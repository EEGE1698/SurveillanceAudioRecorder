package com.surveillance.audio.callrec

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import com.surveillance.audio.RecordingStats
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.encoder.AacAudioEncoder
import com.surveillance.audio.recorder.ChunkedAudioRecorder
import com.surveillance.audio.storage.PublishQueue
import com.surveillance.audio.storage.RecordingLedger
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.atomic.AtomicIntegerArray

/**
 * 通話錄音的總指揮（每個錄音 session 一個，由 AudioRecorderService 建立與釋放）。
 *
 * 兩條路，由系統版本與 helper 是否可用決定：
 *
 *  A. helper 路徑（Android 11+，Shizuku 就緒）
 *     另開一條 CallPipeline → AAC 編碼 → CALL_ 檔。**環境錄音完全不動**（仍是 REC_ 分段）。
 *     先試最有可能錄到雙方的方案，沒聲音就依序換下一個（見 SourcePlanner／ProbePolicy）。
 *     只有「helper 整個失敗」才把環境錄音也切標成 CALL（並走 App 內來源鏈），確保使用者至少有東西可聽。
 *
 *  B. 環境錄音路徑（Android 10 以下，或 helper 不可用）
 *     請 ChunkedAudioRecorder 把通話期間的環境錄音切為獨立 CALL_ 分段，
 *     並在錄音迴圈內依來源鏈換音源（VOICE_CALL → MIC → …，或無障礙的 VOICE_RECOGNITION）。
 *
 * 執行緒：所有狀態只在 [thread]（HandlerThread）上改動。對外的 onXxx() 只是把工作丟進這條執行緒，
 * 可從主執行緒呼叫。helper 的封包從 Binder 執行緒進來，直接進 CallPipeline（它有自己的鎖）。
 * 每個步驟都包 try/catch Throwable：這個類別是「附加功能」，任何例外都只能降級，不能影響環境錄音。
 */
class CallController(
    context: Context,
    private val recorder: ChunkedAudioRecorder,
    private val dir: File
) : HelperClient.Listener {

    enum class Kind { TELEPHONY, VOIP }
    private enum class Route { NONE, HELPER, AMBIENT }

    private class Seg(val file: File) {
        lateinit var enc: AacAudioEncoder
    }

    private class NotReady(val state: ShizukuBridge.State?, val why: String)

    private class Call(val kind: Kind, val incoming: Boolean) {
        val id: String = UUID.randomUUID().toString().take(6)
        val beginEl: Long = SystemClock.elapsedRealtime()
        var route = Route.NONE
        var ambientStarted = false
        var ambientEnded = false
        /** 只切標、不探測（模式關閉／保護暫停／錄音暫停中）：與第十七輪行為相同。 */
        var legacy = false

        // helper 方案
        var plans: List<HelperPlan> = emptyList()
        var learnedFirst = false
        var planIdx = -1
        var rejectedKey: HelperLane? = null
        var sessionId = 0
        var planStartEl = 0L
        var accepted: HelperPlan? = null
        var lockSeen = false
        var lockRetryAt = 0L
        var lockRetries = 0
        var restarts = 0
        var abandoned = false
        var failRecorded = false
        var lastCov: Coverage? = null

        // 輸出
        var pipeline: CallPipeline? = null
        var originUs = 0L
        var seg: Seg? = null
        var segIdx = 0
        var segStartEl = 0L
        var segStartPtsUs = 0L
        var segMs = 10 * 60_000L
        var encFails = 0

        // 結束
        var ending = false
        var endUs = 0L
        var finalizeAt = 0L
    }

    private val app = context.applicationContext
    private val settings = SettingsManager(app)
    private val guard = CallRec.guard(app)
    private val learner = CallRec.learner(app)
    private val ledgerTag = "call" + UUID.randomUUID().toString().take(4)
    private val thread = HandlerThread("callrec-ctl").also { it.start() }
    private val h = Handler(thread.looper)
    private val client = HelperClient(this)

    private var bridge: ShizukuBridge? = null
    private var helperHello = false
    private var sessionCounter = 0
    private var call: Call? = null
    @Volatile private var released = false

    // Binder 執行緒會讀的欄位
    @Volatile private var activeSession = 0
    @Volatile private var pipe: CallPipeline? = null
    @Volatile private var judge: ProbeJudge? = null
    @Volatile private var framesSeen = false
    private val laneHits = AtomicIntegerArray(2)
    @Volatile private var heardAny = false
    private val anyHits = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile private var lastStatus = "（本次錄音尚無通話）"
    @Volatile private var lastInfo = ""

    // VoIP 偵測
    private var voipHits = 0
    private var voipMisses = 0
    private var voipBackoffUntil = 0L

    /** 通話狀態文字變化時呼叫（用來刷新通知）。在控制器執行緒上。 */
    @Volatile var onChanged: (() -> Unit)? = null

    val isCallActive: Boolean get() = call != null

    private val tickRunnable = Runnable { tick() }
    private val voipRunnable = Runnable { voipPoll() }
    private val idleRunnable = Runnable { if (call == null) releaseHelper("閒置") }

    init {
        CallRec.statusProvider = { status() }
        h.postDelayed(voipRunnable, VOIP_POLL_MS)
    }

    // ───────────────────────── 對外入口（任何執行緒） ─────────────────────────

    /** 來電響鈴：預先把 helper 準備好（綁定、安裝），接聽時才不會漏掉開頭。 */
    fun onRinging() = post("ringing") { handleRinging() }

    /** 響鈴結束但沒有接通（漏接、拒接）。 */
    fun onRingEnd() = post("ringEnd") { if (call == null) scheduleIdleRelease() }

    fun onCallBegin(incoming: Boolean) = post("begin") { handleCallBegin(Kind.TELEPHONY, incoming) }

    fun onCallEnd() = post("end") { handleCallEnd(Kind.TELEPHONY) }

    /** 診斷報告用的即時狀態（任何執行緒）。 */
    fun status(): String = lastStatus

    /** 錄音服務停止：收尾所有東西。 */
    fun release() {
        if (released) return
        released = true
        h.removeCallbacksAndMessages(null)
        h.post {
            try { call?.let { c -> if (!c.ending) beginEnding(c, immediate = true) else finishCall(c) } }
            catch (t: Throwable) { DiagLog.log("ctl", "release 收尾例外: $t") }
            try { releaseHelper("錄音停止") } catch (_: Throwable) {}
            if (CallRec.statusProvider != null) CallRec.statusProvider = null
            CallRec.callActive = false
            CallRec.callInfo = ""
            thread.quitSafely()
        }
    }

    private fun post(what: String, block: () -> Unit) {
        if (released) return
        h.post {
            if (released) return@post
            try { block() } catch (t: Throwable) {
                DiagLog.log("ctl", "$what 例外: $t")
                recover()
            }
        }
    }

    /** 控制器例外時的最後保底：確保環境錄音至少有標成通話。 */
    private fun recover() {
        try {
            val c = call ?: return
            if (c.kind == Kind.TELEPHONY && !c.ambientStarted) {
                c.ambientStarted = true
                c.route = Route.AMBIENT
                recorder.onCallBegin(null)
            }
        } catch (_: Throwable) {}
    }

    // ───────────────────────── 響鈴預熱／閒置釋放 ─────────────────────────

    private fun helperWanted(): Boolean =
        Build.VERSION.SDK_INT >= SourcePlanner.HELPER_MIN_SDK &&
            settings.callMode != "off" && settings.callHelperEnabled && !guard.isSuspended()

    private fun handleRinging() {
        if (call != null) return
        cancelIdleRelease()
        if (helperWanted()) {
            val nr = ensureHelper()
            DiagLog.log("ctl", "響鈴預熱：" + (nr?.why ?: "helper 就緒"))
        }
        scheduleIdleRelease()
    }

    private fun scheduleIdleRelease() {
        h.removeCallbacks(idleRunnable)
        if (!released) h.postDelayed(idleRunnable, IDLE_RELEASE_MS)
    }

    private fun cancelIdleRelease() { h.removeCallbacks(idleRunnable) }

    private fun releaseHelper(why: String) {
        val had = bridge != null && (helperHello || client.isAttached)
        helperHello = false
        client.detach()
        try { bridge?.release() } catch (_: Throwable) {}
        bridge = null
        if (had) DiagLog.log("ctl", "已釋放 helper（$why）")
    }

    // ───────────────────────── helper 就緒檢查 ─────────────────────────

    /** @return null＝就緒；否則為不能用的原因。可能阻塞數秒（綁定），只能在控制器執行緒呼叫。 */
    private fun ensureHelper(): NotReady? {
        if (Build.VERSION.SDK_INT < SourcePlanner.HELPER_MIN_SDK)
            return NotReady(ShizukuBridge.State.UNSUPPORTED, "系統版本不支援（需 Android 11 以上）")
        if (!settings.callHelperEnabled) return NotReady(null, "設定已關閉輔助程式")
        val b = bridge ?: try {
            ShizukuBridge(app).also { it.callbacks = bridgeCallbacks; bridge = it }
        } catch (t: Throwable) {
            return NotReady(ShizukuBridge.State.ERROR, "Shizuku 介面初始化失敗: $t")
        }
        val st = b.state()
        if (st != ShizukuBridge.State.READY) return NotReady(st, st.label)
        if (helperHello && client.isAttached) return null
        helperHello = false
        b.bind()
        val binder = b.awaitBinder(BIND_TIMEOUT_MS)
            ?: return NotReady(st, "輔助程式連線逾時（${b.lastError ?: "無錯誤訊息"}）")
        client.attach(binder)
        val hello = try { client.hello() } catch (t: Throwable) { return NotReady(st, "輔助程式握手失敗: $t") }
        DiagLog.log("ctl", "helper hello 協定=${hello.protocol} uid=${hello.uid} sdk=${hello.sdk} ${hello.device}")
        if (hello.protocol != HelperProtocol.PROTOCOL_VERSION) {
            // 舊版 helper 程序還活著（App 更新後）：解除綁定讓 Shizuku 重建
            releaseHelper("協定版本不符")
            return NotReady(st, "輔助程式版本不符，請再試一次")
        }
        if (hello.uid != 2000 && hello.uid != 0) return NotReady(st, "輔助程式不是以 shell 身分執行（uid=${hello.uid}）")
        val inst = try { client.install(app.applicationInfo.sourceDir) } catch (t: Throwable) { false to "例外 $t" }
        if (!inst.first) return NotReady(st, "安裝錄音元件失敗：${inst.second}")
        helperHello = true
        return null
    }

    private val bridgeCallbacks = object : ShizukuBridge.Callbacks {
        override fun onConnected(binder: IBinder) {}
        override fun onDisconnected() { h.post { onHelperLost() } }
    }

    private fun onHelperLost() {
        if (released) return
        helperHello = false
        client.detach()
        val c = call ?: return
        if (c.route == Route.HELPER && c.sessionId != 0) {
            DiagLog.log("ctl", "通話中 helper 連線中斷")
            c.sessionId = 0; activeSession = 0; judge = null
            if (!c.ending) abandon(c, "helper 連線中斷", countFailure = true)
        }
    }

    // ───────────────────────── 通話開始 ─────────────────────────

    private fun handleCallBegin(kind: Kind, incoming: Boolean) {
        val cur = call
        if (cur != null) {
            if (cur.kind == kind) return
            if (cur.kind == Kind.VOIP && kind == Kind.TELEPHONY) {
                // 電話優先：先收掉網路電話
                beginEnding(cur, immediate = true)
            } else return
        }
        cancelIdleRelease()
        val c = Call(kind, incoming)
        call = c
        laneHits.set(0, 0); laneHits.set(1, 0); anyHits.set(0)
        heardAny = false; framesSeen = false
        CallRec.callActive = true
        RecordingStats.inCall = true
        val sdk = Build.VERSION.SDK_INT
        val paused = recorder.currentState == ChunkedAudioRecorder.State.PAUSED
        val suspended = kind == Kind.TELEPHONY && guard.isSuspended()
        DiagLog.log("ctl", "通話開始 kind=$kind 來電=$incoming sdk=$sdk 模式=${settings.callMode} 暫停=$paused 保護暫停=$suspended")

        val enhanced = settings.callMode != "off" && !paused && !suspended
        if (!enhanced) {
            // 第十七輪的行為：只把環境錄音切標為 CALL，不探測、不換來源。
            if (kind == Kind.TELEPHONY) {
                c.legacy = true; c.route = Route.AMBIENT; c.ambientStarted = true
                recorder.onCallBegin(null)
            } else {
                endWithoutRecording(c); return
            }
            setInfo(c); scheduleTick(TICK_SLOW_MS)
            return
        }

        guard.enterCallSection(kind.name)

        val wantHelper = kind == Kind.VOIP || (sdk >= SourcePlanner.HELPER_MIN_SDK && settings.callHelperEnabled)
        if (wantHelper) {
            val nr = ensureHelper()
            if (nr == null) {
                val (plans, learnedFirst) = choosePlans(kind, sdk)
                if (plans.isNotEmpty()) {
                    startHelperCall(c, plans, learnedFirst)
                    return
                }
                DiagLog.log("ctl", "沒有可用的 helper 方案")
            } else {
                DiagLog.log("ctl", "helper 不可用：${nr.why}")
                if (kind == Kind.TELEPHONY) maybeNotify(nr)
            }
        }
        if (kind == Kind.TELEPHONY) {
            c.route = Route.AMBIENT
            startAmbient(c, if (sdk >= SourcePlanner.HELPER_MIN_SDK) "helper 不可用" else "此系統版本走 App 內來源鏈")
            setInfo(c); scheduleTick(TICK_SLOW_MS)
        } else {
            voipBackoffUntil = SystemClock.elapsedRealtime() + VOIP_BACKOFF_MS
            endWithoutRecording(c)
        }
    }

    private fun endWithoutRecording(c: Call) {
        call = null
        CallRec.callActive = false
        RecordingStats.inCall = false
        CallRec.callInfo = ""
        try { guard.leaveCallSection() } catch (_: Throwable) {}
        scheduleIdleRelease()
        notifyChanged()
    }

    private fun maybeNotify(nr: NotReady) {
        val st = nr.state ?: return
        when (st) {
            ShizukuBridge.State.NOT_INSTALLED, ShizukuBridge.State.NOT_RUNNING,
            ShizukuBridge.State.NEED_PERMISSION, ShizukuBridge.State.DENIED, ShizukuBridge.State.TOO_OLD ->
                try { CallNotifier.helperNotReady(app, st) } catch (_: Throwable) {}
            else -> Unit
        }
    }

    private fun choosePlans(kind: Kind, sdk: Int): Pair<List<HelperPlan>, Boolean> {
        if (kind == Kind.VOIP) return listOfNotNull(SourcePlanner.voipPlan(sdk)) to false
        val all = SourcePlanner.helperPlans(sdk)
        val ov = settings.callPlanOverride
        if (ov != "auto") {
            val fixed = all.firstOrNull { it.id == ov }
            if (fixed != null) return listOf(fixed) to false
        }
        val learned = try { learner.learnedId("helper") } catch (_: Throwable) { null }
        return SourcePlanner.orderForLearned(all, learned, SourcePlanner.HELPER_MIC_ID) { it.id }
    }

    // ───────────────────────── helper 路徑 ─────────────────────────

    private fun segmentMs(): Long = settings.segmentDurationMinutes.coerceIn(1, 24 * 60) * 60_000L

    private fun startHelperCall(c: Call, plans: List<HelperPlan>, learnedFirst: Boolean) {
        c.route = Route.HELPER
        c.plans = plans
        c.learnedFirst = learnedFirst
        c.originUs = nowUs()
        c.segMs = segmentMs()
        val p = CallPipeline(2, c.originUs, Scrcpy.SAMPLE_RATE, 800_000L, object : CallPipeline.Output {
            override fun onPcm(data: ByteArray, len: Int, ptsUs: Long) { writePcm(c, data, len, ptsUs) }
        }, onPeak = { lane, peak -> onPeak(lane, peak) })
        c.pipeline = p
        pipe = p
        c.seg = newSegment(c)
        if (c.seg == null) {
            DiagLog.log("ctl", "無法建立通話檔，改走環境錄音")
            pipe = null; c.pipeline = null
            if (c.kind == Kind.TELEPHONY) {
                c.route = Route.AMBIENT
                startAmbient(c, "無法建立通話檔")
                setInfo(c); scheduleTick(TICK_SLOW_MS)
            } else endWithoutRecording(c)
            return
        }
        DiagLog.log("ctl", "helper 路徑：方案順序=" + plans.joinToString(">") { it.id } + " 學習優先=$learnedFirst")
        advancePlan(c)
        setInfo(c)
        scheduleTick(TICK_FAST_MS)
    }

    private fun writePcm(c: Call, data: ByteArray, len: Int, ptsUs: Long) {
        val s = c.seg ?: return
        try {
            if (!s.enc.hasFailed) s.enc.encode(data, 0, len, ptsUs - c.segStartPtsUs)
        } catch (t: Throwable) {
            DiagLog.log("ctl", "編碼例外: $t")
        }
    }

    /** Binder 執行緒呼叫：每批封包的峰值。 */
    private fun onPeak(lane: Int, peak: Float) {
        framesSeen = true
        if (peak >= SOUND_PEAK) {
            if (lane in 0..1) laneHits.incrementAndGet(lane)
            if (anyHits.incrementAndGet() >= 2) heardAny = true
        }
        if (lane == 0) judge?.onSound(peak)
    }

    private fun keyOf(p: HelperPlan): HelperLane = p.lanes[0]

    private fun windowFor(c: Call, i: Int, asLast: Boolean): Long {
        val p = c.plans[i]
        val farEnd = p.coverage != Coverage.USER
        val isLast = asLast && i == c.plans.size - 1
        return ProbePolicy.windowMs(i, isLast, c.incoming, c.learnedFirst && i == 0, farEnd)
    }

    private fun advancePlan(c: Call) {
        if (c.ending) return
        stopSession(c)
        var i = c.planIdx + 1
        val rk = c.rejectedKey
        while (i < c.plans.size && rk != null && keyOf(c.plans[i]) == rk) {
            DiagLog.log("ctl", "略過方案 ${c.plans[i].id}（主通道與剛失敗的相同）")
            i++
        }
        if (i >= c.plans.size) { allPlansFailed(c); return }
        startPlan(c, i)
    }

    private fun startPlan(c: Call, i: Int) {
        val plan = c.plans[i]
        c.planIdx = i
        val sid = ++sessionCounter
        val res = try { client.start(sid, c.originUs, plan.lanes) } catch (t: Throwable) { false to "例外 $t" }
        if (!res.first) {
            DiagLog.log("ctl", "方案 ${plan.id} 啟動失敗：${res.second}")
            c.sessionId = 0; activeSession = 0; judge = null
            c.rejectedKey = keyOf(plan)
            h.post { if (!released && call === c && !c.ending) advancePlan(c) }
            return
        }
        c.sessionId = sid
        c.planStartEl = SystemClock.elapsedRealtime()
        c.lockRetryAt = 0L
        judge = ProbeJudge(windowFor(c, i, asLast = true))
        activeSession = sid
        val win = windowFor(c, i, asLast = true)
        DiagLog.log("ctl", "啟動方案 ${plan.id}（${i + 1}/${c.plans.size}）session=$sid 判定窗口=" +
            (if (win >= ProbePolicy.NEVER_MS) "不拒絕" else "${win}ms") + " 已出聲=${c.accepted?.id ?: "無"}")
        updateMeta(c)
    }

    private fun stopSession(c: Call) {
        val sid = c.sessionId
        c.sessionId = 0
        activeSession = 0
        judge = null
        if (sid != 0) try { client.stop(sid) } catch (_: Throwable) {}
    }

    private fun rejectPlan(c: Call, why: String) {
        if (c.ending || c.planIdx !in c.plans.indices) return
        val plan = c.plans[c.planIdx]
        c.rejectedKey = keyOf(plan)
        // 之前確認過出聲的就是這個方案、現在卻壞了：下一個方案要重新被判定，不能沿用舊的「已出聲」
        if (c.accepted === plan) c.accepted = null
        DiagLog.log("ctl", "方案 ${plan.id} 被捨棄：$why")
        advancePlan(c)
    }

    private fun allPlansFailed(c: Call) {
        DiagLog.log("ctl", "所有 helper 方案都失敗")
        c.sessionId = 0; activeSession = 0; judge = null
        abandon(c, "所有 helper 方案都無法啟動或沒有聲音", countFailure = true)
    }

    private fun onAccepted(c: Call) {
        val plan = c.plans.getOrNull(c.planIdx) ?: return
        c.accepted = plan
        DiagLog.log("ctl", "方案 ${plan.id} 已確認出聲（開始後 ${SystemClock.elapsedRealtime() - c.planStartEl}ms）")
        if (c.kind == Kind.TELEPHONY) try { guard.recordHelperSuccess() } catch (_: Throwable) {}
        updateMeta(c)
    }

    /**
     * 放棄 helper 路徑。電話：把環境錄音切標成 CALL（並用 App 內來源鏈），讓使用者至少有東西可聽。
     * 網路電話：不動環境錄音。helper 的通道若還在跑，繼續跑（之後出聲了照樣收進通話檔）。
     */
    private fun abandon(c: Call, reason: String, countFailure: Boolean) {
        if (c.abandoned) return
        c.abandoned = true
        DiagLog.log("ctl", "放棄 helper：$reason")
        if (c.kind != Kind.TELEPHONY) return
        if (countFailure && !c.failRecorded) {
            c.failRecorded = true
            try { guard.recordHelperFailure(reason) } catch (_: Throwable) {}
        }
        startAmbient(c, reason)
    }

    // ───────────────────────── helper 事件（Binder 執行緒進來，轉到控制器執行緒） ─────────────────────────

    override fun onFrames(sessionId: Int, lane: Int, ptsUs: Long, data: ByteArray) {
        if (sessionId != activeSession) return
        pipe?.onFrames(lane, ptsUs, data, 0, data.size)
    }

    override fun onEvent(sessionId: Int, lane: Int, code: Int, msg: String) {
        if (released) return
        h.post { try { handleEvent(sessionId, lane, code, msg) } catch (t: Throwable) { DiagLog.log("ctl", "事件處理例外: $t") } }
    }

    override fun onLog(msg: String) { DiagLog.log("helper", msg) }

    private fun handleEvent(sid: Int, lane: Int, code: Int, msg: String) {
        val c = call ?: return
        if (c.sessionId == 0 || sid != c.sessionId) return
        DiagLog.log("lane", "L$lane ${HelperProtocol.eventName(code)} $msg")
        when (code) {
            HelperProtocol.EV_DISABLED -> onLaneDisabled(c, lane, msg)
            HelperProtocol.EV_ERROR -> onLaneDown(c, lane, "錯誤 $msg")
            HelperProtocol.EV_ENDED -> onLaneDown(c, lane, "結束 $msg")
            else -> Unit
        }
    }

    private fun onLaneDisabled(c: Call, lane: Int, msg: String) {
        if (c.ending || lane != 0) return          // 次要通道停用：保留主通道，繼續錄
        if (Build.VERSION.SDK_INT == 30 && msg.contains("capture-failed")) {
            // Android 11：螢幕鎖定時 shell 拿不到音訊擷取。解鎖後就會成功，所以每 3 秒重試同一個方案。
            if (!c.lockSeen) DiagLog.log("ctl", "Android 11：擷取被拒（多半是螢幕鎖定），每 ${LOCK_RETRY_MS}ms 重試")
            c.lockSeen = true
            c.lockRetryAt = SystemClock.elapsedRealtime() + LOCK_RETRY_MS
            stopSession(c)
        } else {
            rejectPlan(c, "來源被停用（$msg）")
        }
    }

    private fun onLaneDown(c: Call, lane: Int, why: String) {
        if (c.ending || lane != 0 || c.lockRetryAt != 0L) return
        if (c.restarts < MAX_RESTARTS) {
            c.restarts++
            DiagLog.log("ctl", "主通道中斷（$why），重啟同一方案（第 ${c.restarts} 次）")
            stopSession(c)
            startPlan(c, c.planIdx)
        } else {
            rejectPlan(c, "主通道反覆中斷（$why）")
        }
    }

    // ───────────────────────── 計時：混音推進、判定、重試、分段 ─────────────────────────

    private fun scheduleTick(ms: Long) {
        h.removeCallbacks(tickRunnable)
        if (!released) h.postDelayed(tickRunnable, ms)
    }

    private fun tick() {
        val c = call ?: return
        try { tickCall(c) } catch (t: Throwable) {
            DiagLog.log("ctl", "tick 例外: $t")
            recover()
        }
        if (call === c) scheduleTick(if (c.pipeline != null) TICK_FAST_MS else TICK_SLOW_MS)
    }

    private fun tickCall(c: Call) {
        val el = SystemClock.elapsedRealtime()
        if (c.ending) {
            if (el >= c.finalizeAt) finishCall(c) else c.pipeline?.pump(nowUs(), false)
            return
        }
        c.pipeline?.pump(nowUs(), false)

        if (c.route == Route.HELPER) {
            // 1. 判定目前方案有沒有出聲
            val j = judge
            if (c.sessionId != 0 && j != null && c.accepted == null && c.lockRetryAt == 0L) {
                when (j.verdict(el - c.planStartEl)) {
                    ProbeJudge.Verdict.ACCEPTED -> onAccepted(c)
                    ProbeJudge.Verdict.REJECTED -> rejectPlan(c, "判定窗口內沒有聲音")
                    ProbeJudge.Verdict.PENDING -> Unit
                }
            }
            // 2. Android 11 鎖屏重試
            if (c.lockRetryAt != 0L && el >= c.lockRetryAt && !c.ending) {
                c.lockRetryAt = 0L
                if (++c.lockRetries > MAX_LOCK_RETRIES) rejectPlan(c, "螢幕鎖定超過重試上限")
                else { stopSession(c); startPlan(c, c.planIdx) }
            }
            // 3. 放棄條件
            if (!c.abandoned && c.accepted == null) {
                if (c.lockSeen && !framesSeen && el - c.beginEl >= LOCK_ABANDON_MS) {
                    abandon(c, "Android 11 螢幕鎖定中，暫時無法擷取通話音訊", countFailure = false)
                } else if (c.sessionId != 0 && c.lockRetryAt == 0L && c.planIdx == c.plans.size - 1 &&
                    el - c.planStartEl >= windowFor(c, c.planIdx, asLast = false)) {
                    abandon(c, "最後一個方案「${c.plans[c.planIdx].id}」仍沒有聲音", countFailure = c.kind == Kind.TELEPHONY && !c.lockSeen)
                }
            }
            // 4. 分段輪替
            if (c.seg != null && el - c.segStartEl >= c.segMs) rotate(c)
            // 5. 涵蓋範圍可能隨實際出聲的通道改變
            updateMeta(c)
        }
        setInfo(c)
    }

    // ───────────────────────── 通話檔 ─────────────────────────

    private fun callBitrate(): Int = settings.callBitrate.coerceIn(16_000, 192_000)

    private fun newSegment(c: Call): Seg? {
        return try {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
            val f = File(dir, "CALL_${ts}_${c.id}_${c.segIdx}.aac")
            val s = Seg(f)
            s.enc = AacAudioEncoder(
                sampleRate = Scrcpy.SAMPLE_RATE,
                bitrate = callBitrate(),
                isMono = true,
                outputFile = f,
                onAacFrameReady = null,
                onFatal = { reason -> h.post { if (!released) onSegFatal(c, s, reason) } }
            )
            s.enc.start()
            c.segIdx++
            c.segStartEl = SystemClock.elapsedRealtime()
            c.segStartPtsUs = c.pipeline?.let { it.outputFrames * 1_000_000L / Scrcpy.SAMPLE_RATE } ?: 0L
            try { RecordingLedger.markRecording(app, f.absolutePath, ledgerTag) } catch (_: Throwable) {}
            CallMeta.put(app, f.name, coverageOf(c), c.accepted?.id ?: "")
            DiagLog.log("ctl", "通話檔 ${f.name}")
            s
        } catch (t: Throwable) {
            DiagLog.log("ctl", "建立通話檔失敗: $t")
            null
        }
    }

    private fun rotate(c: Call) {
        val old = c.seg
        val ns = newSegment(c)
        if (ns == null) { c.segStartEl = SystemClock.elapsedRealtime(); return }   // 沿用舊檔，下個分段時長再試
        c.seg = ns
        if (old != null) closeSeg(old)
    }

    private fun onSegFatal(c: Call, s: Seg, reason: String) {
        if (call !== c || c.seg !== s) return
        DiagLog.log("ctl", "通話檔編碼失效: $reason")
        c.encFails++
        if (c.encFails <= 3 && !c.ending) rotate(c)
        else { c.seg = null; closeSeg(s) }
    }

    /** 關閉一個通話檔。整通電話都沒有出過聲就刪掉：一個全零的檔案只會讓人誤以為有錄到。 */
    private fun closeSeg(s: Seg) {
        if (!heardAny) {
            try { s.enc.stop() } catch (_: Throwable) {}
            try { s.file.delete() } catch (_: Throwable) {}
            try { RecordingLedger.forget(app, s.file.absolutePath) } catch (_: Throwable) {}
            try { CallMeta.remove(app, s.file.name) } catch (_: Throwable) {}
            DiagLog.log("ctl", "通話檔 ${s.file.name} 沒有任何聲音，已刪除")
            return
        }
        PublishQueue.submitStopThenClose(app, s.enc, s.file)
    }

    private fun coverageOf(c: Call): Coverage {
        val p = c.accepted ?: return Coverage.UNKNOWN
        return when (p.id) {
            "h:call" -> Coverage.BOTH
            SourcePlanner.HELPER_MIC_ID -> Coverage.USER
            else -> {
                val a = laneHits.get(0) >= 2
                val b = laneHits.get(1) >= 2
                when {
                    a && b -> Coverage.BOTH
                    a -> Coverage.REMOTE
                    b -> Coverage.USER
                    else -> Coverage.UNKNOWN
                }
            }
        }
    }

    private fun updateMeta(c: Call) {
        val s = c.seg ?: return
        val cov = coverageOf(c)
        if (cov == c.lastCov) return
        c.lastCov = cov
        CallMeta.put(app, s.file.name, cov, c.accepted?.id ?: "")
    }

    // ───────────────────────── 環境錄音（App 內來源鏈／只切標） ─────────────────────────

    private fun startAmbient(c: Call, reason: String) {
        if (c.ambientStarted) return
        c.ambientStarted = true
        val req = buildChainRequest(c)
        DiagLog.log("ctl", "環境錄音切為通話段：" +
            (req?.candidates?.joinToString(">") { it.id } ?: "（無來源鏈，只切標）") + "；原因：$reason")
        try { recorder.onCallBegin(req) } catch (t: Throwable) { DiagLog.log("ctl", "切標失敗: $t") }
    }

    private fun buildChainRequest(c: Call): ChainRequest? {
        val sdk = Build.VERSION.SDK_INT
        val a11y = try { CallAccessibility.isEnabled(app) } catch (_: Throwable) { false }
        val cands = SourcePlanner.appChain(sdk, a11y)
        if (cands.isEmpty()) return null
        val learned = try { learner.learnedId("app") } catch (_: Throwable) { null }
        val (ordered, lf) = SourcePlanner.orderForLearned(cands, learned, SourcePlanner.APP_MIC_ID) { it.id }
        return ChainRequest(ordered, c.incoming, lf)
    }

    // ───────────────────────── 通話結束 ─────────────────────────

    private fun handleCallEnd(kind: Kind) {
        val c = call ?: return
        if (c.kind != kind) return
        beginEnding(c, immediate = false)
    }

    /**
     * 通話結束。環境錄音那邊立刻恢復；helper 這邊要多等約 0.5 秒，
     * 讓還在途中的封包（擷取 → Binder → 這裡）進來，才沖出最後一段、停止通道。
     */
    private fun beginEnding(c: Call, immediate: Boolean) {
        if (c.ending) { if (immediate) finishCall(c); return }
        c.ending = true
        c.endUs = nowUs()
        DiagLog.log("ctl", "通話結束 kind=${c.kind} 時長=${(SystemClock.elapsedRealtime() - c.beginEl) / 1000}s 方案=${c.accepted?.id ?: "無"}")
        if (c.ambientStarted && !c.ambientEnded) {
            c.ambientEnded = true
            try { recorder.onCallEnd() } catch (t: Throwable) { DiagLog.log("ctl", "恢復環境分段失敗: $t") }
        }
        if (c.pipeline == null || immediate) { finishCall(c); return }
        c.finalizeAt = SystemClock.elapsedRealtime() + END_GRACE_MS
        setInfo(c)
        scheduleTick(TICK_FAST_MS)
    }

    private fun finishCall(c: Call) {
        if (call !== c) return
        try {
            c.pipeline?.let { p ->
                try { p.pump(c.endUs, true) } catch (t: Throwable) { DiagLog.log("ctl", "沖出尾段例外: $t") }
                DiagLog.log("ctl", "管線統計：" + p.stats())
            }
        } catch (_: Throwable) {}
        stopSession(c)
        pipe = null
        try {
            c.seg?.let { updateMeta(c); closeSeg(it) }
            c.seg = null
        } catch (t: Throwable) { DiagLog.log("ctl", "關閉通話檔例外: $t") }
        if (c.kind == Kind.TELEPHONY) {
            try {
                if (c.accepted != null) {
                    learner.record("helper", c.accepted?.id, SourcePlanner.HELPER_MIC_ID)
                    DiagLog.log("ctl", "學習紀錄：" + learner.summary())
                }
            } catch (_: Throwable) {}
        }
        call = null
        CallRec.callActive = false
        RecordingStats.inCall = false
        CallRec.callInfo = ""
        lastInfo = ""
        try { guard.leaveCallSection() } catch (_: Throwable) {}
        lastStatus = "上一通：${c.kind} 路徑=${c.route} 方案=${c.accepted?.id ?: "無"} 放棄helper=${c.abandoned} " +
            "涵蓋=${CallMetaCodec.label(coverageOf(c)).ifEmpty { "未知" }}"
        notifyChanged()
        if (!released) scheduleIdleRelease()
    }

    // ───────────────────────── 狀態文字 ─────────────────────────

    private fun infoFor(c: Call): String {
        if (c.ending) return "通話結束，收尾中"
        val base = when (c.route) {
            Route.HELPER -> {
                val p = c.accepted
                when {
                    p != null -> "通話錄音中 · " + CallMetaCodec.label(coverageOf(c)).ifEmpty { "已收到聲音" }
                    c.lockSeen && !framesSeen -> "通話中 · 請解鎖螢幕才能錄到雙方"
                    c.planIdx >= 0 -> "通話中 · 偵測錄音來源（${c.planIdx + 1}/${c.plans.size}）"
                    else -> "通話中"
                }
            }
            Route.AMBIENT -> if (c.legacy) "通話中 · 環境錄音" else "通話中 · 環境錄音（嘗試通話音源）"
            Route.NONE -> "通話中"
        }
        return if (c.route == Route.HELPER && c.abandoned) "$base（已同時改錄環境音）" else base
    }

    private var lastStatusAt = 0L

    private fun setInfo(c: Call) {
        val info = infoFor(c)
        val el = SystemClock.elapsedRealtime()
        if (el - lastStatusAt >= 1000L) { lastStatusAt = el; buildStatus(c) }
        if (info != lastInfo) {
            lastInfo = info
            CallRec.callInfo = info
            notifyChanged()
        }
    }

    private fun notifyChanged() { try { onChanged?.invoke() } catch (_: Throwable) {} }

    private fun buildStatus(c: Call) {
        val el = SystemClock.elapsedRealtime()
        val sb = StringBuilder()
        sb.append("通話 kind=").append(c.kind).append(" 來電=").append(c.incoming)
            .append(" 路徑=").append(c.route).append(" 已 ").append((el - c.beginEl) / 1000).append("s\n")
        if (c.route == Route.HELPER) {
            sb.append("方案順序=").append(c.plans.joinToString(">") { it.id })
                .append(" 目前=").append(c.plans.getOrNull(c.planIdx)?.id ?: "無")
                .append(" session=").append(c.sessionId)
                .append(" 已出聲=").append(c.accepted?.id ?: "無")
                .append(" 放棄helper=").append(c.abandoned)
                .append(" 重啟=").append(c.restarts)
                .append(" 鎖屏重試=").append(c.lockRetries).append('\n')
            sb.append("通道出聲次數 L0=").append(laneHits.get(0)).append(" L1=").append(laneHits.get(1))
                .append(" 收到封包=").append(framesSeen).append('\n')
            c.pipeline?.let { sb.append(it.stats()).append('\n') }
            c.seg?.let { sb.append("通話檔 ").append(it.file.name).append('\n') }
        }
        lastStatus = sb.toString().trimEnd()
    }

    // ───────────────────────── 網路電話偵測（實驗性） ─────────────────────────

    private fun voipWanted(): Boolean =
        Build.VERSION.SDK_INT >= SourcePlanner.PLAYBACK_MIN_SDK &&
            settings.callVoipEnabled && settings.callMode != "off" && settings.callHelperEnabled

    private fun voipPoll() {
        if (released) return
        try {
            if (voipWanted()) {
                val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                val inVoip = am != null && am.mode == AudioManager.MODE_IN_COMMUNICATION
                val c = call
                val paused = recorder.currentState == ChunkedAudioRecorder.State.PAUSED
                if (c == null) {
                    if (inVoip && !paused && SystemClock.elapsedRealtime() >= voipBackoffUntil) {
                        if (++voipHits >= 2) { voipHits = 0; handleCallBegin(Kind.VOIP, false) }
                    } else voipHits = 0
                } else if (c.kind == Kind.VOIP) {
                    if (!inVoip) { if (++voipMisses >= 2) { voipMisses = 0; handleCallEnd(Kind.VOIP) } }
                    else voipMisses = 0
                } else { voipHits = 0 }
            } else { voipHits = 0; voipMisses = 0 }
        } catch (t: Throwable) {
            DiagLog.log("ctl", "網路電話偵測例外: $t")
        }
        if (!released) h.postDelayed(voipRunnable, VOIP_POLL_MS)
    }

    private fun nowUs(): Long = System.nanoTime() / 1000L

    companion object {
        private const val TICK_FAST_MS = 100L
        private const val TICK_SLOW_MS = 1000L
        private const val BIND_TIMEOUT_MS = 4000L
        private const val IDLE_RELEASE_MS = 3 * 60_000L
        private const val END_GRACE_MS = 500L
        private const val LOCK_RETRY_MS = 3000L
        private const val MAX_LOCK_RETRIES = 60
        private const val LOCK_ABANDON_MS = 8000L
        private const val MAX_RESTARTS = 2
        private const val VOIP_POLL_MS = 2000L
        private const val VOIP_BACKOFF_MS = 60_000L
        /** 與 ProbeJudge 同一個「有聲音」門檻（4/32768）。 */
        private const val SOUND_PEAK = 4f / 32768f
    }
}
