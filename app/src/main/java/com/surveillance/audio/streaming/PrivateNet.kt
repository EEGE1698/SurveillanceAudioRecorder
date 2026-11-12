package com.surveillance.audio.streaming

/**
 * 判斷連進來的 IP 位址是不是「本機／區網／私有」位址。純字串解析，**不做任何 DNS 查詢**，JVM 上可直接測試。
 *
 * 即時串流是明文 HTTP、靠一組隨機 token 擋人，而伺服器綁在所有網路介面上：
 * 手機若在行動網路上拿到公開 IP（部分電信業者、或有全球 IPv6 位址的 Wi‑Fi），
 * 網際網路上的人也連得進來。所以只放行下列位址，其餘一律拒絕：
 *  - IPv4：127/8 本機、10/8、172.16/12、192.168/16（私有）、169.254/16（連結本地）、
 *    100.64/10（共享位址，Tailscale 等 VPN 使用）
 *  - IPv6：::1 本機、fc00::/7（私有）、fe80::/10（連結本地）、::ffff:a.b.c.d（依上面 IPv4 規則）
 * 熱點、USB 網路共享、乙太網路、區網 Wi‑Fi 都落在這些範圍內，使用方式不變。
 */
object PrivateNet {

    /** 位址格式無法辨識一律回 false（不放行）。null／空白由呼叫端決定怎麼處理。 */
    fun isAllowed(raw: String?): Boolean {
        if (raw == null) return false
        var s = raw.trim()
        if (s.isEmpty() || s.length > 80) return false
        // InetAddress.toString() 形式：「主機名/位址」或「/位址」→ 取最後一個斜線之後
        val slash = s.lastIndexOf('/')
        if (slash >= 0) s = s.substring(slash + 1)
        if (s.length >= 2 && s[0] == '[' && s[s.length - 1] == ']') s = s.substring(1, s.length - 1)
        val pct = s.indexOf('%')                       // IPv6 範圍識別碼，例如 fe80::1%wlan0
        if (pct >= 0) s = s.substring(0, pct)
        if (s.isEmpty()) return false
        return if (s.indexOf(':') >= 0) allowedV6(s) else {
            val v4 = parseV4(s) ?: return false
            allowedV4(v4[0], v4[1])
        }
    }

    private fun allowedV4(a: Int, b: Int): Boolean = when {
        a == 127 -> true
        a == 10 -> true
        a == 172 && b in 16..31 -> true
        a == 192 && b == 168 -> true
        a == 169 && b == 254 -> true
        a == 100 && b in 64..127 -> true
        else -> false
    }

    private fun allowedV6(s: String): Boolean {
        val h = parseV6(s) ?: return false
        var upperZero = true
        for (i in 0..4) if (h[i] != 0) upperZero = false
        if (upperZero && h[5] == 0 && h[6] == 0 && h[7] == 1) return true            // ::1
        if (upperZero && h[5] == 0xFFFF) return allowedV4(h[6] ushr 8, h[6] and 0xFF)  // ::ffff:a.b.c.d
        if ((h[0] and 0xFE00) == 0xFC00) return true                                  // fc00::/7
        if ((h[0] and 0xFFC0) == 0xFE80) return true                                  // fe80::/10
        return false
    }

    /** 「a.b.c.d」→ 四個 0..255；格式不對回 null。只認 ASCII 數字、不接受前導 0（避免八進位歧義）。 */
    private fun parseV4(s: String): IntArray? {
        val parts = s.split('.')
        if (parts.size != 4) return null
        val out = IntArray(4)
        for (i in 0..3) {
            val p = parts[i]
            if (p.isEmpty() || p.length > 3) return null
            if (p.length > 1 && p[0] == '0') return null
            var v = 0
            for (c in p) { if (c < '0' || c > '9') return null; v = v * 10 + (c - '0') }
            if (v > 255) return null
            out[i] = v
        }
        return out
    }

    private fun hexVal(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> -1
    }

    private fun parseHextet(x: String): Int {
        if (x.isEmpty() || x.length > 4) return -1
        var v = 0
        for (c in x) { val d = hexVal(c); if (d < 0) return -1; v = v * 16 + d }
        return v
    }

    /** IPv6 文字 → 八組 16 位元；支援「::」壓縮與結尾內嵌 IPv4；格式不對回 null。 */
    private fun parseV6(src: String): IntArray? {
        var s = src
        var embedded: IntArray? = null
        if (s.indexOf('.') >= 0) {
            val i = s.lastIndexOf(':')
            if (i < 0) return null
            embedded = parseV4(s.substring(i + 1)) ?: return null
            s = s.substring(0, i + 1) + "0:0"          // 先用兩組 0 佔位，解析完再填回
        }
        val dbl = s.indexOf("::")
        if (dbl >= 0 && s.indexOf("::", dbl + 1) >= 0) return null     // 只能有一個「::」
        val head: List<String>
        val tail: List<String>
        if (dbl >= 0) {
            val h = s.substring(0, dbl)
            val t = s.substring(dbl + 2)
            head = if (h.isEmpty()) emptyList() else h.split(':')
            tail = if (t.isEmpty()) emptyList() else t.split(':')
            if (head.size + tail.size > 7) return null                 // 「::」至少代表一組 0
        } else {
            head = s.split(':')
            tail = emptyList()
            if (head.size != 8) return null
        }
        val out = IntArray(8)
        var k = 0
        for (x in head) { val v = parseHextet(x); if (v < 0) return null; out[k++] = v }
        k = 8 - tail.size
        for (x in tail) { val v = parseHextet(x); if (v < 0) return null; out[k++] = v }
        if (embedded != null) {
            out[6] = (embedded[0] shl 8) or embedded[1]
            out[7] = (embedded[2] shl 8) or embedded[3]
        }
        return out
    }
}
