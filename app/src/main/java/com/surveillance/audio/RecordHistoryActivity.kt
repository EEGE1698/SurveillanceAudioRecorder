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
import com.google.android.material.button.MaterialButtonToggleGroup
import com.surveillance.audio.callrec.CallMeta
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
    /** 清單篩選：0 全部、1 環境錄音、2 通話。 */
    private var filterMode = 0
    private var allEntries: List<RecordingEntry> = emptyList()
    private var pendingCount = 0
    private var locationDesc = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        // 獨立式工具列：直接掛返回鍵與重新整理，不經 ActionBar（本主題為 NoActionBar，
        // 舊版因此既沒有返回鍵、menu 也不顯示）。
        val toolbar = findViewById<com.google.android.material.appbar.MaterialToolbar>(R.id.toolbar)
        toolbar.setNavigationOnClickListener { finish() }
        toolbar.inflateMenu(R.menu.menu_history)
        toolbar.setOnMenuItemClickListener {
            if (it.itemId == R.id.action_refresh) { loadRecordings(); true } else false
        }
        recyclerView = findViewById(R.id.recyclerView)
        fabSync = findViewById(R.id.fabSync)
        tvLocation = findViewById(R.id.tvLocation)
        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = RecordAdapter(
            onPlay = { playEntry(it) },
            onShare = { shareEntry(it) },
            onUpload = { uploadEntry(it) },
            onDelete = { deleteEntry(it) },
            onRename = { renameEntry(it) }
        )
        recyclerView.adapter = adapter
        findViewById<MaterialButtonToggleGroup>(R.id.toggleFilter).addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            filterMode = when (checkedId) {
                R.id.btnFilterAmbient -> 1
                R.id.btnFilterCall -> 2
                else -> 0
            }
            applyFilter()
        }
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
            // 只有帳本中 publishPending 的才是「待發布」（目的地還沒有副本）。
            // 已發布、只是在等雲端備份的暫存檔，目的地已有一份，不重複列出。
            val pendingSet = RecordingLedger.publishPendingPaths(this).toSet()
            val pending = if (store.describe() == staging.describe()) emptyList()
                          else staging.list()
                              .filter { it.file?.absolutePath in pendingSet }
                              .map { it.copy(pending = true) }
            val all = (published + pending).sortedByDescending { it.lastModified }
            val desc = StoreFactory.effectiveDescription(this)
            val meta = try { CallMeta.all(this) } catch (_: Throwable) { emptyMap() }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                allEntries = all
                pendingCount = pending.size
                locationDesc = desc
                adapter.setCallMeta(meta)
                applyFilter()
            }
        }.start()
    }

    /** 依分頁篩選後顯示。篩選只影響顯示，不動檔案。 */
    private fun applyFilter() {
        val shown = when (filterMode) {
            1 -> allEntries.filter { !adapter.isCall(it) }
            2 -> allEntries.filter { adapter.isCall(it) }
            else -> allEntries
        }
        adapter.submitList(shown)
        val label = when (filterMode) { 1 -> "環境錄音"; 2 -> "通話"; else -> "全部" }
        tvLocation?.text = "存放位置：$locationDesc" +
            (if (pendingCount > 0) "　|　$pendingCount 個待發布" else "") +
            "　|　$label ${shown.size} 個"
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

    /**
     * 刪除：同時清掉帳本記錄，避免留下孤兒狀態。
     *
     * - 錄製中的檔案不給刪：Linux 上 unlink 一個正被寫入的檔案不會失敗，
     *   編碼器會繼續寫進已脫離目錄的檔案，錄音就此無聲無息地消失。
     *   （存放位置為 App 私有目錄時，錄製中的檔案就列在清單裡。）
     * - 「待發布」的檔案只存在暫存區，要從暫存區刪；舊版一律叫目的地刪，
     *   自訂資料夾（SAF）那邊根本沒有這個檔，回傳失敗，帳本卻照樣被清掉，
     *   結果檔案還躺在暫存區、清單上看不到、也不會再被發布。
     * - 只有真的刪成功才動帳本。
     */
    private fun deleteEntry(entry: RecordingEntry) {
        val recording = RecordingLedger.recordingPaths(this)
        if (entry.file?.absolutePath in recording) {
            Toast.makeText(this, "此檔錄製中，請先停止或等待分段結束", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle("刪除錄音")
            .setMessage("確定刪除「${entry.name}」？此操作無法復原。")
            .setPositiveButton("刪除") { _, _ ->
                Thread {
                    val store = if (entry.pending) StoreFactory.staging(this) else StoreFactory.create(this)
                    val ok = store.delete(entry)
                    if (ok) entry.file?.let { RecordingLedger.forget(this, it.absolutePath) }
                    if (ok) CallMeta.remove(this, entry.name)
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

    /**
     * 列表內更名。
     *
     * 守門：錄製中、或流程未走完（待發布／備份中）的檔案不給改——
     * 中途改名會讓發布佇列與備份 Worker 指向的舊檔名失效，造成孤兒或假成功。
     * 這類檔案請等它完成（列表會自動刷新）再改。
     */
    private fun renameEntry(entry: RecordingEntry) {
        if (entry.pending) {
            Toast.makeText(this, "此檔尚在發布中，完成後才能改名", Toast.LENGTH_SHORT).show()
            return
        }
        entry.file?.let { f ->
            val path = f.absolutePath
            if (path in RecordingLedger.recordingPaths(this)) {
                Toast.makeText(this, "此檔錄製中，請先停止或等待分段結束", Toast.LENGTH_SHORT).show()
                return
            }
            val led = RecordingLedger.entry(this, path)
            if (led != null && (led.publishPending || led.backupPending)) {
                Toast.makeText(this, "此檔發布／備份尚未完成，請稍後再改名", Toast.LENGTH_SHORT).show()
                return
            }
        }

        val input = android.widget.EditText(this).apply {
            setText(entry.name.removeSuffix(".aac"))
            setSelection(text.length)
        }
        AlertDialog.Builder(this)
            .setTitle("重新命名")
            .setMessage("輸入新檔名（會自動保留 .aac）")
            .setView(input)
            .setPositiveButton("確定") { _, _ ->
                val newName = input.text?.toString().orEmpty()
                Thread {
                    val store = StoreFactory.create(this)
                    val result = store.rename(entry, newName)
                    // 檔案式（App 私有目錄）：帳本鍵一併搬移，保留政策／備份狀態不致錯亂
                    if (result?.file != null && entry.file != null) {
                        RecordingLedger.rename(this, entry.file!!.absolutePath, result.file!!.absolutePath)
                    }
                    // 通話檔的附註（雙方／僅本機端）跟著改名，也才不會掉出「通話」分頁
                    if (result != null) CallMeta.rename(this, entry.name, result.name)
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        Toast.makeText(this,
                            if (result != null) "已更名為 ${result.name}"
                            else "更名失敗（名稱重複、含非法字元，或此儲存位置不支援）",
                            Toast.LENGTH_SHORT).show()
                        loadRecordings()
                    }
                }.start()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 把暫存區尚未備份的檔案排入雲端備份。 */
    private fun syncAllPending() {
        val dir = StoreFactory.staging(this).dir
        val all = dir.listFiles { _, n -> n.endsWith(".aac") } ?: emptyArray<File>()
        val active = RecordingLedger.recordingPaths(this)
        val ready = all.filter { it.absolutePath !in active && it.length() > 0 }
        ready.forEach { AudioUploadWorker.enqueue(this, it) }
        Toast.makeText(this,
            if (ready.isEmpty()) "沒有待備份的檔案" else "已排入 ${ready.size} 個檔案",
            Toast.LENGTH_SHORT).show()
    }
}
