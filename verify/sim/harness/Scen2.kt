package simrun

import android.os.Build
import com.surveillance.audio.RecordingStats
import com.surveillance.audio.callrec.CallController
import com.surveillance.audio.callrec.CallRec
import com.surveillance.audio.callrec.Coverage
import com.surveillance.audio.callrec.HelperProtocol
import com.surveillance.audio.callrec.Scrcpy
import simctl.Sim
import java.util.concurrent.atomic.AtomicBoolean

/*
 * 第二十輪新增情境（模擬 A）。每個情境都對應稽核或上一輪變異檢查發現的具體缺口：
 *   S3d  鎖屏放棄條件：資料有進來（只是靜音）就不能當成「鎖屏所以收不到」而放棄
 *   S20  主通道重啟上限 2 次＋重啟耗盡後換下一個方案要「重新判定」（不沿用舊的已出聲記號）
 *   S21  次要通道出錯不影響；重新連線後還沒聽到聲音時，狀態文字要如實說明
 *   S23  掛斷後在途中的尾端封包（收尾寬限 900ms 要涵蓋管線延遲預算）
 *   S24a 錄音服務停止時也要給同樣的寬限
 *   S24b 舊控制器的延遲收尾不得蓋掉新控制器的全域通話狀態
 *   S25a 通話檔編碼器連續失效：如實顯示、定期重試、恢復後接著錄
 *   S25b 平安寫滿一段時間後，連續失效次數歸零
 *   S26a 網路電話：播放通道被停用 → 退到只錄麥克風，不是整個丟掉
 *   S26b 網路電話：對方還沒開口時，依各通道實際出聲如實標示涵蓋範圍
 */

private const val CALL = Scrcpy.SRC_VOICE_CALL
private const val UP = Scrcpy.SRC_VOICE_UPLINK
private const val DOWN = Scrcpy.SRC_VOICE_DOWNLINK
private const val MIC = Scrcpy.SRC_MIC
private const val PLAYBACK = Scrcpy.SRC_PLAYBACK

private fun uncaughtOf(ctl: CallController): List<Throwable> {
    val f = CallController::class.java.getDeclaredField("h")
    f.isAccessible = true
    val h = f.get(ctl) as android.os.Handler
    return h.getLooper().uncaught.toList()
}

