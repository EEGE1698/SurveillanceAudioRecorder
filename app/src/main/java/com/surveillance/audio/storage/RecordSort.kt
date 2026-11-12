package com.surveillance.audio.storage

/**
 * 錄音紀錄的排列方式（第二十輪）。純 Kotlin，JVM 上可直接測試。
 *
 * 名稱排序用「自然排序」：連續的數字依大小比（seg2 排在 seg10 前面），不分大小寫。
 * 一般的字串排序會把 _10 排到 _2 前面，段數一多就亂了。
 */
enum class SortMode(val code: String, val label: String) {
    NEWEST("newest", "最新的在前面"),
    OLDEST("oldest", "最舊的在前面"),
    NAME_ASC("name_asc", "名稱 A → Z（數字依大小）"),
    NAME_DESC("name_desc", "名稱 Z → A"),
    SIZE_DESC("size_desc", "檔案大的在前面"),
    SIZE_ASC("size_asc", "檔案小的在前面");

    /** 由「第二個鍵」決定相等時的次序是否也跟著反向（降冪的模式整個反向）。 */
    val descending: Boolean get() = this == NEWEST || this == NAME_DESC || this == SIZE_DESC

    companion object {
        val DEFAULT = NEWEST
        /** 讀不懂的設定值（舊版、壞檔）一律退回預設，不會丟例外。 */
        fun fromCode(code: String?): SortMode = values().firstOrNull { it.code == code } ?: DEFAULT
    }
}

object RecordSort {

    /**
     * 建立比較器。每一種模式都有確定的「次要鍵」，所以結果完全確定（相同輸入永遠同一個順序）。
     * 不使用 Comparator.reversed()／thenComparing()：那是 API 24 的方法，minSdk 19 的手機上會 NoSuchMethodError。
     */
    fun <T> comparator(mode: SortMode, name: (T) -> String, size: (T) -> Long, time: (T) -> Long): Comparator<T> {
        val byName = Comparator<T> { a, b ->
            val c = naturalCompare(name(a), name(b))
            if (c != 0) c else name(a).compareTo(name(b))
        }
        val byTime = Comparator<T> { a, b -> time(a).compareTo(time(b)) }
        val bySize = Comparator<T> { a, b -> size(a).compareTo(size(b)) }
        val asc: Comparator<T> = when (mode) {
            SortMode.NEWEST, SortMode.OLDEST -> Comparator { a, b -> byTime.compare(a, b).let { if (it != 0) it else byName.compare(a, b) } }
            SortMode.NAME_ASC, SortMode.NAME_DESC -> Comparator { a, b -> byName.compare(a, b).let { if (it != 0) it else byTime.compare(a, b) } }
            SortMode.SIZE_ASC, SortMode.SIZE_DESC -> Comparator { a, b -> bySize.compare(a, b).let { if (it != 0) it else byName.compare(a, b) } }
        }
        return if (mode.descending) Comparator { a, b -> asc.compare(b, a) } else asc
    }

    /** 自然排序：數字連續段依數值大小比、其餘不分大小寫逐字比。是全序（可安全丟給 sort）。 */
    fun naturalCompare(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length && j < b.length) {
            val ca = a[i]
            val cb = b[j]
            if (ca in '0'..'9' && cb in '0'..'9') {
                val si = i
                val sj = j
                while (i < a.length && a[i] in '0'..'9') i++
                while (j < b.length && b[j] in '0'..'9') j++
                val na = a.substring(si, i).trimStart('0')
                val nb = b.substring(sj, j).trimStart('0')
                if (na.length != nb.length) return na.length.compareTo(nb.length)
                val c = na.compareTo(nb)
                if (c != 0) return c
            } else {
                val la = ca.lowercaseChar()
                val lb = cb.lowercaseChar()
                if (la != lb) return la.compareTo(lb)
                i++
                j++
            }
        }
        return (a.length - i).compareTo(b.length - j)
    }
}
