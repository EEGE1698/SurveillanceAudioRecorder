package com.surveillance.audio.callrec

/**
 * scrcpy-server（Apache-2.0，Genymobile）的連線參數與串流格式。
 * 純 Kotlin、不依賴 Android，可直接在 JVM 單元測試。
 *
 * 為什麼用 scrcpy-server 而不是自己寫擷取程式：
 * 一般 App 在 Android 10+ 拿不到 VOICE_CALL／上下行來源（需系統級 CAPTURE_AUDIO_OUTPUT），
 * 只有 shell（uid 2000）身分的程序有這個權限。scrcpy-server 已把「以 shell 身分開 AudioRecord、
 * 處理 Android 11/12+ 差異（FakeContext、前景 Activity 技巧）、各廠牌 Workaround」做完並經大量裝置驗證，
 * 我們直接重用它的音訊管線，只自己處理「資料送回來之後」的部分。
 *
 * 串流格式（v5.0.1，Streamer.java／DesktopConnection.java／Server.java 逐行核對）：
 *   伺服器 → 用戶端，單一音訊 socket，依序為：
 *     1. dummy byte        1 位元組 0x00           （send_dummy_byte=true，tunnel_forward 時）
 *     2. device meta      64 位元組 UTF-8 裝置名   （send_device_meta=true）
 *     3. stream meta       4 位元組 codec id（大端）（send_stream_meta=true）
 *          raw = 0x00726177；0 = 伺服器明確停用音訊（擷取失敗）；1 = 設定錯誤
 *     4. 封包*：12 位元組標頭 ＋ payload
 *          標頭 = 8 位元組 (flags|pts) ＋ 4 位元組 payload 大小（皆大端）
 *          bit63 = session、bit62 = config、bit61 = key frame，其餘 61 位元為 PTS（微秒）
 *     raw 音訊的 payload 是 48000Hz／雙聲道／16-bit 小端 PCM（AudioConfig），
 *     每包最多 1024 樣本框（4096 位元組）。
 *
 * PTS 時基：AudioRecord.getTimestamp(TIMEBASE_MONOTONIC) 的 nanoTime／1000，
 * 即 CLOCK_MONOTONIC 微秒；與 App 端的 System.nanoTime()／1000 同一時鐘（同一台機器同一次開機），
 * 所以可以直接拿來對齊兩個程序、兩條音訊來源的時間軸。
 */
object Scrcpy {
    /** 必須與 assets/scrcpy-server.jar 的版本完全一致，否則伺服器拒絕啟動。 */
    const val VERSION = "5.0.1"

    /** 打包在 assets 內的檔名與完整性資訊。helper 以 shell 權限執行此 jar，故執行前必須驗證雜湊。 */
    const val JAR_ASSET = "scrcpy-server.jar"
    const val JAR_SHA256 = "764eb6f79811d5211fe9df341120882ba9994c7a61b897d7bf3fb662e53bc536"
    const val JAR_SIZE = 733930L

    const val SERVER_MAIN_CLASS = "com.genymobile.scrcpy.Server"

    const val SAMPLE_RATE = 48000
    const val CHANNELS = 2
    const val BYTES_PER_SAMPLE = 2
    const val BYTES_PER_FRAME = CHANNELS * BYTES_PER_SAMPLE

    const val DEVICE_NAME_LEN = 64
    const val FRAME_HEADER_LEN = 12

    /** "raw" 的 4 位元組 ASCII（AudioCodec.RAW）。 */
    const val CODEC_RAW = 0x00726177

    /** 單一封包大小的合理上限；超過視為協定錯誤（避免被壞資料騙去配置巨大陣列）。 */
    const val MAX_PACKET_BYTES = 1 shl 20

    private const val FLAG_SESSION = 1L shl 63
    private const val FLAG_CONFIG = 1L shl 62
    private const val PTS_MASK = (1L shl 61) - 1

    internal fun isSession(v: Long) = (v and FLAG_SESSION) != 0L
    internal fun isConfig(v: Long) = (v and FLAG_CONFIG) != 0L
    internal fun pts(v: Long) = v and PTS_MASK

    /** scid → 抽象 socket 名稱（DesktopConnection.getSocketName：scrcpy_%08x，-1 為 "scrcpy"）。 */
    fun socketName(scid: Int): String =
        if (scid == -1) "scrcpy" else "scrcpy_" + String.format("%08x", scid)

