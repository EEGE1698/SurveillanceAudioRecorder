package com.surveillance.audio.storage

/**
 * 新錄音檔名的「組成順序」（第二十輪）。純 Kotlin，沒有 Android 相依，JVM 上可直接測試。
 *
 * 檔名由幾個「組成項目」用底線串起來，順序由使用者決定：
 *
 *   T 類型（REC 環境錄音／CALL 通話／BOOKMARK 重點）　D 日期（20261112）　H 時間（153000）
 *   S 場次碼（6 碼，同一次錄音共用）　N 段號（第幾段，重點檔沒有）　L 自訂名稱（選填，例如「辦公室」）
 *
 * 預設順序 `TDHSN` 產生的檔名與舊版完全相同（REC_20261112_153000_ab12cd_3.aac）。
 *
 * 安全設計（改名順序不能弄壞錄音本身）：
 *  - 日期、時間、場次碼、段號、類型是**必備**項目：它們合起來保證檔名不重複，而且「通話」分頁靠類型辨識。
 *    使用者只能調整順序、加上自訂名稱，不能拿掉它們；損壞的設定值會被補齊成合法順序（[normalizeOrder]）。
 *  - 自訂名稱經過清洗（[sanitizeLabel]）：不含路徑／非法字元、不含底線（底線是項目分隔符）、
 *    不會剛好等於 REC／CALL／BOOKMARK（否則會被誤判成別的類型）。
 *  - [format] **永遠回傳合法檔名**：組出來的名稱若通不過 [sanitizeAacName]（太長、非法字元），
 *    就退回舊版格式。呼叫端不需要處理失敗。
 */
object NameTemplate {

    /** 組成項目。[code] 是存進設定的單字元代號。 */
    enum class Token(val code: Char, val label: String, val required: Boolean) {
        TYPE('T', "類型", true),
        DATE('D', "日期", true),
        TIME('H', "時間", true),
        SESSION('S', "場次碼", true),
        SEQ('N', "段號", true),
        LABEL('L', "自訂名稱", false);

        companion object {
            fun of(code: Char): Token? = values().firstOrNull { it.code == code }
        }
    }

    /** 檔案類型（用來在清單上分頁、標示）。 */
    enum class Kind { CALL, BOOKMARK, REC, OTHER }

    /** 不用 const：const 會被編譯器內嵌到呼叫端，改了這裡其他類別卻還是舊值。 */
    val DEFAULT_ORDER: String = "TDHSN"
    const val LABEL_MAX_CHARS = 20

    private val REQUIRED_IN_DEFAULT_ORDER = listOf('T', 'D', 'H', 'S', 'N')
    private val RESERVED_WORDS = setOf("REC", "CALL", "BOOKMARK")
    private val ILLEGAL = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    /**
     * 把任何字串整理成合法的順序字串：只留已知代號（不分大小寫）、重複的只留第一個、
     * 缺少的必備項目依預設順序補在最後。null、空字串、亂碼都會得到合法結果。結果是冪等的。
     */
    fun normalizeOrder(raw: String?): String {
        val seen = LinkedHashSet<Char>()
        for (ch in raw.orEmpty()) {
            val c = ch.uppercaseChar()
            if (Token.of(c) != null) seen.add(c)
        }
        for (c in REQUIRED_IN_DEFAULT_ORDER) seen.add(c)
        return seen.joinToString("")
    }

    /**
     * 清洗自訂名稱：去掉非法字元與控制字元、空白與底線改成「-」、去掉開頭的「.」「-」、
     * 最多 [LABEL_MAX_CHARS] 個字，且不能剛好等於類型字樣。清完是空的就回傳空字串（代表不使用）。
     * 表情符號（代理對）整組保留；落單的代理字元（貼上被截斷的表情符號）寫進檔名會變成「?」，一律丟掉。
     */
    fun sanitizeLabel(raw: String?): String {
        if (raw == null) return ""
        val src = raw.trim()
        val sb = StringBuilder()
        var lastDash = false
        var i = 0
        while (i < src.length) {
            val ch = src[i]
            i++
            if (Character.isHighSurrogate(ch)) {
                if (i < src.length && Character.isLowSurrogate(src[i])) { sb.append(ch).append(src[i]); i++; lastDash = false }
                continue
            }
            if (Character.isLowSurrogate(ch)) continue
            val out: Char? = when {
                ch.isISOControl() -> null
                ch in ILLEGAL -> null
                ch.isWhitespace() || ch == '_' || ch == '-' -> '-'
                else -> ch
            }
            if (out == null) continue
            if (out == '-') { if (!lastDash) sb.append('-'); lastDash = true } else { sb.append(out); lastDash = false }
        }
        var s = sb.toString().trim('-', '.')
        if (s.length > LABEL_MAX_CHARS) {
            // 代理對一定是成對的（上面已處理）：第 LABEL_MAX_CHARS 個字若是前半，就連它一起捨去，不切在中間
            var end = LABEL_MAX_CHARS
            if (Character.isHighSurrogate(s[end - 1])) end--
            s = s.substring(0, end).trimEnd('-', '.')
        }
        if (s.uppercase() in RESERVED_WORDS) s += "-"
        return s
    }

