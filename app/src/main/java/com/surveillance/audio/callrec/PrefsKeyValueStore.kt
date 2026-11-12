package com.surveillance.audio.callrec

import android.content.Context
import android.content.SharedPreferences

/**
 * KeyValueStore 的 SharedPreferences 實作。
 * 一律 commit()（同步落盤）：CrashLoopGuard 的「處理中」標記必須在程序被殺前就已寫入，
 * apply() 的非同步寫入在這種時刻可能還沒落盤。寫入頻率很低（每通電話數次），代價可忽略。
 */
class PrefsKeyValueStore(context: Context, name: String) : KeyValueStore {
    private val p: SharedPreferences =
        context.applicationContext.getSharedPreferences(name, Context.MODE_PRIVATE)

    override fun getString(key: String, def: String?): String? = try { p.getString(key, def) } catch (_: Exception) { def }
    override fun putString(key: String, value: String?) {
        try { if (value == null) p.edit().remove(key).commit() else p.edit().putString(key, value).commit() } catch (_: Exception) {}
    }
    override fun getLong(key: String, def: Long): Long = try { p.getLong(key, def) } catch (_: Exception) { def }
    override fun putLong(key: String, value: Long) { try { p.edit().putLong(key, value).commit() } catch (_: Exception) {} }
    override fun remove(key: String) { try { p.edit().remove(key).commit() } catch (_: Exception) {} }
}
