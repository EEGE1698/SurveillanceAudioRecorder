package com.surveillance.audio.callrec

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import rikka.shizuku.Shizuku
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Shizuku 的唯一接觸點。整個 App 只有這個類別會碰 rikka.shizuku.*，
 * 而且只在 Android 11（API 30）以上才會被建立（scrcpy 的音訊擷取需要 Android 11）。
 * Android 10 以下根本不載入這個類別，函式庫（minSdk 24）的相容性問題也就不會碰到舊機。
 *
 * 所有對函式庫的呼叫都包在 try/catch Throwable：Shizuku 未啟動、版本不符、Binder 失效時
 * 函式庫會拋出各種例外，任何一種都不能讓 App 當機。
 */
class ShizukuBridge(context: Context) {

    enum class State(val label: String) {
        UNSUPPORTED("系統版本不支援（需 Android 11 以上）"),
        NOT_INSTALLED("尚未安裝 Shizuku"),
        NOT_RUNNING("Shizuku 已安裝但尚未啟動"),
        TOO_OLD("Shizuku 版本過舊，請更新"),
        NEED_PERMISSION("尚未授權本 App 使用 Shizuku"),
        DENIED("已拒絕授權（請到 Shizuku 管理員中允許）"),
        READY("可用"),
        ERROR("Shizuku 狀態檢查失敗")
    }

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())

    private val args: Shizuku.UserServiceArgs = Shizuku.UserServiceArgs(
        ComponentName(app.packageName, CallCaptureService::class.java.name))
        .daemon(false)
        .processNameSuffix("callrec")
        .tag("callrec")
        .version(HelperProtocol.SERVICE_VERSION * 100000 + appVersionCode())
        .debuggable(false)

    interface Callbacks {
        fun onConnected(binder: IBinder)
        fun onDisconnected()
    }

    @Volatile var callbacks: Callbacks? = null
    @Volatile var binder: IBinder? = null
        private set
    @Volatile private var bindRequested = false
    @Volatile private var latch = CountDownLatch(1)
    @Volatile var lastError: String? = null
        private set

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            if (service == null || !service.pingBinder()) {
                lastError = "helper 連線後無回應"
                DiagLog.log("shizuku", "onServiceConnected 但 binder 無回應")
                return
            }
            binder = service
            lastError = null
            DiagLog.log("shizuku", "helper 已連線")
            latch.countDown()
            try { callbacks?.onConnected(service) } catch (_: Throwable) {}
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            binder = null
            latch = CountDownLatch(1)
            DiagLog.log("shizuku", "helper 連線中斷")
            try { callbacks?.onDisconnected() } catch (_: Throwable) {}
        }
    }

    private val deadListener = object : Shizuku.OnBinderDeadListener {
        override fun onBinderDead() {
            binder = null
            bindRequested = false
            latch = CountDownLatch(1)
            DiagLog.log("shizuku", "Shizuku 服務已停止")
            try { callbacks?.onDisconnected() } catch (_: Throwable) {}
        }
    }

    private var listenersAdded = false

    private fun appVersionCode(): Int = try {
        @Suppress("DEPRECATION")
        app.packageManager.getPackageInfo(app.packageName, 0).versionCode
    } catch (_: Throwable) { 1 }

    private fun managerInstalled(): Boolean = try {
        app.packageManager.getPackageInfo(MANAGER_PACKAGE, 0); true
    } catch (_: Throwable) { false }

    fun state(): State {
        if (Build.VERSION.SDK_INT < 30) return State.UNSUPPORTED
        return try {
            if (!Shizuku.pingBinder()) {
                if (managerInstalled()) State.NOT_RUNNING else State.NOT_INSTALLED
            } else if (Shizuku.isPreV11()) {
                State.TOO_OLD
            } else if (Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED) {
                State.READY
            } else if (Shizuku.shouldShowRequestPermissionRationale()) {
                State.DENIED
            } else {
                State.NEED_PERMISSION
            }
        } catch (t: Throwable) {
            DiagLog.log("shizuku", "狀態檢查例外: $t")
            lastError = t.toString()
            State.ERROR
        }
    }

    fun versionInfo(): String = try {
        if (Shizuku.pingBinder()) "Shizuku API v${Shizuku.getVersion()} uid=${Shizuku.getUid()}" else "Shizuku 未連線"
    } catch (t: Throwable) { "Shizuku 版本讀取失敗: $t" }

    /** 向 Shizuku 要求授權（會彈出 Shizuku 的授權視窗）。結果透過 [onResult] 回報（主執行緒）。 */
    fun requestPermission(onResult: (Boolean) -> Unit) {
        try {
            val code = 7301
            val l = object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    if (requestCode != code) return
                    try { Shizuku.removeRequestPermissionResultListener(this) } catch (_: Throwable) {}
                    main.post { onResult(grantResult == PackageManager.PERMISSION_GRANTED) }
                }
            }
            Shizuku.addRequestPermissionResultListener(l)
            Shizuku.requestPermission(code)
        } catch (t: Throwable) {
            DiagLog.log("shizuku", "要求授權例外: $t")
            lastError = t.toString()
            main.post { onResult(false) }
        }
    }

    /** 要求綁定 helper（非同步）。已綁定或已要求過則忽略。 */
    fun bind() {
        if (binder?.pingBinder() == true || bindRequested) return
        try {
            if (!listenersAdded) {
                Shizuku.addBinderDeadListener(deadListener)
                listenersAdded = true
            }
            bindRequested = true
            Shizuku.bindUserService(args, conn)
            DiagLog.log("shizuku", "已要求綁定 helper")
        } catch (t: Throwable) {
            bindRequested = false
            lastError = t.toString()
            DiagLog.log("shizuku", "綁定 helper 例外: $t")
        }
    }

    /** 等待 helper 連上（在背景執行緒呼叫）。 */
    fun awaitBinder(timeoutMs: Long): IBinder? {
        val b = binder
        if (b != null && b.pingBinder()) return b
        try { latch.await(timeoutMs, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) {}
        val r = binder
        return if (r != null && r.pingBinder()) r else null
    }

    /** 解除綁定並請 Shizuku 結束 helper 程序。 */
    fun release() {
        try {
            if (bindRequested || binder != null) Shizuku.unbindUserService(args, conn, true)
        } catch (t: Throwable) { DiagLog.log("shizuku", "解除綁定例外: $t") }
        try { if (listenersAdded) Shizuku.removeBinderDeadListener(deadListener) } catch (_: Throwable) {}
        listenersAdded = false
        bindRequested = false
        binder = null
        latch = CountDownLatch(1)
    }

    companion object {
        const val MANAGER_PACKAGE = "moe.shizuku.privileged.api"
    }
}
