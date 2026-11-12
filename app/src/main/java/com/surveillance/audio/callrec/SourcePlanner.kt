package com.surveillance.audio.callrec

/**
 * 通話錄音「用哪條路、用哪個音源」的決策（純 Kotlin，可在 JVM 單元測試）。
 *
 * 各 Android 版本實際擋在哪裡（皆已對照 AOSP／LineageOS 各版 frameworks/av 原始碼逐版核對）：
 *
 *  Android 4.4～8.1（API 19～27）
 *    AudioPolicyService 對 VOICE_CALL／上下行沒有權限檢查（4.4、5.1、6.0 的「legacy 輸入」不查；
 *    7.x／8.x 只在裝置回報 TELEPHONY_RX 時才要求 CAPTURE_AUDIO_OUTPUT），
 *    因此一般 App 只要有 RECORD_AUDIO 就可能直接錄到雙方——能不能成取決於機型 HAL。
 *    → 「App 內來源鏈」：通話開始時把 AudioRecord 的來源依序換成 VOICE_CALL → … → MIC 逐一試。
 *
 *  Android 9（API 28）
 *    AudioPolicyInterfaceImpl 對 VOICE_UPLINK／DOWNLINK／CALL 明確要求 CAPTURE_AUDIO_OUTPUT，
 *    一般 App 會被拒絕。→ 只剩麥克風類來源（本機端）。
 *
 *  Android 10（API 29）
 *    通話中（MODE_IN_CALL）一般 App 的錄音串流被靜音；但 AudioPolicyService 對「無障礙服務」所屬的 UID
 *    有例外：該 UID 處於前景服務等級（isA11yOnTop）時，VOICE_RECOGNITION 來源不被靜音。
 *    我們的錄音服務本來就是前景服務，所以只要使用者啟用本 App 的無障礙服務即可。只錄得到本機端。
 *
 *  Android 11+（API 30+）
 *    只有 shell（uid 2000）有 CAPTURE_AUDIO_OUTPUT。透過 Shizuku 取得 shell 身分執行 scrcpy-server，
 *    可錄到雙方（取決於 HAL），並且 shell 的麥克風不會被通話靜音。
 *    無障礙那條路（VOICE_RECOGNITION）在 11+ 仍可作為「只錄本機端」的備援。
 */
enum class Coverage { BOTH, USER, REMOTE, UNKNOWN }

/** android.media.MediaRecorder.AudioSource 的整數值（此檔刻意不引用 Android 類別）。 */
object AndroidSource {
    const val MIC = 1
    const val VOICE_UPLINK = 2
    const val VOICE_DOWNLINK = 3
    const val VOICE_CALL = 4
    const val VOICE_RECOGNITION = 6
    const val VOICE_COMMUNICATION = 7

    fun name(s: Int): String = when (s) {
        MIC -> "MIC"
        VOICE_UPLINK -> "VOICE_UPLINK"
        VOICE_DOWNLINK -> "VOICE_DOWNLINK"
        VOICE_CALL -> "VOICE_CALL"
        5 -> "CAMCORDER"
        VOICE_RECOGNITION -> "VOICE_RECOGNITION"
        VOICE_COMMUNICATION -> "VOICE_COMMUNICATION"
        else -> "SOURCE_$s"
    }
}

/** App 內來源鏈的一個候選。 */
data class InputCandidate(val source: Int, val coverage: Coverage) {
    val id: String get() = "app:" + AndroidSource.name(source)
}

/** helper（scrcpy-server）的一條擷取通道。 */
data class HelperLane(val source: String, val dup: Boolean = false)

/** helper 的一個方案：一或兩條通道混成一個檔。 */
data class HelperPlan(
    val id: String,
    val lanes: List<HelperLane>,
    val coverage: Coverage,
    val experimental: Boolean = false
)

/** 通話中的「環境錄音」要用哪個輸入。 */
enum class AmbientInput { MIC, A11Y_RECOGNITION, APP_CHAIN }

object SourcePlanner {