private fun cleanState(c: Checks, n: String, env: Env, vararg extra: CallController) {
    c.check("$n 通話旗標已清除", !CallRec.callActive && !RecordingStats.inCall && CallRec.callInfo.isEmpty(),
        { "callActive=${CallRec.callActive} inCall=${RecordingStats.inCall} info='${CallRec.callInfo}'" })
    c.check("$n 防當機『處理中』標記已清除", CallRec.kv(env.ctx).getString("cg_inflight", null) == null)
    val u = (listOf(env.ctl) + extra).flatMap { uncaughtOf(it) }
    c.check("$n 控制器執行緒沒有未接住的例外", u.isEmpty(), { u.joinToString { it.toString() } })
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

private fun allStopped(c: Checks, n: String) {
    c.check("$n 所有曾經啟動的編碼器都已停止", Sim.encoders.filter { it.started }.all { it.stopped },
        { Sim.encoders.map { "${it.started}/${it.stopped}" }.toString() })
}

// ─────────────────────────────────────────────────────────────
// S3d 撥出電話；螢幕鎖定 3 秒後解鎖，之後資料一直進來但全是靜音，12 秒才有聲音。
// 「鎖屏放棄」只該在「一直收不到任何資料」時發動；資料有進來就是擷取成功了，只是還沒人說話。
fun s3d(c: Checks) {
    val n = "S3d"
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
    r.begin(false, { _, since -> since >= 12_000 }, zeros = true)
    r.sleepUntilSec(3.0); locked.set(false)
    r.sleepUntilSec(10.0)
    val midInfo = CallRec.callInfo
    c.check("$n 有偵測到鎖屏", env.logHas("多半是螢幕鎖定"))
    c.check("$n 過了 8 秒、資料有進來只是靜音：不能放棄 helper", !env.logHas("放棄 helper") && Sim.recorderCalls.isEmpty(),
        { "recorder=${Sim.recorderCalls}" })
    c.check("$n 狀態文字不是鎖屏提示、也不是改錄環境音", !midInfo.contains("請解鎖螢幕") && !midInfo.contains("已同時改錄環境音"), { midInfo })
    r.sleepUntilSec(16.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val pcm = env.pcmAll(); val len = lenMs(pcm)
    c.eq("$n h:call 啟動兩次（鎖屏一次、重試成功一次）", 2, env.log().count { it.contains("啟動方案 h:call") })
    c.check("$n 沒有被當成 helper 失敗", CallRec.kv(env.ctx).getString("cg_fails", null).isNullOrEmpty())
    c.check("$n 對方 12 秒開口之後有收進檔", peakIn(pcm, 13000, len - 300) >= 2800, { "peak=${peakIn(pcm, 13000, len - 300)}" })
    c.check("$n 開口之前是靜音", peakIn(pcm, 4000, 11500) < 50)
    c.check("$n 長度≈通話時間", Math.abs(len - r.durMs) <= 150, { "len=$len dur=${r.durMs}" })
    val m = env.meta().values.firstOrNull()
    c.eq("$n 附註方案", "h:call", m?.plan)
    c.eq("$n 附註涵蓋", Coverage.BOTH, m?.coverage)
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S20 h:call 出聲之後主通道反覆中斷：同一方案最多重啟 2 次，第 3 次中斷改選下一個方案，
// 而且下一個方案要「重新被判定」——下行全程靜音，必須被淘汰，一路退到 h:mic。
fun s20(c: Checks) {
    val n = "S20"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { src, _ -> src != DOWN && src != UP })       // 下行／上行靜音，通話線路與麥克風有聲
    r.sleepUntilSec(2.5)
    c.check("$n 先確認 h:call 已出聲", env.logHas("方案 h:call 已確認出聲"))
    for (k in 1..3) {
        val sid = Sim.activeStart?.sid ?: -1
        Sim.client?.listener?.onEvent(sid, 0, HelperProtocol.EV_ERROR, "boom$k")
        c.check("$n 第 $k 次中斷後有新的工作階段", env.waitUntil(2500) { Sim.startCalls.size == k + 1 }, { "starts=${Sim.startCalls.size}" })
        env.sleepMs(150)
    }
    val firstFour = Sim.startCalls.take(4).map { it.lanes.map { l -> l.source } }
    c.eq("$n 同一方案只重啟 2 次，第 3 次中斷改選 h:down+mic", listOf(listOf(CALL), listOf(CALL), listOf(CALL), listOf(DOWN, MIC)), firstFour)
    c.check("$n 診斷記錄：主通道反覆中斷、h:call 被捨棄", env.logHas("主通道反覆中斷") && env.logHas("方案 h:call 被捨棄"))
    // h:down+mic 的下行是靜音：必須在窗口（後續方案 8 秒）內被淘汰；h:down+up 主通道相同要略過；最後 h:mic
    c.check("$n 下一個方案被重新判定並淘汰（不沿用 h:call 的已出聲記號）",
        env.waitUntil(13000) { env.logHas("方案 h:down+mic 被捨棄：判定窗口內沒有聲音") }, { env.log().takeLast(8).toString() })
    c.check("$n 略過主通道相同的 h:down+up", env.logHas("略過方案 h:down+up"))
    c.check("$n 最後啟動 h:mic", env.waitUntil(3000) { Sim.startCalls.size == 5 && Sim.startCalls[4].lanes.map { it.source } == listOf(MIC) },
        { Sim.startCalls.map { it.lanes.map { l -> l.source } }.toString() })
    c.check("$n h:mic 已確認出聲", env.waitUntil(3000) { env.logHas("方案 h:mic 已確認出聲") })
    env.sleepMs(1500)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val m = env.meta().values.firstOrNull()
    c.eq("$n 附註方案是最後出聲的 h:mic", "h:mic", m?.plan)
    c.eq("$n 附註涵蓋＝僅本機端", Coverage.USER, m?.coverage)
    c.check("$n 診斷頁寫的是 h:mic", CallRec.statusProvider?.invoke()?.contains("方案=h:mic") == true, { CallRec.statusProvider?.invoke() ?: "null" })
    c.check("$n 沒有動到環境錄音（還有麥克風那條在錄）", Sim.recorderCalls.isEmpty(), { Sim.recorderCalls.toString() })
    val pcm = env.pcmAll()
    c.check("$n 整通都有聲音（含換方案之後）", peakIn(pcm, 500, lenMs(pcm) - 500) >= 2800)
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S21 次要通道（lane 1）出錯不影響；主通道中斷重啟後，新連線還沒聽到聲音的期間，狀態文字如實說明，
// 而且「已出過聲的方案不翻案」——靜音再久也不改選別的方案；聲音回來後恢復。
fun s21(c: Checks) {
    val n = "S21"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { _, since -> since < 4000 || since >= 6500 })
    r.sleepUntilSec(2.0)
    c.check("$n 先確認已出聲、狀態正常", env.logHas("方案 h:call 已確認出聲") && CallRec.callInfo.contains("雙方"), { CallRec.callInfo })
    Sim.client?.listener?.onEvent(Sim.activeStart?.sid ?: -1, 1, HelperProtocol.EV_ERROR, "次要通道出錯")
    env.sleepMs(600)
    c.check("$n 次要通道出錯：不重啟、不換方案", Sim.startCalls.size == 1 && !env.logHas("主通道中斷"), { "starts=${Sim.startCalls.size}" })
    r.sleepUntilSec(4.1)
    Sim.client?.listener?.onEvent(Sim.activeStart?.sid ?: -1, 0, HelperProtocol.EV_ERROR, "link lost")
    c.check("$n 主通道中斷：重啟同一個方案", env.waitUntil(2000) { Sim.startCalls.size == 2 })
    c.eq("$n 重啟的是 h:call", listOf(CALL), Sim.startCalls.getOrNull(1)?.lanes?.map { it.source })
    r.sleepUntilSec(5.6)
    c.check("$n 重新連線後還沒聽到聲音：狀態文字如實說明", CallRec.callInfo.contains("重新連線"), { CallRec.callInfo })
    c.check("$n 診斷頁標示重新連線中", CallRec.statusProvider?.invoke()?.contains("重新連線中=true") == true, { CallRec.statusProvider?.invoke() ?: "null" })
    c.check("$n 靜音再久也不翻案（沒有改選別的方案）", Sim.startCalls.size == 2 && !env.logHas("被捨棄"), { "starts=${Sim.startCalls.size}" })
    r.sleepUntilSec(8.0)
    c.check("$n 聲音回來之後狀態恢復", !CallRec.callInfo.contains("重新連線") && CallRec.callInfo.contains("雙方"), { CallRec.callInfo })
    c.check("$n 有記錄重新連線後再次聽到聲音", env.logHas("重新連線後再次聽到聲音"))
    r.sleepUntilSec(9.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val pcm = env.pcmAll(); val len = lenMs(pcm)
    c.check("$n 中斷前後都有聲音", peakIn(pcm, 800, 3600) >= 2800 && peakIn(pcm, 7200, len - 300) >= 2800)
    c.check("$n 靜音那段確實是靜音", peakIn(pcm, 4400, 6200) < 50)
    c.check("$n 環境錄音沒被動到", Sim.recorderCalls.isEmpty())
    c.eq("$n 附註涵蓋", Coverage.BOTH, env.meta().values.firstOrNull()?.coverage)
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S23 掛斷時，最後 0.1 秒的封包被扣在 Binder 執行緒（掛斷後 0.6 秒才送到，PTS 仍是擷取當時）：
// 在延遲預算內，收尾寬限要等得到它；通話檔長度要與通話時間相符，尾端不能是一段靜音。
fun s23(c: Checks) {
    val n = "S23"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    val f = r.begin(true, { _, _ -> true })
    r.sleepUntilSec(5.9)
    f.holdUntilNs = System.nanoTime() + 700_000_000L          // 5.9s 起扣住，6.6s 才補送（最舊的一包延遲 700ms < 800ms 預算）
    r.sleepUntilSec(6.0)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val pcm = env.pcmAll(); val len = lenMs(pcm)
    c.check("$n 長度≈通話時間（不能少掉尾段）", Math.abs(len - r.durMs) <= 150, { "len=$len dur=${r.durMs}" })
    c.check("$n 最後 0.1 秒（掛斷後才到的封包）有聲音", peakIn(pcm, len - 90, len - 10) >= 2800, { "peak=${peakIn(pcm, len - 90, len - 10)}" })
    c.check("$n 整段沒有掉資料", maxQuietRunMs(pcm, 1000, len - 5) <= 5, { "run=${maxQuietRunMs(pcm, 1000, len - 5)}ms" })
    c.check("$n 沒有晚到被丟的樣本", env.log().any { it.contains("管線統計") && it.contains("晚到丟棄 0ms | ") || it.contains("晚到丟棄 0ms") })
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S24a 同樣的情況，但是由「錄音服務停止」（release）收尾：寬限要一樣給
fun s24a(c: Checks) {
    val n = "S24a"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    val f = r.begin(true, { _, _ -> true })
    r.sleepUntilSec(4.9)
    f.holdUntilNs = System.nanoTime() + 700_000_000L
    r.sleepUntilSec(5.0)
    val t = System.nanoTime(); r.tEnd = t
    env.ctl.release()
    val ok = env.waitUntil(4000) { !CallRec.callActive && Sim.bridgeReleased >= 1 }
    val took = (System.nanoTime() - t) / 1_000_000L
    r.feeder?.stopFeeding()
    c.check("$n release 之後會收尾並拆掉 helper", ok, { "released=${Sim.bridgeReleased} callActive=${CallRec.callActive}" })
    c.check("$n release 有給寬限（不是立刻拆）但不會拖太久", took in 600..2500, { "${took}ms" })
    env.sleepMs(200)
    c.eq("$n 通話檔保留", 1, env.files().size)
    val pcm = env.pcmAll(); val len = lenMs(pcm)
    c.check("$n 長度≈到 release 為止的通話時間", Math.abs(len - r.durMs) <= 150, { "len=$len dur=${r.durMs}" })
    c.check("$n 尾端有聲音（在途封包有等到）", peakIn(pcm, len - 90, len - 10) >= 2800, { "peak=${peakIn(pcm, len - 90, len - 10)}" })
    c.check("$n 工作階段已停", Sim.activeStart == null)
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
}

// ─────────────────────────────────────────────────────────────
// S24b 服務重啟：舊控制器 C1 還在收尾寬限，新控制器 C2 已經接手並開始一通新電話。
// C1 的延遲收尾不得清掉 C2 的全域通話旗標／狀態文字／診斷提供者。
fun s24b(c: Checks) {
    val n = "S24b"
    val env = Env(n, 30); env.create()
    val c1 = env.ctl
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(2.0)
    c1.release()
    val c2 = CallController(env.ctx, env.rec, env.dir)
    // 兩個控制器各自從 1 開始編號工作階段；替身只看編號，會把兩邊混在一起。真實的 helper 沒有這個問題，這裡把 C2 的編號錯開。
    val sc = CallController::class.java.getDeclaredField("sessionCounter"); sc.isAccessible = true; sc.setInt(c2, 100)
    c.check("$n 新控制器成為全域狀態的擁有者", CallRec.owner === c2)
    c2.onCallBegin(true)
    c.check("$n 新通話開始", env.waitUntil(3000) { c2.isCallActive && CallRec.callActive })
    c.check("$n 舊控制器收尾完成", env.waitUntil(4000) { !c1.isCallActive })
    env.sleepMs(400)
    c.check("$n 舊控制器收尾沒有蓋掉新通話的旗標", CallRec.callActive && RecordingStats.inCall, { "callActive=${CallRec.callActive} inCall=${RecordingStats.inCall}" })
    c.check("$n 新通話的狀態文字還在", CallRec.callInfo.isNotEmpty(), { "info='${CallRec.callInfo}'" })
    c.check("$n 診斷提供者還在、而且是新控制器的", CallRec.statusProvider?.invoke()?.contains("通話 kind=") == true, { CallRec.statusProvider?.invoke() ?: "null" })
    c.check("$n 擁有者仍是新控制器", CallRec.owner === c2)
    c.check("$n 新通話有 helper 工作階段、舊的已停", Sim.activeStart != null && Sim.startCalls.count { it.sid >= 100 } == 1, { "starts=${Sim.startCalls.map { it.sid }}" })
    env.sleepMs(1500)
    c2.onCallEnd()
    c.check("$n 新通話正常結束", env.waitUntil(4000) { !c2.isCallActive })
    c2.release()
    c.check("$n 新控制器 release 後全域狀態清掉、擁有者放掉",
        env.waitUntil(3000) { CallRec.owner == null && !CallRec.callActive && CallRec.statusProvider == null && CallRec.callInfo.isEmpty() },
        { "owner=${CallRec.owner} active=${CallRec.callActive} sp=${CallRec.statusProvider} info='${CallRec.callInfo}'" })
    r.feeder?.stopFeeding()
    env.sleepMs(300)
    c.eq("$n 兩通各一個通話檔", 2, env.files().size)
    c.check("$n 兩個檔都有聲音", Sim.encoders.filter { it.started }.all { peakIn(it.pcmBytes(), 300, lenMs(it.pcmBytes()) - 300) >= 2800 },
        { Sim.encoders.map { lenMs(it.pcmBytes()) }.toString() })
    cleanState(c, n, env, c2); fileState(c, n, env); allStopped(c, n)
}

// ─────────────────────────────────────────────────────────────
// S24c 舊控制器是「在新控制器已經成為擁有者、而且新通話已開始之後」才被 release（舊服務的 onDestroy 晚到）：
// 舊控制器收尾時的狀態文字（「通話結束，收尾中」）不能蓋掉新通話的。
fun s24c(c: Checks) {
    val n = "S24c"
    val env = Env(n, 30); env.create()
    val c1 = env.ctl
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(2.0)
    c.check("$n 舊通話進行中", c1.isCallActive)
    val c2 = CallController(env.ctx, env.rec, env.dir)
    val sc = CallController::class.java.getDeclaredField("sessionCounter"); sc.isAccessible = true; sc.setInt(c2, 100)
    c.check("$n 新控制器成為全域狀態的擁有者", CallRec.owner === c2)
    c2.onCallBegin(true)
    // 等「新通話自己的」方案被確認出聲（記錄裡第 2 次「已確認出聲」；第 1 次是舊通話的）。探測階段的「偵測錄音來源」會自然變成
    // 「通話錄音中」，那是新通話自己的進展，不是被誰蓋掉；只看文字會被舊通話留在全域的同一句文字騙過去（時序競爭）。
    fun confirmed() = env.log().count { it.contains("已確認出聲") }
    c.check("$n 新通話開始並有自己的狀態文字", env.waitUntil(3000) { c2.isCallActive && confirmed() >= 2 && CallRec.callInfo.contains("通話錄音中") && !CallRec.callInfo.contains("收尾") }, { "info='${CallRec.callInfo}' confirmed=${confirmed()}" })
    val infoBefore = CallRec.callInfo
    c1.release()                                                   // 舊控制器這時才被釋放，進入收尾寬限
    c.check("$n 舊控制器確實進入了收尾", env.waitUntil(1500) { c1.isCallActive }, { "舊控制器已經直接結束了，這個情境沒有測到東西" })
    env.sleepMs(250)
    c.check("$n 舊控制器收尾中，新通話的狀態文字沒被蓋掉", CallRec.callInfo == infoBefore && !CallRec.callInfo.contains("收尾"), { "before='$infoBefore' now='${CallRec.callInfo}'" })
    c.check("$n 舊控制器收尾完成", env.waitUntil(4000) { !c1.isCallActive })
    env.sleepMs(300)
    c.check("$n 舊控制器收尾完成後，新通話的旗標、狀態文字、擁有者都還在", CallRec.callActive && CallRec.owner === c2 && CallRec.callInfo.isNotEmpty() && !CallRec.callInfo.contains("收尾"),
        { "active=${CallRec.callActive} owner=${CallRec.owner === c2} info='${CallRec.callInfo}'" })
    c2.onCallEnd()
    c.check("$n 新通話正常結束", env.waitUntil(4000) { !c2.isCallActive })
    c2.release()
    r.feeder?.stopFeeding()
    env.sleepMs(300)
    c.check("$n 全域狀態清乾淨", env.waitUntil(3000) { CallRec.owner == null && !CallRec.callActive && CallRec.callInfo.isEmpty() },
        { "owner=${CallRec.owner} active=${CallRec.callActive} info='${CallRec.callInfo}'" })
    c.check("$n 兩通各留一個通話檔", env.files().size == 2, { "files=${env.files().size}" })
}

// ─────────────────────────────────────────────────────────────
// S25a 通話檔編碼器連續失效：前三次各自換新檔；第四次起（而且新檔建不起來）如實顯示「寫入失敗」、
// 每 5 秒重試；編碼器恢復後接著錄。
fun s25a(c: Checks) {
    val n = "S25a"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(2.0)
    fun injectCurrent(tag: String) { Sim.encoders.lastOrNull { it.started && !it.hasFailed }?.injectFatal(tag) }
    for (i in 1..3) { injectCurrent("sim $i"); env.sleepMs(900) }
    c.check("$n 前三次失效都換了新檔", Sim.encoders.count { it.started } == 4, { "started=${Sim.encoders.count { it.started }}" })
    c.check("$n 此時沒有寫入失敗", !CallRec.callInfo.contains("寫入失敗"), { CallRec.callInfo })
    Sim.encoderStartFails = true
    val sizeAt3 = Sim.encoders.size
    injectCurrent("sim 4")
    c.check("$n 第四次失效：改成寫入失敗並如實顯示", env.waitUntil(2500) { CallRec.callInfo.contains("通話檔寫入失敗") }, { "info='${CallRec.callInfo}'" })
    c.check("$n 第四次失效不會立刻再開新檔（連續失效超過上限就先停手，等重試間隔）", Sim.encoders.size == sizeAt3, { "encoders=${Sim.encoders.size} 失效前=$sizeAt3" })
    c.check("$n 診斷頁也標示", env.waitUntil(2500) { CallRec.statusProvider?.invoke()?.contains("寫入失敗=true") == true }, { CallRec.statusProvider?.invoke() ?: "null" })
    c.check("$n 失效的編碼器已被關掉（沒有殘留）", Sim.encoders.filter { it.started }.all { it.stopped })
    val sizeBefore = Sim.encoders.size
    env.sleepMs(6500)
    val retries = Sim.encoders.size - sizeBefore
    c.check("$n 重試了建立新檔（但編碼器還起不來）", retries >= 1 && Sim.encoders.count { it.started } == 4, { "size=${Sim.encoders.size} started=${Sim.encoders.count { it.started }}" })
    c.check("$n 重試有間隔：6.5 秒內只試 1～2 次（不是每個 tick 都試）", retries in 1..2, { "retries=$retries" })
    c.check("$n 重試期間仍如實顯示寫入失敗", CallRec.callInfo.contains("通話檔寫入失敗"), { CallRec.callInfo })
    Sim.encoderStartFails = false
    c.check("$n 編碼器恢復後，下一次重試就接著錄", env.waitUntil(7000) { env.logHas("通話檔已恢復寫入") && Sim.encoders.count { it.started } == 5 })
    c.check("$n 狀態文字恢復正常", env.waitUntil(2500) { !CallRec.callInfo.contains("寫入失敗") && CallRec.callInfo.contains("通話錄音中") }, { CallRec.callInfo })
    env.sleepMs(3000)
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val last = Sim.encoders.last { it.started }
    c.check("$n 恢復後的檔案有聲音（≥2 秒）", lenMs(last.pcmBytes()) >= 2000 && peakIn(last.pcmBytes(), 300, lenMs(last.pcmBytes()) - 300) >= 2800, { "len=${lenMs(last.pcmBytes())}" })
    c.check("$n 失效的幾個檔案都已送發布佇列", Sim.published.size == 5, { "published=${Sim.published.size}" })
    c.check("$n 診斷：記錄了連續失效與重試", env.logHas("通話檔無法繼續寫入"))
    c.check("$n 環境錄音沒被動到", Sim.recorderCalls.isEmpty())
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S25b 平安寫滿 60 秒之後，連續失效次數歸零：之後再失效 3 次仍然各自換新檔（沒歸零的話第 4 次就停寫了）
fun s25b(c: Checks) {
    val n = "S25b"
    val env = Env(n, 30); env.create()
    val r = Run(env)
    r.begin(true, { _, _ -> true })
    r.sleepUntilSec(2.0)
    fun injectCurrent(tag: String) { Sim.encoders.lastOrNull { it.started && !it.hasFailed }?.injectFatal(tag) }
    for (i in 1..3) { injectCurrent("early $i"); env.sleepMs(900) }
    c.check("$n 前三次失效都換了新檔", Sim.encoders.count { it.started } == 4)
    c.check("$n 這時累計失效 3 次", CallRec.statusProvider?.invoke()?.contains("編碼失效=3") == true, { CallRec.statusProvider?.invoke() ?: "null" })
    r.sleepUntilSec(65.5)
    c.check("$n 平安寫滿 60 秒：失效次數歸零", env.waitUntil(2500) { CallRec.statusProvider?.invoke()?.contains("編碼失效=0") == true }, { CallRec.statusProvider?.invoke() ?: "null" })
    for (i in 1..3) { injectCurrent("late $i"); env.sleepMs(1000) }
    c.check("$n 歸零之後的 3 次失效仍各自換新檔", Sim.encoders.count { it.started } == 7, { "started=${Sim.encoders.count { it.started }}" })
    val st = CallRec.statusProvider?.invoke() ?: "null"
    c.check("$n 沒有進入寫入失敗", st.contains("寫入失敗=false") && !CallRec.callInfo.contains("寫入失敗") && st.contains("編碼失效=3"), { st })
    c.check("$n 結束通話", r.end())
    env.sleepMs(100)
    val last = Sim.encoders.last { it.started }
    c.check("$n 最後一個檔案有聲音", peakIn(last.pcmBytes(), 100, lenMs(last.pcmBytes()) - 100) >= 2800, { "len=${lenMs(last.pcmBytes())}" })
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S26a 網路電話：播放通道被停用（App 不讓擷取）→ 退到只錄麥克風的後備方案，不是整個丟掉
fun s26a(c: Checks) {
    val n = "S26a"
    val env = Env(n, 33); env.create()
    env.settings.callVoipEnabled = true
    Sim.startHook = { sc ->
        if (sc.lanes.any { it.source == PLAYBACK }) {
            val t = Thread {
                try { Thread.sleep(150) } catch (_: InterruptedException) {}
                Sim.client?.listener?.onEvent(sc.sid, 0, HelperProtocol.EV_DISABLED, "playback-capture-denied")
            }
            t.isDaemon = true; t.start()
        }
        true to "ok"
    }
    val t0 = System.nanoTime()
    env.ctx.audio.modeValue = 3
    val feeder = Feeder(t0, { src, _ -> src == MIC }); feeder.start()
    c.check("$n 偵測到網路電話，先試 h:voip", env.waitUntil(9000) { Sim.startCalls.size >= 1 })
    c.eq("$n 第一個方案是 播放＋麥克風", listOf(PLAYBACK to true, MIC to false), Sim.startCalls.firstOrNull()?.lanes?.map { it.source to it.dup })
    c.check("$n 播放通道被停用 → 退到只錄麥克風", env.waitUntil(4000) { Sim.startCalls.size == 2 }, { "starts=${Sim.startCalls.size}" })
    c.eq("$n 後備方案只有麥克風", listOf(MIC), Sim.startCalls.getOrNull(1)?.lanes?.map { it.source })
    c.check("$n 診斷：h:voip 被捨棄", env.logHas("方案 h:voip 被捨棄"))
    env.sleepMs(4000)
    c.check("$n 麥克風有聲：如實標示僅本機端", CallRec.callInfo.contains("僅本機端"), { CallRec.callInfo })
    c.check("$n 沒有動到環境錄音", Sim.recorderCalls.isEmpty())
    c.check("$n 還在通話中（沒有整個放棄）", env.ctl.isCallActive)
    env.ctx.audio.modeValue = 0
    c.check("$n 離開通訊模式後結束", env.waitUntil(9000) { !env.ctl.isCallActive })
    env.sleepMs(100)
    feeder.stopFeeding()
    c.eq("$n 一個通話檔", 1, env.files().size)
    val pcm = env.pcmAll()
    c.check("$n 麥克風的聲音有進檔", peakIn(pcm, 800, lenMs(pcm) - 800) >= 2800)
    val m = env.meta().values.firstOrNull()
    c.eq("$n 附註涵蓋＝僅本機端", Coverage.USER, m?.coverage)
    c.eq("$n 附註方案＝h:mic", "h:mic", m?.plan)
    c.check("$n 網路電話不計入電話的 helper 失敗", CallRec.kv(env.ctx).getString("cg_fails", null).isNullOrEmpty())
    c.eq("$n 網路電話不更新電話的學習紀錄", null, CallRec.learner(env.ctx).learnedId("helper"))
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S26b 網路電話：對方 9 秒才開口。之前只有麥克風有聲 → 如實標示僅本機端（不是「偵測中」），
// 而且靜音的播放通道不會被拒絕（不退到後備方案）；對方開口後變成雙方。
fun s26b(c: Checks) {
    val n = "S26b"
    val env = Env(n, 33); env.create()
    env.settings.callVoipEnabled = true
    val t0 = System.nanoTime()
    env.ctx.audio.modeValue = 3
    val feeder = Feeder(t0, { src, since -> src == MIC || since >= 9000 }); feeder.start()
    c.check("$n 偵測到網路電話", env.waitUntil(9000) { Sim.startCalls.size == 1 })
    env.sleepMs(2500)
    c.check("$n 對方還沒開口：依實際出聲標示僅本機端", CallRec.callInfo.contains("僅本機端"), { CallRec.callInfo })
    c.check("$n 靜音的播放通道沒有被拒絕", Sim.startCalls.size == 1 && !env.logHas("被捨棄"), { "starts=${Sim.startCalls.size}" })
    c.check("$n 對方開口後標示雙方", env.waitUntil(8000) { CallRec.callInfo.contains("雙方") }, { CallRec.callInfo })
    c.check("$n 仍是同一個方案", Sim.startCalls.size == 1)
    env.ctx.audio.modeValue = 0
    c.check("$n 離開通訊模式後結束", env.waitUntil(9000) { !env.ctl.isCallActive })
    env.sleepMs(100)
    feeder.stopFeeding()
    val m = env.meta().values.firstOrNull()
    c.eq("$n 附註涵蓋＝雙方", Coverage.BOTH, m?.coverage)
    c.eq("$n 附註方案＝h:voip", "h:voip", m?.plan)
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

// ─────────────────────────────────────────────────────────────
// S26c 網路電話：播放通道（對方）一直沒聲音，超過任何一種「靜音就換方案」的探測窗口（撥出 30 秒）：
// 第一個方案不因靜音被拒絕、也不退到後備方案（只有通道真的壞掉才退）。S26b 的 9 秒比任何窗口都短，涵蓋不到這條規則。
fun s26c(c: Checks) {
    val n = "S26c"
    val env = Env(n, 33); env.create()
    env.settings.callVoipEnabled = true
    val t0 = System.nanoTime()
    env.ctx.audio.modeValue = 3
    val feeder = Feeder(t0, { src, since -> src == MIC || since >= 60000 }); feeder.start()
    c.check("$n 偵測到網路電話", env.waitUntil(9000) { Sim.startCalls.size == 1 })
    val startedAt = Sim.startCalls.firstOrNull()?.atMs ?: 0L
    c.check("$n 診斷記錄的判定窗口是「不拒絕」", env.waitUntil(2000) { env.logHas("判定窗口=不拒絕") })
    // 方案啟動後再等 34 秒（比撥出方案的 30 秒窗口還久）
    val waitMs = 34_000L - (System.nanoTime() / 1_000_000L - startedAt)
    if (waitMs > 0) env.sleepMs(waitMs)
    c.check("$n 超過 30 秒窗口仍是同一個方案（沒有退到後備方案）", Sim.startCalls.size == 1, { "starts=${Sim.startCalls.size}" })
    c.check("$n 沒有任何方案被捨棄", !env.logHas("被捨棄"))
    c.check("$n 還在通話中", env.ctl.isCallActive)
    c.check("$n 對方沒聲音、只有本機有：如實標示僅本機端", CallRec.callInfo.contains("僅本機端"), { CallRec.callInfo })
    env.ctx.audio.modeValue = 0
    c.check("$n 離開通訊模式後結束", env.waitUntil(9000) { !env.ctl.isCallActive })
    env.sleepMs(100)
    feeder.stopFeeding()
    c.eq("$n 一個通話檔", 1, env.files().size)
    val m = env.meta().values.firstOrNull()
    // 對方整通沒出聲＝沒有任何方案被「確認出聲」，附註不寫方案名（寫的是確認過的方案，不是猜的）
    c.eq("$n 附註沒有方案名（整通沒有確認出聲的方案）", "", m?.plan ?: "")
    c.eq("$n 附註涵蓋＝僅本機端", Coverage.USER, m?.coverage)
    cleanState(c, n, env); fileState(c, n, env); allStopped(c, n)
    env.ctl.release()
}

val ALL2: List<Pair<String, (Checks) -> Unit>> = listOf(
    "s3d" to ::s3d, "s20" to ::s20, "s21" to ::s21, "s23" to ::s23, "s24a" to ::s24a, "s24b" to ::s24b, "s24c" to ::s24c,
    "s25a" to ::s25a, "s25b" to ::s25b, "s26a" to ::s26a, "s26b" to ::s26b, "s26c" to ::s26c
)
