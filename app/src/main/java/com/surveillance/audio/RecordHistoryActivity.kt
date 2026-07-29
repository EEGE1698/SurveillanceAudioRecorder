package com.surveillance.audio
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.surveillance.audio.upload.AudioUploadWorker
import java.io.File
class RecordHistoryActivity : AppCompatActivity() {
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: RecordAdapter
    private lateinit var fabSync: FloatingActionButton
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        recyclerView = findViewById(R.id.recyclerView)
        fabSync = findViewById(R.id.fabSync)
        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = RecordAdapter(onPlay = { playFile(it) }, onTranscribe = { transcribeFile(it) }, onUpload = { uploadFile(it) })
        recyclerView.adapter = adapter
        fabSync.setOnClickListener { syncAllPending() }
        loadRecordings()
    }
    override fun onResume() { super.onResume(); loadRecordings() }
    /** 目錄掃描與排序屬磁碟 I/O，移到背景執行緒後再回主執行緒更新清單。 */
    private fun loadRecordings() {
        val dir = getExternalFilesDir("recordings") ?: return
        Thread {
            val files = dir.listFiles { _, n -> n.endsWith(".aac") }
                ?.sortedByDescending { it.lastModified() } ?: emptyList()
            runOnUiThread { if (!isFinishing && !isDestroyed) adapter.submitList(files) }
        }.start()
    }
    private fun playFile(file: File) {
        if (file.absolutePath in SettingsManager(this).activeRecordingPaths) {
            Toast.makeText(this, "此檔案錄製中，請先停止或等待分段結束", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val uri = androidx.core.content.FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "audio/aac")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "無法播放: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
    private fun transcribeFile(file: File) { Toast.makeText(this, "已排入 STT: ${file.name}", Toast.LENGTH_SHORT).show() }
    private fun uploadFile(file: File) { AudioUploadWorker.enqueue(this, file); Toast.makeText(this, "已排入上傳: ${file.name}", Toast.LENGTH_SHORT).show() }
    private fun syncAllPending() {
        val dir = getExternalFilesDir("recordings") ?: return
        val all = dir.listFiles { _, n -> n.endsWith(".aac") } ?: emptyArray()
        val active = SettingsManager(this).activeRecordingPaths
        val ready = all.filter { it.absolutePath !in active && it.length() > 0 }
        ready.forEach { AudioUploadWorker.enqueue(this, it) }
        val skipped = all.size - ready.size
        Toast.makeText(
            this,
            if (skipped > 0) "已同步 ${ready.size} 個（略過 $skipped 個錄製中）" else "已同步 ${ready.size} 個檔案",
            Toast.LENGTH_SHORT
        ).show()
    }
}