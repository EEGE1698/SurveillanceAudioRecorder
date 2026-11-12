package com.surveillance.audio

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import com.surveillance.audio.callrec.CallAccessibility
import com.surveillance.audio.callrec.CallRec
import com.surveillance.audio.callrec.CallSetup
import com.surveillance.audio.callrec.HelperSelfTest
import com.surveillance.audio.callrec.ShizukuBridge
import com.surveillance.audio.callrec.SourcePlanner
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.appbar.MaterialToolbar
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.surveillance.audio.Compat

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 主題是 NoActionBar，supportActionBar 永遠為 null，
        // 因此自備 MaterialToolbar 提供返回鍵（舊版沒有返回鍵可按）。
        setContentView(R.layout.activity_settings)
        findViewById<MaterialToolbar>(R.id.toolbar).setNavigationOnClickListener { finish() }
        supportFragmentManager.beginTransaction()
            .replace(R.id.settings_container, SettingsFragment())
            .commit()
    }

    class SettingsFragment : PreferenceFragmentCompat() {

        // SAF 資料夾選擇器，取得可持久化的讀寫權限
        private val folderPicker = registerForActivityResult(
            ActivityResultContracts.OpenDocumentTree()
        ) { uri: Uri? ->
            if (uri != null) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                try {
                    requireContext().contentResolver.takePersistableUriPermission(uri, flags)
                } catch (_: Exception) {}
                SettingsManager(requireContext()).backupFolderUri = uri.toString()
                updateBackupSummary()
                Toast.makeText(requireContext(), "已設定備份資料夾", Toast.LENGTH_SHORT).show()
            }
        }

        // 錄音存放位置的資料夾選擇器（與雲端備份資料夾是不同用途）
        private val storageFolderPicker = registerForActivityResult(
            ActivityResultContracts.OpenDocumentTree()
        ) { uri: Uri? ->
            if (uri != null) {
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                try { requireContext().contentResolver.takePersistableUriPermission(uri, flags) } catch (_: Exception) {}
                SettingsManager(requireContext()).apply {
                    customFolderUri = uri.toString()
                    storageLocation = "custom"   // 選了就直接切過去，符合直覺
                }
                updateStorageFolderSummary()
                Toast.makeText(requireContext(), "已設定存放資料夾，新錄音將存於此", Toast.LENGTH_LONG).show()
            }
        }

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)

            findPreference<Preference>("custom_folder")?.apply {
                if (!Compat.hasStorageAccessFramework) {
                    summary = "此系統版本不支援自訂資料夾，請改用音樂資料夾"
                    setOnPreferenceClickListener { true }
                } else {
                    setOnPreferenceClickListener {
                        try { storageFolderPicker.launch(null) } catch (e: Exception) {
                            Toast.makeText(requireContext(), "無法開啟資料夾選擇器", Toast.LENGTH_SHORT).show()
                        }
                        true
                    }
                }
            }
            updateStorageFolderSummary()
            // 檔名順序（要在下面 API 19 的提早 return 之前設定）。失敗只會讓這一項沒反應，不影響其他設定。
            try { setupNaming() } catch (t: Throwable) {
                android.util.Log.e("SettingsActivity", "檔名順序設定項初始化失敗", t)
            }
            // 通話錄音區塊（要在下面 API 19 的提早 return 之前設定）
            try { setupCallRecording() } catch (t: Throwable) {
                android.util.Log.e("SettingsActivity", "通話錄音設定區初始化失敗", t)
            }
            // Android 4.4 沒有 SAF 資料夾選擇器，改為顯示固定備份路徑且不可點選
            if (!Compat.hasStorageAccessFramework) {
                findPreference<Preference>("backup_folder")?.apply {
                    summary = "此系統版本備份至：${Compat.legacyBackupDir().absolutePath}\n（可用雲端同步 App 指向此資料夾）"
                    setOnPreferenceClickListener { true }
                }
                return
            }
            findPreference<Preference>("backup_folder")?.setOnPreferenceClickListener {
                try { folderPicker.launch(null) } catch (e: Exception) {
                    Toast.makeText(requireContext(), "無法開啟資料夾選擇器", Toast.LENGTH_SHORT).show()
                }
                true
            }
            updateBackupSummary()
        }

        override fun onResume() {
            super.onResume()
            refreshCallStatus()
            try { updateNameSummary() } catch (_: Throwable) {}
        }

        // ───────────────────────── 檔名順序 ─────────────────────────

        private fun setupNaming() {
            findPreference<Preference>("name_template")?.setOnPreferenceClickListener {
                activity?.let { act -> NameOrderDialog.show(act) { updateNameSummary() } }
                true
            }
            updateNameSummary()
        }

        private fun updateNameSummary() {
            val act = activity ?: return
            findPreference<Preference>("name_template")?.summary = NameOrderDialog.summary(act)
        }

        // ───────────────────────── 通話錄音 ─────────────────────────

        private fun setupCallRecording() {
            val sdk = Build.VERSION.SDK_INT
            // 只顯示這個系統版本用得到的項目：舊手機不會看到 Shizuku 相關選項
            val helperTier = sdk >= SourcePlanner.HELPER_MIN_SDK
            listOf("call_helper", "call_shizuku_perm", "call_shizuku_open", "call_plan", "call_selftest")
                .forEach { findPreference<Preference>(it)?.isVisible = helperTier }
            findPreference<Preference>("call_a11y")?.isVisible = sdk >= 29
            findPreference<Preference>("call_voip")?.isVisible = sdk >= SourcePlanner.PLAYBACK_MIN_SDK

            listOf("call_mode", "call_helper").forEach { key ->
                findPreference<Preference>(key)?.setOnPreferenceChangeListener { _, _ ->
                    // 設定值寫入之後才重算狀態
                    view?.postDelayed({ refreshCallStatus() }, 300)
                    true
                }
            }
            findPreference<Preference>("call_shizuku_perm")?.setOnPreferenceClickListener { requestShizukuPermission(); true }
            findPreference<Preference>("call_shizuku_open")?.setOnPreferenceClickListener { openShizuku(); true }
            findPreference<Preference>("call_a11y")?.setOnPreferenceClickListener { openAccessibility(); true }
            findPreference<Preference>("call_selftest")?.setOnPreferenceClickListener { runSelfTest(); true }
            findPreference<Preference>("call_diag_copy")?.setOnPreferenceClickListener { exportDiagnostics(share = false); true }
            findPreference<Preference>("call_diag_share")?.setOnPreferenceClickListener { exportDiagnostics(share = true); true }
            findPreference<Preference>("call_reset")?.setOnPreferenceClickListener { resetCallState(); true }
        }

        /** 狀態文字要呼叫 Shizuku（Binder），放背景執行緒。 */
        private fun refreshCallStatus() {
            val ctx = context?.applicationContext ?: return
            Thread {
                val snap = try { CallSetup.snapshot(ctx) } catch (t: Throwable) { null }
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    findPreference<Preference>("call_status")?.summary = snap?.text ?: "（無法取得狀態）"
                    findPreference<Preference>("call_a11y")?.summary =
                        (if (snap?.a11yEnabled == true) "目前：已啟用 ✓　" else "目前：尚未啟用　") +
                        "Android 10 以上用來在通話中保住麥克風；本服務不讀取畫面內容。" +
                        (if (Build.VERSION.SDK_INT >= 33) "\n若無法開啟：到「設定 → 應用程式 → 本 App → ⋮ → 允許受限制的設定」後再試。" else "")
                    findPreference<Preference>("call_shizuku_perm")?.summary = when (snap?.shizuku) {
                        ShizukuBridge.State.READY -> "目前：已授權 ✓"
                        null -> "Shizuku 啟動後，點這裡讓本 App 取得使用權限"
                        else -> "目前：${snap.shizuku.label}"
                    }
                }
            }.start()
        }

        private fun requestShizukuPermission() {
            val ctx = requireContext()
            if (Build.VERSION.SDK_INT < SourcePlanner.HELPER_MIN_SDK) return
            val bridge = try { ShizukuBridge(ctx) } catch (t: Throwable) {
                Toast.makeText(ctx, "Shizuku 介面初始化失敗：$t", Toast.LENGTH_LONG).show(); return
            }
            val st = bridge.state()
            when (st) {
                ShizukuBridge.State.READY -> Toast.makeText(ctx, "已經授權了", Toast.LENGTH_SHORT).show()
                ShizukuBridge.State.NEED_PERMISSION, ShizukuBridge.State.DENIED -> {
                    bridge.requestPermission { granted ->
                        if (!isAdded) return@requestPermission
                        Toast.makeText(ctx, if (granted) "已授權" else "未授權", Toast.LENGTH_SHORT).show()
                        refreshCallStatus()
                    }
                }
                else -> AlertDialog.Builder(ctx)
                    .setTitle(st.label)
                    .setMessage(HelperSelfTest.advice(st).removePrefix("→ "))
                    .setPositiveButton("知道了", null)
                    .show()
            }
        }

        private fun openShizuku() {
            val ctx = requireContext()
            try {
                val launch = ctx.packageManager.getLaunchIntentForPackage(ShizukuBridge.MANAGER_PACKAGE)
                if (launch != null) { startActivity(launch); return }
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/RikkaApps/Shizuku/releases")))
            } catch (e: Exception) {
                Toast.makeText(ctx, "無法開啟：請自行搜尋「Shizuku」下載", Toast.LENGTH_LONG).show()
            }
        }

        private fun openAccessibility() {
            val ctx = requireContext()
            if (Build.VERSION.SDK_INT >= 33) {
                Toast.makeText(ctx, "若選項是灰色的：先到「應用程式資訊 → ⋮ → 允許受限制的設定」", Toast.LENGTH_LONG).show()
            }
            CallAccessibility.openSettings(ctx)
        }

        private fun runSelfTest() {
            val ctx = requireContext().applicationContext
            Toast.makeText(ctx, "測試中，約需 10 秒…", Toast.LENGTH_SHORT).show()
            Thread {
                val result = try { HelperSelfTest.run(ctx) } catch (t: Throwable) { "測試失敗：$t" }
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    AlertDialog.Builder(requireContext())
                        .setTitle("輔助程式測試結果")
                        .setMessage(result)
                        .setPositiveButton("關閉", null)
                        .setNeutralButton("複製") { _, _ -> copyText(ctx, result) }
                        .show()
                    refreshCallStatus()
                }
            }.start()
        }

        private fun exportDiagnostics(share: Boolean) {
            val ctx = requireContext().applicationContext
            Thread {
                val text = try { CallRec.report(ctx) } catch (t: Throwable) { "產生診斷報告失敗：$t" }
                activity?.runOnUiThread {
                    if (!isAdded) return@runOnUiThread
                    if (share) {
                        try {
                            startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                putExtra(Intent.EXTRA_SUBJECT, "通話錄音診斷報告")
                                putExtra(Intent.EXTRA_TEXT, text)
                            }, "分享診斷報告"))
                        } catch (e: Exception) {
                            Toast.makeText(ctx, "無法分享：${e.message}", Toast.LENGTH_SHORT).show()
                        }
                    } else {
                        copyText(ctx, text)
                    }
                }
            }.start()
        }

        private fun copyText(ctx: Context, text: String) {
            try {
                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("通話錄音診斷", text))
                Toast.makeText(ctx, "已複製（${text.lines().size} 行）", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(ctx, "複製失敗：${e.message}", Toast.LENGTH_SHORT).show()
            }
        }

        private fun resetCallState() {
            val ctx = requireContext().applicationContext
            AlertDialog.Builder(requireContext())
                .setTitle("重置保護與學習紀錄")
                .setMessage("會清除「暫停通話錄音強化」的狀態，並忘記已學到的錄音方式（下一通電話重新探測）。")
                .setPositiveButton("重置") { _, _ ->
                    Thread {
                        try { CallRec.guard(ctx).reset(); CallRec.learner(ctx).clearAll() } catch (_: Throwable) {}
                        activity?.runOnUiThread {
                            if (!isAdded) return@runOnUiThread
                            Toast.makeText(ctx, "已重置", Toast.LENGTH_SHORT).show()
                            refreshCallStatus()
                        }
                    }.start()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        private fun updateStorageFolderSummary() {
            if (!Compat.hasStorageAccessFramework) return
            val uri = SettingsManager(requireContext()).customFolderUri
            findPreference<Preference>("custom_folder")?.summary =
                if (uri == null) "尚未設定（點擊選擇任意資料夾）"
                else "目前：${Uri.parse(uri).lastPathSegment ?: uri}"
        }

        private fun updateBackupSummary() {
            val uri = SettingsManager(requireContext()).backupFolderUri
            findPreference<Preference>("backup_folder")?.summary =
                if (uri == null) "尚未設定（點擊選擇資料夾）"
                else "已設定：${Uri.parse(uri).lastPathSegment ?: uri}"
        }
    }
}
