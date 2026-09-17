package com.surveillance.audio.storage

import android.content.Context
import android.net.Uri
import android.util.Log
import com.surveillance.audio.Compat
import com.surveillance.audio.SettingsManager

/**
 * 依設定建立對應的 RecordingStore，並在目標不可用時安全退回。
 *
 * 退回規則（永遠不讓錄音因為存放位置問題而失敗）：
 *  - 自訂資料夾未設定／授權撤銷／系統版本不支援 SAF → 退回音樂資料夾
 *  - 音樂資料夾不可用（未掛載外部儲存等）→ 退回 App 私有目錄
 * App 私有目錄永遠可用，是最後的保底。
 */
object StoreFactory {

    private const val TAG = "StoreFactory"

    enum class Location(val id: String, val label: String) {
        APP_PRIVATE("app_private", "App 私有目錄（其他程式讀不到）"),
        MUSIC("music", "音樂資料夾 Music/SurveillanceAudio"),
        CUSTOM("custom", "自訂資料夾（自由選擇）");

        companion object {
            fun from(id: String?): Location = entries.firstOrNull { it.id == id } ?: MUSIC
        }
    }

    /** 暫存區：錄音一律先寫這裡，分段完成後才發布到目的地。 */
    fun staging(context: Context): AppPrivateStore = AppPrivateStore(context)

    /**
     * 目前實際使用中的位置是否與設定目標一致。
     * 退回時必須讓 UI 說清楚，否則使用者會以為錄音存在 SD 卡，
     * 實際上卻在 Music——這種靜默偏離比直接失敗更糟。
     */
    fun effectiveDescription(context: Context): String {
        val settings = SettingsManager(context)
        val configured = Location.from(settings.storageLocation)
        val actual = create(context)
        val matches = when (configured) {
            Location.CUSTOM -> actual is CustomFolderStore
            Location.MUSIC -> actual is MusicFolderStore
            Location.APP_PRIVATE -> actual is AppPrivateStore
        }
        return if (matches) actual.describe()
        else "${actual.describe()}　⚠ 設定的「${configured.label}」目前不可用，已暫時改存此處"
    }

    fun create(context: Context): RecordingStore {
        val settings = SettingsManager(context)
        return when (Location.from(settings.storageLocation)) {
            Location.CUSTOM -> {
                val uriStr = settings.customFolderUri
                if (!Compat.hasStorageAccessFramework || uriStr == null) {
                    Log.w(TAG, "自訂資料夾不可用，退回音樂資料夾")
                    fallbackMusic(context)
                } else {
                    val store = CustomFolderStore(context, Uri.parse(uriStr))
                    if (store.isAvailable()) store else {
                        Log.w(TAG, "自訂資料夾授權失效，退回音樂資料夾")
                        fallbackMusic(context)
                    }
                }
            }
            Location.MUSIC -> fallbackMusic(context)
            Location.APP_PRIVATE -> AppPrivateStore(context)
        }
    }

    private fun fallbackMusic(context: Context): RecordingStore {
        val music = MusicFolderStore(context)
        return if (music.isAvailable()) music else {
            Log.w(TAG, "音樂資料夾不可用，退回 App 私有目錄")
            AppPrivateStore(context)
        }
    }
}