    /** scrcpy 音訊需要 Android 11。 */
    const val HELPER_MIN_SDK = 30

    /** AudioPlaybackCapture（scrcpy 的 playback 來源）需要 Android 13。 */
    const val PLAYBACK_MIN_SDK = 33

    /**
     * App 內來源鏈（舊機，以及無障礙備援）。
     * @param a11yEnabled 本 App 的無障礙服務是否已啟用（API 29+ 才有意義）
     */
    fun appChain(sdk: Int, a11yEnabled: Boolean): List<InputCandidate> = when {
        // 順序的理由：VOICE_CALL 成功就能錄到雙方，所以排第一；它沒聲音時退到 MIC
        // （通話中 MIC 仍可用，開擴音時還會收到對方），MIC 也被 HAL 靜音才輪到
        // 處理方式不同的 VOICE_RECOGNITION／VOICE_COMMUNICATION。
        sdk <= 27 -> listOf(
            InputCandidate(AndroidSource.VOICE_CALL, Coverage.BOTH),
            InputCandidate(AndroidSource.MIC, Coverage.USER),
            InputCandidate(AndroidSource.VOICE_RECOGNITION, Coverage.USER),
            InputCandidate(AndroidSource.VOICE_COMMUNICATION, Coverage.USER)
        )
        // 9：沒有 VOICE_CALL 可用；MIC 在通話中仍可錄（本機端＋擴音漏音），
        // 少數機型的 MIC 會被 HAL 靜音，才退到其他麥克風類來源。
        sdk == 28 -> listOf(
            InputCandidate(AndroidSource.MIC, Coverage.USER),
            InputCandidate(AndroidSource.VOICE_RECOGNITION, Coverage.USER),
            InputCandidate(AndroidSource.VOICE_COMMUNICATION, Coverage.USER)
        )
        // 29+：一般 App 的錄音通話中被靜音；只有無障礙 UID 的 VOICE_RECOGNITION 例外
        else -> if (a11yEnabled) listOf(InputCandidate(AndroidSource.VOICE_RECOGNITION, Coverage.USER))
                else emptyList()
    }

    /** 學習紀錄用的「只剩麥克風」方案識別碼。 */
    const val APP_MIC_ID = "app:MIC"
    const val HELPER_MIC_ID = "h:mic"

    /**
     * 嘗試 AudioRecord 格式的順序：先用 session 的格式（不必轉換），
     * 不行再退到電話線路常見的 16k／8k 單聲道，最後才是高取樣率。
     */
    fun formatCandidates(sessRate: Int, sessMono: Boolean): List<Pair<Int, Boolean>> {
        val out = LinkedHashSet<Pair<Int, Boolean>>()
        out += sessRate to sessMono
        out += 16000 to true
        out += 8000 to true
        out += 44100 to true
        out += 48000 to true
        return out.toList()
    }

    /** helper 方案，依優先順序。 */
    fun helperPlans(sdk: Int): List<HelperPlan> {
        if (sdk < HELPER_MIN_SDK) return emptyList()
        return listOf(
            HelperPlan("h:call", listOf(HelperLane(Scrcpy.SRC_VOICE_CALL)), Coverage.BOTH),
            HelperPlan("h:down+mic",
                listOf(HelperLane(Scrcpy.SRC_VOICE_DOWNLINK), HelperLane(Scrcpy.SRC_MIC)), Coverage.BOTH),
            HelperPlan("h:down+up",
                listOf(HelperLane(Scrcpy.SRC_VOICE_DOWNLINK), HelperLane(Scrcpy.SRC_VOICE_UPLINK)), Coverage.BOTH),
            HelperPlan("h:mic", listOf(HelperLane(Scrcpy.SRC_MIC)), Coverage.USER)
        )
    }

