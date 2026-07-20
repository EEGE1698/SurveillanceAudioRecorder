package com.surveillance.audio
import android.content.Context
import android.net.Uri
import android.util.Log
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
class CloudUploadManager(context: Context) {
    private val storage = FirebaseStorage.getInstance().reference
    private val settings = SettingsManager(context)
    private val wifi = WiFiMonitor(context)
    suspend fun uploadFile(file: File, onComplete: (Boolean, String?) -> Unit) {
        if (!settings.cloudBackupEnabled) { onComplete(false, "雲端備份已關閉"); return }
        if (!wifi.isWiFiConnected()) { onComplete(false, "未連接 WiFi"); return }
        withContext(Dispatchers.IO) {
            try {
                val ref = storage.child("audio_recordings/${System.currentTimeMillis()}_${file.name}")
                ref.putFile(Uri.fromFile(file)).addOnSuccessListener { onComplete(true, null); file.delete() }.addOnFailureListener { e -> onComplete(false, e.message) }
            } catch (e: Exception) { onComplete(false, e.message) }
        }
    }
}