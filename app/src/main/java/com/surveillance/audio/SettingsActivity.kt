package com.surveillance.audio

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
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
