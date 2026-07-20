package com.surveillance.audio
import android.content.Context
import android.content.SharedPreferences
import androidx.preference.PreferenceManager
class SettingsManager(context: Context) {
    private val p: SharedPreferences = PreferenceManager.getDefaultSharedPreferences(context)
    var sampleRate: Int get() = p.getString("sample_rate","44100")?.toInt()?:44100 set(v)=p.edit().putString("sample_rate",v.toString()).apply()
    var bitrate: Int get() = p.getString("bitrate","128000")?.toInt()?:128000 set(v)=p.edit().putString("bitrate",v.toString()).apply()
    var segmentDurationMinutes: Int get() = p.getString("segment_duration","10")?.toInt()?:10 set(v)=p.edit().putString("segment_duration",v.toString()).apply()
    var isMono: Boolean get() = p.getBoolean("mono",true) set(v)=p.edit().putBoolean("mono",v).apply()
    var cloudBackupEnabled: Boolean get() = p.getBoolean("cloud_backup",true) set(v)=p.edit().putBoolean("cloud_backup",v).apply()
    var autoStartOnBoot: Boolean get() = p.getBoolean("auto_start",false) set(v)=p.edit().putBoolean("auto_start",v).apply()
}