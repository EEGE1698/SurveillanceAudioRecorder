package com.surveillance.audio.callrec

/**
 * 通話檔的附註資料（涵蓋範圍、使用的方案）的編解碼（純 Kotlin）。
 *
 * 為什麼不把涵蓋範圍編進檔名：檔案在開啟時就要命名，但涵蓋範圍要等方案探測出結果才知道；
 * 一個通話檔也可能中途換方案。改以「檔名 → 附註」對照表保存，檔案關閉時才寫入最終結果。
 * 檔案被使用者改名後對照會失效，只是少了標籤，不影響播放。
 */
object CallMetaCodec {
    data class Meta(val coverage: Coverage, val plan: String)

    const val MAX_ENTRIES = 400

    fun parse(raw: String?): LinkedHashMap<String, Meta> {
        val out = LinkedHashMap<String, Meta>()
        if (raw.isNullOrEmpty()) return out
        for (line in raw.split('\n')) {
            val parts = line.split('\t')
            if (parts.size < 3) continue
            val cov = try { Coverage.valueOf(parts[1]) } catch (_: Exception) { continue }
            if (parts[0].isEmpty()) continue
            out[parts[0]] = Meta(cov, parts[2])
        }
        return out
    }

    fun encode(map: Map<String, Meta>): String {
        val sb = StringBuilder()
        for ((k, v) in map) {
            if (sb.isNotEmpty()) sb.append('\n')
            sb.append(clean(k)).append('\t').append(v.coverage.name).append('\t').append(clean(v.plan))
        }
        return sb.toString()
    }

    /** 放入一筆並維持上限（最舊的先被擠掉；重複放入同名者視為最新）。 */
    fun put(map: LinkedHashMap<String, Meta>, name: String, meta: Meta) {
        val key = clean(name)
        map.remove(key)
        map[key] = meta
        while (map.size > MAX_ENTRIES) {
            val it = map.keys.iterator()
            it.next(); it.remove()
        }
    }

    /**
     * 改名：把 [oldName] 的附註搬到 [newName]。
     * 舊名稱沒有附註 → 回傳 false、對照表不動；新名稱若已有（過期）附註則被覆蓋；
     * 新舊名稱清理後相同 → 原地保留（不改變新舊順序）。
     */
    fun rename(map: LinkedHashMap<String, Meta>, oldName: String, newName: String): Boolean {
        val oldKey = clean(oldName)
        val newKey = clean(newName)
        val meta = map[oldKey] ?: return false
        if (oldKey == newKey) return true
        map.remove(oldKey)
        put(map, newKey, meta)
        return true
    }

    /** 刪檔時一併清掉附註，避免日後同名檔案誤套標籤。回傳是否真的移除了東西。 */
    fun remove(map: LinkedHashMap<String, Meta>, name: String): Boolean = map.remove(clean(name)) != null

    fun label(c: Coverage): String = when (c) {
        Coverage.BOTH -> "雙方"
        Coverage.USER -> "僅本機端"
        Coverage.REMOTE -> "僅對方"
        Coverage.UNKNOWN -> ""
    }

    private fun clean(s: String): String = s.replace('\t', ' ').replace('\n', ' ')
}
