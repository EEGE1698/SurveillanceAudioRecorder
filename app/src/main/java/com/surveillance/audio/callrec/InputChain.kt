package com.surveillance.audio.callrec

/**
 * App 內來源鏈的決策狀態機（純 Kotlin，可在 JVM 單元測試）。
 *
 * 單一 AudioRecord 逐一嘗試「候選來源 × 取樣格式」：
 *  - 打得開、聽得到聲音 → 接受，之後不再翻案
 *  - 打不開（建構失敗、格式不支援、啟動失敗）→ 同一來源換下一個格式；格式用盡換下一個來源
 *  - 打得開但窗口內全零 → 換下一個來源（同一來源換格式不會讓全零變有聲，直接跳過）
 *  - 最後一個候選永遠不拒絕（沒有下一個可換）
 *
 * 實際開 AudioRecord 與切換由 ChunkedAudioRecorder 的錄音迴圈執行；這裡只決定「下一步試什麼」。
 * 多執行緒：迴圈執行緒呼叫 nextChoice／skipCandidate／opened／onBatch，
 * 計時器執行緒只呼叫 verdict，故相關狀態皆為 @Volatile，判定本身（ProbeJudge）有同步。
 */
data class ChainRequest(
    val candidates: List<InputCandidate>,
    val incoming: Boolean,
    /** candidates[0] 是否為上次實測可用的方案。 */
    val learnedFirst: Boolean
)

class InputChain(
    private val req: ChainRequest,
    private val formats: List<Pair<Int, Boolean>>,
    private val clock: () -> Long
) {
    data class Choice(
        val candidate: InputCandidate,
        val index: Int,
        val rate: Int,
        val mono: Boolean,
        val isLast: Boolean
    )

    private val candidates = req.candidates
    private var candIdx = 0
    private var fmtIdx = 0

    @Volatile private var judge: ProbeJudge? = null
    @Volatile private var startedAt = 0L

    /** 目前已打開的組合。 */
    @Volatile var current: Choice? = null
        private set

    /** 已確認出過聲的候選（接受後永久有效）。 */
    @Volatile var accepted: InputCandidate? = null
        private set

    /** 是否至少嘗試過一個組合。 */
    @Volatile var attempts = 0
        private set

    val size: Int get() = candidates.size

    /** 下一個要試的組合；用盡回 null。 */
    fun nextChoice(): Choice? {
        while (candIdx < candidates.size) {
            if (fmtIdx >= formats.size) { candIdx++; fmtIdx = 0; continue }
            val f = formats[fmtIdx++]
            attempts++
            return Choice(candidates[candIdx], candIdx, f.first, f.second, candIdx == candidates.size - 1)
        }
        return null
    }

    /** 放棄目前這個來源（打開了但無聲）：下一次 nextChoice 從下一個來源開始。 */
    fun skipCandidate() {
        candIdx++
        fmtIdx = 0
        current = null
        judge = null
    }

    /** 組合已成功打開，開始計時。 */
    fun opened(c: Choice) {
        current = c
        startedAt = clock()
        val farEnd = c.candidate.coverage != Coverage.USER
        judge = ProbeJudge(ProbePolicy.windowMs(c.index, c.isLast, req.incoming,
            req.learnedFirst && c.index == 0, farEnd))
    }

    /** 每批資料的峰值（0～1）。 */
    fun onBatch(peak: Float) {
        val j = judge ?: return
        j.onSound(peak)
        if (accepted == null && j.isAccepted()) accepted = current?.candidate
    }

    fun verdict(): ProbeJudge.Verdict {
        val j = judge ?: return ProbeJudge.Verdict.PENDING
        return j.verdict(clock() - startedAt)
    }

    /** 診斷用的一行描述。 */
    fun describe(): String {
        val c = current
        return "候選=${candidates.joinToString(">") { it.id }} 目前=" +
            (if (c == null) "無" else "${c.candidate.id}@${c.rate}Hz/${if (c.mono) "單" else "雙"}聲道") +
            " 已出聲=${accepted?.id ?: "無"}"
    }
}
