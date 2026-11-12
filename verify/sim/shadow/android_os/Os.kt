@file:Suppress("unused", "UNUSED_PARAMETER")
package android.os

import java.util.PriorityQueue

/** JVM 上的 SystemClock：以 nanoTime 為準。 */
object SystemClock {
    @JvmStatic fun elapsedRealtime(): Long = System.nanoTime() / 1_000_000L
    @JvmStatic fun uptimeMillis(): Long = System.nanoTime() / 1_000_000L
}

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
    val hostUid = InheritableThreadLocal<Int>().apply { }
    val callingUid = ThreadLocal<Int>()
    const val APP_UID = 10234
    const val SHELL_UID = 2000
    fun uid(): Int = hostUid.get() ?: APP_UID
}

object Process {
    @JvmStatic fun myUid(): Int = SimProc.uid()
    @JvmStatic fun myPid(): Int = if (SimProc.uid() == SimProc.SHELL_UID) 4321 else 1234
}

/** 訊息迴圈。行為對齊 Android：quitSafely 會處理完「已到期」的訊息，丟掉未到期者。 */
class Looper internal constructor() {
    private class Msg(val whenMs: Long, val seq: Long, val r: Runnable)

    private val q = PriorityQueue<Msg>(compareBy<Msg>({ it.whenMs }, { it.seq }))
    private val lock = Object()
    private var seq = 0L
    @Volatile private var quitting = false
    @Volatile var thread: Thread? = null
        internal set
    @JvmField val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()

    private fun now() = System.nanoTime() / 1_000_000L

    internal fun enqueue(r: Runnable, delayMs: Long): Boolean {
        synchronized(lock) {
            if (quitting) return false
            q.add(Msg(now() + delayMs.coerceAtLeast(0), seq++, r))
            lock.notifyAll()
        }
        return true
    }

    internal fun remove(r: Runnable) {
        synchronized(lock) { q.removeAll { it.r === r } }
    }

    internal fun clear() {
        synchronized(lock) { q.clear() }
    }

    fun quitSafely() {
        synchronized(lock) { quitting = true; lock.notifyAll() }
    }

    fun quit() {
        synchronized(lock) { quitting = true; q.clear(); lock.notifyAll() }
    }

    internal fun loop() {
        while (true) {
            var m: Msg? = null
            synchronized(lock) {
                while (m == null) {
                    val head = q.peek()
                    val t = now()
                    if (head == null) {
                        if (quitting) return
                        lock.wait()
                    } else if (head.whenMs <= t) {
                        m = q.poll()
                    } else {
                        if (quitting) { q.clear(); return }
                        lock.wait(head.whenMs - t)
                    }
                }
            }
            try { m!!.r.run() } catch (t: Throwable) { uncaught.add(t) }
        }
    }

    companion object {
        @JvmStatic fun getMainLooper(): Looper = main
        private val main = Looper().also { l ->
            val t = Thread({ l.loop() }, "sim-main-looper"); t.isDaemon = true; l.thread = t; t.start()
        }
    }
}

open class Handler(private val looper: Looper) {
    constructor() : this(Looper.getMainLooper())
    fun post(r: Runnable): Boolean = looper.enqueue(r, 0)
    fun postDelayed(r: Runnable, delayMs: Long): Boolean = looper.enqueue(r, delayMs)
    fun removeCallbacks(r: Runnable) = looper.remove(r)
    fun removeCallbacksAndMessages(token: Any?) = looper.clear()
    fun getLooper(): Looper = looper
}

open class HandlerThread(name: String) : Thread(name) {
    private val ready = java.util.concurrent.CountDownLatch(1)
    private var lp: Looper? = null

    override fun run() {
        val l = Looper()
        l.thread = this
        lp = l
        ready.countDown()
        l.loop()
    }

    fun getLooper(): Looper {
        if (!isAlive) throw IllegalStateException("HandlerThread 尚未啟動")
        ready.await()
        return lp!!
    }

    fun quitSafely(): Boolean { lp?.quitSafely(); return lp != null }
    fun quit(): Boolean { lp?.quit(); return lp != null }
}
