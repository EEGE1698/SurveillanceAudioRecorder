package simrun

import com.surveillance.audio.callrec.CallRec
import com.surveillance.audio.callrec.DiagLog
import com.surveillance.audio.callrec.HelperProtocol
import com.surveillance.audio.callrec.ShizukuBridge
import com.surveillance.audio.recorder.ChunkedAudioRecorder
import simctl.Sim

/** 隨機操作壓力：同時亂丟生命週期事件、helper 事件、狀態切換、畸形封包，最後檢查不變式。 */
fun chaos(c: Checks, seed: Long) {
    val n = "chaos$seed"
    val rnd = java.util.Random(seed)
    val sdk = intArrayOf(30, 33, 30, 28, 19, 31)[(seed % 6).toInt()]
    val env = Env(n, sdk); env.create()
    env.settings.callVoipEnabled = sdk >= 33
    val epoch = System.nanoTime()
    val seedMix = seed
    val feeder = Feeder(epoch, { src, since -> ((since / 2500 + (src.hashCode().toLong() and 0xff) + seedMix) % 5) != 0L }, true)
    feeder.start()
    val states = ShizukuBridge.State.values()
    val modes = arrayOf("auto", "auto", "auto", "off")
    val plans = arrayOf("auto", "auto", "h:call", "h:mic", "h:down+mic", "zzz")
    val endAt = System.nanoTime() + 45_000_000_000L
    var ops = 0
    val counts = HashMap<Int, Int>()
    while (System.nanoTime() < endAt) {
        val op = rnd.nextInt(24)
        counts[op] = (counts[op] ?: 0) + 1
        try {
            when (op) {
                0, 1 -> env.ctl.onRinging()
                2 -> env.ctl.onRingEnd()
                3, 4, 5 -> env.ctl.onCallBegin(rnd.nextBoolean())
                6, 7 -> env.ctl.onCallEnd()
                8, 9, 10 -> {
                    val sid = Sim.activeStart?.sid ?: 1
                    val useSid = when (rnd.nextInt(4)) { 0 -> sid - 1; 1 -> sid + 1; 2 -> 0; else -> sid }
                    val code = 1 + rnd.nextInt(7)
                    val msg = arrayOf("capture-failed", "config-error", "x", "")[rnd.nextInt(4)]
                    Sim.client?.listener?.onEvent(useSid, rnd.nextInt(3), code, msg)
                }
                11 -> {
                    val sid = Sim.activeStart?.sid
                    if (sid != null && !Sim.stopCalls.contains(sid)) Sim.onStop(sid)
                    Sim.bridge?.callbacks?.onDisconnected()
                }
                12 -> Sim.shizukuState = if (rnd.nextInt(4) == 0) states[rnd.nextInt(states.size)] else ShizukuBridge.State.READY
                13 -> { Sim.bindOk = rnd.nextInt(5) != 0; Sim.bindDelayMs = longArrayOf(0, 0, 200, 1500)[rnd.nextInt(4)] }
                14 -> { val fail = rnd.nextInt(3) == 0; Sim.startHook = { _ -> if (fail) (false to "chaos") else (true to "ok") } }
                15 -> Sim.encoders.lastOrNull()?.injectFatal("chaos")
                16 -> Sim.encoderStartFails = rnd.nextInt(4) == 0
                17 -> env.rec.currentState = if (rnd.nextInt(5) == 0) ChunkedAudioRecorder.State.PAUSED else ChunkedAudioRecorder.State.RECORDING
                18 -> env.settings.callMode = modes[rnd.nextInt(modes.size)]
                19 -> env.settings.callPlanOverride = plans[rnd.nextInt(plans.size)]
                20 -> env.ctx.audio.modeValue = if (rnd.nextBoolean()) 3 else 0
                21, 22 -> {
                    val sid = Sim.activeStart?.sid ?: rnd.nextInt(5)
                    val len = intArrayOf(0, 1, 2, 3, 1920, 1920, 3840, 19200)[rnd.nextInt(8)]
                    val now = System.nanoTime() / 1000
                    val pts = when (rnd.nextInt(6)) {
                        0 -> Long.MAX_VALUE; 1 -> Long.MIN_VALUE; 2 -> 0L
                        3 -> now - rnd.nextInt(5_000_000); 4 -> now + rnd.nextInt(5_000_000); else -> now
                    }
                    val data = ByteArray(len); rnd.nextBytes(data)
                    Sim.client?.listener?.onFrames(sid, rnd.nextInt(4) - 1, pts, data)
                }
                23 -> Sim.a11yEnabled = rnd.nextBoolean()
            }
        } catch (t: Throwable) {
            c.failures.add("$n 操作 $op 在測試端丟出例外: $t")
        }
        ops++
        Thread.sleep(20L + rnd.nextInt(500))
    }
    // 收尾：把環境恢復成正常，讓排隊中的事件跑完
    Sim.bindDelayMs = 0; Sim.bindOk = true; Sim.encoderStartFails = false
    Sim.startHook = { _ -> true to "ok" }
    env.ctx.audio.modeValue = 0
    env.ctl.onCallEnd()
    c.check("$n 結束後通話狀態會歸零", env.waitUntil(15000) { !env.ctl.isCallActive }, { "info='${CallRec.callInfo}'" })
    env.sleepMs(1500)
    c.check("$n 再次確認沒有殘留通話", !env.ctl.isCallActive)
    env.ctl.release()
    c.check("$n release 後旗標清除", env.waitUntil(5000) { !CallRec.callActive && CallRec.callInfo.isEmpty() })
    env.sleepMs(800)
    feeder.stopFeeding()
    c.note("$n sdk=$sdk 操作=$ops 方案啟動=${Sim.startCalls.size} 環境切標=${Sim.recorderCalls.count { it.startsWith("begin") }} 編碼器=${Sim.encoders.size} 留下檔案=${env.files().size}")

    // ── 不變式 ──
    cleanStateChaos(c, n, env)
    // 環境錄音的切標與恢復必須成對、不重疊
    var open = false; var bad = ""
    for (e in Sim.recorderCalls.toList()) {
        if (e.startsWith("begin")) { if (open) bad = "連續兩次 begin" ; open = true }
        else { if (!open) bad = "沒有 begin 卻 end"; open = false }
    }
    c.check("$n 環境錄音切標／恢復成對", bad.isEmpty() && !open, { "bad='$bad' open=$open seq=${Sim.recorderCalls.toList()}" })
    c.check("$n 所有成功啟動的編碼器都已停止", Sim.encoders.filter { it.started }.all { it.stopped }, { Sim.encoders.map { "${it.started}/${it.stopped}" }.toString() })
    val ids = Sim.startCalls.map { it.sid }
    c.check("$n 工作階段編號遞增且不重複", ids == ids.sorted() && ids.size == ids.toSet().size, { ids.toString() })
    val dup = Sim.stopCalls.groupBy { it }.filter { it.value.size > 1 }.keys
    if (dup.isNotEmpty()) c.note("$n 同一工作階段被重複停止（無害）：$dup")
    c.check("$n 停止的都是啟動過的工作階段", Sim.stopCalls.all { it in ids }, { "stops=${Sim.stopCalls} starts=$ids" })
    fileState(c, n, env)
    // 一定有碰到各種操作
    c.check("$n 操作種類足夠", counts.size >= 20, { "kinds=${counts.size}" })
}

