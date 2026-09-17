package com.surveillance.audio

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import com.google.android.material.appbar.MaterialToolbar

class SettingsActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        // 主題為 NoActionBar，改用自備 Toolbar 提供返回鍵。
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

        override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
            setPreferencesFromResource(R.xml.preferences, rootKey)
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

        private fun updateBackupSummary() {
            val uri = SettingsManager(requireContext()).backupFolderUri
            findPreference<Preference>("backup_folder")?.summary =
                if (uri == null) "尚未設定（點擊選擇資料夾）"
                else "已設定：${Uri.parse(uri).lastPathSegment ?: uri}"
        }
    }
}
