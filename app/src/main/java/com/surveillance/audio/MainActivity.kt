package com.surveillance.audio

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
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
    private lateinit var tvAudioState: androidx.appcompat.widget.AppCompatTextView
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

    // 音源狀態：使用者選的（偏好）、實際在用的、麥克風是否被靜音
    private var actualSource = AudioRouteManager.AudioSource.BUILTIN_MIC
    private var micSilent = false
    private var micOthers = 0
    private var restoringToast = false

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
                    "idle" -> { isRecording = false; isPaused = false; micSilent = false; micOthers = 0; updateUIState() }
                    "fatal" -> {
                        val msg = intent.getStringExtra("extra") ?: "致命錯誤"
                        Toast.makeText(this@MainActivity, "錄音終止: $msg", Toast.LENGTH_LONG).show()
                        isRecording = false; isPaused = false; updateUIState()
                    }
                    "bookmark" -> {
                        Toast.makeText(this@MainActivity, "開始擷取重點（前 3 分＋後 7 分），完成後會通知", Toast.LENGTH_LONG).show()
                    }
                    "bookmark_completed" -> {
                        val name = intent.getStringExtra("extra")?.substringAfterLast('/') ?: ""
                        Toast.makeText(this@MainActivity, "重點片段已完成：$name", Toast.LENGTH_SHORT).show()
                    }
                    "bookmark_failed" -> {
                        val msg = intent.getStringExtra("extra") ?: "Bookmark 建立失敗"
                        Toast.makeText(this@MainActivity, msg, Toast.LENGTH_SHORT).show()
                    }
                    "source_changed" -> onSourceChanged(intent.getStringExtra("extra"))
                    "mic_state" -> onMicState(intent.getStringExtra("extra"))
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        settingsManager = SettingsManager(this)
        initViews()
        checkPermissions()
        // 電池最佳化請求只在「第一次且尚未加入白名單」時跳出，而且任何 ROM 找不到該頁面都不可崩潰
        requestBatteryOptimizationOnce()
        updateStorageInfo()
    }

    private fun prefSource(): AudioRouteManager.AudioSource =
        runCatching { AudioRouteManager.AudioSource.valueOf(settingsManager.audioSourcePref) }
            .getOrDefault(AudioRouteManager.AudioSource.BUILTIN_MIC)

    private fun idOf(source: AudioRouteManager.AudioSource): Int = when (source) {
        AudioRouteManager.AudioSource.BLUETOOTH_SCO -> R.id.btnSourceBluetooth
        AudioRouteManager.AudioSource.WIRED_HEADSET -> R.id.btnSourceWired
        else -> R.id.btnSourceBuiltin
    }

    private fun initViews() {
        tvStatus = findViewById(R.id.tvStatus); tvStreamInfo = findViewById(R.id.tvStreamInfo)
        tvStorageInfo = findViewById(R.id.tvStorageInfo); tvAudioState = findViewById(R.id.tvAudioState)
        btnStart = findViewById(R.id.btnStart); btnPause = findViewById(R.id.btnPause); btnStop = findViewById(R.id.btnStop)
        btnBookmark = findViewById(R.id.btnBookmark); btnHistory = findViewById(R.id.btnHistory)
        btnSettings = findViewById(R.id.btnSettings); btnSync = findViewById(R.id.btnSync)
        toggleSource = findViewById(R.id.toggleSource)

        // 版本字串一律取自 BuildConfig。寫死在 layout 的話，改了 build.gradle
        // 也不會跟著動，畫面會長期顯示錯誤版本。
        findViewById<android.widget.TextView>(R.id.tvVersion).text =
            "v${BuildConfig.VERSION_NAME} | Audio Surveillance"

        btnStart.setOnClickListener { startRecording() }
        btnPause.setOnClickListener { togglePauseResume() }
        btnStop.setOnClickListener { stopRecording() }
        btnBookmark.setOnClickListener { triggerBookmark() }
        btnHistory.setOnClickListener { startActivity(Intent(this, RecordHistoryActivity::class.java)) }
        btnSettings.setOnClickListener { startActivity(Intent(this, SettingsActivity::class.java)) }
        btnSync.setOnClickListener { syncAll() }

        // 清單 = 使用者的「選擇」，並持久化。耳機斷線時清單不動（只是實際暫時改用內建麥克風），
        // 裝置回來後自動恢復成這個選擇。
        toggleSource.check(idOf(prefSource()))
        toggleSource.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (!isChecked) return@addOnButtonCheckedListener
            val source = when (checkedId) {
                R.id.btnSourceBluetooth -> AudioRouteManager.AudioSource.BLUETOOTH_SCO
                R.id.btnSourceWired -> AudioRouteManager.AudioSource.WIRED_HEADSET
                else -> AudioRouteManager.AudioSource.BUILTIN_MIC
            }
            settingsManager.audioSourcePref = source.name
            if (isRecording) {
                try {
                    startService(Intent(this, AudioRecorderService::class.java).apply {
                        action = AudioRecorderService.ACTION_SWITCH_ROUTE
                        putExtra(AudioRecorderService.EXTRA_AUDIO_SOURCE, source.ordinal)
                    })
                } catch (e: Exception) {
                    Toast.makeText(this, "切換音源失敗：${e.message}", Toast.LENGTH_SHORT).show()
                }
            } else {
                actualSource = source
            }
            renderAudioState()
        }
        updateUIState()
    }

    /**
     * 開始錄音前重新確認「真正必要」的執行期權限。
     *
     * 舊版對 FOREGROUND_SERVICE_MICROPHONE 做執行期請求——那是安裝期權限，
     * 宣告在 Manifest 即生效，請求它沒有意義；真正需要使用者同意的
     * RECORD_AUDIO 反而沒在按下開始時再確認，拒絕後要到服務啟動才失敗。
     * READ_PHONE_STATE 只用於來電切斷分段，屬選用，拒絕也不擋錄音。
     */
    private fun startRecording() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            ActivityCompat.requestPermissions(this, arrayOf(Manifest.permission.RECORD_AUDIO), 102)
            Toast.makeText(this, "需要麥克風權限才能錄音", Toast.LENGTH_SHORT).show()
            return
        }
        val source = prefSource()
        try {
            // startForegroundService 為 API 26 新增；API 19~25 直接呼叫會 NoSuchMethodError
            Compat.startServiceCompat(this, Intent(this, AudioRecorderService::class.java).apply {
                action = AudioRecorderService.ACTION_START
                putExtra(AudioRecorderService.EXTRA_AUDIO_SOURCE, source.ordinal)
            })
        } catch (e: Exception) {
            // Android 12+ 背景啟動限制、14+ 麥克風前台服務限制：不可讓 App 因此崩潰
            Toast.makeText(this, "無法啟動錄音服務：${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun togglePauseResume() {
        startService(Intent(this, AudioRecorderService::class.java).apply {
            action = if (isPaused) AudioRecorderService.ACTION_RESUME else AudioRecorderService.ACTION_PAUSE
        })
    }

    private fun stopRecording() { startService(Intent(this, AudioRecorderService::class.java).apply { action = AudioRecorderService.ACTION_STOP }) }
    private fun triggerBookmark() { startService(Intent(this, AudioRecorderService::class.java).apply { action = AudioRecorderService.ACTION_BOOKMARK }) }

    private fun syncAll() {
        val dir = getExternalFilesDir("recordings") ?: return
        val all = dir.listFiles { _, n -> n.endsWith(".aac") } ?: emptyArray()
        // 排除錄音器正在寫入的檔案：其 ADTS 尚未寫完，上傳會在雲端留下損毀備份
        // 讀帳本而非 settings.activeRecordingPaths：後者只在輪替時刷新，會殘留已關檔的檔案
        val active = com.surveillance.audio.storage.RecordingLedger.recordingPaths(this)
        val ready = all.filter { it.absolutePath !in active && it.length() > 0 }
        ready.forEach { AudioUploadWorker.enqueue(this, it) }
        val skipped = all.size - ready.size
        val msg = if (skipped > 0) "已同步 ${ready.size} 個檔案（略過 $skipped 個錄製中）"
                  else "已同步 ${ready.size} 個檔案"
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
        updateStorageInfo()
    }

    private fun updateUIState() {
        if (isRecording) {
            btnStart.visibility = MaterialButton.GONE; btnPause.visibility = MaterialButton.VISIBLE; btnStop.visibility = MaterialButton.VISIBLE; btnBookmark.isEnabled = true
            if (isPaused) {
                tvStatus.text = "已暫停"; tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_paused))
                btnPause.text = "繼續"; btnPause.setIconResource(android.R.drawable.ic_media_play)
                tvStreamInfo.text = "串流：暫停中"
            } else {
                tvStatus.text = "錄音中"; tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_recording))
                btnPause.text = "暫停"; btnPause.setIconResource(android.R.drawable.ic_media_pause)
                tvStreamInfo.text = buildStreamInfo()
            }
        } else {
            btnStart.visibility = MaterialButton.VISIBLE; btnPause.visibility = MaterialButton.GONE; btnStop.visibility = MaterialButton.GONE; btnBookmark.isEnabled = false
            tvStatus.text = "待命"; tvStatus.setTextColor(ContextCompat.getColor(this, R.color.status_idle))
            tvStreamInfo.text = "串流：未啟動"
        }
        renderAudioState()
    }

    // ───────────────────────── 音源／麥克風狀態 ─────────────────────────

    private fun label(s: AudioRouteManager.AudioSource) = when (s) {
        AudioRouteManager.AudioSource.BLUETOOTH_SCO -> "藍牙"
        AudioRouteManager.AudioSource.WIRED_HEADSET -> "有線耳機"
        else -> "本機（手機內建麥克風）"
    }

    /** 「source_changed」extra 格式：偏好,實際。 */
    private fun onSourceChanged(extra: String?) {
        val parts = (extra ?: "").split(",")
        val pref = runCatching { AudioRouteManager.AudioSource.valueOf(parts.getOrNull(0) ?: "") }.getOrNull()
        val actual = runCatching { AudioRouteManager.AudioSource.valueOf(parts.getOrNull(1) ?: "") }
            .getOrDefault(AudioRouteManager.AudioSource.BUILTIN_MIC)
        val wasFallback = actualSource != (pref ?: prefSource()) && pref != null
        actualSource = actual
        val p = pref ?: prefSource()
        if (actual != p) {
            // 偏好的裝置不可用：只是暫時換成內建，偏好保留
            restoringToast = true
            Toast.makeText(this, "「${label(p)}」沒有可用的麥克風（或已斷線），暫時改用手機內建麥克風，接回後自動恢復", Toast.LENGTH_LONG).show()
        } else if (restoringToast || wasFallback) {
            restoringToast = false
            Toast.makeText(this, "已恢復使用「${label(p)}」", Toast.LENGTH_SHORT).show()
        }
        renderAudioState()
    }

    /** 「mic_state」extra 格式：是否靜音,收音類型,其他App數。 */
    private fun onMicState(extra: String?) {
        val parts = (extra ?: "").split(",")
        micSilent = parts.getOrNull(0) == "true"
        micOthers = parts.getOrNull(2)?.toIntOrNull() ?: 0
        renderAudioState()
    }

    /** 在狀態卡顯示：目前實際收音來源、是否正常有聲音、有沒有其他 App 同時收音。 */
    private fun renderAudioState() {
        if (!::tvAudioState.isInitialized) return
        val pref = prefSource()
        val actual = if (isRecording) actualSource else pref
        val lines = ArrayList<String>()
        var warn = false
        lines.add("收音來源：${label(actual)}")
        if (isRecording && actual != pref) {
            lines.add("⚠ 你選的是「${label(pref)}」，目前沒有可用的麥克風，暫用手機麥克風；接回後自動恢復")
            warn = true
        }
        if (isRecording && !isPaused) {
            if (micSilent) {
                lines.add("⚠ 目前收到的是靜音：麥克風被系統或其他 App 佔用（已自動嘗試切換收音模式）")
                warn = true
            } else if (micOthers > 0) {
                lines.add("同時有 $micOthers 個 App 在收音，目前共用中、錄音有聲音")
            }
        }
        tvAudioState.text = lines.joinToString("\n")
        tvAudioState.setTextColor(ContextCompat.getColor(this, if (warn) R.color.status_warning else R.color.text_secondary))
    }

    /**
     * 統計儲存用量。listFiles() 與逐檔 length() 都是磁碟 I/O，
     * 檔案累積到數百個時在主執行緒做會造成畫面卡頓，故移到背景執行緒，
     * 完成後再回主執行緒更新 UI。
     */
    private fun updateStorageInfo() {
        val dir = getExternalFilesDir("recordings")
        Thread {
            // 裸 Thread 一旦拋出例外會直接殺掉整個 App，所以整段包起來
            try {
                val store = com.surveillance.audio.storage.StoreFactory.create(this)
                val entries = store.list()
                val total = entries.sumOf { it.sizeBytes }
                val staged = (dir?.listFiles { _, n -> n.endsWith(".aac") } ?: emptyArray()).size
                // 一併顯示真實路徑：錄音存在 /Android/data/... ，
                // Android 11 起檔案總管無法進入該目錄，不寫出來使用者會以為檔案消失了。
                val text = String.format(
                    "%.2f MB (%d 個檔案)\n存放於 %s%s",
                    total / (1024.0 * 1024.0), entries.size,
                    com.surveillance.audio.storage.StoreFactory.effectiveDescription(this),
                    if (staged > 0) "\n暫存區尚有 $staged 個待發布" else ""
                )
                runOnUiThread { if (!isFinishing && !isDestroyed) tvStorageInfo.text = text }
            } catch (e: Exception) {
                android.util.Log.w("MainActivity", "統計儲存用量失敗", e)
            }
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

    /**
     * 電池最佳化白名單請求。
     *
     * 舊版每次開啟 App 只要還沒加入白名單就再跳一次，而且 startActivity 沒有保護：
     * 部分 ROM／Android Go 版本沒有這個設定頁，會直接 ActivityNotFoundException 而閃退。
     * 現在：只在第一次問；找不到頁面就退回電池最佳化清單，再不行就略過。
     */
    private fun requestBatteryOptimizationOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || !Compat.hasBatteryOptimization) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) return
            val sp = getSharedPreferences("ui_state", Context.MODE_PRIVATE)
            if (sp.getBoolean("battery_asked", false)) return
            sp.edit().putBoolean("battery_asked", true).apply()
            try {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply { data = Uri.parse("package:$packageName") })
            } catch (e: Exception) {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        } catch (e: Exception) {
            android.util.Log.w("MainActivity", "無法開啟電池最佳化設定", e)
        }
    }

    override fun onResume() {
        super.onResume()
        updateStorageInfo()
        // 關鍵：狀態只在變化時廣播一次。若本 Activity 在背景被系統回收，
        // 重建後永遠等不到那次廣播，畫面會停在版面預設的「待命」，
        // 而服務其實還在錄音——就是「通知列顯示錄音中、主頁顯示待命」的成因。
        // 這裡直接讀取服務的即時狀態（同程序靜態旗標）校正畫面。
        syncStateFromService()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(statusReceiver, IntentFilter(AudioRecorderService.ACTION_STATUS_CHANGED), RECEIVER_NOT_EXPORTED)
        } else { registerReceiver(statusReceiver, IntentFilter(AudioRecorderService.ACTION_STATUS_CHANGED)) }
        // 三星 One UI／小米／Android Go 等容易在背景中斷錄音的 ROM：提醒一次
        if (OemPowerGuide.shouldShow(this)) OemPowerGuide.show(this)
    }

    /**
     * 以服務的真實狀態校正畫面，不依賴是否曾收到廣播。
     * 直接覆寫本地旗標後再重繪，避免按鈕停在錯誤狀態
     * （例如顯示「開始」但按下去因服務已在錄音而毫無反應）。
     */
    private fun syncStateFromService() {
        isRecording = AudioRecorderService.isActivelyRecording
        isPaused = isRecording && AudioRecorderService.isPausedState
        // 清單固定顯示「使用者的選擇」；實際來源與麥克風狀態另外顯示在狀態卡
        val pref = prefSource()
        if (toggleSource.checkedButtonId != idOf(pref)) toggleSource.check(idOf(pref))
        actualSource = if (isRecording) AudioRouteManager.lastActualSource else pref
        micSilent = isRecording && AudioRecorderService.micSilentStatic
        micOthers = if (isRecording) AudioRecorderService.micOthersStatic else 0
        updateUIState()
    }

    override fun onPause() {
        super.onPause()
        try { unregisterReceiver(statusReceiver) } catch (_: Exception) {}
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        // 只有麥克風被拒才是阻擋性的；電話、通知、藍牙被拒時各自降級
        val micDenied = permissions.indices.any {
            permissions[it] == Manifest.permission.RECORD_AUDIO &&
                grantResults.getOrNull(it) != PackageManager.PERMISSION_GRANTED
        }
        if (micDenied) Toast.makeText(this, "未授予麥克風權限，無法錄音", Toast.LENGTH_LONG).show()
    }
}