    /** 舊版（第二十輪之前）的檔名格式，也是 [format] 的後備。 */
    fun legacy(type: String, date: String, time: String, session: String, seq: Int?): String =
        "${type}_${date}_${time}_${session}" + (if (seq != null) "_$seq" else "") + ".aac"

    /**
     * 依順序組出含 .aac 的檔名。**永遠回傳合法檔名**（見類別說明）。
     * @param seq 段號；重點檔沒有段號，傳 null（順序字串裡的 N 會被略過）。
     * @param padSeq 段號補零到 3 位（001、002…），讓檔案總管依名稱排序時＝時間順序。
     */
    fun format(
        order: String?, label: String?, padSeq: Boolean,
        type: String, date: String, time: String, session: String, seq: Int?
    ): String {
        val fallback = legacy(type, date, time, session, seq)
        return try {
            val lab = sanitizeLabel(label)
            val parts = ArrayList<String>(6)
            for (c in normalizeOrder(order)) {
                when (Token.of(c)) {
                    Token.TYPE -> parts.add(type)
                    Token.DATE -> parts.add(date)
                    Token.TIME -> parts.add(time)
                    Token.SESSION -> parts.add(session)
                    // Locale.US：不讓阿拉伯文等語系把數字印成非 ASCII 數字
                    Token.SEQ -> if (seq != null) parts.add(if (padSeq) String.format(java.util.Locale.US, "%03d", seq) else seq.toString())
                    Token.LABEL -> if (lab.isNotEmpty()) parts.add(lab)
                    null -> Unit
                }
            }
            sanitizeAacName(parts.joinToString("_")) ?: fallback
        } catch (_: Throwable) {
            fallback
        }
    }

    /** 設定畫面用的預覽：用目前日期時間、示範場次碼與段號。 */
    fun preview(order: String?, label: String?, padSeq: Boolean, date: String, time: String): String =
        format(order, label, padSeq, "REC", date, time, "ab12cd", 3)

    private fun isDigits(s: String, n: Int) = s.length == n && s.all { it in '0'..'9' }

    /**
     * 由檔名判斷類型。讀得懂舊格式（以類型開頭）與任何順序的新格式：
     * 新格式要求名稱裡同時有「日期（8 位數字）」「時間（6 位數字）」兩個項目（不必相鄰——
     * 使用者可能把場次碼夾在中間）加上類型字樣，所以使用者自己改的名字（例如「客戶_CALL_備忘」）
     * 不會被誤判成通話。自訂名稱不含底線也不會等於類型字樣（見 [sanitizeLabel]），不會干擾判斷。
     * 舊規則（以「CALL_」開頭一律算通話）保留，改名後附註表仍會另外把它歸回通話。
     */
    fun kindOf(name: String): Kind {
        if (name.startsWith("CALL_")) return Kind.CALL
        val base = if (name.endsWith(".aac", ignoreCase = true)) name.dropLast(4) else name
        val t = base.split('_')
        val hasStamp = t.any { isDigits(it, 8) } && t.any { isDigits(it, 6) }
        if (hasStamp) {
            if ("CALL" in t) return Kind.CALL
            if ("BOOKMARK" in t) return Kind.BOOKMARK
            if ("REC" in t) return Kind.REC
        }
        if (name.startsWith("BOOKMARK_")) return Kind.BOOKMARK
        if (name.startsWith("REC_")) return Kind.REC
        return Kind.OTHER
    }

    fun isCall(name: String): Boolean = kindOf(name) == Kind.CALL
}
