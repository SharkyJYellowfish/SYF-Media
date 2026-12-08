/**
 * Quiet-output gates. Routine diagnostics stay off at the default of 0.
 * Protocol progress lines and terminal directory failures still come through.
 */
package com.screamingyellowfish.media.applet.desktop

import com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.StationCatalog
import com.screamingyellowfish.media.engine.StationDirectory as EngineStationDirectory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets

/**
 * Defaults, suppressed suppliers, restored categories, protocol progress, and a terminal directory failure.
 */
class QuietOutputTest {
    /**
     * Every routine control, including artwork and logos, starts at 0.
     *
     * @throws AssertionError when a control is already enabled.
     */
    @Test
    fun traceControlsDefaultToOff() {
        assertEquals(0, startupTraceLevel)
        assertEquals(0, navigationTraceLevel)
        assertEquals(0, directoryTraceLevel)
        assertEquals(0, playbackTraceLevel)
        assertEquals(0, avatarTraceLevel)
        assertEquals(0, logoTraceLevel)
    }

    /**
     * A disabled startup supplier is not called, and raising the control emits that same line.
     *
     * @throws AssertionError when the supplier runs while the control is 0, or the enabled line is missing.
     */
    @Test
    fun startupSupplierIsSkippedUntilTheControlIsOn() {
        val previous = startupTraceLevel
        startupTraceLevel = 0
        try {
            var evaluated = false
            traceStartup("quiet-startup-off") {
                evaluated = true
                "built"
            }
            assertFalse(evaluated)
            startupTraceLevel = 1
            val text = captureErr {
                traceStartup("quiet-startup-on") { "marker=quiet-startup" }
            }
            assertTrue(text.contains("quiet-startup-on"))
            assertTrue(text.contains("marker=quiet-startup"))
        } finally {
            startupTraceLevel = previous
        }
    }

    /**
     * Playback and navigation suppliers stay unevaluated at 0. A failed navigation still emits.
     *
     * @throws AssertionError when a quiet supplier runs, or the failure line is missing.
     */
    @Test
    fun playbackAndNavigationStayQuietUntilEnabled() {
        val previousPlayback = playbackTraceLevel
        val previousNavigation = navigationTraceLevel
        playbackTraceLevel = 0
        navigationTraceLevel = 0
        try {
            var playbackBuilt = false
            tracePlayback("playback playing") {
                playbackBuilt = true
                "station=quiet"
            }
            assertFalse(playbackBuilt)
            var navigationBuilt = false
            traceNavigation("navigation select") {
                navigationBuilt = true
                "success=true"
            }
            assertFalse(navigationBuilt)
            val failed = captureErr {
                traceNavigation("navigation select", failed = true) { "success=false" }
            }
            assertTrue(failed.contains("navigation select"))
            assertTrue(failed.contains("success=false"))
            playbackTraceLevel = 1
            val restored = captureErr {
                tracePlayback("playback playing") { "station=restored" }
            }
            assertTrue(restored.contains("playback playing"))
            assertTrue(restored.contains("station=restored"))
        } finally {
            playbackTraceLevel = previousPlayback
            navigationTraceLevel = previousNavigation
        }
    }

    /**
     * [DesktopTrace.progress] still prints when startup tracing is off, and [DesktopTrace.start] does not.
     * The session id is still stored for later lines.
     *
     * @throws AssertionError when the progress line is missing, or `main entered` is printed.
     */
    @Test
    fun progressStaysAvailableWhileTheStartupEchoIsQuiet() {
        val previous = startupTraceLevel
        startupTraceLevel = 0
        try {
            val progress = captureErr { DesktopTrace.progress("quiet-progress-probe") }
            assertTrue(progress.contains("applet-desktop: progress stage=quiet-progress-probe"))
            val started = captureErr { DesktopTrace.start("quiet-session", 4) }
            assertFalse(started.contains("main entered"))
            assertEquals("quiet-session", DesktopTrace.sessionId())
            val failure = captureErr { DesktopTrace.event("playback failed", "type=quiet-probe") }
            assertTrue(failure.contains("playback failed"))
            assertTrue(failure.contains("type=quiet-probe"))
        } finally {
            startupTraceLevel = previous
        }
    }

    /**
     * A directory reset does not call its sink at level 0. The same reset does when the control is 1.
     * A thrown fetch still delivers `directory terminal failure` while batch-start stays quiet.
     *
     * @throws AssertionError when a quiet sink runs, the enabled line is missing, or the terminal line is missing.
     */
    @Test
    fun directoryRoutineIsQuietAndTerminalFailureRemains() {
        val previous = directoryTraceLevel
        directoryTraceLevel = 0
        try {
            val quiet = mutableListOf<String>()
            RadioBrowserDirectory(trace = { name, _ -> quiet += name }).prepareFreshAttempt()
            assertTrue(quiet.isEmpty())
            directoryTraceLevel = 1
            val enabled = mutableListOf<String>()
            RadioBrowserDirectory(trace = { name, _ -> enabled += name }).prepareFreshAttempt()
            assertTrue(enabled.contains("directory failure state reset"))
            directoryTraceLevel = 0
            val traces = mutableListOf<String>()
            val loader = StationLoader(
                catalog = StationCatalog(),
                directory = object : EngineStationDirectory {
                    override fun fetchPage(
                        countryCode: String,
                        offset: Int,
                        limit: Int,
                        cancelled: () -> Boolean,
                    ) = throw UnknownHostException("quiet.example")
                },
                trace = { name, _ -> synchronized(traces) { traces += name } },
                onUi = { it.run() },
            )
            loader.request("US")
            val deadline = System.nanoTime() + 2_000_000_000L
            while (System.nanoTime() < deadline && synchronized(traces) { "directory terminal failure" !in traces }) {
                Thread.sleep(10)
            }
            val seen = synchronized(traces) { traces.toList() }
            assertTrue(seen.contains("directory terminal failure"))
            assertFalse(seen.contains("directory batch start"))
        } finally {
            directoryTraceLevel = previous
        }
    }

    private fun captureErr(block: () -> Unit): String {
        val buffer = ByteArrayOutputStream()
        val previous = System.err
        System.setErr(PrintStream(buffer, true, StandardCharsets.UTF_8))
        try {
            block()
        } finally {
            System.setErr(previous)
        }
        return buffer.toString(StandardCharsets.UTF_8)
    }
}
