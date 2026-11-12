package com.surveillance.audio.callrec

import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader

/**
 * helper 端（shell 身分）的「單一通道」執行器：啟動一個 scrcpy-server 子程序、
 * 連上它的抽象 socket、解析串流、把單聲道 PCM 與 PTS 交給 [LaneListener]。
 *
 * 對外介面（LaneEnv／ServerProc／StreamConn）刻意抽象掉 ProcessBuilder 與 LocalSocket，
 * 讓整條流程能在 JVM 上以假的程序與串流測試：連線重試、子程序提前死亡、
 * 伺服器停用音訊、協定錯誤、被中途停止，都不需要真機。
 */
interface ServerProc {
    /** 子程序的標準輸出（已合併標準錯誤）。 */
    val stdout: InputStream
    fun isAlive(): Boolean
    /** 未結束時回 -1。 */
    fun exitValue(): Int
    fun destroy()
    /** 強制結束（SIGKILL）。destroy() 只送 SIGTERM；沒有實作的環境（測試用的假程序）退回一般結束。 */
    fun destroyForcibly() { destroy() }
}

interface StreamConn {
    val input: InputStream
    /** 對端行程的 uid；系統查不到時回 -1。 */
    val peerUid: Int get() = -1
    fun close()
}

interface LaneEnv {
    /** 啟動 scrcpy-server；失敗回 null。 */
    fun spawn(args: List<String>): ServerProc?
    /** 嘗試連到抽象 socket 一次；連不上回 null。 */
    fun connect(socketName: String): StreamConn?
    fun nowMs(): Long
    fun sleep(ms: Long)
    /**
     * 預期的對端 uid。抽象 socket 沒有存取控制，同一台手機上的任何 App 都能連或先佔名稱；
     * 子程序是 helper 自己啟動的，身分與 helper 相同，連上之後對不上就不能用這條連線。-1＝不檢查。
     */
    val expectedPeerUid: Int get() = -1
}

interface LaneListener {
    /** mono 為單聲道 48kHz 16-bit 小端；只在呼叫期間有效。 */
    fun onFrames(lane: Int, ptsUs: Long, mono: ByteArray, off: Int, len: Int)
    fun onEvent(lane: Int, code: Int, msg: String)
    fun onLog(msg: String)
}

