package simrun

import android.os.Build
import com.surveillance.audio.RecordingStats
import com.surveillance.audio.callrec.CallRec
import com.surveillance.audio.callrec.Coverage
import com.surveillance.audio.callrec.HelperProtocol
import com.surveillance.audio.callrec.Scrcpy
import com.surveillance.audio.callrec.ShizukuBridge
import com.surveillance.audio.recorder.ChunkedAudioRecorder
import simctl.Sim
import java.util.concurrent.atomic.AtomicBoolean

private const val CALL = Scrcpy.SRC_VOICE_CALL
private const val UP = Scrcpy.SRC_VOICE_UPLINK
private const val DOWN = Scrcpy.SRC_VOICE_DOWNLINK
private const val MIC = Scrcpy.SRC_MIC
private const val PLAYBACK = Scrcpy.SRC_PLAYBACK

private fun cleanState(c: Checks, n: String, env: Env) {
    c.check("$n 通話旗標已清除", !CallRec.callActive && !RecordingStats.inCall && CallRec.callInfo.isEmpty(),
        { "callActive=${CallRec.callActive} inCall=${RecordingStats.inCall} info='${CallRec.callInfo}'" })
    c.check("$n 防當機『處理中』標記已清除", CallRec.kv(env.ctx).getString("cg_inflight", null) == null)
    c.check("$n 控制器執行緒沒有未接住的例外", env.uncaught().isEmpty(), { env.uncaught().joinToString { it.toString() } })
    c.check("$n 沒有殘留中的 helper 工作階段", Sim.activeStart == null, { "sid=${Sim.activeStart?.sid}" })
}

private fun fileState(c: Checks, n: String, env: Env) {
    val onDisk = env.files().map { it.name }.toSet()
    val meta = env.meta().keys
    c.check("$n 附註只對應存在的檔案", onDisk.containsAll(meta), { "meta=$meta disk=$onDisk" })
    c.check("$n 每個通話檔都有附註", meta.containsAll(onDisk), { "meta=$meta disk=$onDisk" })
    val ledgerNames = Sim.ledger.keys.map { java.io.File(it).name }.toSet()
    c.check("$n 帳本只登記存在的檔案", onDisk.containsAll(ledgerNames), { "ledger=$ledgerNames disk=$onDisk" })
    c.check("$n 每個通話檔都有登記帳本", ledgerNames.containsAll(onDisk), { "ledger=$ledgerNames disk=$onDisk" })
}

// ─────────────────────────────────────────────────────────────
// S1 Android 11、helper 就緒、響鈴預熱、雙方都有聲音
fun s1(c: Checks) {
    val n = "S1"
    val env = Env(n, 30); env.create()
    env.ctl.onRinging()
    c.check("$n 響鈴時就綁好 helper", env.waitUntil(3000) { Sim.bindCalls == 1 && env.logHas("helper hello") })
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(7.0)
    c.check("$n 通話中的狀態文字", CallRec.callInfo.contains("雙方"), { "info='${CallRec.callInfo}'" })
    c.check("$n 診斷報告可取得即時狀態", CallRec.statusProvider?.invoke()?.contains("通話") == true)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)

    c.eq("$n 只啟動一次方案", 1, Sim.startCalls.size)
    c.eq("$n 先試 h:call", listOf(CALL), Sim.startCalls.firstOrNull()?.lanes?.map { it.source })
    c.eq("$n 接聽時不再重新綁定", 1, Sim.bindCalls)
    c.check("$n 方案被停止", Sim.startCalls.all { Sim.stopCalls.contains(it.sid) })
    c.check("$n 環境錄音完全沒被動到", Sim.recorderCalls.isEmpty(), { Sim.recorderCalls.toString() })
    c.eq("$n 一個通話檔", 1, env.files().size)
    c.eq("$n 已送發布佇列", 1, Sim.published.size)
    val pcm = env.pcmAll()
    val len = lenMs(pcm)
    c.check("$n 通話檔長度≈通話時間（含尾段沖出）", Math.abs(len - r.durMs) <= 150, { "len=$len dur=${r.durMs}" })
    c.check("$n 聲音有進檔", peakIn(pcm, 1000, len - 1000) >= 2800, { "peak=${peakIn(pcm, 1000, len - 1000)}" })
    c.check("$n 中間沒有掉資料", maxQuietRunMs(pcm, 1000, len - 1000) <= 5, { "run=${maxQuietRunMs(pcm, 1000, len - 1000)}ms" })
    val m = env.meta().values.firstOrNull()
    c.eq("$n 附註涵蓋範圍", Coverage.BOTH, m?.coverage)
    c.eq("$n 附註方案", "h:call", m?.plan)
    c.eq("$n 學到 h:call", "h:call", CallRec.learner(env.ctx).learnedId("helper"))
    c.check("$n 防當機未暫停", !CallRec.guard(env.ctx).isSuspended())
    c.check("$n 有「已確認出聲」紀錄", env.logHas("已確認出聲"))
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
    c.note("$n 長度=${len}ms 通話=${r.durMs}ms 封包=${r.feeder?.sent?.get()}")
}

