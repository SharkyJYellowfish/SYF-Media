package com.screamingyellowfish.media.applet.desktop

import com.sun.jna.Native
import com.sun.jna.platform.win32.Kernel32
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Kotlin-side trace. Each event goes to stderr (WPF pane + session file) and
 * OutputDebugStringW. The host must not send those stderr copies to ODS again.
 */
internal object DesktopTrace {
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
    private val firstDrawLogged = AtomicBoolean(false)
    private var startNs = 0L
    private var attemptId = 0
    private var sessionId = "0"

    fun start(session: String, attempt: Int) {
        sessionId = session.ifBlank { "0" }
        attemptId = attempt
        startNs = System.nanoTime()
        event("main entered", "pid=${ProcessHandle.current().pid()}")
    }

    fun elapsedMs(): Long {
        if (startNs == 0L) {
            return 0L
        }
        return (System.nanoTime() - startNs) / 1_000_000L
    }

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

    fun event(name: String, extra: String = "") {
        val detail = if (extra.isEmpty()) "" else " $extra"
        val line = format(name + detail)
        System.err.println(line)
        System.err.flush()
        try {
            DebugOutput.INSTANCE.OutputDebugStringW(line)
        } catch (ex: Exception) {
            System.err.println(format("OutputDebugString failed ${ex.javaClass.simpleName}: ${ex.message}"))
            System.err.flush()
        }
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
