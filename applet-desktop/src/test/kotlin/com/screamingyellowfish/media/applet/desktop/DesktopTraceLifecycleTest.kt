package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertTrue
import org.junit.Test

class DesktopTraceLifecycleTest {
    @Test
    fun startReturnsWithoutWaitingForOdsSink() {
        val started = System.nanoTime()
        DesktopTrace.start("test-session", 1)
        DesktopTrace.event("lifecycle probe")
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        DesktopTrace.shutdown()
        assertTrue(
            "DesktopTrace.start blocked the caller for ${elapsedMs}ms; ODS must not gate startup",
            elapsedMs < 400,
        )
    }
}
