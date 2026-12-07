package com.surveillance.audio

import android.content.Intent
import android.os.Bundle
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.surveillance.audio.storage.RecordingEntry
import com.surveillance.audio.storage.RecordingLedger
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
            onUpload = { uploadEntry(it) },
            onDelete = { deleteEntry(it) }
        )
        recyclerView.adapter = adapter
        fabSync.setOnClickListener { syncAllPending() }
        loadRecordings()
    }

    override fun onResume() { super.onResume(); loadRecordings() }

    override fun onCreateOptionsMenu(menu: android.view.Menu?): Boolean {
        menuInflater.inflate(R.menu.menu_history, menu)
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        return if (item.itemId == R.id.action_refresh) { loadRecordings(); true }
        else super.onOptionsItemSelected(item)
    }

    /**
     * 從使用者選定的儲存位置讀取清單（可能是 MediaStore 或 SAF，
     * 兩者都是 content provider 查詢），故一律在背景執行緒。
     * 同時列出暫存區中尚未發布成功的檔案，避免看起來像消失了。
     */
    private fun loadRecordings() {
        Thread {
            // 裸 Thread 一旦拋出例外會直接殺掉整個 App（含正在背景錄音的服務所在程序），
            // 所以整段都要包起來，失敗時只顯示空清單與原因。
            try {
                val store = StoreFactory.create(this)
                val published = store.list()
                val staging = StoreFactory.staging(this)
                // 只有帳本中 publishPending 的才是「待發布」（目的地還沒有副本）。
                // 已發布、只是在等雲端備份的暫存檔，目的地已有一份，不重複列出。
                val pendingSet = RecordingLedger.publishPendingPaths(this).toSet()
                val pending = if (store.describe() == staging.describe()) emptyList()
                              else staging.list()
                                  .filter { it.file?.absolutePath in pendingSet }
                                  .map { it.copy(name = it.name + "（待發布）") }
                val all = (published + pending).sortedByDescending { it.lastModified }
                val desc = StoreFactory.effectiveDescription(this)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    adapter.submitList(all)
                    tvLocation?.text = "存放位置：$desc" +
                        (if (pending.isNotEmpty()) "　|　${pending.size} 個待發布" else "")
                }
            } catch (e: Exception) {
                android.util.Log.w("RecordHistory", "載入錄音清單失敗", e)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    tvLocation?.text = "存放位置：讀取失敗（${e.javaClass.simpleName}）"
                }
            }
        }.start()
    }

    /**
     * 應用內播放。不再丟外部 ACTION_VIEW——
     * .aac 在許多裝置上沒有 App 接手，外部 intent 常常直接失敗。
     */
    private fun playEntry(entry: RecordingEntry) {
        val recording = RecordingLedger.recordingPaths(this)
        if (entry.file?.absolutePath in recording) {
            Toast.makeText(this, "此檔案錄製中，請先停止或等待分段結束", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            AudioPlayerDialog(this, entry.playbackUri(this), entry.name).show()
        } catch (e: Exception) {
            Toast.makeText(this, "無法播放: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    /** 刪除：同時清掉帳本記錄，避免留下孤兒狀態。 */
    private fun deleteEntry(entry: RecordingEntry) {
        // 正在寫入中的分段不可刪：編碼器還握著檔案，刪掉會造成資料遺失並讓錄音寫入失敗。
        val recording = RecordingLedger.recordingPaths(this)
        if (entry.file?.absolutePath in recording) {
            Toast.makeText(this, "此檔案正在錄製中，無法刪除", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("刪除錄音")
            .setMessage("確定刪除「${entry.name}」？此操作無法復原。")
            .setPositiveButton("刪除") { _, _ ->
                Thread {
                    var ok = false
                    try {
                        val store = StoreFactory.create(this)
                        ok = store.delete(entry)
                        entry.file?.let { RecordingLedger.forget(this, it.absolutePath) }
                    } catch (e: Exception) {
                        android.util.Log.w("RecordHistory", "刪除失敗", e)
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this, if (ok) "已刪除" else "刪除失敗", Toast.LENGTH_SHORT).show()
                        loadRecordings()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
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
        val active = RecordingLedger.recordingPaths(this)
        val ready = all.filter { it.absolutePath !in active && it.length() > 0 }
        ready.forEach { AudioUploadWorker.enqueue(this, it) }
        Toast.makeText(this,
            if (ready.isEmpty()) "沒有待備份的檔案" else "已排入 ${ready.size} 個檔案",
            Toast.LENGTH_SHORT).show()
    }
}
