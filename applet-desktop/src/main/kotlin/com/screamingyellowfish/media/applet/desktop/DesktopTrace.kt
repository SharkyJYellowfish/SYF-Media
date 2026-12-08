/**
 * Stderr trace for the desktop applet.
 * Lines are written as the caller supplies them. This file does not redact.
 */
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
    /** Timestamp prefix for [format]. Local date-time, millisecond precision. */
    private val timestamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")

    /** Set after the first [onFirstDraw] event. [start] and [shutdown] do not clear it. */
    private val firstDrawLogged = AtomicBoolean(false)

    /** Set after the first [onFirstStationRows] event. [start] and [shutdown] do not clear it. */
    private val firstStationRowsLogged = AtomicBoolean(false)

    /** [System.nanoTime] origin from [start], or 0 before the first start. */
    private var startNs = 0L

    /** Attempt stored by [start]. Printed on every [format] line. */
    private var attemptId = 0

    /** Session stored by [start]. A blank session is stored as `"0"`. */
    private var sessionId = "0"

    /**
     * Stopwatch origin. The line is flushed to stderr. The call returns when the
     * pipe accepts it, so a host that stops reading can delay this thread.
     *
     * @param session session id printed on later lines. Blank becomes `"0"`.
     * @param attempt attempt id printed on later lines.
     */
    fun start(session: String, attempt: Int) {
        sessionId = session.ifBlank { "0" }
        attemptId = attempt
        startNs = System.nanoTime()
        if (startupTraceLevel <= 0) {
            return
        }
        val pid = ProcessHandle.current().pid()
        emit("main entered pid=$pid tracePipeline=stderr-host")
    }

    /**
     * Milliseconds since [start].
     *
     * @return 0 when [start] has not run. After [start], the elapsed time from that call. A later [start] replaces the origin.
     */
    fun elapsedMs(): Long {
        if (startNs == 0L) {
            return 0L
        }
        return (System.nanoTime() - startNs) / 1_000_000L
    }

    /**
     * Session id stored by [start].
     *
     * @return the stored session, or `"0"` before [start].
     */
    fun sessionId(): String = sessionId

    /**
     * Writes a start line, runs [block], then writes an end line with `spanMs`.
     * The end line is written from `finally`, including when [block] throws. The exception still propagates.
     *
     * @param name span name. The lines are `"$name start"` and `"$name end"`.
     * @param extra text appended to both lines. Empty adds nothing.
     * @param trace false runs [block] and writes neither line. Startup spans pass [startupTraceLevel].
     * @param block work to time.
     * @return the result of [block].
     */
    inline fun <T> span(name: String, extra: String = "", trace: Boolean = true, block: () -> T): T {
        if (!trace) {
            return block()
        }
        val t0 = System.nanoTime()
        event("$name start", extra)
        try {
            return block()
        } finally {
            val spanMs = (System.nanoTime() - t0) / 1_000_000L
            event("$name end", "spanMs=$spanMs${if (extra.isEmpty()) "" else " $extra"}")
        }
    }

    /**
     * Writes a short stage line to stderr and flushes it.
     * The line is `applet-desktop: progress stage=...`, without the [format] timestamp prefix.
     *
     * @param stage stage token printed after `stage=`.
     */
    fun progress(stage: String) {
        System.err.println("applet-desktop: progress stage=$stage")
        System.err.flush()
    }

    /**
     * Writes [name] and, when [extra] is not empty, a space plus [extra].
     * The text is not redacted here.
     *
     * @param name event name.
     * @param extra detail appended after a space. Empty omits the space and the detail.
     */
    fun event(name: String, extra: String = "") {
        val detail = if (extra.isEmpty()) "" else " $extra"
        emit(name + detail)
    }

    /**
     * Writes a Win32 call result together with [Kernel32.GetLastError] on this thread.
     * Call this immediately after the Win32 call. The last-error value is thread-local and is not cleared here.
     *
     * @param name event name, usually the Win32 function.
     * @param ok value the caller treats as success.
     * @param extra further detail. Empty omits it.
     */
    inline fun win32(name: String, ok: Boolean, extra: () -> String = { "" }) {
        // ShowWindow's Boolean is the previous visibility, not a failure.
        val failure = !ok && name != "ShowWindow"
        if (!failure && startupTraceLevel <= 0) {
            return
        }
        val error = Kernel32.INSTANCE.GetLastError()
        val detail = extra()
        event(name, "ok=$ok lastError=$error${if (detail.isEmpty()) "" else " $detail"}")
    }

    /**
     * Writes the exception class, message, and stack trace.
     * The message is included as [Throwable.message] reports it. It is not redacted.
     *
     * @param name event name.
     * @param ex exception to record.
     */
    fun exception(name: String, ex: Throwable) {
        event(name, ex::class.simpleName + ": " + ex.message + "\n" + ex.stackTraceToString().trim())
    }

    /**
     * Writes `first Compose draw completed` once.
     * Does nothing when [start] has not run, or when this event was already written. The flag stays set across [start] and [shutdown].
     */
    fun onFirstDraw() {
        if (startupTraceLevel <= 0) {
            return
        }
        if (startNs == 0L || !firstDrawLogged.compareAndSet(false, true)) {
            return
        }
        event("first Compose draw completed")
    }

    /**
     * Writes `first station rows drawn` once, with the country and count from this call.
     * Later calls are ignored, including calls for another country. The flag stays set across [start] and [shutdown].
     *
     * @param countryCode country printed as `country=`.
     * @param count row count printed as `count=`.
     */
    fun onFirstStationRows(countryCode: String, count: Int) {
        if (startupTraceLevel <= 0) {
            return
        }
        if (!firstStationRowsLogged.compareAndSet(false, true)) {
            return
        }
        event("first station rows drawn", "country=$countryCode count=$count")
    }

    /** No-op. Present so callers can mark process end without a second sink to close. */
    fun shutdown() {
    }

    /**
     * Writes one formatted line to stderr and flushes it.
     * The message is copied through as given.
     *
     * @param message text after the [format] prefix.
     */
    private fun emit(message: String) {
        // The text is copied through as the caller passed it. This object does not redact.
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

    /**
     * Builds the prefixed trace line.
     *
     * @param message caller text, already including any extra detail.
     * @return one line with timestamp, pid, thread id, session, attempt, and elapsed milliseconds.
     */
    private fun format(message: String): String {
        // Thread.id is deprecated. The trace still prints that id.
        @Suppress("DEPRECATION")
        val threadId = Thread.currentThread().id
        val pid = ProcessHandle.current().pid()
        return "${timestamp.format(LocalDateTime.now())} applet-desktop pid=$pid tid=$threadId " +
            "session=$sessionId attempt=$attemptId elapsedMs=${elapsedMs()} $message"
    }
}
