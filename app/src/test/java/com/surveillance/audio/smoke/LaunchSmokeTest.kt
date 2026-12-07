package com.surveillance.audio.smoke

import android.app.Application
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Looper
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.LayoutInflater
import android.view.View
import android.widget.PopupMenu
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import androidx.test.core.app.ApplicationProvider
import com.google.android.material.button.MaterialButtonToggleGroup
import com.surveillance.audio.AudioRecorderService
import com.surveillance.audio.AudioRouteManager
import com.surveillance.audio.MainActivity
import com.surveillance.audio.OemPowerGuide
import com.surveillance.audio.R
import com.surveillance.audio.RecordHistoryActivity
import com.surveillance.audio.SettingsActivity
import com.surveillance.audio.SettingsManager
import com.surveillance.audio.storage.StoreFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 啟動冒煙測試（Robolectric）：不需要手機，在電腦上模擬 Android 10（SUGAR Y13s 同版本）與 Android 14。
 *
 * 為什麼要有：v1.0.7／v13 曾經「Gradle 建置成功、但一開 App 就閃退」（layout 的 <Button>
 * 被當成 MaterialButton 轉型）。建置成功不代表打得開，所以每次交付 APK 之前都要跑這一組。
 * 跑法見 CLAUDE.md（gradlew testDebugUnitTest）。
 *
 * 背景執行緒丟出的未處理例外在真機上會直接殺掉整個 App（含正在背景錄音的服務），
 * 所以每個測試結束都檢查有沒有這種例外。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29, 34])
class LaunchSmokeTest {

