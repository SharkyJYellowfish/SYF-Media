package com.screamingyellowfish.media.applet.desktop

import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Kotlin-side trace. Stderr is immediate (WPF pane + session file).
 * OutputDebugStringW is a deferred sink: JNA load must not gate protocol or UI.
 */
internal object DesktopTrace {
    private const val OdsQueueCapacity = 256
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val firstDrawLogged = AtomicBoolean(false)
    private val firstStationRowsLogged = AtomicBoolean(false)
    private val odsQueue = ArrayBlockingQueue<String>(OdsQueueCapacity)
    private val odsStarted = AtomicBoolean(false)
    private val odsFailed = AtomicBoolean(false)
    @Volatile
    private var odsThread: Thread? = null
    private var startNs = 0L
    private var attemptId = 0
    private var sessionId = "0"

    /**
     * Stopwatch origin. "main entered" is stderr-only; ODS initialization runs
     * on a daemon thread and does not block this call.
     */
    fun start(session: String, attempt: Int) {
        sessionId = session.ifBlank { "0" }
        attemptId = attempt
        startNs = System.nanoTime()
        val pid = ProcessHandle.current().pid()
        emit("main entered pid=$pid tracePipeline=stderr")
        startOdsSink()
    }

    fun elapsedMs(): Long {
        if (startNs == 0L) {
            return 0L
        }
        return (System.nanoTime() - startNs) / 1_000_000L
    }

    fun sessionId(): String = sessionId

    inline fun <T> span(name: String, extra: String = "", block: () -> T): T {
        val t0 = System.nanoTime()
        event("$name start", extra)
        try {
            return block()
        } finally {
            val spanMs = (System.nanoTime() - t0) / 1_000_000L
            event("$name end", "spanMs=$spanMs${if (extra.isEmpty()) "" else " $extra"}")
        }
    }

    fun progress(stage: String) {
        System.err.println("applet-desktop: progress stage=$stage")
        System.err.flush()
    }

    fun event(name: String, extra: String = "") {
        val detail = if (extra.isEmpty()) "" else " $extra"
        emit(name + detail)
    }

    fun win32(name: String, ok: Boolean, extra: String = "") {
        val error = Kernel32.INSTANCE.GetLastError()
        event(name, "ok=$ok lastError=$error${if (extra.isEmpty()) "" else " $extra"}")
    }

    fun exception(name: String, ex: Throwable) {
        event(name, ex::class.simpleName + ": " + ex.message + "\n" + ex.stackTraceToString().trim())
    }

    fun onFirstDraw() {
        if (startNs == 0L || !firstDrawLogged.compareAndSet(false, true)) {
            return
        }
        event("first Compose draw completed")
    }

    fun onFirstStationRows(countryCode: String, count: Int) {
        if (!firstStationRowsLogged.compareAndSet(false, true)) {
            return
        }
        event("first station rows drawn", "country=$countryCode count=$count")
    }

    fun shutdown() {
        odsThread?.interrupt()
    }

    private fun emit(message: String) {
        val line = format(message)
        System.err.println(line)
        System.err.flush()
        if (odsFailed.get()) {
            return
        }
        if (!odsQueue.offer(line)) {
            System.err.println(format("OutputDebugString queue full; event remains on stderr"))
            System.err.flush()
        }
    }

    private fun startOdsSink() {
        if (!odsStarted.compareAndSet(false, true)) {
            return
        }
        val thread = Thread({
            val sinkStart = System.nanoTime()
            val sink = try {
                DebugOutput.INSTANCE
            } catch (ex: Exception) {
                odsFailed.set(true)
                odsQueue.clear()
                System.err.println(format("OutputDebugString init failed ${ex.javaClass.simpleName}: ${ex.message}"))
                System.err.flush()
                return@Thread
            }
            val initMs = (System.nanoTime() - sinkStart) / 1_000_000L
            System.err.println(format("OutputDebugString init end spanMs=$initMs thread=${Thread.currentThread().name}"))
            System.err.flush()
            try {
                sink.OutputDebugStringW(format("OutputDebugString init end spanMs=$initMs"))
            } catch (_: Exception) {
            }
            drainOds(sink)
        }, "desktop-trace-ods")
        thread.isDaemon = true
        odsThread = thread
        thread.start()
    }

    private fun drainOds(sink: DebugOutput) {
        try {
            while (!Thread.currentThread().isInterrupted) {
                val line = odsQueue.poll(250, TimeUnit.MILLISECONDS) ?: continue
                try {
                    sink.OutputDebugStringW(line)
                } catch (ex: Exception) {
                    System.err.println(format("OutputDebugString failed ${ex.javaClass.simpleName}: ${ex.message}"))
                    System.err.flush()
                }
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        while (true) {
            val line = odsQueue.poll() ?: break
            try {
                sink.OutputDebugStringW(line)
            } catch (_: Exception) {
            }
        }
    }

    private fun format(message: String): String {
        @Suppress("DEPRECATION")
        val threadId = Thread.currentThread().id
        val pid = ProcessHandle.current().pid()
        return "${timestamp.format(LocalDateTime.now())} applet-desktop pid=$pid tid=$threadId " +
            "session=$sessionId attempt=$attemptId elapsedMs=${elapsedMs()} $message"
    }
}

/** Unicode OutputDebugStringW; Kernel32 JNA bindings omit this entry. */
private interface DebugOutput : StdCallLibrary {
    fun OutputDebugStringW(message: String)

    companion object {
        val INSTANCE: DebugOutput = Native.load("kernel32", DebugOutput::class.java, W32APIOptions.UNICODE_OPTIONS)
    }
}