    /**
     * 網路電話（LINE、WhatsApp 等）。它們不走電信 VOICE_CALL，對方聲音是 App 自己播放的，
     * 要靠 scrcpy 的 playback 來源（AudioPlaybackCapture，Android 13+）＋ audio_dup 才不會把喇叭靜音。
     * 實驗性：各 App 可自行選擇不被擷取，且各機型行為不一，預設關閉。
     */
    fun voipPlan(sdk: Int): HelperPlan? {
        if (sdk < PLAYBACK_MIN_SDK) return null
        return HelperPlan("h:voip",
            listOf(HelperLane(Scrcpy.SRC_PLAYBACK, dup = true), HelperLane(Scrcpy.SRC_MIC)),
            Coverage.BOTH, experimental = true)
    }

    /** 把上次實測可用的方案排到最前面（其餘維持原順序）。 */
    fun <T> preferLearned(items: List<T>, learnedId: String?, idOf: (T) -> String): List<T> {
        if (learnedId == null) return items
        val hit = items.firstOrNull { idOf(it) == learnedId } ?: return items
        return listOf(hit) + items.filter { it !== hit }
    }

    /**
     * 依學習紀錄排序，並回報「學到的方案是否生效」。
     * 學到的若是「只剩麥克風」：連續多通電話都只有麥克風出聲，之後直接只用它，
     * 不再每通電話都花幾秒去探測注定無聲的方案（探測期間本機端的聲音也錄不到）。
     */
    fun <T> orderForLearned(items: List<T>, learnedId: String?, micId: String, idOf: (T) -> String): Pair<List<T>, Boolean> {
        if (learnedId == null) return items to false
        val hit = items.firstOrNull { idOf(it) == learnedId } ?: return items to false
        if (learnedId == micId) return listOf(hit) to true
        return (listOf(hit) + items.filter { it !== hit }) to true
    }

    /**
     * 通話中「環境錄音」要用哪個輸入。
     *  - 舊機（≤ 9）：由來源鏈同時負責環境與通話
     *  - 10+ 且無障礙已啟用：VOICE_RECOGNITION（無障礙 UID 的靜音例外）
     *  - 其餘：維持 MIC——通話中多半被系統靜音，如實記錄為空白
     */
    fun ambientInput(sdk: Int, a11yEnabled: Boolean): AmbientInput = when {
        sdk <= 28 -> AmbientInput.APP_CHAIN
        a11yEnabled -> AmbientInput.A11Y_RECOGNITION
        else -> AmbientInput.MIC
    }
}

/**
 * 探測判定：一個方案在通話中「有沒有真的送出聲音」。
 *
 * 以牆鐘判定而非累計資料量：VOICE_* 來源沒聲音時可能完全不送資料（read 阻塞），
 * 資料量不會增加，累計式判定永遠等不到結論。
 *
 * 判準是「數位全零」（峰值低於 4/32768）而不是「很小聲」：
 * 被系統靜音或 HAL 不給資料時才會是全零，真實麥克風的底噪遠高於此。
 * 一旦聽到過聲音就永久接受（之後對方沉默不能把方案翻案）。
 */
class ProbeJudge(
    private val rejectAfterMs: Long,
    private val soundPeak: Float = 4f / 32768f,
    private val minSoundHits: Int = 2
) {
    enum class Verdict { PENDING, ACCEPTED, REJECTED }

    private var hits = 0
    private var accepted = false

    /** 每收到一批資料就呼叫一次（peak 為該批峰值 0～1）。 */
    @Synchronized
    fun onSound(peak: Float) {
        if (accepted) return
        if (peak >= soundPeak) {
            hits++
            if (hits >= minSoundHits) accepted = true
        }
    }

    @Synchronized
    fun verdict(elapsedMs: Long): Verdict = when {
        accepted -> Verdict.ACCEPTED
        elapsedMs >= rejectAfterMs -> Verdict.REJECTED
        else -> Verdict.PENDING
    }

    @Synchronized
    fun isAccepted(): Boolean = accepted
}