class LaneRunner(
    private val lane: Int,
    private val spec: HelperLane,
    private val scid: Int,
    private val env: LaneEnv,
    private val listener: LaneListener,
    private val connectTimeoutMs: Long = 8_000L,
    private val connectRetryMs: Long = 100L
) {
    @Volatile private var stopped = false
    @Volatile private var proc: ServerProc? = null
    @Volatile private var conn: StreamConn? = null
    private var thread: Thread? = null
    private var pumpThread: Thread? = null

    /** 結束原因（診斷用）；執行中為 null。 */
    @Volatile var endReason: String? = null
        private set
    @Volatile var done = false
        private set
    @Volatile var packets = 0L
        private set
    @Volatile var frames = 0L
        private set

    private val tail = ArrayDeque<String>()

    private companion object {
        const val REAP_POLLS = 15
        const val REAP_POLL_MS = 20L
    }

    fun start() {
        val t = Thread({ run() }, "callrec-lane-$lane")
        t.isDaemon = true
        thread = t
        t.start()
    }

    /** 可重複呼叫。會關閉連線、結束子程序並等待執行緒收尾。 */
    fun stop() {
        stopped = true
        try { conn?.close() } catch (_: Throwable) {}
        try { proc?.destroy() } catch (_: Throwable) {}
        val t = thread
        if (t != null && t !== Thread.currentThread()) {
            try { t.join(2000) } catch (_: InterruptedException) {}
        }
        val p = pumpThread
        if (p != null && p !== Thread.currentThread()) {
            try { p.join(500) } catch (_: InterruptedException) {}
        }
        reap()
    }

    /**
     * 確認子程序真的結束了。destroy() 只送 SIGTERM（Android 8 起），子程序可能還在收尾，
     * 或卡在不可中斷的系統呼叫。給它最多約 0.3 秒；還活著就補一刀 SIGKILL。
     * 這個程序以 shell 身分在收音，不能因為 App 端以為通話結束了就讓它繼續收下去。
     * 以「次數」而不是時間計：測試用的假時鐘不會讓它卡住。
     */
    private fun reap() {
        val p = proc ?: return
        try {
            var i = 0
            while (p.isAlive() && i < REAP_POLLS) { env.sleep(REAP_POLL_MS); i++ }
            if (p.isAlive()) p.destroyForcibly()
        } catch (_: Throwable) {}
    }

    fun describe(): String =
        "L$lane ${spec.source}${if (spec.dup) "+dup" else ""} " +
            (if (done) "已結束(${endReason ?: "?"})" else "執行中") +
            " 封包=$packets 樣本=$frames"

    fun recentLog(): List<String> = synchronized(tail) { tail.toList() }

    private fun fail(msg: String) {
        endReason = msg
        if (!stopped) listener.onEvent(lane, HelperProtocol.EV_ERROR, msg)
    }

    private fun run() {
        try {
            runInner()
        } catch (t: Throwable) {
            fail("例外: $t")
        } finally {
            try { conn?.close() } catch (_: Throwable) {}
            try { proc?.destroy() } catch (_: Throwable) {}
            done = true
        }
    }

    private fun runInner() {
        val args = Scrcpy.serverArgs(scid, spec.source, spec.dup)
        val p = env.spawn(args)
        if (p == null) { fail("無法啟動 scrcpy 子程序"); return }
        proc = p
        if (stopped) return
        // 說明文字不帶 scid：它就是抽象 socket 名稱的一部分，寫進日誌／診斷紀錄等於把門牌號碼貼出去。
        listener.onEvent(lane, HelperProtocol.EV_STARTED,
            "source=${spec.source}${if (spec.dup) " dup" else ""}")
        startPump(p)

        // 連線：子程序需要時間啟動並建立抽象 socket，反覆嘗試直到逾時或子程序死亡
        val name = Scrcpy.socketName(scid)
        val deadline = env.nowMs() + connectTimeoutMs
        var c: StreamConn? = null
        while (!stopped && c == null) {
            if (!p.isAlive()) {
                // 給輸出執行緒一點時間把最後幾行錯誤訊息讀完
                try { pumpThread?.join(300) } catch (_: InterruptedException) {}
                fail("scrcpy 子程序在連線前就結束（exit=${p.exitValue()}）：" + lastLines(3))
                return
            }
            c = env.connect(name)
            if (c == null) {
                if (env.nowMs() >= deadline) { fail("連線逾時（${connectTimeoutMs}ms）：" + lastLines(3)); return }
                env.sleep(connectRetryMs)
            }
        }
        if (stopped || c == null) return
        // 連上的對面必須是我們自己啟動的子程序；別的程序先佔了這個名稱就整條不用
        val bad = PeerPolicy.mismatch(c.peerUid, env.expectedPeerUid)
        if (bad != null) {
            try { c.close() } catch (_: Throwable) {}
            fail("對端身分不符，已中斷：$bad")
            return
        }
        conn = c
        listener.onEvent(lane, HelperProtocol.EV_CONNECTED, "")

        var monoBuf = ByteArray(4096)
        var first = true
        val parser = ScrcpyStreamParser(listener = object : ScrcpyStreamParser.Listener {
            override fun onDeviceName(name: String) { listener.onLog("[L$lane] 裝置名稱=$name") }
            override fun onStreamHeader(codecId: Int) { listener.onLog("[L$lane] 串流標頭 raw") }
            override fun onStreamDisabled(error: Boolean) {
                val m = if (error) "config-error" else "capture-failed"
                endReason = "伺服器停用音訊($m)"
                if (!stopped) listener.onEvent(lane, HelperProtocol.EV_DISABLED, m)
            }
            override fun onPacket(ptsUs: Long, config: Boolean, data: ByteArray, off: Int, len: Int) {
                if (config || len < Scrcpy.BYTES_PER_FRAME) return
                val need = len / 2
                if (monoBuf.size < need) monoBuf = ByteArray(need)
                val m = PcmConvert.stereoToMono(data, off, len, monoBuf, 0)
                if (m <= 0) return
                packets++
                frames += (m / 2).toLong()
                if (first) { first = false; listener.onEvent(lane, HelperProtocol.EV_FIRST_DATA, "") }
                if (!stopped) listener.onFrames(lane, ptsUs, monoBuf, 0, m)
            }
            override fun onProtocolError(message: String) { fail("協定錯誤: $message") }
        })

        val input = c.input
        val buf = ByteArray(8192)
        while (!stopped) {
            val n = try { input.read(buf) } catch (e: IOException) {
                if (stopped) break
                fail("讀取失敗: ${e.message ?: e.javaClass.simpleName}")
                return
            }
            if (n < 0) break
            if (n == 0) continue
            parser.feed(buf, 0, n)
            if (parser.failed || parser.disabled) return
        }
        if (!stopped) {
            val code = p.exitValue()
            endReason = "串流結束 packets=$packets exit=$code"
            listener.onEvent(lane, HelperProtocol.EV_ENDED, endReason!!)
        }
    }

    private fun lastLines(n: Int): String = synchronized(tail) { tail.toList().takeLast(n).joinToString(" / ") }

    /** 子程序輸出：前幾十行全留，之後只留錯誤／警告，避免洗版。 */
    private fun startPump(p: ServerProc) {
        val t = Thread({
            var count = 0
            try {
                val r = BufferedReader(InputStreamReader(p.stdout, Charsets.UTF_8))
                while (true) {
                    val line = r.readLine() ?: break
                    count++
                    val keep = count <= 25 || line.contains("ERROR") || line.contains("WARN") ||
                        line.contains("Exception")
                    if (!keep) continue
                    synchronized(tail) { tail.addLast(line.take(200)); while (tail.size > 30) tail.removeFirst() }
                    listener.onLog("[L$lane] " + line.take(200))
                }
            } catch (_: Throwable) {}
        }, "callrec-lane-$lane-out")
        t.isDaemon = true
        pumpThread = t
        t.start()
    }
}
