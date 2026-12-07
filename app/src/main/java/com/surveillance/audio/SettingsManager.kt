package com.surveillance.audio

import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
import com.surveillance.audio.storage.NameTemplate
import com.surveillance.audio.storage.SortMode

class SettingsManager(context: Context) {
    private val p: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)

    var sampleRate: Int
        get() = p.getString("sample_rate", "44100")?.toIntOrNull() ?: 44100
        set(v) = p.edit().putString("sample_rate", v.toString()).apply()

    var bitrate: Int
        get() = p.getString("bitrate", "128000")?.toIntOrNull() ?: 128000
        set(v) = p.edit().putString("bitrate", v.toString()).apply()

    var segmentDurationMinutes: Int
        get() = p.getString("segment_duration", "10")?.toIntOrNull() ?: 10
        set(v) = p.edit().putString("segment_duration", v.toString()).apply()

    var isMono: Boolean
        get() = p.getBoolean("mono", true)
        set(v) = p.edit().putBoolean("mono", v).apply()

    /**
     * 收音來源類型（MediaRecorder.AudioSource）：MIC / VOICE_RECOGNITION / UNPROCESSED /
     * CAMCORDER / VOICE_COMMUNICATION / VOICE_PERFORMANCE。
     * 不同類型在「多個 App 同時收音」時，系統與廠商 HAL 的處理可能不同，所以做成可設定。
     */
    var captureSource: String
        get() = p.getString("capture_source", "AUTO") ?: "AUTO"
        set(v) = p.edit().putString("capture_source", v).apply()

    /** AUTO 模式下，上次確認「有聲音」的收音來源類型，下次錄音直接從它開始。 */
    var workingCaptureSource: String
        get() = p.getString("working_capture_source", "") ?: ""
        set(v) = p.edit().putString("working_capture_source", v).apply()

    /** 使用者選擇的音源偏好（BUILTIN_MIC / BLUETOOTH_SCO / WIRED_HEADSET）。斷線時只暫時改用內建，偏好不變。 */
    var audioSourcePref: String
        get() = p.getString("audio_source_pref", "BUILTIN_MIC") ?: "BUILTIN_MIC"
        set(v) = p.edit().putString("audio_source_pref", v).apply()

    var cloudBackupEnabled: Boolean
        get() = p.getBoolean("cloud_backup", true)
        set(v) = p.edit().putBoolean("cloud_backup", v).apply()

    var autoStartOnBoot: Boolean
        get() = p.getBoolean("auto_start", false)
        set(v) = p.edit().putBoolean("auto_start", v).apply()

    /** 是否開啟區網即時串流。預設關閉——錄音內容敏感，需使用者明確啟用。 */
    var streamingEnabled: Boolean
        get() = p.getBoolean("streaming_enabled", false)
        set(v) = p.edit().putBoolean("streaming_enabled", v).apply()

    /** 本次串流的存取權杖（由服務寫入，UI 讀取以組出網址）。 */
    var streamingToken: String?
        get() = p.getString("streaming_token", null)
        set(v) = p.edit().putString("streaming_token", v).apply()

    /** 串流實際綁定的埠（偏好埠被佔用時可能不是 8080）。 */
    var streamingPort: Int
        get() = p.getInt("streaming_port", 8080)
        set(v) = p.edit().putInt("streaming_port", v).apply()

    /**
     * 錄音最終存放位置：app_private / music / custom。
     * 預設 music——錄音存在 App 私有目錄其他程式讀不到，
     * 對錄音 App 而言不是合理的預設值。
     */
    var storageLocation: String
        get() = p.getString("storage_location", "music") ?: "music"
        set(v) = p.edit().putString("storage_location", v).apply()

    /** 自訂存放資料夾的 SAF URI（storageLocation = custom 時使用）。 */
    var customFolderUri: String?
        get() = p.getString("custom_folder_uri", null)
        set(v) = p.edit().putString("custom_folder_uri", v).apply()

    /**
     * 發布失敗、等待重試的暫存檔路徑。
     * 這些檔案是唯一副本，保留政策不得刪除。
     */
    var pendingPublishPaths: Set<String>
        get() = p.getStringSet("pending_publish_paths", emptySet()) ?: emptySet()
        set(v) = p.edit().putStringSet("pending_publish_paths", HashSet(v)).apply()

    /** SAF 備份資料夾 URI（persistable permission）。null = 尚未設定。 */
    var backupFolderUri: String?
        get() = p.getString("backup_folder_uri", null)
        set(v) = p.edit().putString("backup_folder_uri", v).apply()

    /** 本地最大儲存 MB，超過時從最舊刪起。0 = 不限制。 */
    var maxStorageMb: Int
        get() = p.getString("max_storage_mb", "2048")?.toIntOrNull() ?: 2048
        set(v) = p.edit().putString("max_storage_mb", v.toString()).apply()

    /**
     * 目前正在寫入的錄音檔絕對路徑集合（常規分段 + Bookmark）。
     * 由 ChunkedAudioRecorder 維護，供 UI 的「手動同步」排除未閉合的檔案。
     */
    var activeRecordingPaths: Set<String>
        get() = p.getStringSet("active_recording_paths", emptySet()) ?: emptySet()
        set(v) = p.edit().putStringSet("active_recording_paths", HashSet(v)).apply()

    // ── 通話錄音（第十八輪） ──

    /** auto＝依系統版本自動選最方便的做法；off＝完全不處理通話（維持第十七輪行為）。 */
    var callMode: String
        get() = p.getString("call_mode", "auto") ?: "auto"
        set(v) = p.edit().putString("call_mode", v).apply()

    /** Android 11 以上是否使用 Shizuku 輔助程式錄雙方通話。 */
    var callHelperEnabled: Boolean
        get() = p.getBoolean("call_helper", true)
        set(v) = p.edit().putBoolean("call_helper", v).apply()

    /** 網路電話（LINE、WhatsApp…）偵測與錄音，實驗性，預設關閉。Android 13 以上才有可能。 */
    var callVoipEnabled: Boolean
        get() = p.getBoolean("call_voip", false)
        set(v) = p.edit().putBoolean("call_voip", v).apply()

    /** 通話檔 AAC 位元率（單聲道 48kHz）。 */
    var callBitrate: Int
        get() = p.getString("call_bitrate", "48000")?.toIntOrNull() ?: 48000
        set(v) = p.edit().putString("call_bitrate", v.toString()).apply()

    /** auto＝自動探測；或固定某個 helper 方案識別碼（h:call、h:down+mic、h:down+up、h:mic）。 */
    var callPlanOverride: String
        get() = p.getString("call_plan", "auto") ?: "auto"
        set(v) = p.edit().putString("call_plan", v).apply()

    /** 自動刪除超過 N 天的錄音。0 = 不刪除。 */
    var autoDeleteDays: Int
        get() = p.getString("auto_delete_days", "30")?.toIntOrNull() ?: 30
        set(v) = p.edit().putString("auto_delete_days", v.toString()).apply()

    // ── 檔名順序與列表排序（第二十輪） ──

    /**
     * 新錄音檔名的組成順序（見 [NameTemplate]）。預設 TDHSN 與舊版格式完全相同。
     * 讀寫都會整理成合法順序：存了亂碼也不會讓錄音取不到檔名。
     */
    var nameOrder: String
        get() = NameTemplate.normalizeOrder(p.getString("name_order", NameTemplate.DEFAULT_ORDER))
        set(v) = p.edit().putString("name_order", NameTemplate.normalizeOrder(v)).apply()

    /** 檔名裡的自訂名稱（選填，例如「辦公室」）。空字串＝不使用。 */
    var nameLabel: String
        get() = NameTemplate.sanitizeLabel(p.getString("name_label", ""))
        set(v) = p.edit().putString("name_label", NameTemplate.sanitizeLabel(v)).apply()

    /** 段號補零成 3 位（001、002…），讓檔案總管依名稱排序時就是時間順序。 */
    var nameSeqPad: Boolean
        get() = p.getBoolean("name_seq_pad", false)
        set(v) = p.edit().putBoolean("name_seq_pad", v).apply()

    /** 錄音紀錄列表的排列方式（[SortMode.code]）。 */
    var historySort: String
        get() = SortMode.fromCode(p.getString("history_sort", null)).code
        set(v) = p.edit().putString("history_sort", SortMode.fromCode(v).code).apply()
}
