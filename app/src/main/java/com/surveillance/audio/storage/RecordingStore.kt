package com.surveillance.audio.storage

import android.content.Context
import android.net.Uri
import java.io.File

/**
 * 錄音檔的最終存放位置抽象。
 *
 * 架構說明（為什麼不直接寫入目的地）：
 * 錄音是持續輪替的串流，若直接寫進 Music/ 或 SAF 資料夾會有三個問題——
 *  1. 寫到一半的檔案會被音樂 App 掃到，呈現為損壞檔
 *  2. MediaStore 若在寫入中被系統終止，會留下 IS_PENDING 的孤兒項目，
 *     使用者看不到也刪不掉
 *  3. 目的地隨時可能失效（SD 卡拔除、雲端供應者登出），直接寫會整段錄音遺失
 *
 * 因此採「暫存區 → 分段完成即自動發布」：
 * 錄音一律先寫 App 私有暫存區（永遠可寫、免權限），
 * 每個分段一結束就立刻搬到使用者選定的位置。
 * 對使用者而言，檔案會在分段結束後數秒內自動出現在指定資料夾，
 * **不需要任何手動匯出動作**。
 */
interface RecordingStore {

    /** 顯示給使用者看的位置描述。 */
    fun describe(): String

    /** 是否可寫入（例如 SAF 授權被撤銷時回傳 false）。 */
    fun isAvailable(): Boolean

    /**
     * 把暫存區的已完成分段發布到此位置。
     * @return 成功與否；成功後呼叫端會刪除暫存檔。
     */
    fun publish(staged: File): Boolean

    /** 列出此位置的所有錄音。 */
    fun list(): List<RecordingEntry>

    fun delete(entry: RecordingEntry): Boolean

    /**
     * 更名。newBaseName 為使用者輸入的新名稱（可含或不含副檔名）。
     * 回傳更名後的 entry；失敗（名稱非法、重複、或此位置不支援）回 null。
     * 一律保留 .aac 副檔名。
     */
    fun rename(entry: RecordingEntry, newBaseName: String): RecordingEntry?

    /** 總佔用位元組數。 */
    fun totalBytes(): Long = list().sumOf { it.sizeBytes }

    /**
     * 此位置的檔案是否由使用者自行管理。
     * 若為 true，保留政策（自動刪除／容量上限）**不得**作用於此處——
     * 不能擅自刪除使用者看得到、可能已另作他用的檔案。
     */
    val userManaged: Boolean
}

/** 統一的錄音項目模型：檔案式（File）與內容式（MediaStore／SAF）共用。 */
data class RecordingEntry(
    val name: String,
    val sizeBytes: Long,
    val lastModified: Long,
    /** 內容式來源（MediaStore／SAF）。檔案式為 null。 */
    val uri: Uri? = null,
    /** 檔案式來源。內容式為 null。 */
    val file: File? = null,
    /**
     * 尚未發布到目的地、只存在於暫存區的檔案（列表上標示「待發布」）。
     * 用欄位而非在檔名後面加字串辨識：舊版靠檔名含「（待發布）」判斷，
     * 使用者若把檔案改名成含這幾個字，就永遠無法再改名；
     * 而且刪除時也無從得知該去暫存區刪，而不是目的地。
     */
    val pending: Boolean = false
) {
    /** 供播放／分享使用的 Uri；檔案式會透過 FileProvider 轉換。 */
    fun playbackUri(context: Context): Uri = uri
        ?: androidx.core.content.FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", file!!
        )

    val sizeMb: Double get() = sizeBytes / (1024.0 * 1024.0)
}

/** 含 .aac 的完整檔名上限（UTF-8 位元組）。Linux 檔名上限 255 位元組，留餘裕給系統自動加的「 (1)」。 */
const val MAX_AAC_NAME_BYTES = 200

/** 字串裡有沒有「落單」的代理字元（沒有配成對的 UTF-16 半個字）。成對的表情符號不算。 */
fun hasLoneSurrogate(s: String): Boolean {
    var i = 0
    while (i < s.length) {
        val c = s[i]
        if (Character.isHighSurrogate(c)) {
            if (i + 1 < s.length && Character.isLowSurrogate(s[i + 1])) { i += 2; continue }
            return true
        }
        if (Character.isLowSurrogate(c)) return true
        i++
    }
    return false
}

/**
 * 清洗使用者輸入的檔名並補上 .aac。
 * 拒絕空字串、路徑分隔字元、控制字元與過長名稱（避免路徑穿越與檔案系統問題）。
 * 回傳含 .aac 的安全檔名，非法則回 null。
 *
 * 長度以 UTF-8 **位元組**計，不是字元數：檔案系統限制的是位元組（255），
 * 中文每字 3 位元組，舊版「120 個字元」的上限放行的 120 個中文字有 360 位元組，
 * 必然在 renameTo 時失敗，使用者只會看到含糊的「更名失敗」。
 */
fun sanitizeAacName(raw: String): String? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    val base = if (t.endsWith(".aac", ignoreCase = true)) t.dropLast(4).trimEnd() else t
    if (base.isBlank()) return null
    // 以「.」開頭會變成隱藏檔：MediaStore 與檔案總管都不列出，改完名檔案就從列表消失了
    if (base.startsWith('.')) return null
    // 檔名不得含路徑分隔與控制字元；冒號、問號等在部分檔案系統也不合法
    val illegal = charArrayOf('/', '\\', ':', '*', '?', '"', '<', '>', '|')
    if (base.any { it in illegal || it.isISOControl() }) return null
    // 落單的代理字元（例如貼上被截斷的表情符號）編碼成 UTF-8 會變成「?」，檔案系統可能拒絕或顯示亂碼
    if (hasLoneSurrogate(base)) return null
    val name = "$base.aac"
    if (name.toByteArray(Charsets.UTF_8).size > MAX_AAC_NAME_BYTES) return null
    return name
}
