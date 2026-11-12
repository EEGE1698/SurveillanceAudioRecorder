@file:Suppress("unused", "UNUSED_PARAMETER")
package android.net

import java.io.IOException
import java.io.InputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path

/**
 * JVM 沒有 Linux 的「抽象命名空間」socket，所以把抽象名稱對應到 $SIM_SOCKDIR 底下的同名檔案路徑；
 * 假的 app_process（Python）在同一個路徑建立伺服器端。連不上時與真實 LocalSocket 一樣丟 IOException。
 */
class LocalSocketAddress(private val name: String, private val ns: Namespace) {
    enum class Namespace { ABSTRACT, RESERVED, FILESYSTEM }
    constructor(name: String) : this(name, Namespace.ABSTRACT)
    fun getName(): String = name
    fun getNamespace(): Namespace = ns
}

/** android.net.Credentials：SO_PEERCRED 讀到的對端身分。 */
class Credentials(private val pid: Int, private val uid: Int, private val gid: Int) {
    fun getPid(): Int = pid
    fun getUid(): Int = uid
    fun getGid(): Int = gid
}

class LocalSocket : java.io.Closeable {
    @Volatile private var ch: SocketChannel? = null
    @Volatile private var closed = false

    companion object {
        /**
         * 測試可改：連線之後「核心」回報的對端 uid。null＝預設，也就是 helper 自己的身分（shell）。
         * 真實的 SO_PEERCRED 在 client socket 上回的是「建立並監聽這個 socket 的那一端」的身分，
         * 也就是 helper 自己啟動的 scrcpy 子程序，與 helper 同 uid；換成別的 uid＝有別的程序佔了這個名稱。
         */
        @JvmField @Volatile var peerUidOverride: Int? = null
        /** 測試可開：getPeerCredentials 丟例外（模擬系統查不到）。 */
        @JvmField @Volatile var peerCredsThrows: Boolean = false
        /** 模擬 getPeerCredentials 回 null（沒有資訊）。 */
        @JvmField @Volatile var peerCredsNull: Boolean = false
    }

    /** 回對端身分。連線之前呼叫與真實行為一樣會丟 IOException。 */
    fun getPeerCredentials(): Credentials? {
        if (ch == null) throw IOException("尚未連線")
        if (peerCredsThrows) throw IOException("模擬：讀不到 SO_PEERCRED")
        if (peerCredsNull) return null
        return Credentials(0, peerUidOverride ?: android.os.SimProc.SHELL_UID, 0)
    }

    fun connect(addr: LocalSocketAddress) {
        if (closed) throw IOException("socket 已關閉")
        val dir = System.getenv("SIM_SOCKDIR") ?: throw IOException("未設定 SIM_SOCKDIR")
        val p = Path.of(dir, addr.getName())
        if (!Files.exists(p)) throw IOException("連線失敗: ${addr.getName()}（ENOENT）")
        val c = SocketChannel.open(StandardProtocolFamily.UNIX)
        try {
            c.connect(UnixDomainSocketAddress.of(p))
        } catch (e: IOException) {
            try { c.close() } catch (_: Throwable) {}
            throw e
        }
        ch = c
    }

    fun getInputStream(): InputStream {
        val c = ch ?: throw IOException("尚未連線")
        return Channels.newInputStream(c)
    }

    override fun close() {
        closed = true
        try { ch?.close() } catch (_: Throwable) {}
    }
}
