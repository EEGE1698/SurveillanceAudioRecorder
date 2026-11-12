@file:Suppress("unused", "UNUSED_PARAMETER", "OVERRIDE_DEPRECATION")
package android.os

import java.io.FileDescriptor
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/*
 * 在 JVM 上模擬「兩個程序（App 與 shell 端 helper）」之間的 Binder／Parcel。
 * 與真實 Android 一致的行為（正是這些行為會讓真機出問題）：
 *  - Parcel 依寫入順序讀回；這裡進一步「記型別」，讀到型別不符就記錄並丟 AssertionError（真實 Parcel 只會讀到垃圾）。
 *  - 讀過頭：真實 Parcel 回 0／null，不丟例外；這裡同樣回 0／null，但計數，供測試檢查。
 *  - writeException：只支援幾種例外型別；其他型別會「先寫 0 再把例外丟出去」——也就是回覆裡只剩一個 0，客戶端會當成成功。
 *  - 同步交易：在呼叫端執行緒上執行 onTransact，期間 callingUid 為呼叫端、myUid 為被呼叫端所在程序。
 *  - oneway 交易：資料先複製，丟到目標 Binder 專屬的單一執行緒依序執行，呼叫端不阻塞；例外只記錄。
 *  - 程序死亡：killHost(uid) 之後，該程序的所有 Binder 都是死的：transact 丟 DeadObjectException，死亡通知被呼叫。
 *  - 故障注入（測試用）：Binder.oneWayFault＝oneway 交易丟 RemoteException 家族；
 *    Binder.replyWriteFault＝n：下一次同步交易的回覆寫了 n 項之後，下一次寫入丟 IllegalStateException（模擬寫到一半失敗）。
 */

class Build {
    class VERSION {
        companion object {
            @JvmField var SDK_INT: Int = 30
            @JvmField var RELEASE: String = "11"
        }
    }
    companion object {
        @JvmField var MANUFACTURER: String = "SimCo"
        @JvmField var MODEL: String = "SimPhone"
        @JvmField var DEVICE: String = "sim"
        @JvmField var SUPPORTED_ABIS: Array<String> = arrayOf("arm64-v8a")
        @JvmField var CPU_ABI: String = "armeabi-v7a"
        @JvmField var CPU_ABI2: String = "armeabi"
    }
}

/** 模擬行程身分：thread-local，可被子執行緒繼承。 */
object SimProc {
    val hostUid = InheritableThreadLocal<Int>()
    val callingUid = ThreadLocal<Int>()
    const val APP_UID = 10234
    const val SHELL_UID = 2000
    fun uid(): Int = hostUid.get() ?: APP_UID
}

object Process {
    @JvmStatic fun myUid(): Int = SimProc.uid()
    @JvmStatic fun myPid(): Int = if (SimProc.uid() == SimProc.SHELL_UID) 4321 else 1234
}

open class RemoteException : Exception {
    constructor() : super()
    constructor(message: String?) : super(message)
}

open class DeadObjectException : RemoteException {
    constructor() : super()
    constructor(message: String?) : super(message)
}

open class TransactionTooLargeException : RemoteException {
    constructor() : super()
    constructor(message: String?) : super(message)
}

class Parcel private constructor() {
    private sealed class E {
        class I(val v: Int) : E()
        class J(val v: Long) : E()
        class S(val v: String?) : E()
        class B(val v: ByteArray?) : E()
        class N(val v: IBinder?) : E()
    }

    private val items = ArrayList<E>()
    private var pos = 0
    private var recycled = false

    private fun live() { if (recycled) throw IllegalStateException("Parcel 已 recycle 還被使用") }

    fun recycle() {
        if (recycled) throw IllegalStateException("Parcel 重複 recycle")
        recycled = true
        liveCount.decrementAndGet()
        items.clear()
    }

    fun setDataPosition(p: Int) { live(); pos = p }
    fun dataPosition(): Int = pos
    fun dataSize(): Int = items.size
    fun setDataSize(n: Int) { live(); if (n == 0) items.clear() }

    internal fun copyForOneway(): Parcel {
        val c = obtain()
        c.items.addAll(items)
        return c
    }

    internal fun recycleQuiet() { if (!recycled) recycle() }

