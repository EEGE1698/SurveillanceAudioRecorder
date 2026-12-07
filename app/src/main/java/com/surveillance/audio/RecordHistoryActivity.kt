package com.surveillance.audio

import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.google.android.material.button.MaterialButtonToggleGroup
import androidx.core.content.ContextCompat
import com.surveillance.audio.callrec.CallMeta
import com.surveillance.audio.storage.AndroidRenamePorts
import com.surveillance.audio.storage.RecordSort
import com.surveillance.audio.storage.RecordingEntry
import com.surveillance.audio.storage.RecordingLedger
import com.surveillance.audio.storage.RenameCoordinator
import com.surveillance.audio.storage.RenameRules
import com.surveillance.audio.storage.SortMode
import com.surveillance.audio.storage.StoreFactory
import com.surveillance.audio.upload.AudioUploadWorker
import java.io.File

class RecordHistoryActivity : AppCompatActivity() {
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: RecordAdapter
    private lateinit var fabSync: FloatingActionButton
    private var tvLocation: TextView? = null
    private var tvEmpty: TextView? = null
    /** 清單篩選：0 全部、1 環境錄音、2 通話。 */
    private var filterMode = 0
    /** 清單排序（記在設定裡，下次進來還是這個）。預設最新的在前面，與舊版相同。 */
    private var sortMode: SortMode = SortMode.DEFAULT
    /** 第一次載入完成之前不顯示「沒有錄音」，免得一進來先閃一下空白提示。 */
    private var loaded = false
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
            when (it.itemId) {
                R.id.action_refresh -> { loadRecordings(); true }
                R.id.action_sort -> { showSortDialog(); true }
                else -> false
            }
        }
        recyclerView = findViewById(R.id.recyclerView)
        fabSync = findViewById(R.id.fabSync)
        tvLocation = findViewById(R.id.tvLocation)
        tvEmpty = findViewById(R.id.tvEmpty)
        sortMode = try { SortMode.fromCode(SettingsManager(this).historySort) } catch (_: Throwable) { SortMode.DEFAULT }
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
            // 裸 Thread 一旦拋出例外會直接殺掉整個 App（含正在背景錄音的服務所在程序），
            // 所以整段都要包起來，失敗時只顯示原因。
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
                                  .map { it.copy(pending = true) }
                val all = published + pending
                val desc = StoreFactory.effectiveDescription(this)
                val meta = try { CallMeta.all(this) } catch (_: Throwable) { emptyMap() }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    allEntries = all
                    loaded = true
                    pendingCount = pending.size
                    locationDesc = desc
                    adapter.setCallMeta(meta)
                    applyFilter()
                }
            } catch (e: Throwable) {
                android.util.Log.w("RecordHistory", "載入錄音清單失敗", e)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    tvLocation?.text = "存放位置：讀取失敗（${e.javaClass.simpleName}）"
                }
            }
        }.start()
    }

    /** 依分頁篩選、依排序方式排好後顯示。篩選與排序只影響顯示，不動檔案。 */
    private fun applyFilter() {
        val filtered = when (filterMode) {
            1 -> allEntries.filter { !adapter.isCall(it) }
            2 -> allEntries.filter { adapter.isCall(it) }
            else -> allEntries
        }
        val shown = sortedForDisplay(filtered)
        adapter.submitList(shown)
        val label = when (filterMode) { 1 -> "環境錄音"; 2 -> "通話"; else -> "全部" }
        tvLocation?.text = "存放位置：$locationDesc" +
            (if (pendingCount > 0) "　|　$pendingCount 個待發布" else "") +
            "　|　$label ${shown.size} 個" +
            (if (sortMode != SortMode.DEFAULT) "　|　排序：${sortMode.label}" else "")
        updateEmptyState(shown.isEmpty())
    }

    /** 排序失敗（理論上不會）就退回舊版的「修改時間由新到舊」，列表一定要顯示得出來。 */
    private fun sortedForDisplay(list: List<RecordingEntry>): List<RecordingEntry> = try {
        list.sortedWith(RecordSort.comparator<RecordingEntry>(sortMode, { it.name }, { it.sizeBytes }, { it.lastModified }))
    } catch (t: Throwable) {
        android.util.Log.w(TAG, "排序失敗，改用修改時間由新到舊", t)
        list.sortedByDescending { it.lastModified }
    }

    private fun updateEmptyState(shownEmpty: Boolean) {
        val tv = tvEmpty ?: return
        if (!loaded || !shownEmpty) { tv.visibility = View.GONE; return }
        tv.text = if (allEntries.isEmpty()) "還沒有錄音\n按「開始錄音」後，錄好的檔案會出現在這裡"
                  else "這個分類沒有錄音\n點上面的「全部」可以看到所有錄音"
        tv.visibility = View.VISIBLE
    }

    private fun showSortDialog() {
        try {
            val modes = SortMode.values()
            AlertDialog.Builder(this)
                .setTitle("排序方式")
                .setSingleChoiceItems(modes.map { it.label }.toTypedArray(), modes.indexOf(sortMode)) { d, which ->
                    sortMode = modes[which]
                    try { SettingsManager(this).historySort = sortMode.code } catch (_: Throwable) {}
                    applyFilter()
                    d.dismiss()
                }
                .setNegativeButton("取消", null)
                .show()
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "排序對話框失敗", t)
            Toast.makeText(this, "無法開啟排序選單", Toast.LENGTH_SHORT).show()
        }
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
                    var ok = false
                    try {
                        val store = if (entry.pending) StoreFactory.staging(this) else StoreFactory.create(this)
                        ok = store.delete(entry)
                        if (ok) entry.file?.let { RecordingLedger.forget(this, it.absolutePath) }
                        if (ok) CallMeta.remove(this, entry.name)
                    } catch (e: Throwable) {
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

    /**
     * 列表內更名（第二十輪重做）：輸入時就即時檢查並說明哪裡不行，確定後由 [RenameCoordinator] 一次處理
     * 存放位置的檔案、暫存區的備份來源、雲端備份工作、通話附註。
     *
     * 舊版只要「備份／發布尚未完成」就一律不給改名，預設的 WiFi 備份常常要等好幾個小時，使用者覺得改不了。
     * 現在只有「錄製中」與「還在發布（目的地還沒有副本）」兩種狀態不給改，其餘都能改，備份會跟著搬到新名稱。
     *
     * 新對話框整段包在 try/catch：萬一建不起來，退回舊版的簡易改名（[renameEntrySimple]），改名功能不會因此消失。
     */
    private fun renameEntry(entry: RecordingEntry) {
        try {
            showRenameDialog(entry)
        } catch (t: Throwable) {
            android.util.Log.w(TAG, "新版改名對話框失敗，改用簡易版", t)
            try { renameEntrySimple(entry) } catch (t2: Throwable) {
                Toast.makeText(this, "無法開啟改名：${t2.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showRenameDialog(entry: RecordingEntry) {
        if (entry.pending) {
            Toast.makeText(this, "此檔尚在發布中，完成後才能改名", Toast.LENGTH_SHORT).show()
            return
        }
        if (entry.file?.absolutePath in RecordingLedger.recordingPaths(this)) {
            Toast.makeText(this, "此檔錄製中，請先停止或等待分段結束", Toast.LENGTH_SHORT).show()
            return
        }
        val others = allEntries.map { it.name }
        val colorHint = ContextCompat.getColor(this, R.color.text_secondary)
        val colorBad = ContextCompat.getColor(this, R.color.red)

        val input = androidx.appcompat.widget.AppCompatEditText(this).apply {
            val base = if (entry.name.endsWith(".aac", ignoreCase = true)) entry.name.dropLast(4) else entry.name
            setText(base)
            setSelection(base.length)
            hint = "新檔名"
            inputType = InputType.TYPE_CLASS_TEXT
            setSingleLine(true)
            imeOptions = EditorInfo.IME_ACTION_DONE
            setTextColor(ContextCompat.getColor(this@RecordHistoryActivity, R.color.text_primary))
            setHintTextColor(ContextCompat.getColor(this@RecordHistoryActivity, R.color.text_tertiary))
        }
        val tip = TextView(this).apply {
            textSize = 12f
            setTextColor(colorHint)
            setPadding(0, Ui.dp(this@RecordHistoryActivity, 8), 0, 0)
            text = "會自動加上 .aac"
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val side = Ui.dp(this@RecordHistoryActivity, 24)
            setPadding(side, Ui.dp(this@RecordHistoryActivity, 8), side, 0)
            addView(input, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            addView(tip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("重新命名")
            .setView(box)
            .setPositiveButton("確定", null)   // 點擊行為在 show() 之後接，這樣輸入有誤時對話框不會被關掉
            .setNegativeButton("取消", null)
            .create()

        fun check() = RenameRules.check(input.text?.toString().orEmpty(), entry.name, others)
        fun refresh() {
            val r = check()
            when (r) {
                is RenameRules.Check.Ok -> { tip.setTextColor(colorHint); tip.text = "新檔名：${r.fileName}" }
                is RenameRules.Check.Unchanged -> { tip.setTextColor(colorHint); tip.text = "名稱沒有變更" }
                is RenameRules.Check.Bad -> { tip.setTextColor(colorBad); tip.text = r.message }
            }
            dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.isEnabled = r is RenameRules.Check.Ok
        }
        fun commit() {
            // 即使按鈕被停用，輸入法的「完成」鍵也會走到這裡：一律重新檢查一次
            val r = check()
            if (r is RenameRules.Check.Ok) { dialog.dismiss(); doRename(entry, r.fileName) } else refresh()
        }

        dialog.show()
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dialog.getButton(AlertDialog.BUTTON_POSITIVE)?.setOnClickListener { commit() }
        input.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) { refresh() }
        })
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) { commit(); true } else false
        }
        input.requestFocus()
        refresh()
    }

    /** 背景執行：存放位置可能是 MediaStore／SAF（content provider 查詢）。 */
    private fun doRename(entry: RecordingEntry, target: String) {
        Thread {
            val outcome: RenameCoordinator.Outcome = try {
                RenameCoordinator(AndroidRenamePorts(this)).rename(entry, target)
            } catch (t: Throwable) {
                android.util.Log.w(TAG, "改名流程例外", t)
                RenameCoordinator.Outcome.Failed("更名失敗：${t.message ?: t.javaClass.simpleName}")
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val (msg, long) = when (outcome) {
                    is RenameCoordinator.Outcome.Done ->
                        "已更名為 ${outcome.newName}" + (outcome.note?.let { "\n$it" } ?: "") to (outcome.note != null)
                    is RenameCoordinator.Outcome.Refused -> outcome.reason to true
                    is RenameCoordinator.Outcome.Failed -> outcome.reason to true
                }
                Toast.makeText(this, msg, if (long) Toast.LENGTH_LONG else Toast.LENGTH_SHORT).show()
                loadRecordings()
            }
        }.start()
    }

    /**
     * 第二十輪之前的改名流程（原樣保留，只當新對話框建不起來時的後備）。
     *
     * 守門：錄製中、或流程未走完（待發布／備份中）的檔案不給改。
     */
    private fun renameEntrySimple(entry: RecordingEntry) {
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

    private companion object {
        const val TAG = "RecordHistory"
    }
}
