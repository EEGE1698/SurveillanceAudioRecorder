package com.surveillance.audio.callrec

/**
 * helper（以 shell 身分執行的程序）的存取判斷。純函式、不依賴 Android，JVM 上可完整測試；
 * [CallCaptureService] 只負責把 Binder 收到的資訊（呼叫端 uid、套件清單、路徑）餵進來，照結果放行或拒絕。
 *
 * 原則：寧可「查不到就維持舊行為」，也不能讓正常使用者的通話錄音因為檢查本身出錯而失效——
 * 但「查得到、而且明確不符」一律拒絕。
 */
object HelperAuth {

    /** 一般 App 的 uid 從 10000 起算；以下是 root／system／shell 等系統層級身分。 */
    const val FIRST_APP_UID = 10000

    /**
     * 本 App 的套件名稱。必須與 app/build.gradle 的 applicationId 相同
     * （verify/tools/resaudit.py 會核對，改了其中一個卻忘了另一個，稽核會擋下）。
     */
    const val APP_PACKAGE = "com.surveillance.audio"

    /**
     * T_DESTROY（Shizuku 慣例：結束使用者服務）的呼叫端是否可信。
     * 這筆交易不帶介面描述子（是 Shizuku 伺服端自己送的），所以改驗呼叫端 uid：
     * helper 自己的 uid（Shizuku 伺服端是父程序）、系統層級 uid（root／system／shell，
     * 伺服端不論以 adb 或 root 啟動都落在這裡，而且本來就能殺掉這個程序）、已握手的 App。
     * 其餘一般 App 一律忽略。
     */
    fun destroyAllowed(callerUid: Int, helperUid: Int, ownerUid: Int): Boolean =
        callerUid >= 0 && (callerUid == helperUid || callerUid < FIRST_APP_UID || (ownerUid != -1 && callerUid == ownerUid))

    /**
     * 一般交易（HELLO／INSTALL／START／STOP／STATUS）。回 null＝放行；否則回拒絕原因。
     *
     * 還沒有主人（沒人握過手）時，只有 HELLO 能進來：舊版在握手之前什麼交易都收，
     * 拿得到 Binder 的程序可以直接叫 helper 以 shell 身分安裝、啟動、停止。
     * 有了主人之後，只有主人的 uid 能呼叫。
     */
    fun checkCall(code: Int, callerUid: Int, ownerUid: Int): String? = when {
        ownerUid == -1 -> if (code == HelperProtocol.T_HELLO) null else "尚未握手"
        callerUid != ownerUid -> "呼叫端 uid 不符"
        else -> null
    }

    /**
     * 第一個 HELLO 能不能成為主人。
     * [packages]＝該 uid 對應的套件名稱（查不到傳 null 或空清單）；[expected]＝可接受的本 App 套件名稱。
     *  - 系統層級 uid 永遠不是合法的主人：正常情況下握手的是本 App 的程序（一般 App 的 uid）。
     *  - 查得到套件、而且沒有任何一個是本 App → 拒絕。
     *  - 查不到 → 放行（維持舊行為；由 Shizuku 只把 Binder 交給綁定它的 App 這一層把關）。
     */
    fun rejectNewOwner(callerUid: Int, packages: Collection<String>?, expected: Collection<String>): String? {
        if (callerUid < FIRST_APP_UID) return "系統身分不能當主人（uid=$callerUid）"
        if (packages == null || packages.isEmpty() || expected.isEmpty()) return null
        return if (packages.any { it in expected }) null
        else "呼叫端不是本 App（uid=$callerUid，套件=${packages.joinToString(",")}）"
    }

    /** 已安裝 App 的 APK 會在這些目錄之下；其他位置的路徑不是 APK 該在的地方。 */
    private val APK_ROOTS = listOf("/data/app/", "/mnt/expand/", "/system/", "/product/", "/vendor/", "/system_ext/")

    /**
     * T_INSTALL 的 apkPath 是否像一個真的 APK 路徑。helper 以 shell 身分去開這個路徑；
     * 不限縮的話，任何呼叫端都能叫 shell 去開任意檔案、從回應探測檔案存不存在。
     * 即使通過，也只會取出「雜湊完全吻合」的那個 jar，不會執行別的東西。
     *
     * 呼叫時對「原始路徑」與「正規化後的路徑」各呼叫一次（防符號連結繞出去）。
     */
    fun isPlausibleApkPath(path: String?): Boolean {
        if (path == null || path.length < 8 || path.length > 512) return false
        if (path.indexOf('\u0000') >= 0) return false
        if (!path.endsWith(".apk")) return false
        if (APK_ROOTS.none { path.startsWith(it) }) return false
        // 路徑穿越：任何一段是 ".." 都不要
        for (seg in path.split('/')) if (seg == "..") return false
        return true
    }
}

/** 抽象 socket 連線之後，確認「對面真的是我們啟動的那個子程序」。 */
object PeerPolicy {
    /**
     * 回 null＝可以接受；否則為拒絕原因。
     * [expectedUid]＜0＝呼叫端沒有要求檢查；[peerUid]＜0＝系統查不到對端（維持舊行為，不因此中斷錄音）。
     * 子程序是 helper 自己啟動的，uid 與 helper 相同；不同代表有別的程序佔了這個 socket 名稱。
     */
    fun mismatch(peerUid: Int, expectedUid: Int): String? = when {
        expectedUid < 0 -> null
        peerUid < 0 -> null
        peerUid == expectedUid -> null
        else -> "對端 uid=$peerUid，預期 $expectedUid"
    }
}