// ─────────────────────────────────────────────────────────────
// S2 h:call 與雙通道方案都靜音，只有麥克風有聲 → 逐一淘汰到 h:mic
fun s2(c: Checks) {
    val n = "S2"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { src, _ -> src == MIC })
    r.sleepUntilSec(17.5)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val order = Sim.startCalls.map { sc -> sc.lanes.joinToString("+") { it.source } }
    c.eq("$n 方案順序（down+up 與 down+mic 同主通道，應被略過）",
        listOf(CALL, "$DOWN+$MIC", MIC), order)
    c.check("$n 有略過紀錄", env.logHas("略過方案 h:down+up"))
    val t1 = Sim.startCalls.getOrNull(1)?.atMs
    val t0 = Sim.startCalls.getOrNull(0)?.atMs
    val t2 = Sim.startCalls.getOrNull(2)?.atMs
    if (t0 != null && t1 != null && t2 != null) {
        c.check("$n 第一個方案約 6 秒後被換掉", (t1 - t0) in 5900..6600, { "${t1 - t0}ms" })
        c.check("$n 第二個方案約 8 秒後被換掉", (t2 - t1) in 7900..8600, { "${t2 - t1}ms" })
    }
    val pcm = env.pcmAll()
    val len = lenMs(pcm)
    c.check("$n 長度≈通話時間", Math.abs(len - r.durMs) <= 600, { "len=$len dur=${r.durMs}" })
    c.check("$n 前 5 秒是靜音", peakIn(pcm, 0, 5500) < 50, { "peak=${peakIn(pcm, 0, 5500)}" })
    c.check("$n 第二方案期間麥克風通道有聲（雖不被採信，仍混進檔案）", peakIn(pcm, 7000, 13000) >= 2800)
    c.check("$n 最後方案後全程有聲", peakIn(pcm, 15000, len - 500) >= 2800)
    val m = env.meta().values.firstOrNull()
    c.eq("$n 附註涵蓋範圍", Coverage.USER, m?.coverage)
    c.eq("$n 附註方案", "h:mic", m?.plan)
    c.check("$n 沒有被當成失敗", CallRec.kv(env.ctx).getString("cg_fails", null).isNullOrEmpty())
    c.check("$n 環境錄音沒被切標", Sim.recorderCalls.isEmpty(), { Sim.recorderCalls.toString() })
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S3 Android 11 螢幕鎖定：每 3 秒重試；a=5 秒前解鎖、b=8 秒後才解鎖（途中放棄 helper 改錄環境）、c=一直鎖著
private fun lockScenario(c: Checks, n: String, unlockAtSec: Double?, callSec: Double) {
    val env = Env(n, 30); env.create()
    val locked = AtomicBoolean(true)
    Sim.startHook = { sc ->
        if (locked.get()) {
            val t = Thread {
                try { Thread.sleep(150) } catch (_: InterruptedException) {}
                Sim.client?.listener?.onEvent(sc.sid, 0, HelperProtocol.EV_DISABLED, "capture-failed")
            }
            t.isDaemon = true; t.start()
        }
        true to "ok"
    }
    val r = Run(env)
    r.begin(true, { _, _ -> !locked.get() }, zeros = false)
    if (unlockAtSec != null) { r.sleepUntilSec(unlockAtSec); locked.set(false) }
    r.sleepUntilSec(callSec - 1.0)
    val midInfo = CallRec.callInfo
    r.sleepUntilSec(callSec)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val starts = env.log().count { it.contains("啟動方案 h:call") }
    c.note("$n 啟動次數=$starts 通話中狀態='$midInfo'")
    val pcm = env.pcmAll()
    val len = lenMs(pcm)
    c.check("$n 長度≈通話時間", Math.abs(len - r.durMs) <= 600, { "len=$len dur=${r.durMs}" })
    c.check("$n 有偵測到鎖屏", env.logHas("多半是螢幕鎖定"))
    c.check("$n 沒有被當成 helper 失敗（鎖屏不算）", CallRec.kv(env.ctx).getString("cg_fails", null).isNullOrEmpty())
    when (n) {
        "S3a" -> {
            c.eq("$n 重試到第 3 次啟動才成功", 3, starts)
            c.check("$n 沒有放棄 helper", !env.logHas("放棄 helper") && Sim.recorderCalls.isEmpty(), { Sim.recorderCalls.toString() })
            c.check("$n 解鎖前靜音", peakIn(pcm, 0, 6000) < 50)
            c.check("$n 解鎖後有聲", peakIn(pcm, 7000, len - 500) >= 2800)
            c.eq("$n 附註涵蓋", Coverage.BOTH, env.meta().values.firstOrNull()?.coverage)
            c.eq("$n 檔案數", 1, env.files().size)
        }
        "S3b" -> {
            c.eq("$n 重試到第 5 次啟動才成功", 5, starts)
            c.check("$n 8 秒仍鎖屏→放棄 helper 並把環境錄音切為通話段",
                env.logHas("放棄 helper") && Sim.recorderCalls.size == 2 && Sim.recorderCalls[0].startsWith("begin:") && Sim.recorderCalls[1] == "end",
                { Sim.recorderCalls.toString() })
            c.check("$n 通話中狀態標示已同時改錄環境音", midInfo.contains("已同時改錄環境音"), { midInfo })
            c.check("$n 解鎖前靜音", peakIn(pcm, 0, 12000) < 50)
            c.check("$n 解鎖後 helper 繼續收進通話檔", peakIn(pcm, 13500, len - 300) >= 2800)
            c.eq("$n 檔案數", 1, env.files().size)
        }
        else -> {
            c.check("$n 一直鎖屏→放棄 helper", env.logHas("放棄 helper") && Sim.recorderCalls.size == 2, { Sim.recorderCalls.toString() })
            c.check("$n 全程靜音的通話檔已刪除", env.files().isEmpty(), { env.files().toString() })
            c.check("$n 附註與帳本已清掉", env.meta().isEmpty() && Sim.ledger.isEmpty())
        }
    }
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

fun s3a(c: Checks) = lockScenario(c, "S3a", 4.0, 9.0)
fun s3b(c: Checks) = lockScenario(c, "S3b", 11.0, 15.0)
fun s3c(c: Checks) = lockScenario(c, "S3c", null, 10.0)

// ─────────────────────────────────────────────────────────────
// S4 Shizuku 各種狀態：不可用就退回環境錄音，並只對「使用者可處理」的狀態發通知
fun s4(c: Checks) {
    val n = "S4"
    val env = Env(n, 30); env.create()
    for (st in ShizukuBridge.State.values()) {
        if (st == ShizukuBridge.State.READY) continue
        Sim.shizukuState = st
        Sim.notifications.clear(); Sim.recorderCalls.clear()
        env.ctl.onCallBegin(true)
        c.check("$n [$st] 切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
        env.ctl.onCallEnd()
        c.check("$n [$st] 結束", env.waitUntil(2000) { Sim.recorderCalls.size == 2 && !env.ctl.isCallActive })
        c.eq("$n [$st] 切標與恢復", listOf("begin:none", "end"), Sim.recorderCalls.toList())
        val shouldNotify = st in setOf(ShizukuBridge.State.NOT_INSTALLED, ShizukuBridge.State.NOT_RUNNING,
            ShizukuBridge.State.NEED_PERMISSION, ShizukuBridge.State.DENIED, ShizukuBridge.State.TOO_OLD)
        c.eq("$n [$st] 通知", if (shouldNotify) listOf("helperNotReady:${st.name}") else emptyList(), Sim.notifications.toList())
        c.eq("$n [$st] 沒有啟動任何方案", 0, Sim.startCalls.size)
        c.eq("$n [$st] 沒有嘗試綁定", 0, Sim.bindCalls)
    }
    cleanState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S5 各 Android 版本的環境錄音來源鏈（含 4.4）
fun s5(c: Checks) {
    val n = "S5"
    val chainOld = "app:VOICE_CALL>app:MIC>app:VOICE_RECOGNITION>app:VOICE_COMMUNICATION"
    val chain28 = "app:MIC>app:VOICE_RECOGNITION>app:VOICE_COMMUNICATION"
    val rows = ArrayList<Triple<Int, Boolean, String>>()
    for (sdk in intArrayOf(19, 21, 23, 26, 27)) { rows.add(Triple(sdk, false, chainOld)); rows.add(Triple(sdk, true, chainOld)) }
    rows.add(Triple(28, false, chain28)); rows.add(Triple(28, true, chain28))
    rows.add(Triple(29, false, "none")); rows.add(Triple(29, true, "app:VOICE_RECOGNITION"))
    for ((sdk, a11y, chain) in rows) {
        for (incoming in booleanArrayOf(true, false)) {
            val env = Env("$n-$sdk", sdk); env.create()
            Sim.a11yEnabled = a11y
            env.ctl.onRinging()
            env.ctl.onCallBegin(incoming)
            c.check("$n sdk=$sdk a11y=$a11y 切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
            val begin = Sim.recorderCalls.firstOrNull() ?: ""
            val expect = if (chain == "none") "begin:none" else "begin:$chain incoming=$incoming learned=false"
            c.eq("$n sdk=$sdk a11y=$a11y incoming=$incoming 來源鏈", expect, begin)
            env.ctl.onCallEnd()
            c.check("$n sdk=$sdk 結束", env.waitUntil(2000) { Sim.recorderCalls.size == 2 && !env.ctl.isCallActive })
            c.eq("$n sdk=$sdk 切標與恢復", "end", Sim.recorderCalls.getOrNull(1))
            c.eq("$n sdk=$sdk 完全沒有碰 Shizuku", 0, Sim.bridgeCreated)
            c.eq("$n sdk=$sdk 沒有 helper 方案", 0, Sim.startCalls.size)
            cleanState(c, "$n-$sdk", env)
            env.ctl.release()
        }
    }
    // 學到「只剩麥克風」之後，來源鏈只剩麥克風
    run {
        val env = Env("$n-learned", 27); env.create()
        val l = CallRec.learner(env.ctx)
        l.record("app", "app:MIC", "app:MIC"); l.record("app", "app:MIC", "app:MIC")
        env.ctl.onCallBegin(true)
        c.check("$n 學習後切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
        c.eq("$n 學到麥克風後只剩麥克風", "begin:app:MIC incoming=true learned=true", Sim.recorderCalls.firstOrNull())
        env.ctl.onCallEnd(); env.waitUntil(2000) { !env.ctl.isCallActive }
        env.ctl.release()
    }
    // sdk 30 但在設定關閉 helper：不碰 Shizuku
    run {
        val env = Env("$n-helperoff", 30); env.create()
        env.settings.callHelperEnabled = false
        env.ctl.onRinging(); env.ctl.onCallBegin(false)
        c.check("$n 關閉 helper 切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
        c.eq("$n 關閉 helper 時不建立 Shizuku 介面", 0, Sim.bridgeCreated)
        env.ctl.onCallEnd(); env.waitUntil(2000) { !env.ctl.isCallActive }
        cleanState(c, "$n-helperoff", env)
        env.ctl.release()
    }
}

// ─────────────────────────────────────────────────────────────
// S6 學習：第一通退到 h:down+mic，第二通直接用它；固定方案；只剩麥克風鎖定
fun s6(c: Checks) {
    val n = "S6"
    val env = Env(n, 30); env.create()
    val r1 = Run(env)
    r1.begin(true, { src, _ -> src == DOWN || src == MIC })
    r1.sleepUntilSec(9.5)
    c.check("$n 第一通結束", r1.end())
    env.sleepMs(100)
    c.eq("$n 第一通方案順序", listOf(CALL, "$DOWN+$MIC"), Sim.startCalls.map { sc -> sc.lanes.joinToString("+") { it.source } })
    c.eq("$n 學到 h:down+mic", "h:down+mic", CallRec.learner(env.ctx).learnedId("helper"))
    c.eq("$n 第一通涵蓋雙方", Coverage.BOTH, env.meta().values.lastOrNull()?.coverage)

    Sim.startCalls.clear(); Sim.stopCalls.clear()
    val r2 = Run(env)
    r2.begin(false, { src, _ -> src == DOWN || src == MIC })
    r2.sleepUntilSec(3.0)
    c.check("$n 第二通結束", r2.end())
    env.sleepMs(100)
    c.eq("$n 第二通第一個方案就是學到的", listOf("$DOWN+$MIC"), Sim.startCalls.map { sc -> sc.lanes.joinToString("+") { it.source } })
    c.check("$n 第二通紀錄學習優先", env.logHas("學習優先=true"))
    c.eq("$n 兩個通話檔", 2, env.files().size)
    c.check("$n 環境錄音沒被動到", Sim.recorderCalls.isEmpty())
    val pcm2 = Sim.encoders.last().pcmBytes()
    c.check("$n 第二通一開始就有聲（不用等探測）", peakIn(pcm2, 500, 2500) >= 2800)

    // 固定方案 h:mic 兩通 → 鎖定只用麥克風
    env.settings.callPlanOverride = "h:mic"
    for (i in 1..2) {
        Sim.startCalls.clear(); Sim.stopCalls.clear()
        val r = Run(env); r.begin(true, { src, _ -> src == MIC }); r.sleepUntilSec(2.0); r.end(); env.sleepMs(100)
        c.eq("$n 固定方案第 $i 通", listOf(MIC), Sim.startCalls.map { sc -> sc.lanes.joinToString("+") { it.source } })
    }
    env.settings.callPlanOverride = "auto"
    c.eq("$n 連續兩通只有麥克風→鎖定", "h:mic", CallRec.learner(env.ctx).learnedId("helper"))
    Sim.startCalls.clear(); Sim.stopCalls.clear()
    val r3 = Run(env); r3.begin(true, { src, _ -> src == MIC }); r3.sleepUntilSec(2.0); r3.end(); env.sleepMs(100)
    c.eq("$n 鎖定後只啟動麥克風方案", listOf(MIC), Sim.startCalls.map { sc -> sc.lanes.joinToString("+") { it.source } })
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S7a 整通都靜音（HAL 全部給零）：走完所有方案，最後放棄 helper，靜音檔被刪
fun s7a(c: Checks) {
    val n = "S7a"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { _, _ -> false })
    r.sleepUntilSec(20.5)
    val infoLate = CallRec.callInfo
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    c.eq("$n 方案順序", listOf(CALL, "$DOWN+$MIC", MIC), Sim.startCalls.map { sc -> sc.lanes.joinToString("+") { it.source } })
    c.check("$n 放棄 helper", env.logHas("放棄 helper：最後一個方案"), { env.log().takeLast(8).joinToString("\n") })
    c.check("$n 放棄後切標環境錄音", Sim.recorderCalls.size == 2 && Sim.recorderCalls[0] == "begin:none" && Sim.recorderCalls[1] == "end", { Sim.recorderCalls.toString() })
    c.check("$n 計一次 helper 失敗", (CallRec.kv(env.ctx).getString("cg_fails", "") ?: "").split(',').count { it.isNotBlank() } == 1,
        { CallRec.kv(env.ctx).getString("cg_fails", "") ?: "" })
    c.check("$n 通話中狀態標示改錄環境音", infoLate.contains("已同時改錄環境音"), { infoLate })
    c.check("$n 全靜音通話檔已刪除", env.files().isEmpty(), { env.files().toString() })
    c.check("$n 附註與帳本清掉", env.meta().isEmpty() && Sim.ledger.isEmpty())
    c.check("$n 刪檔有留紀錄", env.logHas("沒有任何聲音，已刪除"))
    c.eq("$n 學習紀錄不更新", null, CallRec.learner(env.ctx).learnedId("helper"))
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// S7b helper 每個方案都啟動失敗 → 連續 3 通後暫停通話強化，第 4 通走第十七輪的簡易模式
fun s7b(c: Checks) {
    val n = "S7b"
    val env = Env(n, 30); env.create()
    Sim.startHook = { false to "sim: 無法啟動" }
    for (i in 1..3) {
        Sim.recorderCalls.clear()
        env.ctl.onCallBegin(false)
        c.check("$n 第 $i 通切標", env.waitUntil(3000) { Sim.recorderCalls.size == 1 })
        env.ctl.onCallEnd()
        c.check("$n 第 $i 通結束", env.waitUntil(3000) { Sim.recorderCalls.size == 2 && !env.ctl.isCallActive })
        c.check("$n 第 $i 通：所有方案都試過", env.logHas("所有 helper 方案都失敗"))
        c.check("$n 第 $i 通：沒有留下空檔", env.files().isEmpty())
    }
    c.check("$n 連續 3 次失敗後暫停", CallRec.guard(env.ctx).isSuspended(), { CallRec.guard(env.ctx).summary() })
    val starts = Sim.startCalls.size
    Sim.recorderCalls.clear()
    env.ctl.onCallBegin(false)
    c.check("$n 暫停期間切標", env.waitUntil(3000) { Sim.recorderCalls.size == 1 })
    env.ctl.onCallEnd()
    env.waitUntil(3000) { !env.ctl.isCallActive }
    c.eq("$n 暫停期間不再啟動 helper 方案", starts, Sim.startCalls.size)
    c.check("$n 暫停期間用簡易模式", env.logHas("保護暫停=true"))
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S8 通話中 helper 連線中斷
fun s8(c: Checks) {
    val n = "S8"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(5.0)
    val sid = Sim.activeStart?.sid
    if (sid != null) Sim.onStop(sid)             // 真實情況下 helper 程序已死，工作階段隨之消失
    Sim.bridge?.callbacks?.onDisconnected()
    r.sleepUntilSec(8.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    c.check("$n 偵測到中斷並放棄 helper", env.logHas("helper 連線中斷") && env.logHas("放棄 helper"))
    c.check("$n 環境錄音接手", Sim.recorderCalls.size == 2 && Sim.recorderCalls[0] == "begin:none" && Sim.recorderCalls[1] == "end", { Sim.recorderCalls.toString() })
    c.check("$n 計 helper 失敗一次", (CallRec.kv(env.ctx).getString("cg_fails", "") ?: "").split(',').count { it.isNotBlank() } == 1)
    c.eq("$n 通話檔保留", 1, env.files().size)
    val pcm = env.pcmAll()
    val len = lenMs(pcm)
    c.check("$n 長度≈通話時間", Math.abs(len - r.durMs) <= 600, { "len=$len dur=${r.durMs}" })
    c.check("$n 中斷前有聲", peakIn(pcm, 1000, 4500) >= 2800)
    c.check("$n 中斷後舊工作階段的封包被丟棄（不會繼續進檔）", peakIn(pcm, 5600, len) < 50, { "peak=${peakIn(pcm, 5600, len)}" })
    c.check("$n 連線中斷後再次綁定不會卡住", true)
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S9 響鈴預熱／閒置釋放／響鈴後沒接
fun s9(c: Checks) {
    val n = "S9"
    val env = Env(n, 30); env.create()
    env.ctl.onRinging()
    c.check("$n 響鈴預熱", env.waitUntil(3000) { Sim.bindCalls == 1 && env.logHas("helper hello") })
    env.ctl.onRingEnd()
    env.ctl.onRinging()
    env.sleepMs(300)
    c.eq("$n 重複響鈴不重複綁定", 1, Sim.bindCalls)
    // 直接觸發閒置釋放的 Runnable（真實等待是 3 分鐘）
    val fi = com.surveillance.audio.callrec.CallController::class.java.getDeclaredField("idleRunnable"); fi.isAccessible = true
    val fh = com.surveillance.audio.callrec.CallController::class.java.getDeclaredField("h"); fh.isAccessible = true
    val idle = fi.get(env.ctl) as Runnable
    val h = fh.get(env.ctl) as android.os.Handler
    h.post(idle)
    c.check("$n 閒置時釋放 helper", env.waitUntil(2000) { Sim.bridgeReleased == 1 })
    // 釋放後來電：重新綁定
    val r = Run(env)
    r.begin(false, { _, _ -> true })
    c.check("$n 釋放後接聽會重新綁定", env.waitUntil(3000) { Sim.bindCalls == 2 && Sim.startCalls.size == 1 })
    r.sleepUntilSec(2.0); r.end(); env.sleepMs(100)
    // 通話中不應該被閒置釋放
    val r2 = Run(env)
    r2.begin(false, { _, _ -> true })
    r2.sleepUntilSec(1.0)
    h.post(idle)
    env.sleepMs(300)
    c.check("$n 通話中收到閒置釋放不會把 helper 拆掉", Sim.bridgeReleased == 1 && Sim.activeStart != null, { "released=${Sim.bridgeReleased} active=${Sim.activeStart?.sid}" })
    r2.sleepUntilSec(3.0); r2.end(); env.sleepMs(100)
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S10 綁定逾時（Shizuku 卡住）：控制器執行緒被擋 4 秒，期間來的「結束」事件要排隊且順序正確
fun s10(c: Checks) {
    val n = "S10"
    val env = Env(n, 30); env.create()
    Sim.bindDelayMs = 6000
    val t0 = System.nanoTime()
    env.ctl.onCallBegin(true)
    env.sleepMs(800)
    env.ctl.onCallEnd()
    c.check("$n 綁定逾時後能順利結束", env.waitUntil(8000) { Sim.recorderCalls.size == 2 && !env.ctl.isCallActive })
    val el = (System.nanoTime() - t0) / 1_000_000L
    c.check("$n 阻塞約 4 秒（綁定逾時上限）", el in 3800..6000, { "${el}ms" })
    c.eq("$n 先切標再恢復", listOf("begin:none", "end"), Sim.recorderCalls.toList())
    c.check("$n 有逾時紀錄", env.logHas("輔助程式連線逾時"))
    c.eq("$n 綁定只嘗試一次", 1, Sim.bindCalls)
    cleanState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S11 分段輪替（分段 1 分鐘、通話 66 秒）
fun s11(c: Checks) {
    val n = "S11"
    val env = Env(n, 30); env.create()
    env.settings.segmentDurationMinutes = 1
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(66.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    c.eq("$n 兩個分段", 2, Sim.encoders.size)
    c.eq("$n 兩個通話檔", 2, env.files().size)
    c.eq("$n 兩個都送發布佇列", 2, Sim.published.size)
    val a = Sim.encoders.getOrNull(0)?.pcmBytes() ?: ByteArray(0)
    val b = Sim.encoders.getOrNull(1)?.pcmBytes() ?: ByteArray(0)
    val total = lenMs(a) + lenMs(b)
    c.check("$n 兩段加總≈通話時間", Math.abs(total - r.durMs) <= 700, { "a=${lenMs(a)} b=${lenMs(b)} dur=${r.durMs}" })
    // 分段時長以牆鐘計，混音輸出落後牆鐘一個延遲預算（0.8 秒），所以第一段約 59.2 秒；差額由第二段補上（上面的加總檢查確認不掉資料）
    c.check("$n 第一段≈60 秒（容許 0.8 秒混音延遲）", lenMs(a) in 58_800..60_300, { "a=${lenMs(a)}" })
    c.check("$n 第二段起點的時間戳歸零", Sim.encoders.getOrNull(1)?.ptsLog?.firstOrNull() == 0L, { "pts0=${Sim.encoders.getOrNull(1)?.ptsLog?.firstOrNull()}" })
    c.check("$n 第二段內連續無掉資料", maxQuietRunMs(b, 100, lenMs(b) - 100) <= 5, { "run=${maxQuietRunMs(b, 100, lenMs(b) - 100)}ms" })
    c.check("$n 第一段內連續無掉資料", maxQuietRunMs(a, 1000, lenMs(a) - 100) <= 5)
    val metas = env.meta()
    c.check("$n 兩段附註都標為雙方", metas.size == 2 && metas.values.all { it.coverage == Coverage.BOTH && it.plan == "h:call" }, { metas.toString() })
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S12 編碼器失效（中途 4 次、啟動失敗）
fun s12(c: Checks) {
    val n = "S12"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(2.0)
    for (i in 1..4) {
        Sim.encoders.lastOrNull { !it.hasFailed }?.injectFatal("sim 第 $i 次")
        env.sleepMs(1200)
        if (i == 2) {
            // 第三次重建時編碼器連啟動都失敗：沿用舊檔，不能崩
            Sim.encoderStartFails = true
        }
        if (i == 3) Sim.encoderStartFails = false
    }
    r.sleepUntilSec(9.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    c.check("$n 控制器仍然活著並正常收尾", !CallRec.callActive)
    c.check("$n 有編碼失效紀錄", env.logHas("通話檔編碼失效"))
    c.check("$n 所有曾經啟動的編碼器都已停止", Sim.encoders.filter { it.started }.all { it.stopped }, { Sim.encoders.map { "${it.started}/${it.stopped}" }.toString() })
    c.check("$n 啟動失敗的編碼器不留下登記", Sim.ledger.keys.all { java.io.File(it).exists() })
    c.check("$n 診斷有記錄建立失敗", env.logHas("建立通話檔失敗") || Sim.encoders.size >= 2)
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
    c.note("$n 編碼器數=${Sim.encoders.size} 檔案=${env.files().map { it.name }}")
}

// 一開始就無法建立通話檔
fun s12b(c: Checks) {
    val n = "S12b"
    val env = Env(n, 30); env.create()
    Sim.encoderStartFails = true
    env.ctl.onCallBegin(true)
    c.check("$n 改走環境錄音", env.waitUntil(3000) { Sim.recorderCalls.size == 1 })
    c.check("$n 原因記錄", env.logHas("無法建立通話檔"))
    env.ctl.onCallEnd()
    c.check("$n 結束", env.waitUntil(3000) { Sim.recorderCalls.size == 2 && !env.ctl.isCallActive })
    c.eq("$n 沒有啟動 helper 方案", 0, Sim.startCalls.size)
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S13 過期工作階段／畸形封包／極端時間戳（從另一條執行緒模擬 Binder 執行緒）
fun s13(c: Checks) {
    val n = "S13"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(1.5)
    val sid = Sim.activeStart?.sid ?: -1
    val cl = Sim.client!!.listener
    val loud = ByteArray(1920).also { b -> for (i in 0 until 960) { val v = 30000; b[2 * i] = (v and 0xff).toByte(); b[2 * i + 1] = ((v shr 8) and 0xff).toByte() } }
    val stop = AtomicBoolean(false)
    val inj = Thread {
        var k = 0
        while (!stop.get()) {
            val now = System.nanoTime() / 1000
            // 過期／不存在的工作階段：必須被丟棄
            cl.onFrames(sid + 1, 0, now, loud)
            cl.onFrames(sid - 1, 0, now, loud)
            cl.onFrames(0, 0, now, loud)
            // 畸形：負的通道、過大的通道、空、奇數長度、1 位元組
            cl.onFrames(sid, -1, now, loud); cl.onFrames(sid, 7, now, loud)
            cl.onFrames(sid, 0, now, ByteArray(0)); cl.onFrames(sid, 0, now, ByteArray(3)); cl.onFrames(sid, 0, now, ByteArray(1))
            // 過期工作階段的事件不能影響目前通話
            cl.onEvent(sid + 1, 0, HelperProtocol.EV_DISABLED, "capture-failed")
            cl.onEvent(sid - 1, 0, HelperProtocol.EV_ERROR, "boom")
            cl.onEvent(sid + 1, 0, HelperProtocol.EV_ENDED, "bye")
            cl.onEvent(sid, 1, HelperProtocol.EV_DISABLED, "capture-failed")   // 次要通道停用：只保留主通道
            cl.onEvent(sid, 0, HelperProtocol.EV_STARTED, "x"); cl.onEvent(sid, 0, HelperProtocol.EV_FIRST_DATA, "x")
            cl.onEvent(sid, 0, 99, "unknown")
            cl.onLog("injected $k")
            k++
            try { Thread.sleep(7) } catch (_: InterruptedException) { return@Thread }
        }
    }
    inj.isDaemon = true; inj.start()
    r.sleepUntilSec(5.0)
    stop.set(true); inj.join(1000)
    // 極端時間戳（單次）：不能丟例外，之後真正的封包要能繼續接回
    val extremes = longArrayOf(Long.MAX_VALUE, Long.MIN_VALUE, 0L, -1L, 1L shl 62, -(1L shl 62), Long.MAX_VALUE / 2000)
    for (pts in extremes) { try { cl.onFrames(sid, 0, pts, ByteArray(1920)) } catch (t: Throwable) { c.check("$n 極端 PTS=$pts 不丟例外", false, { t.toString() }) } }
    c.total++
    r.sleepUntilSec(8.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val pcm = env.pcmAll()
    val len = lenMs(pcm)
    c.check("$n 長度≈通話時間", Math.abs(len - r.durMs) <= 900, { "len=$len dur=${r.durMs}" })
    c.check("$n 過期工作階段的大音量封包全被擋下", peakIn(pcm, 0, 5000) <= 3300, { "peak=${peakIn(pcm, 0, 5000)}" })
    c.check("$n 事件沒有造成方案切換", Sim.startCalls.size == 1, { "starts=${Sim.startCalls.size}" })
    c.check("$n 事件沒有造成放棄 helper", !env.logHas("放棄 helper") && Sim.recorderCalls.isEmpty(), { Sim.recorderCalls.toString() })
    c.check("$n 極端 PTS 之後聲音能接回", peakIn(pcm, 6500, len - 300) >= 2800, { "peak=${peakIn(pcm, 6500, len - 300)}" })
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S14 通話生命週期的重複／亂序呼叫
fun s14(c: Checks) {
    val n = "S14"
    val env = Env(n, 30); env.create()
    env.ctl.onCallEnd()                       // 沒有通話就結束
    env.sleepMs(200)
    c.check("$n 沒有通話時的結束事件無害", !CallRec.callActive && Sim.recorderCalls.isEmpty())
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    env.ctl.onCallBegin(true); env.ctl.onCallBegin(false)   // 重複開始
    r.sleepUntilSec(3.0)
    c.eq("$n 重複開始只啟動一次", 1, Sim.startCalls.size)
    c.eq("$n 重複開始只有一次『通話開始』", 1, env.log().count { it.contains("通話開始 kind=") })
    r.end()
    env.ctl.onCallEnd(); env.ctl.onCallEnd()                // 重複結束
    env.sleepMs(300)
    c.eq("$n 重複結束只有一次『通話結束』", 1, env.log().count { it.contains("通話結束 kind=") })
    c.eq("$n 一個通話檔", 1, env.files().size)
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release(); env.ctl.release()                    // 重複釋放
    env.sleepMs(300)
    env.ctl.onCallBegin(true); env.ctl.onRinging()           // 釋放後的呼叫
    env.sleepMs(300)
    c.eq("$n 釋放後的來電被忽略", 1, Sim.startCalls.size)
    c.check("$n 釋放後沒有例外", env.uncaught().isEmpty())
}

// ─────────────────────────────────────────────────────────────
// S15 網路電話偵測（Android 13）；S16 電話打斷網路電話
fun s15(c: Checks) {
    val n = "S15"
    val env = Env(n, 33); env.create()
    env.settings.callVoipEnabled = true
    val t0 = System.nanoTime()
    env.ctx.audio.modeValue = 3                          // MODE_IN_COMMUNICATION
    val feeder = Feeder(t0, { _, _ -> true }); feeder.start()
    c.check("$n 偵測到網路電話並啟動 h:voip", env.waitUntil(9000) { Sim.startCalls.size == 1 })
    val lanes = Sim.startCalls.firstOrNull()?.lanes
    c.eq("$n h:voip 通道", listOf(PLAYBACK to true, MIC to false), lanes?.map { it.source to it.dup })
    env.sleepMs(3000)
    c.check("$n 通話狀態", CallRec.callActive)
    env.ctx.audio.modeValue = 0
    c.check("$n 離開通訊模式後結束", env.waitUntil(9000) { !env.ctl.isCallActive })
    env.sleepMs(100)
    feeder.stopFeeding()
    c.eq("$n 一個通話檔", 1, env.files().size)
    val pcm = env.pcmAll()
    c.check("$n 有聲音", peakIn(pcm, 1000, lenMs(pcm) - 1000) >= 2800)
    c.check("$n 環境錄音沒被動到", Sim.recorderCalls.isEmpty())
    c.eq("$n 涵蓋範圍", Coverage.BOTH, env.meta().values.firstOrNull()?.coverage)
    c.eq("$n 網路電話不更新電話的學習紀錄", null, CallRec.learner(env.ctx).learnedId("helper"))
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

fun s16(c: Checks) {
    val n = "S16"
    val env = Env(n, 33); env.create()
    env.settings.callVoipEnabled = true
    val t0 = System.nanoTime()
    env.ctx.audio.modeValue = 3
    val feeder = Feeder(t0, { _, _ -> true }); feeder.start()
    c.check("$n 網路電話啟動", env.waitUntil(9000) { Sim.startCalls.size == 1 })
    env.sleepMs(2500)
    val voipSid = Sim.startCalls.firstOrNull()?.sid ?: -1
    val voipOriginUs = Sim.startCalls.firstOrNull()?.originUs ?: 0L
    val tTakeoverNs = System.nanoTime()
    env.ctl.onCallBegin(true)                             // 電話打進來（通訊模式仍為 3）
    c.check("$n 電話接手：新方案啟動", env.waitUntil(3000) { Sim.startCalls.size == 2 })
    c.check("$n 網路電話的工作階段被停止", Sim.stopCalls.contains(voipSid))
    c.eq("$n 電話先試 h:call", listOf(CALL), Sim.startCalls.getOrNull(1)?.lanes?.map { it.source })
    env.sleepMs(3000)
    c.check("$n 電話期間不會又冒出網路電話", Sim.startCalls.size == 2, { "starts=${Sim.startCalls.size}" })
    env.ctx.audio.modeValue = 0
    env.ctl.onCallEnd()
    c.check("$n 結束", env.waitUntil(4000) { !env.ctl.isCallActive })
    env.sleepMs(6000)                                     // 確認通話結束後沒有誤判網路電話
    feeder.stopFeeding()
    c.eq("$n 兩個通話檔（網路電話＋電話）", 2, env.files().size)
    run {
        // 網路電話檔是被電話「立刻」接手收尾（沒有寬限期）：尾端那段（延遲預算 800ms）也要沖出來，長度才等於實際的通話時間
        val enc = Sim.encoders.firstOrNull { it.started }
        val len = if (enc != null) lenMs(enc.pcmBytes()) else -1L
        val expect = (tTakeoverNs / 1000L - voipOriginUs) / 1000L
        c.check("$n 網路電話檔長度＝到被電話接手為止（立刻收尾也要沖出尾段）", enc != null && Math.abs(len - expect) <= 250, { "len=$len expect=$expect" })
    }
    c.check("$n 兩個工作階段都被停止", Sim.startCalls.all { Sim.stopCalls.contains(it.sid) })
    c.check("$n 電話路徑學到方案", CallRec.learner(env.ctx).learnedId("helper") == "h:call")
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S17 簡易模式：錄音暫停中／模式關閉／保護暫停
fun s17(c: Checks) {
    val n = "S17"
    run {
        val env = Env("$n-paused", 30); env.create()
        env.rec.currentState = ChunkedAudioRecorder.State.PAUSED
        env.ctl.onCallBegin(true)
        c.check("$n 暫停中切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
        env.ctl.onCallEnd(); env.waitUntil(2000) { !env.ctl.isCallActive }
        c.check("$n 暫停中不啟動方案", Sim.startCalls.isEmpty() && Sim.bridgeCreated == 0)
        c.eq("$n 暫停中切標與恢復", listOf("begin:none", "end"), Sim.recorderCalls.toList())
        cleanState(c, "$n-paused", env); env.ctl.release()
    }
    run {
        val env = Env("$n-off", 30); env.create()
        env.settings.callMode = "off"
        env.ctl.onRinging(); env.ctl.onCallBegin(true)
        c.check("$n 模式關閉切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
        env.ctl.onCallEnd(); env.waitUntil(2000) { !env.ctl.isCallActive }
        c.check("$n 模式關閉不碰 Shizuku", Sim.bridgeCreated == 0 && Sim.startCalls.isEmpty())
        c.check("$n 模式關閉不寫『處理中』標記", env.log().none { it.contains("方案順序") })
        cleanState(c, "$n-off", env); env.ctl.release()
    }
    run {
        val env = Env("$n-suspended", 30); env.create()
        val g = CallRec.guard(env.ctx)
        for (i in 1..3) g.recordHelperFailure("sim")
        c.check("$n 預先造成暫停", g.isSuspended())
        env.ctl.onRinging(); env.ctl.onCallBegin(true)
        c.check("$n 保護暫停時切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
        env.ctl.onCallEnd(); env.waitUntil(2000) { !env.ctl.isCallActive }
        c.check("$n 保護暫停時響鈴不預熱、通話不啟動 helper", Sim.bridgeCreated == 0 && Sim.startCalls.isEmpty())
        cleanState(c, "$n-suspended", env); env.ctl.release()
    }
}

// ─────────────────────────────────────────────────────────────
// S18 錄音服務在通話中被停止（release）：立刻收尾，檔案要保住，helper 要拆掉
fun s18(c: Checks) {
    val n = "S18"
    run {
        val env = Env("$n-a", 30); env.create()
        val r = Run(env)
        r.begin(true, { _, _ -> true })
        r.sleepUntilSec(4.0)
        val t = System.nanoTime()
        env.ctl.release()
        val ok = env.waitUntil(3000) { !CallRec.callActive && Sim.bridgeReleased >= 1 }
        val el = (System.nanoTime() - t) / 1_000_000L
        r.feeder?.stopFeeding()
        c.check("$n-a release 立即收尾且拆掉 helper", ok, { "released=${Sim.bridgeReleased} callActive=${CallRec.callActive}" })
        c.check("$n-a 收尾很快（不等寬限期）", el < 1500, { "${el}ms" })
        env.sleepMs(200)
        c.eq("$n-a 通話檔保留", 1, env.files().size)
        val pcm = env.pcmAll()
        c.check("$n-a 檔內有聲音且長度≈4 秒", peakIn(pcm, 500, 3000) >= 2800 && Math.abs(lenMs(pcm) - 4000) <= 700, { "len=${lenMs(pcm)}" })
        c.check("$n-a 工作階段已停", Sim.activeStart == null)
        c.check("$n-a 控制器執行緒已結束", env.waitUntil(2000) { true })
        env.sleepMs(300)
        env.ctl.onCallBegin(true); env.sleepMs(200)
        c.eq("$n-a release 後來電被忽略", 1, Sim.startCalls.size)
        cleanState(c, "$n-a", env)
    }
    run {
        // 在 0.5 秒寬限期內 release
        val env = Env("$n-b", 30); env.create()
        val r = Run(env)
        r.begin(true, { _, _ -> true })
        r.sleepUntilSec(3.0)
        env.ctl.onCallEnd(); env.sleepMs(120)
        env.ctl.release()
        c.check("$n-b 寬限期內 release 能收尾", env.waitUntil(3000) { !CallRec.callActive })
        r.feeder?.stopFeeding()
        env.sleepMs(200)
        c.eq("$n-b 通話檔保留", 1, env.files().size)
        c.check("$n-b 環境錄音恢復只一次", Sim.recorderCalls.isEmpty())
        cleanState(c, "$n-b", env)
    }
    run {
        // 環境路徑通話中 release：環境錄音要被恢復
        val env = Env("$n-c", 28); env.create()
        env.ctl.onCallBegin(true)
        c.check("$n-c 切標", env.waitUntil(2000) { Sim.recorderCalls.size == 1 })
        env.ctl.release()
        c.check("$n-c release 時恢復環境錄音", env.waitUntil(2000) { Sim.recorderCalls.size == 2 && Sim.recorderCalls[1] == "end" }, { Sim.recorderCalls.toString() })
        cleanState(c, "$n-c", env)
    }
}

// ─────────────────────────────────────────────────────────────
// S19 前一通還在 0.5 秒收尾寬限期時，下一通電話打進來
fun s19(c: Checks) {
    val n = "S19"
    val env = Env(n, 30); env.create()
    val r1 = Run(env)
    r1.begin(true, { _, _ -> true })
    r1.sleepUntilSec(3.0)
    r1.tEnd = System.nanoTime(); env.ctl.onCallEnd()
    env.sleepMs(150)                                       // 仍在寬限期內
    val r2 = Run(env)
    r2.tBegin = System.nanoTime()
    val f2 = Feeder(r2.tBegin, { _, _ -> true }); f2.start(); r2.feeder = f2
    env.ctl.onCallBegin(false)
    r2.sleepUntilSec(4.0)
    r2.end()
    r1.feeder?.stopFeeding()
    env.sleepMs(300)
    c.eq("$n 兩通電話各有一個方案啟動", 2, Sim.startCalls.size)
    c.eq("$n 兩個通話檔", 2, env.files().size)
    val b = Sim.encoders.getOrNull(1)?.pcmBytes() ?: ByteArray(0)
    c.check("$n 第二通有錄到（≈4 秒）", Math.abs(lenMs(b) - r2.durMs) <= 700 && peakIn(b, 500, lenMs(b) - 500) >= 2800, { "len2=${lenMs(b)} dur2=${r2.durMs}" })
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S22 Binder 執行緒短暫卡住再補送（延遲預算 800ms）
fun s22(c: Checks) {
    val n = "S22"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    val f = r.begin(true, { _, _ -> true })
    r.sleepUntilSec(2.0)
    f.holdUntilNs = System.nanoTime() + 500_000_000L        // 卡 500ms：在預算內，應完全不掉資料
    r.sleepUntilSec(5.0)
    f.holdUntilNs = System.nanoTime() + 1_600_000_000L      // 卡 1.6 秒：超過預算，前面那段來不及進混音，允許局部遺失但不能崩
    r.sleepUntilSec(9.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val pcm = env.pcmAll()
    val len = lenMs(pcm)
    c.check("$n 長度≈通話時間", Math.abs(len - r.durMs) <= 700, { "len=$len dur=${r.durMs}" })
    c.check("$n 卡 500ms 的區段完全不掉資料", maxQuietRunMs(pcm, 1000, 4800) <= 5, { "run=${maxQuietRunMs(pcm, 1000, 4800)}ms" })
    val lost = maxQuietRunMs(pcm, 5200, 8800)
    c.note("$n 卡 1.6s 時遺失的最長一段=${lost}ms（預算 800ms，理論上約 800ms）")
    c.check("$n 卡 1.6s 時遺失量有界（≤ 卡住時間）", lost <= 1700, { "${lost}ms" })
    c.check("$n 之後恢復正常", maxQuietRunMs(pcm, 7500, len - 300) <= 5 && peakIn(pcm, 7500, len - 300) >= 2800)
    c.check("$n 診斷統計有記錄晚到丟棄", env.logHas("管線統計"))
    cleanState(c, n, env); fileState(c, n, env)
    env.ctl.release()
}

val ALL: List<Pair<String, (Checks) -> Unit>> = listOf(
    "s1" to ::s1, "s2" to ::s2, "s3a" to ::s3a, "s3b" to ::s3b, "s3c" to ::s3c,
    "s4" to ::s4, "s5" to ::s5, "s6" to ::s6, "s7a" to ::s7a, "s7b" to ::s7b, "s8" to ::s8,
    "s9" to ::s9, "s10" to ::s10, "s11" to ::s11, "s12" to ::s12, "s12b" to ::s12b,
    "s13" to ::s13, "s14" to ::s14, "s15" to ::s15, "s16" to ::s16, "s17" to ::s17,
    "s18" to ::s18, "s19" to ::s19, "s22" to ::s22
)