    private val uncaught = CopyOnWriteArrayList<Throwable>()
    private var previousHandler: Thread.UncaughtExceptionHandler? = null
    private val app: Application get() = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> uncaught.add(e) }
    }

    @After
    fun tearDown() {
        Thread.setDefaultUncaughtExceptionHandler(previousHandler)
        assertTrue("背景執行緒丟出未處理的例外（真機上會直接殺掉整個 App）：$uncaught", uncaught.isEmpty())
    }

    // ───────────────────────── 資源 ─────────────────────────

    @Test
    fun everyLayoutInflatesUnderTheAppTheme() {
        val inflater = LayoutInflater.from(ContextThemeWrapper(app, R.style.Theme_SurveillanceAudio))
        val ours = R.layout::class.java.fields.filter { it.name.matches(Regex("(activity|item|dialog)_.*")) }
        assertTrue("應該找到 5 個以上的版面，只找到 ${ours.size}", ours.size >= 5)
        for (f in ours) inflater.inflate(f.getInt(null), null)
    }

    @Test
    fun everyMenuInflates() {
        val ctx = ContextThemeWrapper(app, R.style.Theme_SurveillanceAudio)
        for (id in listOf(R.menu.menu_history, R.menu.menu_record_item)) {
            val popup = PopupMenu(ctx, View(ctx))
            popup.menuInflater.inflate(id, popup.menu)
            assertTrue(popup.menu.size() > 0)
        }
    }

    @Test
    fun everyIconAndBackgroundDrawableLoads() {
        val ours = R.drawable::class.java.fields.filter { it.name.startsWith("ic_") || it.name.startsWith("bg_") }
        assertTrue("應該找到圖示，只找到 ${ours.size}", ours.size >= 5)
        val ctx = ContextThemeWrapper(app, R.style.Theme_SurveillanceAudio)
        for (f in ours) assertNotNull("無法載入 drawable ${f.name}", ctx.getDrawable(f.getInt(null)))
    }

    // ───────────────────────── 主畫面 ─────────────────────────

    @Test
    fun mainActivityLaunches() {
        val a = launchMain()
        assertNotNull(a.findViewById<View>(R.id.btnStart))
        assertNotNull(a.findViewById<TextView>(R.id.tvAudioState))
        assertTrue(a.findViewById<TextView>(R.id.tvVersion).text.contains("1.0."))
    }

    @Test
    fun chosenSourceIsRestoredAndShownAsActualSource() {
        SettingsManager(app).audioSourcePref = AudioRouteManager.AudioSource.WIRED_HEADSET.name
        val a = launchMain()
        val group = a.findViewById<MaterialButtonToggleGroup>(R.id.toggleSource)
        assertEquals("重開 App 後清單要記得上次選的音源", R.id.btnSourceWired, group.checkedButtonId)
        assertTrue(a.findViewById<TextView>(R.id.tvAudioState).text.contains("有線耳機"))
    }

    @Test
    fun clickingASourcePersistsIt() {
        val a = launchMain()
        a.findViewById<View>(R.id.btnSourceBluetooth).performClick()
        assertEquals(AudioRouteManager.AudioSource.BLUETOOTH_SCO.name, SettingsManager(app).audioSourcePref)
        assertTrue(a.findViewById<TextView>(R.id.tvAudioState).text.contains("藍牙"))
    }

    @Test
    fun batteryPromptIsAskedOnlyOnce() {
        launchMain(); launchMain(); launchMain()
        val asked = drainStartedIntents().count { it.action == Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS }
        assertTrue("電池最佳化請求最多只能問一次，實際 $asked 次", asked <= 1)
    }

    @Test
    fun romWithoutAnyBatterySettingsPageStillOpens() {
        // 沒有 ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，也沒有 ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS
        shadowOf(app).checkActivities(true)
        registerPermissionDialogAsResolvable()
        val a = launchMain()
        assertNotNull(a.findViewById<View>(R.id.btnStart))
    }

    @Test
    fun oemPowerGuideNeverCrashesWhateverTheVendor() {
        val a = launchMain()
        for (vendor in listOf("samsung", "Xiaomi", "HUAWEI", "OPPO", "vivo", "asus", "TRANSSION", "Google", "")) {
            ReflectionHelpers.setStaticField(Build::class.java, "MANUFACTURER", vendor)
            if (OemPowerGuide.shouldShow(a)) OemPowerGuide.show(a)
        }
    }

    // ───────────────────────── 其他畫面 ─────────────────────────

    @Test
    fun settingsActivityLaunches() {
        Robolectric.buildActivity(SettingsActivity::class.java).create().start().resume().visible()
    }

    @Test
    fun historyListsSeededRecordingsAndRenameButtonWorks() {
        // 預設存放位置是「音樂資料夾」（MediaStore），測試要明確指定 App 私有目錄才讀得到種下去的檔案
        SettingsManager(app).storageLocation = StoreFactory.Location.APP_PRIVATE.id
        val dir = StoreFactory.staging(app).dir
        for (i in 1..3) java.io.File(dir, "REC_20261208_01000${i}_abc123_$i.aac").writeBytes(ByteArray(2048 * i) { 1 })
        val a = Robolectric.buildActivity(RecordHistoryActivity::class.java).create().start().resume().visible().get()
        val list = a.findViewById<RecyclerView>(R.id.recyclerView)
        waitUntil("清單應列出 3 個錄音") { list.adapter?.itemCount == 3 }
        list.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY))
        list.layout(0, 0, 1080, 1920)
        val first = list.getChildAt(0)
        assertNotNull("清單第一列應該有畫出來", first)
        first.findViewById<View>(R.id.btnRename).performClick()
        shadowOf(Looper.getMainLooper()).idle()
    }

    // ───────────────────────── 錄音服務與音源管理 ─────────────────────────

    @Test
    fun unavailableWiredHeadsetFallsBackButPreferenceIsKept() {
        val mgr = AudioRouteManager(app)
        val events = ArrayList<Pair<AudioRouteManager.AudioSource, AudioRouteManager.AudioSource>>()
        mgr.onSourceChanged = { requested, actual -> events.add(requested to actual) }
        mgr.selectSource(null, AudioRouteManager.AudioSource.WIRED_HEADSET)
        assertEquals(AudioRouteManager.AudioSource.WIRED_HEADSET, mgr.getPreferredSource())
        assertEquals("沒有有線耳機麥克風時要暫時改用內建麥克風", AudioRouteManager.AudioSource.BUILTIN_MIC, mgr.getCurrentSource())
        assertEquals(AudioRouteManager.AudioSource.WIRED_HEADSET to AudioRouteManager.AudioSource.BUILTIN_MIC, events.last())
        assertTrue("裝置沒回來之前不該有東西可以恢復", !mgr.restorePreferred(null))
        assertEquals(AudioRouteManager.AudioSource.WIRED_HEADSET, mgr.getPreferredSource())
    }

    @Test
    fun recorderServiceStartsWithoutExtrasAndStops() {
        SettingsManager(app).audioSourcePref = AudioRouteManager.AudioSource.BUILTIN_MIC.name
        shadowOf(app).grantPermissions(android.Manifest.permission.RECORD_AUDIO)
        val controller = Robolectric.buildService(
            AudioRecorderService::class.java,
            Intent(app, AudioRecorderService::class.java).setAction(AudioRecorderService.ACTION_START)
        ).create()
        controller.startCommand(0, 1)
        Thread.sleep(500)
        shadowOf(Looper.getMainLooper()).idle()
        val stop = Intent(app, AudioRecorderService::class.java).setAction(AudioRecorderService.ACTION_STOP)
        controller.get().onStartCommand(stop, 0, 2)
        Thread.sleep(500)
        shadowOf(Looper.getMainLooper()).idle()
        controller.destroy()
    }

    // ───────────────────────── 輔助 ─────────────────────────

    private fun launchMain(): MainActivity =
        Robolectric.buildActivity(MainActivity::class.java).create().start().resume().visible().get()

    private fun drainStartedIntents(): List<Intent> {
        val out = ArrayList<Intent>()
        while (true) out.add(shadowOf(app).nextStartedActivity ?: break)
        return out
    }

    /** 權限請求對話框是系統的 Activity；開了 checkActivities(true) 之後要讓它「找得到」，否則是測試本身的假警報。 */
    private fun registerPermissionDialogAsResolvable() {
        val pm = shadowOf(app.packageManager)
        val pkg = try {
            PackageManagerCompat.permissionControllerPackage(app)
        } catch (_: Throwable) { "com.google.android.permissioncontroller" }
        val cn = ComponentName(pkg, "$pkg.permission.ui.GrantPermissionsActivity")
        pm.addActivityIfNotPresent(cn)
        pm.addIntentFilterForActivity(cn, IntentFilter("android.content.pm.action.REQUEST_PERMISSIONS").apply {
            addCategory(Intent.CATEGORY_DEFAULT)
        })
    }

    private object PackageManagerCompat {
        fun permissionControllerPackage(ctx: Context): String =
            ctx.packageManager.javaClass.getMethod("getPermissionControllerPackageName").invoke(ctx.packageManager) as String
    }

    private fun waitUntil(what: String, timeoutMs: Long = 8000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            shadowOf(Looper.getMainLooper()).idle()
            if (cond()) return
            Thread.sleep(50)
        }
        throw AssertionError("逾時：$what")
    }
}
