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
        adapter = RecordAdapter(onPlay = { playFile(it) }, onExport = { exportFile(it) }, onUpload = { uploadFile(it) })
        recyclerView.adapter = adapter
        fabSync.setOnClickListener { syncAllPending() }
        fabSync.setOnLongClickListener { exportAll(); true }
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
    /**
     * 匯出到 Music/SurveillanceAudio，讓檔案總管與音樂 App 看得到。
     * 錄音平時存在 /Android/data/... ，Android 11 起檔案總管無法進入該目錄。
     */
    private fun exportFile(file: File) {
        Toast.makeText(this, "匯出中...", Toast.LENGTH_SHORT).show()
        Thread {
            val r = ExportManager.export(this, file)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val msg = when (r) {
                    is ExportManager.Result.Success -> "已匯出至 ${r.displayPath}"
                    is ExportManager.Result.Skipped -> "略過（${r.reason}）"
                    is ExportManager.Result.Failure -> "匯出失敗：${r.reason}"
                }
                Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
            }
        }.start()
    }

    /** 長按同步鈕：批次匯出全部（略過錄製中的檔案）。 */
    private fun exportAll() {
        val dir = getExternalFilesDir("recordings") ?: return
        Toast.makeText(this, "開始批次匯出...", Toast.LENGTH_SHORT).show()
        Thread {
            val files = dir.listFiles { _, n -> n.endsWith(".aac") }?.sortedBy { it.lastModified() } ?: emptyList()
            var ok = 0; var skip = 0; var fail = 0
            files.forEach {
                when (ExportManager.export(this, it)) {
                    is ExportManager.Result.Success -> ok++
                    is ExportManager.Result.Skipped -> skip++
                    is ExportManager.Result.Failure -> fail++
                }
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this,
                    "匯出完成：成功 $ok、略過 $skip、失敗 $fail\n位置：${ExportManager.exportTargetDescription()}",
                    Toast.LENGTH_LONG).show()
            }
        }.start()
    }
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