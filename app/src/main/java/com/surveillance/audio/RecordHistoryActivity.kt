package com.surveillance.audio

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.surveillance.audio.storage.RecordingEntry
import com.surveillance.audio.storage.StoreFactory
import com.surveillance.audio.upload.AudioUploadWorker
import java.io.File

class RecordHistoryActivity : AppCompatActivity() {
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: RecordAdapter
    private lateinit var fabSync: FloatingActionButton
    private var tvLocation: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        recyclerView = findViewById(R.id.recyclerView)
        fabSync = findViewById(R.id.fabSync)
        tvLocation = findViewById(R.id.tvLocation)
        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = RecordAdapter(
            onPlay = { playEntry(it) },
            onShare = { shareEntry(it) },
            onUpload = { uploadEntry(it) }
        )
        recyclerView.adapter = adapter
        fabSync.setOnClickListener { syncAllPending() }
        loadRecordings()
    }

    override fun onResume() { super.onResume(); loadRecordings() }

    /**
     * 從使用者選定的儲存位置讀取清單（可能是 MediaStore 或 SAF，
     * 兩者都是 content provider 查詢），故一律在背景執行緒。
     * 同時列出暫存區中尚未發布成功的檔案，避免看起來像消失了。
     */
    private fun loadRecordings() {
        Thread {
            val store = StoreFactory.create(this)
            val published = store.list()
            val staging = StoreFactory.staging(this)
            val pending = if (store.describe() == staging.describe()) emptyList()
                          else staging.list().map { it.copy(name = it.name + "（待發布）") }
            val all = (published + pending).sortedByDescending { it.lastModified }
            val desc = StoreFactory.effectiveDescription(this)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                adapter.submitList(all)
                tvLocation?.text = "存放位置：$desc" +
                    (if (pending.isNotEmpty()) "　|　${pending.size} 個待發布" else "")
            }
        }.start()
    }

    private fun playEntry(entry: RecordingEntry) {
        if (entry.file?.absolutePath in SettingsManager(this).activeRecordingPaths) {
            Toast.makeText(this, "此檔案錄製中，請先停止或等待分段結束", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(entry.playbackUri(this@RecordHistoryActivity), "audio/aac")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "無法播放: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 分享到任意 App（Email、雲端、通訊軟體等）。 */
    private fun shareEntry(entry: RecordingEntry) {
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                type = "audio/aac"
                putExtra(Intent.EXTRA_STREAM, entry.playbackUri(this@RecordHistoryActivity))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "分享錄音"))
        } catch (e: Exception) {
            Toast.makeText(this, "無法分享: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun uploadEntry(entry: RecordingEntry) {
        val f = entry.file
        if (f == null) {
            Toast.makeText(this, "此位置的檔案請用「分享」送出", Toast.LENGTH_SHORT).show()
            return
        }
        AudioUploadWorker.enqueue(this, f)
        Toast.makeText(this, "已排入上傳: ${entry.name}", Toast.LENGTH_SHORT).show()
    }

    /** 把暫存區尚未備份的檔案排入雲端備份。 */
    private fun syncAllPending() {
        val dir = getExternalFilesDir("recordings") ?: return
        val all = dir.listFiles { _, n -> n.endsWith(".aac") } ?: emptyArray<File>()
        val active = SettingsManager(this).activeRecordingPaths
        val ready = all.filter { it.absolutePath !in active && it.length() > 0 }
        ready.forEach { AudioUploadWorker.enqueue(this, it) }
        Toast.makeText(this,
            if (ready.isEmpty()) "沒有待備份的檔案" else "已排入 ${ready.size} 個檔案",
            Toast.LENGTH_SHORT).show()
    }
}
