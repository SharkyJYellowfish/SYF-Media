/**
 * Default state of [StartupProfiler] when this test process has not opted in.
 */
package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertFalse
import org.junit.Test

/** [StartupProfiler.enabled] with no profile property set by the test. */
class StartupProfilerTest {
    /**
     * Profiling is off in a process that has not set the property or the environment variable.
     * A developer environment that has already opted in will fail this assertion.
     */
    @Test
    fun detailedJfrIsOffByDefault() {
        assertFalse(StartupProfiler.enabled())
    }
}
