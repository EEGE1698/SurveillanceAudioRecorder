package com.surveillance.audio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.google.android.material.button.MaterialButton
import com.surveillance.audio.upload.AudioUploadWorker
import com.google.android.material.button.MaterialButtonToggleGroup
import java.net.NetworkInterface

class MainActivity : AppCompatActivity() {
    private lateinit var tvStatus: androidx.appcompat.widget.AppCompatTextView
    private lateinit var tvStreamInfo: androidx.appcompat.widget.AppCompatTextView
    private lateinit var tvStorageInfo: androidx.appcompat.widget.AppCompatTextView
    private lateinit var btnStart: MaterialButton
    private lateinit var btnPause: MaterialButton
    private lateinit var btnStop: MaterialButton
    private lateinit var btnBookmark: MaterialButton
    private lateinit var btnHistory: MaterialButton
    private lateinit var btnSettings: MaterialButton
    private lateinit var btnSync: MaterialButton
    private lateinit var toggleSource: MaterialButtonToggleGroup
    private lateinit var settingsManager: SettingsManager
    private var isRecording = false
    private var isPaused = false
    /** 依系統版本組合權限：對該版本不存在的權限提出請求，部分客製 ROM 行為異常。 */
    private val PERMISSIONS: Array<String> = buildList {
        add(Manifest.permission.RECORD_AUDIO)
        add(Manifest.permission.READ_PHONE_STATE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) add(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) add(Manifest.permission.BLUETOOTH_CONNECT)
    }.toTypedArray()

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra("status") ?: return
            runOnUiThread {
                when (status) {
                    "recording" -> { isRecording = true; isPaused = false; updateUIState() }
                    "paused" -> { isRecording = true; isPaused = true; updateUIState() }
                    "idle" -> { isRecording = false; isPaused = false; updateUIState() }
                    "fatal" -> {
                        val msg = intent.getStringExtra("extra") ?: "致命錯誤"
                        Toast.makeText(this@MainActivity, "錄音終止: $msg", Toast.LENGTH_LONG).show()
                        isRecording = false; isPaused = false; updateUIState()
                    }
                    "bookmark" -> {
                        val path = intent.getStringExtra("extra")
                        val name = path?.substringAfterLast('/') ?: ""
                        Toast.makeText(this@MainActivity, "重點已標記: $name", Toast.LENGTH_SHORT).show()
                    }
                    "bookmark_failed" -> {
                        val msg = intent.getStringExtra("extra") ?: "Bookmark 建立失敗"
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    /** 耳機/藍牙 SCO 狀態改變時，即時更新音源按鈕的可用狀態。 */
    private val audioDeviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) { updateSourceAvailability() }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settingsManager = SettingsManager(this)
        initViews()
        checkPermissions()
        requestBatteryOptimization()
        updateStorageInfo()
    }

    private fun initViews() {
        tvStatus = findViewById(R.id.tvStatus); tvStreamInfo = findViewById(R.id.tvStreamInfo)
        tvStorageInfo = findViewById(R.id.tvStorageInfo)
        btnStart = findViewById(R.id.btnStart); btnPause = findViewById(R.id.btnPause); btnStop = findViewById(R.id.btnStop)
        btnBookmark = findViewById(R.id.btnBookmark); btnHistory = findViewById(R.id.btnHistory)
        btnSettings = findViewById(R.id.btnSettings); btnSync = findViewById(R.id.btnSync)
        toggleSource = findViewById(R.id.toggleSource)

        btnStart.setOnClickListener { startRecording() }
        btnPause.setOnClickListener { togglePauseResume() }
        btnStop.setOnClickListener { stopRecording() }
        btnBookmark.setOnClickListener { triggerBookmark() }
        btnHistory.setOnClickListener { startActivity(Intent(this, RecordHistoryActivity::class.java)) }
        btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        btnSync.setOnClickListener { syncAll() }

        toggleSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val source = when (checkedId) {
                R.id.btnSourceBluetooth -> AudioRouteManager.AudioSource.BLUETOOTH_SCO
                R.id.btnSourceWired -> AudioRouteManager.AudioSource.WIRED_HEADSET
                else -> AudioRouteManager.AudioSource.BUILTIN_MIC
            }
            if (isRecording) startService(Intent(this, AudioRecorderService::class.java).apply {
                action = AudioRecorderService.ACTION_SWITCH_ROUTE
                putExtra(AudioRecorderService.EXTRA_AUDIO_SOURCE, source.ordinal)
            })
        }
        updateUIState()
        updateSourceAvailability()
    }

