/**
 * One-time library work overlapped with idle time before the Web Radio embed.
 * The daemon thread does not create the HWND. `addNotify` still runs on the EDT.
 */
package com.screamingyellowfish.media.applet.desktop

import com.sun.jna.platform.win32.User32
import java.awt.Font
import java.awt.Toolkit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * After protocol listening, overlap JRE font registration, JNA User32, and
 * Skiko/Compose class+native load with idle time before Web Radio embed.
 * addNotify still creates the HWND on the EDT; this only pays one-time
 * library work that JFR showed happening there on first peer realization.
 */
internal object StartupWarmup {
    /** Set when [start] has launched the daemon. A second [start] returns. */
    private val started = AtomicBoolean(false)

    /** Set at the end of a successful [warmNativeAndAwt]. A thrown init leaves it false. */
    private val nativeReady = AtomicBoolean(false)

    /**
     * Whether [warmNativeAndAwt] has finished.
     *
     * @return the flag. False while warmup has not finished, including while it is still running.
     */
    fun nativeReady(): Boolean = nativeReady.get()

    /**
     * Starts the `startup-warmup` daemon once.
     * The thread runs native, font, and class warmup inside one [DesktopTrace.span]. A second call returns.
     */
    fun start() {
        if (!started.compareAndSet(false, true)) {
            return
        }
        Thread({
            DesktopTrace.span("startup warmup", trace = startupTraceLevel > 0) {
                warmNativeAndAwt()
                warmFonts()
                warmSkikoAndCompose()
            }
        }, "startup-warmup").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Runs [warmNativeAndAwt] on the caller.
     * Shares the same lock as the daemon thread.
     */
    fun ensureNativeAndAwt() {
        warmNativeAndAwt()
    }

    /**
     * Loads User32 through JNA and touches the default AWT toolkit.
     * The ready flag is set only after both calls. A failure leaves it false, so a later call can try again.
     */
    @Synchronized
    private fun warmNativeAndAwt() {
        if (nativeReady.get()) {
            return
        }
        traceStartup("before native library initialization")
        DesktopTrace.progress("native-initializing")
        // Using the JNA singleton is what loads User32. The hash code itself is discarded.
        User32.INSTANCE.hashCode()
        traceStartup("after native library initialization")
        DesktopTrace.progress("native-ready")
        traceStartup("before AWT initialization")
        Toolkit.getDefaultToolkit()
        traceStartup("after AWT initialization")
        nativeReady.set(true)
    }

    /**
     * Asks the JRE font manager for the family of a dialog font.
     * Wrapped in a [DesktopTrace.span]. Exceptions from the font manager propagate on the warmup thread.
     */
    private fun warmFonts() {
        DesktopTrace.span("font manager warmup", trace = startupTraceLevel > 0) {
            Font(Font.DIALOG, Font.PLAIN, 12).getFamily()
        }
    }

    /**
     * Loads the Skiko and Compose classes the embed path uses, by name.
     * This does not construct a [androidx.compose.ui.awt.ComposePanel] and does not create a window.
     * A missing class throws from the warmup thread.
     */
    private fun warmSkikoAndCompose() {
        DesktopTrace.span("skiko compose warmup", trace = startupTraceLevel > 0) {
            Class.forName("org.jetbrains.skiko.SkiaLayer")
            Class.forName("org.jetbrains.skiko.Library")
            Class.forName("androidx.compose.ui.awt.ComposePanel")
            Class.forName("com.screamingyellowfish.media.applet.desktop.WebRadioContentKt")
        }
    }
}
