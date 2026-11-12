package com.surveillance.audio.callrec

import android.content.Context
import android.os.Build
import java.io.File
import java.util.concurrent.Executors

/**
 * 通話錄音功能的行程內共用入口（Android 端黏合層）：
 * 防當機迴圈、學習紀錄、診斷落盤、診斷報告、即時狀態。
 *
 * 這些都只依賴 SharedPreferences／檔案，不依賴 Shizuku，在任何 Android 版本都能安全呼叫。
 */
object CallRec {
    private const val KV_NAME = "callrec_state"
    private const val DIAG_FILE = "callrec_diag.log"
    private const val DIAG_MAX_BYTES = 256 * 1024L
    private const val DIAG_KEEP_LINES = 500

    fun kv(ctx: Context): KeyValueStore = PrefsKeyValueStore(ctx, KV_NAME)
    fun guard(ctx: Context): CrashLoopGuard = CrashLoopGuard(kv(ctx), { System.currentTimeMillis() })
    fun learner(ctx: Context): PlanLearner = PlanLearner(kv(ctx), { System.currentTimeMillis() })

    /**
     * 目前擁有全域通話狀態（下面三個欄位）的控制器。每個錄音 session 一個控制器，
     * 停止後再開始時，舊控制器的收尾是非同步的、可能比新控制器的建立還晚完成：
     * 舊版它無條件清掉 statusProvider／callActive／callInfo，把新控制器剛設好的狀態抹掉。
     * 現在只有「目前的擁有者」才能寫這些欄位（見 CallController.isOwner）。
     */
    @Volatile var owner: Any? = null

    /** 控制器每次狀態變化時更新的即時狀態文字（診斷報告用）。 */
    @Volatile var statusProvider: (() -> String)? = null

    /** 是否正在處理一通電話（自我測試據此避免互相干擾）。 */
    @Volatile var callActive = false

    /** 通話處理中給使用者看的簡短狀態（通知與主畫面用）；空字串＝沒有通話。 */
    @Volatile var callInfo: String = ""

    private val io = Executors.newSingleThreadExecutor { r -> Thread(r, "callrec-diag-io").also { it.isDaemon = true } }
    @Volatile private var inited = false

    /** Application.onCreate 呼叫：還原診斷歷史、掛上落盤、結算「上次是否死在通話處理中」。 */
    fun init(ctx: Context) {
        if (inited) return
        inited = true
        val app = ctx.applicationContext
        val f = File(app.filesDir, DIAG_FILE)
        try {
            if (f.exists()) DiagLog.preload(f.readLines(Charsets.UTF_8).takeLast(DIAG_KEEP_LINES))
        } catch (_: Throwable) {}
        DiagLog.persist = { line -> io.execute { appendLine(f, line) } }
        DiagLog.log("app", "程序啟動 sdk=${Build.VERSION.SDK_INT} ${Build.MANUFACTURER} ${Build.MODEL}")
        try {
            val suspendedNow = guard(app).onProcessStart()
            if (suspendedNow) {
                DiagLog.log("guard", "偵測到通話處理中反覆異常終止，暫停通話錄音強化：" + guard(app).summary())
                CallNotifier.guardSuspended(app)
            }
        } catch (t: Throwable) { DiagLog.log("guard", "結算例外: $t") }
    }

    private fun appendLine(f: File, line: String) {
        try {
            if (f.length() > DIAG_MAX_BYTES) {
                val keep = f.readLines(Charsets.UTF_8).takeLast(DIAG_KEEP_LINES)
                f.writeText(keep.joinToString("\n") + "\n", Charsets.UTF_8)
            }
            f.appendText(line + "\n", Charsets.UTF_8)
        } catch (_: Throwable) {}
    }

    @Suppress("DEPRECATION")
    private fun abiList(): String = try {
        if (Build.VERSION.SDK_INT >= 21) {
            Build.SUPPORTED_ABIS?.joinToString(",") ?: ""
        } else {
            listOfNotNull(Build.CPU_ABI, Build.CPU_ABI2).filter { it.isNotEmpty() }.joinToString(",")
        }
    } catch (_: Throwable) { "" }

