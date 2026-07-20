package com.surveillance.audio.upload

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.work.*
import com.google.firebase.storage.FirebaseStorage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

class AudioUploadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val filePath = inputData.getString(KEY_FILE_PATH) ?: return Result.failure()
        val file = File(filePath)
        if (!file.exists()) return Result.failure()
        return withContext(Dispatchers.IO) {
            try {
                val ref = FirebaseStorage.getInstance().reference.child("audio_recordings/${System.currentTimeMillis()}_${file.name}")
                ref.putFile(Uri.fromFile(file)).await()
                file.delete()
                Log.d(TAG, "上傳成功: ${file.name}")
                Result.success()
            } catch (e: Exception) {
                Log.e(TAG, "上傳失敗", e)
                Result.retry()
            }
        }
    }
    companion object {
        const val KEY_FILE_PATH = "file_path"
        private const val TAG = "AudioUploadWorker"
        fun enqueue(context: Context, file: File) {
            val constraints = Constraints.Builder()
                .setRequiredNetworkType(NetworkType.UNMETERED)
                .setRequiresBatteryNotLow(true)
                .build()
            val data = workDataOf(KEY_FILE_PATH to file.absolutePath)
            val request = OneTimeWorkRequestBuilder<AudioUploadWorker>()
                .setConstraints(constraints)
                .setInputData(data)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, WorkRequest.MIN_BACKOFF_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS)
                .addTag("audio_upload")
                .build()
            WorkManager.getInstance(context).enqueue(request)
        }
    }
}