    /**
     * 只有實際偵測到藍牙/有線輸入裝置時才允許選取對應音源；未連接則停用該按鈕，
     * 避免選了不存在的來源導致錄音靜音。API 19/20 無法列舉輸入裝置，保持可選。
     */
    private fun updateSourceAvailability() {
        var btAvailable = false
        var wiredAvailable = false
        if (Compat.hasAudioDeviceApi) {
            try {
                val am = getSystemService(Context.AUDIO_SERVICE) as AudioManager
                for (d in am.getDevices(AudioManager.GET_DEVICES_INPUTS)) {
                    when (d.type) {
                        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> btAvailable = true
                        AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_USB_HEADSET -> wiredAvailable = true
                    }
                }
            } catch (_: Exception) { btAvailable = true; wiredAvailable = true }
        } else {
            btAvailable = true; wiredAvailable = true
        }
        setSourceEnabled(R.id.btnSourceBluetooth, btAvailable)
        setSourceEnabled(R.id.btnSourceWired, wiredAvailable)
    }

    private fun setSourceEnabled(id: Int, enabled: Boolean) {
        findViewById<MaterialButton>(id).isEnabled = enabled
        // 目前選中的來源若變為不可用，退回本機（會觸發 listener，錄音中則自動切回）。
        if (!enabled && toggleSource.checkedButtonId == id) {
            toggleSource.check(R.id.btnSourceBuiltin)
        }
    }

