@file:Suppress("unused")
package org.json

/**
 * 測試用的 org.json 最小替身（android.jar 內的 org.json 方法全是 "Stub!" 例外，JVM 上跑不了）。
 * 只做帳本（RecordingLedger）用到的部分：JSONObject 的 put／opt／get／keys／toString／解析。
 * 簽章（JVM descriptor）與 Android 的 JSONObject 一致，已編譯好的專案類別可直接連到它。
 * 這是替身：序列化格式照 Android（`/` 輸出成 `\/`），但不是 Android 的實作，不能當成「org.json 沒問題」的證據。
 */
class JSONException(message: String?) : Exception(message)

class JSONObject() {
    private val m = LinkedHashMap<String, Any?>()

    constructor(json: String) : this() {
        val p = Parser(json)
        val v = p.value()
        p.skipWs()
        if (!p.atEnd()) throw JSONException("trailing characters at ${p.pos}")
        if (v !is JSONObject) throw JSONException("not an object")
        m.putAll(v.m)
    }

    fun put(name: String, value: Boolean): JSONObject { m[name] = value; return this }
    fun put(name: String, value: Int): JSONObject { m[name] = value.toLong(); return this }
    fun put(name: String, value: Long): JSONObject { m[name] = value; return this }
    fun put(name: String, value: Double): JSONObject { m[name] = value; return this }
    fun put(name: String, value: Any?): JSONObject { if (value == null) m.remove(name) else m[name] = value; return this }

    fun has(name: String): Boolean = m.containsKey(name)
    fun keys(): Iterator<String> = m.keys.toList().iterator()
    fun length(): Int = m.size

    fun getJSONObject(name: String): JSONObject =
        m[name] as? JSONObject ?: throw JSONException("no object for $name")

    fun optString(name: String, fallback: String): String = (m[name] as? String) ?: fallback
    fun optBoolean(name: String, fallback: Boolean): Boolean = (m[name] as? Boolean) ?: fallback
    fun optLong(name: String, fallback: Long): Long = (m[name] as? Number)?.toLong() ?: fallback
    fun optInt(name: String, fallback: Int): Int = (m[name] as? Number)?.toInt() ?: fallback

    override fun toString(): String {
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in m) {
            if (!first) sb.append(',')
            first = false
            quote(sb, k); sb.append(':'); write(sb, v)
        }
        return sb.append('}').toString()
    }

    private fun write(sb: StringBuilder, v: Any?) {
        when (v) {
            null -> sb.append("null")
            is String -> quote(sb, v)
            is Boolean, is Long, is Int -> sb.append(v.toString())
            is Double -> sb.append(v.toString())
            is JSONObject -> sb.append(v.toString())
            else -> quote(sb, v.toString())
        }
    }

    private fun quote(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '/' -> sb.append("\\/")          // Android 的 JSONStringer 也會把 / 跳脫
            '\b' -> sb.append("\\b")
            '\u000c' -> sb.append("\\f")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format("\\u%04x", c.code)) else sb.append(c)
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        var pos = 0
        fun atEnd() = pos >= s.length
        fun skipWs() { while (pos < s.length && s[pos].isWhitespace()) pos++ }

        fun value(): Any? {
            skipWs()
            if (atEnd()) throw JSONException("unexpected end")
            return when (val c = s[pos]) {
                '{' -> obj()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> { lit("null", null); null }
                else -> if (c == '-' || c.isDigit()) num() else throw JSONException("bad char '$c' at $pos")
            }
        }

        private fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, pos)) throw JSONException("bad literal at $pos")
            pos += word.length; return v
        }

        private fun num(): Any {
            val st = pos
            if (s[pos] == '-') pos++
            while (pos < s.length && (s[pos].isDigit() || s[pos] in ".eE+-")) pos++
            val t = s.substring(st, pos)
            return t.toLongOrNull() ?: t.toDoubleOrNull() ?: throw JSONException("bad number $t")
        }

        private fun str(): String {
            pos++ // opening quote
            val sb = StringBuilder()
            while (true) {
                if (atEnd()) throw JSONException("unterminated string")
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (atEnd()) throw JSONException("bad escape")
                        when (val e = s[pos++]) {
                            '"', '\\', '/' -> sb.append(e)
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw JSONException("bad \\u")
                                sb.append(s.substring(pos, pos + 4).toInt(16).toChar()); pos += 4
                            }
                            else -> throw JSONException("bad escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        private fun obj(): JSONObject {
            pos++ // {
            val o = JSONObject()
            skipWs()
            if (!atEnd() && s[pos] == '}') { pos++; return o }
            while (true) {
                skipWs()
                if (atEnd() || s[pos] != '"') throw JSONException("expected key at $pos")
                val k = str()
                skipWs()
                if (atEnd() || s[pos] != ':') throw JSONException("expected ':' at $pos")
                pos++
                o.m[k] = value()
                skipWs()
                if (atEnd()) throw JSONException("unterminated object")
                when (s[pos++]) {
                    ',' -> continue
                    '}' -> return o
                    else -> throw JSONException("expected ',' or '}' at ${pos - 1}")
                }
            }
        }
    }
}