    // ── 寫 ──
    /** 測試用故障注入：>= 0 時再寫這麼多次之後，下一次寫入丟 IllegalStateException（只丟一次）。 */
    internal var failAfter = -1
    private fun tick() {
        val f = failAfter
        if (f < 0) return
        if (f == 0) { failAfter = -1; throw IllegalStateException("注入：Parcel 寫入失敗") }
        failAfter = f - 1
    }

    fun writeInt(v: Int) { live(); tick(); items.add(E.I(v)) }
    fun writeLong(v: Long) { live(); tick(); items.add(E.J(v)) }
    fun writeString(v: String?) { live(); tick(); items.add(E.S(v)) }
    fun writeStrongBinder(b: IBinder?) { live(); tick(); items.add(E.N(b)) }
    fun writeByteArray(b: ByteArray?) { live(); tick(); items.add(E.B(b?.copyOf())) }
    fun writeByteArray(b: ByteArray?, off: Int, len: Int) {
        live(); tick()
        if (b == null) { items.add(E.B(null)); return }
        if (off < 0 || len < 0 || off + len > b.size) throw ArrayIndexOutOfBoundsException("off=$off len=$len size=${b.size}")
        items.add(E.B(b.copyOfRange(off, off + len)))
    }

    fun writeInterfaceToken(descriptor: String) { writeInt(0); writeString(descriptor) }

    fun writeNoException() { writeInt(0) }

    fun writeException(e: Exception) {
        val code = when (e) {
            is SecurityException -> -1
            is IllegalArgumentException -> -3
            is NullPointerException -> -4
            is IllegalStateException -> -5
            is UnsupportedOperationException -> -7
            else -> 0
        }
        writeInt(code)
        if (code == 0) {
            // 真實 Parcel.writeException：不支援的型別，已寫出 0 之後把例外重新丟出
            if (e is RuntimeException) throw e
            throw RuntimeException(e)
        }
        writeString(e.message)
    }

    // ── 讀 ──
    private fun <T : E> next(cls: Class<T>, what: String): T? {
        live()
        if (pos >= items.size) { underflows.incrementAndGet(); return null }
        val e = items[pos]
        if (!cls.isInstance(e)) {
            val msg = "Parcel 第 $pos 項型別不符：預期 $what，實際 ${e.javaClass.simpleName}"
            mismatches.add(msg)
            throw AssertionError(msg)
        }
        pos++
        return cls.cast(e)
    }

    fun readInt(): Int = next(E.I::class.java, "int")?.v ?: 0
    fun readLong(): Long = next(E.J::class.java, "long")?.v ?: 0L
    fun readString(): String? = next(E.S::class.java, "String")?.v
    fun readStrongBinder(): IBinder? = next(E.N::class.java, "IBinder")?.v
    fun createByteArray(): ByteArray? = next(E.B::class.java, "byte[]")?.v

    fun enforceInterface(descriptor: String) {
        readInt()
        val d = readString()
        if (d != descriptor) throw SecurityException("Binder invocation to an incorrect interface")
    }

    fun readException() {
        val code = readInt()
        if (code == 0) return
        val msg = readString()
        throw when (code) {
            -1 -> SecurityException(msg)
            -3 -> IllegalArgumentException(msg)
            -4 -> NullPointerException(msg)
            -5 -> IllegalStateException(msg)
            -7 -> UnsupportedOperationException(msg)
            else -> RuntimeException("不明的例外碼 $code：$msg")
        }
    }

    companion object {
        val liveCount = AtomicInteger(0)
        val underflows = AtomicInteger(0)
        val mismatches = CopyOnWriteArrayList<String>()

        @JvmStatic fun obtain(): Parcel { liveCount.incrementAndGet(); return Parcel() }

        fun resetStats() { underflows.set(0); mismatches.clear() }
    }
}

open class Binder : IBinder {
    private val hostUid: Int = SimProc.uid()
    @Volatile private var dead = false
    private val recipients = CopyOnWriteArrayList<IBinder.DeathRecipient>()
    private val oneway: ExecutorService by lazy {
        Executors.newSingleThreadExecutor { r -> Thread(r, "binder-oneway-${System.identityHashCode(this)}").also { it.isDaemon = true } }
    }