    private fun startRecording() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.FOREGROUND_SERVICE_MICROPHONE) != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.FOREGROUND_SERVICE_MICROPHONE), 101); return
            }
        }
        val source = when (toggleSource.checkedButtonId) {
            R.id.btnSourceBluetooth -> AudioRouteManager.AudioSource.BLUETOOTH_SCO
            R.id.btnSourceWired -> AudioRouteManager.AudioSource.WIRED_HEADSET
            else -> AudioRouteManager.AudioSource.BUILTIN_MIC
        }
        startForegroundService(Intent(this, AudioRecorderService::class.java).apply {
            action = AudioRecorderService.ACTION_START
            putExtra(AudioRecorderService.EXTRA_AUDIO_SOURCE, source.ordinal)
        })
    }

    private fun togglePauseResume() {
        startService(Intent(this, AudioRecorderService::class.java).apply {
            action = if (isPaused) AudioRecorderService.ACTION_RESUME else AudioRecorderService.ACTION_PAUSE
        })
    }

    private fun stopRecording() { startService(Intent(this, AudioRecorderService::class.java).apply { action = AudioRecorderService.ACTION_STOP }) }
    private fun triggerBookmark() { startService(Intent(this, AudioRecorderService::class.java).apply { action = AudioRecorderService.ACTION_BOOKMARK }) }

    private fun syncAll() {
        if (!backupConfigured()) { promptConfigureBackup(); return }
        // 掃兩個目錄並逐檔讀 length() 屬磁碟 I/O，檔案多時在主執行緒會卡頓，移到背景。
        Thread {
            val all = RecordingStorage.listAll(this@MainActivity)
            // 排除錄音器正在寫入的檔案：其 ADTS 尚未寫完，上傳會在雲端留下損毀備份
            val active = settingsManager.activeRecordingPaths
            val ready = all.filter { it.absolutePath !in active && it.length() > 0 }
            ready.forEach { AudioUploadWorker.enqueue(this@MainActivity, it) }
            val skipped = all.size - ready.size
            val msg = when {
                ready.isEmpty() -> "沒有可同步的檔案"
                skipped > 0 -> "已排入同步 ${ready.size} 個（略過 $skipped 個錄製中，連上 WiFi 後上傳）"
                else -> "已排入同步 ${ready.size} 個（連上 WiFi 後上傳）"
            }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                updateStorageInfo()
            }
        }.start()
    }

    /** 是否已設定備份目的地：API19/20 用固定公開資料夾一律視為已設定；SAF 需已選資料夾。 */
    private fun backupConfigured(): Boolean {
        if (!settingsManager.cloudBackupEnabled) return false
        if (!Compat.hasStorageAccessFramework) return true
        return settingsManager.backupFolderUri != null
    }

    private fun promptConfigureBackup() {
        val msg = if (!settingsManager.cloudBackupEnabled) "雲端備份已關閉，請先到設定開啟並選擇備份資料夾。"
                  else "尚未設定備份資料夾，請先到設定選擇要備份到哪裡。"
        AlertDialog.Builder(this)
            .setTitle("無法同步")
            .setMessage(msg)
            .setNegativeButton("取消", null)
            .setPositiveButton("前往設定") { _, _ -> startActivity(Intent(this, SettingsActivity::class.java)) }
            .show()
    }

    private fun updateUIState() {
        if (isRecording) {
            btnStart.visibility = MaterialButton.GONE; btnPause.visibility = MaterialButton.VISIBLE; btnStop.visibility = MaterialButton.VISIBLE; btnBookmark.isEnabled = true
            if (isPaused) {
                tvStatus.text = "已暫停"; tvStatus.setTextColor(ContextCompat.getColor(this, R.color.purple_200))
                btnPause.text = "繼續"; btnPause.setIconResource(android.R.drawable.ic_media_play)
                tvStreamInfo.text = "串流：暫停中"
            } else {
                tvStatus.text = "錄音中"; tvStatus.setTextColor(ContextCompat.getColor(this, R.color.red))
                btnPause.text = "暫停"; btnPause.setIconResource(android.R.drawable.ic_media_pause)
                tvStreamInfo.text = buildStreamInfo()
            }
        } else {
            btnStart.visibility = MaterialButton.VISIBLE; btnPause.visibility = MaterialButton.GONE; btnStop.visibility = MaterialButton.GONE; btnBookmark.isEnabled = false
            tvStatus.text = "待命"; tvStatus.setTextColor(ContextCompat.getColor(this, R.color.green))
            tvStreamInfo.text = "串流：未啟動"
        }
    }

    /**
     * 統計儲存用量。listFiles() 與逐檔 length() 都是磁碟 I/O，
     * 檔案累積到數百個時在主執行緒做會造成畫面卡頓，故移到背景執行緒，
     * 完成後再回主執行緒更新 UI。
     */
    private fun updateStorageInfo() {
        Thread {
            val files = RecordingStorage.listAll(this@MainActivity)
            val total = files.sumOf { it.length() }
            val text = String.format("%.2f MB (%d 個檔案)", total / (1024.0 * 1024.0), files.size)
            runOnUiThread { if (!isFinishing && !isDestroyed) tvStorageInfo.text = text }
        }.start()
    }

    /** 串流狀態文字：未啟用時明確告知，啟用時附上含 token 的完整網址。 */
    private fun buildStreamInfo(): String {
        if (!settingsManager.streamingEnabled) return "串流：未啟用（可於進階設定開啟）"
        val token = settingsManager.streamingToken
            ?: return "串流：啟動中..."
        return "區網串流：http://${getLocalIpAddress()}:${settingsManager.streamingPort}/live.aac?token=$token"
    }

    /**
     * 取得區網 IP。
     *
     * 原本只過濾「非 loopback 的 IPv4」並回傳第一個命中的位址，
     * 若同時開著行動網路（rmnet）或 VPN（tun0），很容易抓到非區網介面，
     * 導致畫面顯示的串流網址在區網內根本連不上。
     *
     * 改為三段式：優先 WiFi/熱點介面 → 其次任何 site-local 私有位址 → 最後才退回。
     */
    private fun getLocalIpAddress(): String {
        val wifiLike = listOf("wlan", "ap", "eth")
        val excluded = listOf("rmnet", "tun", "ppp", "pdp", "clat", "dummy")
        var siteLocalFallback: String? = null

        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return "127.0.0.1"
            while (interfaces.hasMoreElements()) {
                val nif = interfaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val name = nif.name.lowercase()
                if (excluded.any { name.startsWith(it) }) continue

                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr.isLoopbackAddress || addr.address.size != 4) continue
                    val host = addr.hostAddress ?: continue

                    if (wifiLike.any { name.startsWith(it) }) return host   // 最佳解
                    if (addr.isSiteLocalAddress && siteLocalFallback == null) {
                        siteLocalFallback = host                            // 次佳解
                    }
                }
            }
        } catch (_: Exception) {}

        return siteLocalFallback ?: "127.0.0.1"
    }

    private fun checkPermissions() {
        val missing = PERMISSIONS.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) ActivityCompat.requestPermissions(this, missing.toTypedArray(), 100)
    }

    private fun requestBatteryOptimization() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (Compat.hasBatteryOptimization && !pm.isIgnoringBatteryOptimizations(packageName)) {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply { data = Uri.parse("package:$packageName") })
            }
        }
    }

    override fun onResume() {
        super.onResume(); updateStorageInfo(); updateSourceAvailability()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, IntentFilter(AudioRecorderService.ACTION_STATUS_CHANGED), RECEIVER_NOT_EXPORTED)
        } else { registerReceiver(statusReceiver, IntentFilter(AudioRecorderService.ACTION_STATUS_CHANGED), AudioRecorderService.PERM_INTERNAL, null) }
        // 音源插拔為系統廣播，API 33+ 須以 EXPORTED 註冊才能收到。
        val audioFilter = IntentFilter().apply {
            addAction(AudioManager.ACTION_HEADSET_PLUG)
            addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(audioDeviceReceiver, audioFilter, RECEIVER_EXPORTED)
        } else { registerReceiver(audioDeviceReceiver, audioFilter) }
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
        try { unregisterReceiver(audioDeviceReceiver) } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.any { it != PackageManager.PERMISSION_GRANTED }) Toast.makeText(this, "需要權限才能錄音", Toast.LENGTH_LONG).show()
    }
}
