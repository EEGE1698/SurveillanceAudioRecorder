package com.surveillance.audio.callrec

import android.content.Context
import android.os.Build
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * 輔助程式（Shizuku）自我測試：不必等一通電話，就能在設定頁確認整條路是通的。
 *
 * 這個功能從未在真機上跑過，「第一次不能用」是預期內的事；這個測試把每一步分開驗證，
 * 失敗時直接指出卡在哪一步與怎麼處理，而不是讓使用者等到打電話才發現沒錄到。
 *
 * 步驟：Shizuku 狀態 → 綁定 helper → 握手（協定、身分）→ 安裝 scrcpy-server → 擷取麥克風數秒。
 * 麥克風不需要通話，所以平常就能測；若測試時環境錄音正在進行，也順便驗證了「兩邊同時用麥克風」。
 *
 * 會阻塞數秒，只能在背景執行緒呼叫。
 */
object HelperSelfTest {

    private const val TEST_SESSION = 9001
    private const val WAIT_FIRST_DATA_MS = 8000L
    private const val OBSERVE_MS = 2500L

    fun run(ctx: Context, progress: ((String) -> Unit)? = null): String {
        val app = ctx.applicationContext
        val out = StringBuilder()
        fun step(ok: Boolean?, msg: String) {
            val line = (if (ok == true) "✓ " else if (ok == false) "✗ " else "• ") + msg
            out.append(line).append('\n')
            DiagLog.log("selftest", line)
            try { progress?.invoke(line) } catch (_: Throwable) {}
        }

        if (Build.VERSION.SDK_INT < SourcePlanner.HELPER_MIN_SDK) {
            step(null, "此系統版本（Android ${Build.VERSION.RELEASE}）不使用輔助程式，通話錄音走 App 內來源鏈，不需要測試。")
            return out.toString().trim()
        }
        if (CallRec.callActive) {
            step(false, "通話進行中，請通話結束後再測試。")
            return out.toString().trim()
        }

        val bridge = try { ShizukuBridge(app) } catch (t: Throwable) {
            step(false, "Shizuku 介面初始化失敗：$t")
            return out.toString().trim()
        }
        var client: HelperClient? = null
        try {
            val st = bridge.state()
            step(st == ShizukuBridge.State.READY, "Shizuku 狀態：${st.label}　${bridge.versionInfo()}")
            if (st != ShizukuBridge.State.READY) {
                out.append(advice(st)).append('\n')
                return out.toString().trim()
            }

            val frames = AtomicInteger(0)
            val peakBits = AtomicInteger(0)
            val lastEvent = AtomicInteger(-1)
            val lastEventMsg = arrayOf("")
            val firstDataAt = AtomicLong(0L)
            val c = HelperClient(object : HelperClient.Listener {
                override fun onFrames(sessionId: Int, lane: Int, ptsUs: Long, data: ByteArray) {
                    if (sessionId != TEST_SESSION) return
                    if (frames.incrementAndGet() == 1) firstDataAt.set(System.currentTimeMillis())
                    val p = (PcmConvert.peak(data, 0, data.size) * 32768f).toInt()
                    while (true) {
                        val cur = peakBits.get()
                        if (p <= cur || peakBits.compareAndSet(cur, p)) break
                    }
                }
                override fun onEvent(sessionId: Int, lane: Int, code: Int, msg: String) {
                    if (sessionId != TEST_SESSION) return
                    lastEvent.set(code)
                    synchronized(lastEventMsg) { lastEventMsg[0] = msg }
                    DiagLog.log("selftest", "事件 L$lane ${HelperProtocol.eventName(code)} $msg")
                }
                override fun onLog(msg: String) { DiagLog.log("helper", msg) }
            })
            client = c

            bridge.bind()
            val binder = bridge.awaitBinder(6000L)
            if (binder == null) {
                step(false, "綁定輔助程式逾時：${bridge.lastError ?: "沒有錯誤訊息"}")
                out.append("→ 請確認 Shizuku 仍在執行；若剛更新過本 App，請在 Shizuku 管理員中重新啟動 Shizuku 後再試。\n")
                return out.toString().trim()
            }
            c.attach(binder)
            step(true, "已綁定輔助程式")

            val hello = c.hello()
            val protoOk = hello.protocol == HelperProtocol.PROTOCOL_VERSION
            val uidOk = hello.uid == 2000 || hello.uid == 0
            step(protoOk && uidOk, "握手：協定 ${hello.protocol}（需要 ${HelperProtocol.PROTOCOL_VERSION}）、身分 uid=${hello.uid}" +
                "${if (hello.uid == 2000) "（shell）" else if (hello.uid == 0) "（root）" else ""}、${hello.device}")
            if (!protoOk) { out.append("→ helper 版本與 App 不符，請再執行一次測試（會自動重建）。\n"); return out.toString().trim() }
            if (!uidOk) { out.append("→ 輔助程式不是以 shell 或 root 身分執行，無法擷取通話音訊。\n"); return out.toString().trim() }

            val inst = c.install(app.applicationInfo.sourceDir)
            step(inst.first, "安裝 scrcpy-server：${inst.second}")
            if (!inst.first) return out.toString().trim()

            val lanes = listOf(HelperLane(Scrcpy.SRC_MIC))
            val origin = System.nanoTime() / 1000L
            val started = c.start(TEST_SESSION, origin, lanes)
            step(started.first, "啟動麥克風擷取：${started.second}")
            if (!started.first) return out.toString().trim()

            val t0 = System.currentTimeMillis()
            while (System.currentTimeMillis() - t0 < WAIT_FIRST_DATA_MS && frames.get() == 0 && lastEvent.get() != HelperProtocol.EV_DISABLED &&
                lastEvent.get() != HelperProtocol.EV_ERROR) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { break }
            }
            if (frames.get() > 0) {
                val waited = firstDataAt.get() - t0
                step(true, "收到音訊：第一批資料在 ${waited}ms 後到達")
                try { Thread.sleep(OBSERVE_MS) } catch (_: InterruptedException) {}
                val pk = peakBits.get()
                step(null, "觀察 ${OBSERVE_MS}ms：共 ${frames.get()} 批，峰值 $pk／32768" +
                    if (pk < 4) "（全是靜音——麥克風可能被其他程式或系統獨佔）" else "")
                step(true, "輔助程式可用。通話時會依手機的音訊支援自動選擇能錄到雙方的方式。")
            } else {
                val ev = lastEvent.get()
                val msg = synchronized(lastEventMsg) { lastEventMsg[0] }
                step(false, "${WAIT_FIRST_DATA_MS / 1000} 秒內沒有收到音訊" +
                    (if (ev >= 0) "（最後事件：${HelperProtocol.eventName(ev)} $msg）" else ""))
                if (ev == HelperProtocol.EV_DISABLED && Build.VERSION.SDK_INT == 30) {
                    out.append("→ Android 11 需要螢幕解鎖才能擷取音訊，請解鎖螢幕後再測一次。\n")
                } else {
                    out.append("→ 請把這份報告（設定 → 複製診斷報告）回報，裡面有 helper 的完整輸出。\n")
                }
            }
            return out.toString().trim()
        } catch (t: Throwable) {
            step(false, "測試過程例外：$t")
            return out.toString().trim()
        } finally {
            try { client?.stop(TEST_SESSION) } catch (_: Throwable) {}
            try { client?.detach() } catch (_: Throwable) {}
            try { bridge.release() } catch (_: Throwable) {}
        }
    }

    /** 各狀態的處理建議（只講使用者能做的事）。 */
    fun advice(st: ShizukuBridge.State): String = when (st) {
        ShizukuBridge.State.NOT_INSTALLED ->
            "→ 請先安裝 Shizuku（Google Play 或 GitHub 發行頁），啟動後再回來授權。"
        ShizukuBridge.State.NOT_RUNNING ->
            "→ Shizuku 尚未啟動。Android 11 以上可在「開發人員選項 → 無線偵錯」開啟後，於 Shizuku 內用「配對」啟動，不需要電腦、不需要 root。\n" +
            "   注意：未 root 的手機每次重新開機後，都要重新啟動一次 Shizuku。"
        ShizukuBridge.State.NEED_PERMISSION, ShizukuBridge.State.DENIED ->
            "→ 請按設定裡的「授權」，或到 Shizuku 管理員允許本 App。"
        ShizukuBridge.State.TOO_OLD -> "→ Shizuku 版本過舊，請更新。"
        ShizukuBridge.State.UNSUPPORTED -> "→ 此系統版本不使用輔助程式。"
        else -> "→ 請查看診斷報告。"
    }
}
