/**
 * Checks that [DesktopTrace.start] returns without waiting on a host sink.
 */
package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertTrue
import org.junit.Test

/** Timing bound for [DesktopTrace.start] and one following event. */
class DesktopTraceLifecycleTest {
    /**
     * [DesktopTrace.start] plus one event returns in under 400 ms, then [DesktopTrace.shutdown] is called.
     * The test does not install an OutputDebugString listener. The limit is this test's own bound.
     */
    @Test
    fun startReturnsWithoutWaitingForOdsSink() {
        val started = System.nanoTime()
        DesktopTrace.start("test-session", 1)
        DesktopTrace.event("lifecycle probe")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        DesktopTrace.shutdown()
        // 400 ms is the test's ceiling. The body itself does not wait on the host.
        assertTrue(
            "DesktopTrace.start blocked the caller for ${elapsedMs}ms; ODS must not gate startup",
            elapsedMs < 400,
        )
    }
}