    // ── 音訊來源名稱（AudioSource.java） ──
    const val SRC_VOICE_CALL = "voice-call"
    const val SRC_VOICE_UPLINK = "voice-call-uplink"
    const val SRC_VOICE_DOWNLINK = "voice-call-downlink"
    const val SRC_MIC = "mic"
    const val SRC_MIC_COMM = "mic-voice-communication"
    const val SRC_MIC_RECOG = "mic-voice-recognition"
    const val SRC_PLAYBACK = "playback"

    /** helper 只接受這些來源名稱（以 shell 身分執行的程序不該把任意字串當參數）。 */
    val KNOWN_SOURCES: Set<String> = setOf(
        SRC_VOICE_CALL, SRC_VOICE_UPLINK, SRC_VOICE_DOWNLINK, SRC_MIC,
        SRC_MIC_COMM, SRC_MIC_RECOG, SRC_PLAYBACK
    )

    fun isKnownSource(name: String?): Boolean = name != null && name in KNOWN_SOURCES

    /**
     * 組出啟動參數（不含 app_process 與 main class）。
     * 只開音訊、不開影像與控制通道，並關掉所有會碰系統設定的選項：
     *  - cleanup=false：不另外啟動 CleanUp 程序（它只負責還原螢幕相關設定，我們不動這些）
     *  - stay_awake／show_touches／power_on／clipboard_autosync 全部明確關閉
     */
    fun serverArgs(scid: Int, source: String, audioDup: Boolean = false): List<String> {
        val a = ArrayList<String>()
        a += VERSION
        a += "scid=" + Integer.toHexString(scid)
        a += "log_level=info"
        a += "tunnel_forward=true"
        a += "video=false"
        a += "control=false"
        a += "audio=true"
        a += "audio_codec=raw"
        a += "audio_source=$source"
        if (audioDup) a += "audio_dup=true"
        a += "cleanup=false"
        a += "stay_awake=false"
        a += "show_touches=false"
        a += "power_on=false"
        a += "clipboard_autosync=false"
        // 保留 dummy byte、device meta、stream meta、frame meta（預設值）：
        // 我們需要 PTS 才能補缺口，且 dummy byte 讓連線問題能被及早偵測
        return a
    }
}

/**
 * 串流解析器：允許資料在任意位置被切開（socket read 的邊界無法預期）。
 * 回呼中的 data 只在回呼期間有效，呼叫端若要保留必須自行複製。
 */