    /** 完整診斷報告（設定頁「複製／分享」用）。 */
    fun report(ctx: Context): String {
        val app = ctx.applicationContext
        val env = ArrayList<Pair<String, String>>()
        env.add("時間" to java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
        env.add("Android" to "${Build.VERSION.RELEASE}（API ${Build.VERSION.SDK_INT}）")
        env.add("裝置" to "${Build.MANUFACTURER} ${Build.MODEL}（${Build.DEVICE}）")
        // SUPPORTED_ABIS 是 API 21 才有的欄位；Android 4.4 直接讀會 NoSuchFieldError
        // （而且是 Error，catch Exception 接不住），舊版改讀 CPU_ABI / CPU_ABI2。
        env.add("ABI" to abiList())
        try {
            val pi = app.packageManager.getPackageInfo(app.packageName, 0)
            env.add("App" to "${pi.versionName}")
        } catch (_: Throwable) {}
        val sections = ArrayList<Pair<String, String>>()
        val s = com.surveillance.audio.SettingsManager(app)
        sections.add("設定" to "模式=${s.callMode} helper=${s.callHelperEnabled} 網路電話=${s.callVoipEnabled} " +
            "位元率=${s.callBitrate} 方案=${s.callPlanOverride}")
        sections.add("無障礙備援" to if (CallAccessibility.isEnabled(app)) "已啟用" else "未啟用")
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                val b = ShizukuBridge(app)
                sections.add("Shizuku" to (b.state().label + "\n" + b.versionInfo()))
            } catch (t: Throwable) { sections.add("Shizuku" to "檢查例外: $t") }
        } else {
            sections.add("Shizuku" to "不適用（Android 10 以下走 App 內來源鏈）")
        }
        sections.add("學習紀錄" to learner(app).summary())
        sections.add("防當機保護" to guard(app).summary())
        try { statusProvider?.invoke()?.let { sections.add("即時狀態" to it) } } catch (_: Throwable) {}
        return DiagReport.build(env, sections, DiagLog.snapshot())
    }
}

/** 通話檔附註（涵蓋範圍／方案）的 SharedPreferences 存取。 */
object CallMeta {
    private const val PREFS = "callrec_meta"
    private const val KEY = "m"
    private val lock = Any()

    fun put(ctx: Context, name: String, coverage: Coverage, plan: String) {
        synchronized(lock) {
            try {
                val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val map = CallMetaCodec.parse(p.getString(KEY, null))
                CallMetaCodec.put(map, name, CallMetaCodec.Meta(coverage, plan))
                p.edit().putString(KEY, CallMetaCodec.encode(map)).apply()
            } catch (_: Throwable) {}
        }
    }

    /** 使用者在歷史清單改檔名時，把附註一併搬到新名稱（否則通話標籤與「通話」分頁歸類會丟失）。 */
    fun rename(ctx: Context, oldName: String, newName: String) {
        synchronized(lock) {
            try {
                val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val map = CallMetaCodec.parse(p.getString(KEY, null))
                if (!CallMetaCodec.rename(map, oldName, newName)) return
                p.edit().putString(KEY, CallMetaCodec.encode(map)).apply()
            } catch (_: Throwable) {}
        }
    }

    /** 使用者刪除通話檔時，一併清掉它的附註。 */
    fun remove(ctx: Context, name: String) {
        synchronized(lock) {
            try {
                val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                val map = CallMetaCodec.parse(p.getString(KEY, null))
                if (!CallMetaCodec.remove(map, name)) return
                p.edit().putString(KEY, CallMetaCodec.encode(map)).apply()
            } catch (_: Throwable) {}
        }
    }

    fun all(ctx: Context): Map<String, CallMetaCodec.Meta> = synchronized(lock) {
        try {
            val p = ctx.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            CallMetaCodec.parse(p.getString(KEY, null))
        } catch (_: Throwable) { emptyMap() }
    }
}
