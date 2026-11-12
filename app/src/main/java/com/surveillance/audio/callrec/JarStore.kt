package com.surveillance.audio.callrec

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/**
 * helper 用的 scrcpy-server.jar 存放處（/data/local/tmp 下的一個檔案）。純 JVM 檔案操作，可直接測試。
 *
 * 規則：
 *  - 只有「大小與 SHA-256 都吻合」的檔案才算數；寫到 `.part` 驗證通過才更名，驗證不過就刪掉、不使用。
 *  - 檔案只有建立它的使用者（shell 或 root）讀得到、寫得到。子程序由 helper 自己啟動、身分相同，
 *    不需要「全域可讀」；舊版設成全域可讀，等於把一個放在 App 沙箱外面的可執行檔開給所有人看。
 *  - [remove] 在 helper 結束時清掉它；下一次 [install]（或 start 前的自我修復）會再放回來。
 *
 * 殘餘風險（寫在這裡而不是假裝不存在）：驗完雜湊到子程序真正開檔之間有一小段空窗，
 * 能趁這段時間換檔的只有同一台手機上的 shell 或 root 身分——那已經等於擁有 helper 的全部權限。
 */
class JarStore(
    private val dir: File,
    private val fileName: String,
    private val expectedSize: Long,
    private val expectedSha256: String,
    private val log: (String) -> Unit = {}
) {
    /** 一個可以取得 jar 內容的來源（例如 APK 裡的 assets、App 的 assets）。open 回 null＝這個來源沒有。 */
    class Source(val name: String, val open: () -> InputStream?)

    class Result(val file: File?, val message: String)

    val dest: File get() = File(dir, fileName)
    private val part: File get() = File(dir, "$fileName.part")

    fun isOk(f: File = dest): Boolean {
        if (!f.isFile || f.length() != expectedSize) return false
        return try { sha256(f).equals(expectedSha256, ignoreCase = true) } catch (_: Throwable) { false }
    }

    /**
     * 已就緒就沿用；否則依序嘗試各來源，第一個「取得且雜湊吻合」的勝出。
     * 某個來源取得的內容雜湊不符（例如 APK 正在被更新、讀到一半）不會讓整個安裝失敗：丟掉它、改試下一個。
     * 沒有任何來源給得出吻合的檔案才回失敗。
     */
    fun install(sources: List<Source>): Result {
        try {
            val d = dest
            if (isOk(d)) { lockDown(d); return Result(d, "已就緒（沿用既有檔案）") }
            val tmp = part
            var how = ""
            var accepted = false
            var mismatched = false
            for (s in sources) {
                try {
                    val ins = s.open() ?: continue
                    ins.use { copyTo(it, tmp) }
                    if (isOk(tmp)) { accepted = true; how = s.name; break }
                    mismatched = true
                    log("來源 ${s.name} 的 jar 雜湊不符，改試下一個來源")
                } catch (t: Throwable) {
                    log("從 ${s.name} 取出失敗: $t")
                }
                try { tmp.delete() } catch (_: Throwable) {}
            }
            if (!accepted) {
                try { tmp.delete() } catch (_: Throwable) {}
                return Result(null,
                    if (mismatched) "scrcpy-server.jar 雜湊不符，已拒絕使用"
                    else "找不到 scrcpy-server.jar（試過：" + sources.joinToString("、") { it.name } + "）")
            }
            lockDown(tmp)
            if (d.exists()) d.delete()
            if (!tmp.renameTo(d)) { tmp.delete(); return Result(null, "無法寫入 ${d.absolutePath}") }
            return Result(d, "已安裝（來源 $how）")
        } catch (t: Throwable) {
            return Result(null, "安裝例外: $t")
        }
    }

    /** 刪除 jar 與殘留的 .part。任何一個刪不掉都不丟例外。 */
    fun remove() {
        try { dest.delete() } catch (_: Throwable) {}
        try { part.delete() } catch (_: Throwable) {}
    }

    /** 只留給擁有者讀寫（等同 0600）：先收掉所有人的，再開給擁有者。 */
    private fun lockDown(f: File) {
        try {
            f.setReadable(false, false); f.setReadable(true, true)
            f.setWritable(false, false); f.setWritable(true, true)
            f.setExecutable(false, false)
        } catch (_: Throwable) {}
    }

    private fun copyTo(input: InputStream, out: File) {
        // 先建好空檔並收緊權限，再寫內容：不留「內容已寫入、權限還是預設值」的空窗
        try { out.delete() } catch (_: Throwable) {}
        try { out.createNewFile(); lockDown(out) } catch (_: Throwable) {}
        java.io.FileOutputStream(out).use { o ->
            val buf = ByteArray(32 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                o.write(buf, 0, n)
            }
            o.flush()
        }
    }

    private fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { ins ->
            val buf = ByteArray(32 * 1024)
            while (true) { val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n) }
        }
        val sb = StringBuilder()
        for (b in md.digest()) sb.append(String.format("%02x", b))
        return sb.toString()
    }
}
