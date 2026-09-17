package com.surveillance.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.floatingactionbutton.FloatingActionButton
import com.surveillance.audio.upload.AudioUploadWorker
import java.io.File

class RecordHistoryActivity : AppCompatActivity() {
    private lateinit var recyclerView: RecyclerView
    private lateinit var adapter: RecordAdapter
    private lateinit var fabSync: FloatingActionButton
    private val handler = Handler(Looper.getMainLooper())

    // 錄音狀態改變（尤其結束/新分段）時刷新清單，讓剛結束的檔案盡快出現。
    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { loadRecordings() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_history)
        findViewById<MaterialToolbar>(R.id.toolbar).apply {
            setNavigationOnClickListener { finish() }
            inflateMenu(R.menu.menu_history)
            setOnMenuItemClickListener {
                if (it.itemId == R.id.action_refresh) {
                    loadRecordings()
                    Toast.makeText(this@RecordHistoryActivity, "已重新整理", Toast.LENGTH_SHORT).show()
                    true
                } else false
            }
        }
        recyclerView = findViewById(R.id.recyclerView)
        fabSync = findViewById(R.id.fabSync)
        recyclerView.layoutManager = LinearLayoutManager(this)
        adapter = RecordAdapter(
            onPlay = { playFile(it) },
            onTranscribe = { transcribeFile(it) },
            onUpload = { uploadFile(it) },
            onDelete = { confirmDelete(it) }
        )
        recyclerView.adapter = adapter
        fabSync.setOnClickListener { syncAllPending() }
        loadRecordings()
    }

    override fun onResume() {
        super.onResume()
        val filter = IntentFilter(AudioRecorderService.ACTION_STATUS_CHANGED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            registerReceiver(statusReceiver, filter, RECEIVER_NOT_EXPORTED)
        else registerReceiver(statusReceiver, filter, AudioRecorderService.PERM_INTERNAL, null)
        loadRecordings()
        // 剛按停止時，最後一段是非同步 flush 收尾；延遲再載一次，讓最終大小/新檔即時出現。
        handler.postDelayed({ loadRecordings() }, 1200)
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        handler.removeCallbacksAndMessages(null)
    }

    /** 目錄掃描與排序屬磁碟 I/O，移到背景執行緒後再回主執行緒更新清單。 */
    private fun loadRecordings() {
        Thread {
            val files = RecordingStorage.listAll(this@RecordHistoryActivity)
                .sortedByDescending { it.lastModified() }
            runOnUiThread { if (!isFinishing && !isDestroyed) adapter.submitList(files) }
        }.start()
    }

    private fun playFile(file: File) {
        if (file.absolutePath in SettingsManager(this).activeRecordingPaths) {
            Toast.makeText(this, "此檔案錄製中，請先停止或等待分段結束", Toast.LENGTH_SHORT).show(); return
        }
        if (!file.exists() || file.length() == 0L) {
            Toast.makeText(this, "檔案不存在或為空", Toast.LENGTH_SHORT).show(); return
        }
        AudioPlayerDialog(this, file).show()   // App 內播放，不跳出到外部程式
    }

    private fun transcribeFile(file: File) {
        Toast.makeText(this, "已排入 STT: ${file.name}", Toast.LENGTH_SHORT).show()
    }

    private fun uploadFile(file: File) {
        if (!backupConfigured()) { promptConfigureBackup(); return }
        AudioUploadWorker.enqueue(this, file)
        Toast.makeText(this, "已排入同步（連上 WiFi 後上傳）: ${file.name}", Toast.LENGTH_SHORT).show()
    }

    private fun confirmDelete(file: File) {
        AlertDialog.Builder(this)
            .setTitle("刪除錄音")
            .setMessage("確定刪除「${file.name}」？此動作無法復原。")
            .setNegativeButton("取消", null)
            .setPositiveButton("刪除") { _, _ ->
                if (file.absolutePath in SettingsManager(this).activeRecordingPaths) {
                    Toast.makeText(this, "此檔案錄製中，無法刪除", Toast.LENGTH_SHORT).show()
                    return@setPositiveButton
                }
                val ok = try { file.delete() } catch (_: Exception) { false }
                Toast.makeText(this, if (ok) "已刪除" else "刪除失敗", Toast.LENGTH_SHORT).show()
                loadRecordings()
            }
            .show()
    }

    private fun syncAllPending() {
        if (!backupConfigured()) { promptConfigureBackup(); return }
        // 掃兩個目錄並逐檔讀 length() 屬磁碟 I/O，檔案多時在主執行緒會卡頓，移到背景。
        Thread {
            val all = RecordingStorage.listAll(this@RecordHistoryActivity)
            val active = SettingsManager(this@RecordHistoryActivity).activeRecordingPaths
            val ready = all.filter { it.absolutePath !in active && it.length() > 0 }
            ready.forEach { AudioUploadWorker.enqueue(this@RecordHistoryActivity, it) }
            val skipped = all.size - ready.size
            val msg = when {
                ready.isEmpty() -> "沒有可同步的檔案"
                skipped > 0 -> "已排入同步 ${ready.size} 個（略過 $skipped 個錄製中，連上 WiFi 後上傳）"
                else -> "已排入同步 ${ready.size} 個（連上 WiFi 後上傳）"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this@RecordHistoryActivity, msg, Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /** 是否已設定備份目的地：API19/20 用固定公開資料夾一律視為已設定；SAF 需已選資料夾。 */
    private fun backupConfigured(): Boolean {
        val s = SettingsManager(this)
        if (!s.cloudBackupEnabled) return false
        if (!Compat.hasStorageAccessFramework) return true
        return s.backupFolderUri != null
    }

    private fun promptConfigureBackup() {
        val s = SettingsManager(this)
        val msg = if (!s.cloudBackupEnabled) "雲端備份已關閉，請先到設定開啟並選擇備份資料夾。"
                  else "尚未設定備份資料夾，請先到設定選擇要備份到哪裡。"
        AlertDialog.Builder(this)
            .setTitle("無法同步")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("前往設定") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
            .show()
    }
}
