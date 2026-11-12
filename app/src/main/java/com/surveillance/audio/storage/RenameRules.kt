package com.surveillance.audio.storage

/**
 * 列表改名的「輸入檢查」（第二十輪）。純 Kotlin，JVM 上可直接測試。
 *
 * 舊版只在存檔之後回一句含糊的「更名失敗（名稱重複、含非法字元，或此儲存位置不支援）」，
 * 使用者不知道是哪一個。現在輸入的當下就用同一套規則（[sanitizeAacName]）檢查，並說清楚錯在哪。
 * 規則只有一份：這裡的「通過」一定也會被儲存層接受，不會出現兩邊判斷不一致。
 */
object RenameRules {

    sealed class Check {
        /** 通過；[fileName] 是含 .aac 的最終檔名。 */
        data class Ok(val fileName: String) : Check()
        /** 與現在的名稱相同，不需要動作。 */
        object Unchanged : Check()
        data class Bad(val message: String) : Check()
    }

    private val ILLEGAL = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')

    /**
     * @param otherNames 同一個清單裡的其他檔名（不含自己），用來擋同名。
     *   比對不分大小寫：Android 的共用儲存空間、FAT／exFAT 都不分大小寫，只差大小寫的兩個名字實際上會撞在一起。
     */
    fun check(raw: String, currentName: String, otherNames: Collection<String>): Check {
        val t = raw.trim()
        val base = if (t.endsWith(".aac", ignoreCase = true)) t.dropLast(4).trimEnd() else t
        if (base.isBlank()) return Check.Bad("名稱不能空白")
        if (base.startsWith('.')) return Check.Bad("名稱不能以「.」開頭（會變成隱藏檔，列表就看不到了）")
        base.firstOrNull { it in ILLEGAL }?.let { return Check.Bad("名稱不能包含「$it」") }
        if (base.any { it.isISOControl() }) return Check.Bad("名稱含有看不見的控制字元")
        if (hasLoneSurrogate(base)) return Check.Bad("名稱含有不完整的符號（可能是貼上時被截斷的表情符號）")
        val name = sanitizeAacName(raw)
        if (name == null) {
            val bytes = "$base.aac".toByteArray(Charsets.UTF_8).size
            return if (bytes > MAX_AAC_NAME_BYTES)
                Check.Bad("名稱太長（上限約 ${(MAX_AAC_NAME_BYTES - 4) / 3} 個中文字，或 ${MAX_AAC_NAME_BYTES - 4} 個英數字）")
            else Check.Bad("名稱不合法")
        }
        if (name == currentName) return Check.Unchanged
        if (otherNames.any { it != currentName && it.equals(name, ignoreCase = true) })
            return Check.Bad("已經有同名的錄音：$name")
        return Check.Ok(name)
    }
}