class ScrcpyStreamParser(
    private val expectDummyByte: Boolean = true,
    private val expectDeviceMeta: Boolean = true,
    private val expectStreamMeta: Boolean = true,
    private val expectFrameMeta: Boolean = true,
    private val listener: Listener
) {
    interface Listener {
        fun onDeviceName(name: String) {}
        /** 收到 stream meta 且為 raw。 */
        fun onStreamHeader(codecId: Int) {}
        /** 伺服器明確停用音訊：error=false 為擷取失敗（例如 Android 11 螢幕鎖定）；error=true 為設定錯誤。 */
        fun onStreamDisabled(error: Boolean) {}
        fun onPacket(ptsUs: Long, config: Boolean, data: ByteArray, off: Int, len: Int)
        fun onProtocolError(message: String) {}
    }

    enum class Stage { DUMMY, DEVICE_META, STREAM_META, FRAME_HEADER, FRAME_PAYLOAD, RAW, DISABLED, FAILED }

    var stage: Stage = firstStage()
        private set

    val failed: Boolean get() = stage == Stage.FAILED
    val disabled: Boolean get() = stage == Stage.DISABLED

    /** 已成功解出的封包數與 payload 位元組，供診斷。 */
    var packets = 0L
        private set
    var payloadBytes = 0L
        private set

    private val head = ByteArray(Scrcpy.DEVICE_NAME_LEN)
    private var fill = 0

    private var payload = ByteArray(4096)
    private var payloadSize = 0
    private var payloadFill = 0
    private var payloadPts = 0L
    private var payloadConfig = false

    private fun firstStage(): Stage = when {
        expectDummyByte -> Stage.DUMMY
        expectDeviceMeta -> Stage.DEVICE_META
        expectStreamMeta -> Stage.STREAM_META
        expectFrameMeta -> Stage.FRAME_HEADER
        else -> Stage.RAW
    }

    private fun afterDummy(): Stage = when {
        expectDeviceMeta -> Stage.DEVICE_META
        expectStreamMeta -> Stage.STREAM_META
        expectFrameMeta -> Stage.FRAME_HEADER
        else -> Stage.RAW
    }

    private fun afterDeviceMeta(): Stage = when {
        expectStreamMeta -> Stage.STREAM_META
        expectFrameMeta -> Stage.FRAME_HEADER
        else -> Stage.RAW
    }

    private fun fail(msg: String) {
        stage = Stage.FAILED
        listener.onProtocolError(msg)
    }

    /** 從 [buf] 取最多 need - fill 個位元組進 head，回傳實際取走的數量。 */
    private fun take(buf: ByteArray, p: Int, end: Int, need: Int): Int {
        val n = minOf(need - fill, end - p)
        System.arraycopy(buf, p, head, fill, n)
        fill += n
        return n
    }

    fun feed(buf: ByteArray, off: Int, len: Int) {
        var p = off
        val end = off + len
        while (p < end) {
            when (stage) {
                Stage.DUMMY -> {
                    p++                                  // 內容無意義，只是讓用戶端能 read() 偵測連線
                    stage = afterDummy()
                }
                Stage.DEVICE_META -> {
                    p += take(buf, p, end, Scrcpy.DEVICE_NAME_LEN)
                    if (fill == Scrcpy.DEVICE_NAME_LEN) {
                        var n = 0
                        while (n < fill && head[n] != 0.toByte()) n++
                        val name = String(head, 0, n, Charsets.UTF_8)
                        fill = 0
                        stage = afterDeviceMeta()
                        listener.onDeviceName(name)
                    }
                }
                Stage.STREAM_META -> {
                    p += take(buf, p, end, 4)
                    if (fill == 4) {
                        val id = ((head[0].toInt() and 0xff) shl 24) or ((head[1].toInt() and 0xff) shl 16) or
                                ((head[2].toInt() and 0xff) shl 8) or (head[3].toInt() and 0xff)
                        fill = 0
                        when (id) {
                            0 -> { stage = Stage.DISABLED; listener.onStreamDisabled(false) }
                            1 -> { stage = Stage.DISABLED; listener.onStreamDisabled(true) }
                            Scrcpy.CODEC_RAW -> {
                                stage = if (expectFrameMeta) Stage.FRAME_HEADER else Stage.RAW
                                listener.onStreamHeader(id)
                            }
                            else -> fail("非預期的 codec id: 0x" + Integer.toHexString(id))
                        }
                    }
                }
                Stage.FRAME_HEADER -> {
                    p += take(buf, p, end, Scrcpy.FRAME_HEADER_LEN)
                    if (fill == Scrcpy.FRAME_HEADER_LEN) {
                        var v = 0L
                        for (i in 0 until 8) v = (v shl 8) or (head[i].toLong() and 0xff)
                        val size = ((head[8].toInt() and 0xff) shl 24) or ((head[9].toInt() and 0xff) shl 16) or
                                ((head[10].toInt() and 0xff) shl 8) or (head[11].toInt() and 0xff)
                        fill = 0
                        if (Scrcpy.isSession(v)) {
                            fail("音訊串流出現 session 封包")
                        } else if (size < 0 || size > Scrcpy.MAX_PACKET_BYTES) {
                            fail("封包大小異常: $size")
                        } else if (size > 0) {
                            payloadSize = size
                            payloadFill = 0
                            payloadPts = Scrcpy.pts(v)
                            payloadConfig = Scrcpy.isConfig(v)
                            stage = Stage.FRAME_PAYLOAD
                        }
                        // size == 0：空封包，直接等下一個標頭
                    }
                }
                Stage.FRAME_PAYLOAD -> {
                    val avail = end - p
                    if (payloadFill == 0 && avail >= payloadSize) {
                        // 整個 payload 都在這次讀取內：零複製直接交出去。
                        // deliver() 會把 payloadSize 歸零，所以位移量必須先存下來。
                        val size = payloadSize
                        deliver(buf, p, size)
                        p += size
                    } else {
                        if (payload.size < payloadSize) payload = ByteArray(payloadSize)
                        val n = minOf(payloadSize - payloadFill, avail)
                        System.arraycopy(buf, p, payload, payloadFill, n)
                        payloadFill += n
                        p += n
                        if (payloadFill == payloadSize) deliver(payload, 0, payloadSize)
                    }
                }
                Stage.RAW -> {
                    packets++
                    payloadBytes += (end - p)
                    listener.onPacket(-1L, false, buf, p, end - p)
                    p = end
                }
                Stage.DISABLED, Stage.FAILED -> p = end
            }
        }
    }

    private fun deliver(data: ByteArray, off: Int, len: Int) {
        val pts = payloadPts
        val config = payloadConfig
        payloadFill = 0
        payloadSize = 0
        stage = Stage.FRAME_HEADER
        packets++
        payloadBytes += len
        listener.onPacket(pts, config, data, off, len)
    }
}