    init { all.add(java.lang.ref.WeakReference(this)) }

    protected open fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == IBinder.INTERFACE_TRANSACTION) { reply?.writeString(getInterfaceDescriptor()); return true }
        if (code == IBinder.PING_TRANSACTION) return true
        return false
    }

    private fun <T> runAs(callerUid: Int, f: () -> T): T {
        val prevCalling = SimProc.callingUid.get()
        val prevHost = SimProc.hostUid.get()
        SimProc.callingUid.set(callerUid)
        SimProc.hostUid.set(hostUid)
        try {
            return f()
        } finally {
            if (prevCalling == null) SimProc.callingUid.remove() else SimProc.callingUid.set(prevCalling)
            if (prevHost == null) SimProc.hostUid.remove() else SimProc.hostUid.set(prevHost)
        }
    }

    /** 框架在呼叫 onTransact 時做的事：例外一律接住，同步交易把例外寫進回覆（寫不進去就算了），oneway 只記錄。 */
    private fun safeOnTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        return try {
            onTransact(code, data, reply, flags)
        } catch (e: Throwable) {
            uncaught.add(e)
            if ((flags and IBinder.FLAG_ONEWAY) == 0 && reply != null && e is Exception) {
                try { reply.setDataSize(0); reply.setDataPosition(0); reply.writeException(e) } catch (_: Throwable) {}
            }
            true
        }
    }

    final override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (dead) throw DeadObjectException()
        val callerUid = SimProc.uid()
        if ((flags and IBinder.FLAG_ONEWAY) != 0) {
            oneWayFault?.invoke()?.let { throw it }          // 測試用：模擬交易緩衝區吃緊（TransactionTooLarge）或對方已死
            val copy = data.copyForOneway()
            try {
                oneway.execute {
                    try { runAs(callerUid) { safeOnTransact(code, copy, null, flags) } } finally { copy.recycleQuiet() }
                }
            } catch (e: java.util.concurrent.RejectedExecutionException) {
                copy.recycleQuiet()
                throw DeadObjectException()
            }
            return true
        }
        data.setDataPosition(0)
        val fault = replyWriteFault
        if (fault >= 0) { replyWriteFault = -1; reply?.failAfter = fault }
        val r = runAs(callerUid) { safeOnTransact(code, data, reply, flags) }
        reply?.setDataPosition(0)
        return r
    }

    override fun getInterfaceDescriptor(): String? = ""
    override fun pingBinder(): Boolean = !dead
    override fun isBinderAlive(): Boolean = !dead
    override fun queryLocalInterface(descriptor: String): IInterface? = null
    override fun dump(fd: FileDescriptor, args: Array<String>?) {}
    override fun dumpAsync(fd: FileDescriptor, args: Array<String>?) {}

    override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
        if (SimProc.uid() == hostUid) return              // 本地物件：沒有「對方死亡」這回事
        if (dead) throw DeadObjectException()
        recipients.add(recipient)
    }

    override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean = recipients.remove(recipient)

    companion object {
        private val all = CopyOnWriteArrayList<java.lang.ref.WeakReference<Binder>>()
        val uncaught = CopyOnWriteArrayList<Throwable>()

        /** 測試用：非 null 時，每次 oneway 交易先呼叫它；回傳例外就丟出（RemoteException 家族）。 */
        @JvmField @Volatile var oneWayFault: (() -> Exception?)? = null

        /** 測試用：>= 0 時，下一次同步交易的「回覆」會在寫了這麼多項之後，下一次寫入失敗（只失敗一次，用完自動歸 -1）。 */
        @JvmField @Volatile var replyWriteFault: Int = -1

        @JvmStatic fun getCallingUid(): Int = SimProc.callingUid.get() ?: SimProc.uid()
        @JvmStatic fun getCallingPid(): Int = Process.myPid()

        /** 測試用：整個模擬程序死亡。 */
        @JvmStatic fun killHost(uid: Int) {
            val victims = all.mapNotNull { it.get() }.filter { it.hostUid == uid }
            for (b in victims) b.dead = true
            for (b in victims) for (r in b.recipients) {
                Thread { try { r.binderDied() } catch (_: Throwable) {} }.also { it.isDaemon = true }.start()
            }
        }
    }
}
