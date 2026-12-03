package com.screamingyellowfish.media.applet.desktop

import com.sun.jna.platform.win32.Kernel32
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Kotlin-side trace. Stderr is the only applet sink. The WPF host copies each
 * line into the diagnostics pane, the session log, and OutputDebugString so a
 * debugger attached to SyfMedia.DesktopHost.exe sees it once.
 */
internal object DesktopTrace {
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val firstDrawLogged = AtomicBoolean(false)
    private val firstStationRowsLogged = AtomicBoolean(false)
    private var startNs = 0L
    private var attemptId = 0
    private var sessionId = "0"

    /** Stopwatch origin. Writing stderr does not wait on the host. */
    fun start(session: String, attempt: Int) {
        sessionId = session.ifBlank { "0" }
        attemptId = attempt
        startNs = System.nanoTime()
        val pid = ProcessHandle.current().pid()
        emit("main entered pid=$pid tracePipeline=stderr-host")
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
    }

    private fun emit(message: String) {
        val line = format(message)
        try {
            System.err.println(line)
            System.err.flush()
        } catch (ex: Exception) {
            // The host is the only remaining sink. A failed write is reported
            // on the same stream once more, then dropped.
            System.err.println(format("diagnostics stderr write failed ${ex.javaClass.simpleName}"))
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
