package com.surveillance.audio.storage

/**
 * 「檔名順序」設定畫面背後的狀態（第二十輪）。純 Kotlin，JVM 上可直接測試；畫面只負責顯示與按鈕。
 *
 * 畫面上永遠列出 6 個項目（類型、日期、時間、場次碼、段號、自訂名稱），使用者用上移／下移調整順序。
 * 儲存的順序字串由 [order] 產生，再經 [NameTemplate.normalizeOrder] 保證合法——
 * 也就是說不論畫面怎麼操作，存下去的設定一定能產生合法、不重複的檔名。
 */
class NameOrderModel(order: String?, label: String?, padSeq: Boolean) {

    private val items = ArrayList<NameTemplate.Token>(6)

    /** 目前輸入的自訂名稱（原樣，尚未清洗）。實際用在檔名的是 [cleanLabel]。 */
    var label: String = label.orEmpty()
    var padSeq: Boolean = padSeq

    init {
        loadOrder(order)
    }

    private fun loadOrder(order: String?) {
        items.clear()
        for (c in NameTemplate.normalizeOrder(order)) NameTemplate.Token.of(c)?.let { items.add(it) }
        // 設定裡沒有 L（預設順序就沒有）：畫面上仍要有這一列，放在最後
        if (NameTemplate.Token.LABEL !in items) items.add(NameTemplate.Token.LABEL)
    }

    val size: Int get() = items.size

    fun tokenAt(i: Int): NameTemplate.Token = items[i]

    /** 目前由上到下的項目（複本）。 */
    fun tokens(): List<NameTemplate.Token> = ArrayList(items)

    fun canMoveUp(i: Int): Boolean = i in 1 until items.size
    fun canMoveDown(i: Int): Boolean = i in 0 until items.size - 1

    /** 上移一格；回傳該項目的新位置（不能移就維持原位）。 */
    fun moveUp(i: Int): Int {
        if (!canMoveUp(i)) return i
        java.util.Collections.swap(items, i, i - 1)
        return i - 1
    }

    /** 下移一格；回傳該項目的新位置（不能移就維持原位）。 */
    fun moveDown(i: Int): Int {
        if (!canMoveDown(i)) return i
        java.util.Collections.swap(items, i, i + 1)
        return i + 1
    }

    fun reset() {
        loadOrder(NameTemplate.DEFAULT_ORDER)
        label = ""
        padSeq = false
    }

    fun cleanLabel(): String = NameTemplate.sanitizeLabel(label)

    /**
     * 要存進設定的順序字串。自訂名稱是空的、又排在最後時省略 L，
     * 這樣沒動過任何設定就存回預設的 `TDHSN`；自訂名稱是空但排在中間，L 保留，下次輸入名稱時位置還在。
     */
    fun order(): String {
        val sb = StringBuilder()
        for (t in items) sb.append(t.code)
        val raw = if (cleanLabel().isEmpty() && items.last() == NameTemplate.Token.LABEL) sb.substring(0, sb.length - 1) else sb.toString()
        return NameTemplate.normalizeOrder(raw)
    }

    /** 跟出廠設定完全一樣（舊版檔名格式）。 */
    fun isDefault(): Boolean {
        if (padSeq || cleanLabel().isNotEmpty()) return false
        // 沒有自訂名稱時 L 的位置不影響檔名，所以比對時略過 L
        return order().filter { it != NameTemplate.Token.LABEL.code } == NameTemplate.DEFAULT_ORDER
    }

    /** 一行文字描述目前的順序，例如「類型 → 日期 → 時間 → 場次碼 → 段號」。沒有填自訂名稱就不列那一項。 */
    fun describe(): String {
        val lab = cleanLabel()
        val parts = ArrayList<String>(items.size)
        for (t in items) {
            if (t == NameTemplate.Token.LABEL) { if (lab.isNotEmpty()) parts.add("「$lab」") } else parts.add(t.label)
        }
        return parts.joinToString(" → ") + if (padSeq) "（段號補零）" else ""
    }

    /** 預覽用檔名：場次碼與段號用示範值。 */
    fun preview(type: String, date: String, time: String): String =
        NameTemplate.format(order(), label, padSeq, type, date, time, "ab12cd", if (type == "BOOKMARK") null else 3)
}
