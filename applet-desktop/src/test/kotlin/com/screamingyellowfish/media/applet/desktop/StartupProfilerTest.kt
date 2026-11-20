package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertFalse
import org.junit.Test

class StartupProfilerTest {
    @Test
    fun detailedJfrIsOffByDefault() {
        assertFalse(StartupProfiler.enabled())
    }
}