private fun cleanStateChaos(c: Checks, n: String, env: Env) {
    c.check("$n 通話旗標已清除", !CallRec.callActive && !com.surveillance.audio.RecordingStats.inCall && CallRec.callInfo.isEmpty(),
        { "callActive=${CallRec.callActive} inCall=${com.surveillance.audio.RecordingStats.inCall} info='${CallRec.callInfo}'" })
    c.check("$n 防當機『處理中』標記已清除", CallRec.kv(env.ctx).getString("cg_inflight", null) == null)
    val u = env.uncaught()
    c.check("$n 控制器執行緒沒有未接住的例外", u.isEmpty(), { u.joinToString { it.toString() + " @" + it.stackTrace.take(3).joinToString(">") } })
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

fun main(args: Array<String>) {
    val everything = ALL + ALL2
    val names = if (args.isEmpty()) everything.map { it.first } else args.toList()
    var failed = 0
    for (nm in names) {
        val c = Checks()
        val t0 = System.nanoTime()
        try {
            if (nm.startsWith("chaos")) chaos(c, nm.removePrefix("chaos").toLong())
            else (everything.firstOrNull { it.first == nm }?.second ?: error("未知情境 $nm"))(c)
        } catch (t: Throwable) {
            c.failures.add("$nm 腳本例外: $t\n    " + t.stackTrace.take(10).joinToString("\n    "))
        }
        val el = (System.nanoTime() - t0) / 1e9
        println((if (c.failures.isEmpty()) "PASS " else "FAIL ") + nm + "  檢查=" + c.total + "  用時=" + String.format("%.1f", el) + "s")
        for (x in c.notes) println("  note: $x")
        for (f in c.failures) println("  ✗ $f")
        if (c.failures.isNotEmpty()) {
            failed++
            println("  --- 診斷紀錄尾端 ---")
            DiagLog.snapshot().takeLast(45).forEach { println("  | $it") }
        }
        System.out.flush()
    }
    kotlin.system.exitProcess(if (failed == 0) 0 else 1)
}