/**
 * 探測窗口：一個方案要在多久之內「出聲」才算數，否則換下一個。
 *
 * 為什麼不能一律 N 秒：
 *  - 有「對方端」涵蓋的來源（VOICE_CALL、下行），在撥出電話的響鈴期間本來就可能全零，
 *    窗口太短會把正常的來源誤判成壞掉，白白退到只有本機端的方案。
 *  - 麥克風類來源（涵蓋本機端）活著的時候一定有底噪，與通話方向無關，幾秒沒聲音就是被靜音了。
 *  - 已經實測過可用的方案（學習紀錄）不該因為對方暫時沒說話就被翻案，給很長的窗口。
 *  - 最後一個候選沒有下一個可換，永遠不拒絕。
 */
object ProbePolicy {
    const val INCOMING_FIRST_MS = 6_000L
    const val OUTGOING_FIRST_MS = 30_000L
    const val MIC_LIKE_MS = 4_000L
    const val LATER_FAR_END_MS = 8_000L
    const val LEARNED_MS = 90_000L
    const val NEVER_MS = Long.MAX_VALUE / 4

    /**
     * @param index    在候選序列中的位置（0 = 第一個）
     * @param isLast   是否最後一個候選
     * @param incoming 是否來電（響鈴後接聽）；撥出為 false
     * @param learned  此候選是否為上次實測可用的方案
     * @param farEnd   此候選是否涵蓋對方端
     */
    fun windowMs(index: Int, isLast: Boolean, incoming: Boolean, learned: Boolean, farEnd: Boolean): Long = when {
        isLast -> NEVER_MS
        learned && index == 0 -> LEARNED_MS
        !farEnd -> MIC_LIKE_MS
        index == 0 -> if (incoming) INCOMING_FIRST_MS else OUTGOING_FIRST_MS
        else -> LATER_FAR_END_MS
    }
}

/**
 * 學習紀錄：記住哪個方案「真的出過聲」，下次通話直接用，省下探測時間。
 *
 *  - 有對方端涵蓋的方案出聲 → 記為學到的方案，清掉「只剩麥克風」的連續計數。
 *  - 只有麥克風出聲 → 連續計數加一；連續 [micStreakToLock] 通都如此，就鎖定為只用麥克風
 *    （鎖定期間不更新時間戳，七天到期後會重新探測，避免永久卡死在最差的方案）。
 *  - 紀錄七天後失效。
 * scope 區分「helper 方案」與「App 內來源鏈」，兩者的識別碼不通用。
 */
class PlanLearner(
    private val kv: KeyValueStore,
    private val clock: () -> Long,
    private val ttlMs: Long = 7L * 24 * 3600 * 1000,
    private val micStreakToLock: Int = 2
) {
    private fun kId(scope: String) = "pl_${scope}_id"
    private fun kAt(scope: String) = "pl_${scope}_at"
    private fun kStreak(scope: String) = "pl_${scope}_streak"

    fun learnedId(scope: String): String? {
        val id = kv.getString(kId(scope), null) ?: return null
        val at = kv.getLong(kAt(scope), 0L)
        if (clock() - at !in 0..ttlMs) { clear(scope); return null }
        return id
    }

    /** @param acceptedId 這通電話中「有聽到聲音」的方案識別碼；null = 沒有任何方案出聲（不更動紀錄）。 */
    fun record(scope: String, acceptedId: String?, micId: String) {
        if (acceptedId == null) return
        val now = clock()
        if (acceptedId != micId) {
            kv.putString(kId(scope), acceptedId)
            kv.putLong(kAt(scope), now)
            kv.remove(kStreak(scope))
            return
        }
        val streak = kv.getLong(kStreak(scope), 0L) + 1
        kv.putLong(kStreak(scope), streak)
        val cur = learnedId(scope)
        if (streak >= micStreakToLock && cur != micId) {
            kv.putString(kId(scope), micId)
            kv.putLong(kAt(scope), now)
        }
    }

    fun clear(scope: String) {
        kv.remove(kId(scope)); kv.remove(kAt(scope)); kv.remove(kStreak(scope))
    }

    fun clearAll() { clear("helper"); clear("app") }

    fun summary(): String {
        val h = learnedId("helper"); val a = learnedId("app")
        return "helper=${h ?: "未學習"}　app=${a ?: "未學習"}"
    }
}
