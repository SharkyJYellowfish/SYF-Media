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
    private val started = AtomicBoolean(false)
    private val nativeReady = AtomicBoolean(false)

    fun nativeReady(): Boolean = nativeReady.get()

    fun start() {
        if (!started.compareAndSet(false, true)) {
            return
        }
        Thread({
            DesktopTrace.span("startup warmup") {
                warmNativeAndAwt()
                warmFonts()
                warmSkikoAndCompose()
            }
        }, "startup-warmup").apply {
            isDaemon = true
            start()
        }
    }

    fun ensureNativeAndAwt() {
        warmNativeAndAwt()
    }

    @Synchronized
    private fun warmNativeAndAwt() {
        if (nativeReady.get()) {
            return
        }
        DesktopTrace.event("before native library initialization")
        DesktopTrace.progress("native-initializing")
        User32.INSTANCE.hashCode()
        DesktopTrace.event("after native library initialization")
        DesktopTrace.progress("native-ready")
        DesktopTrace.event("before AWT initialization")
        Toolkit.getDefaultToolkit()
        DesktopTrace.event("after AWT initialization")
        nativeReady.set(true)
    }

    private fun warmFonts() {
        DesktopTrace.span("font manager warmup") {
            Font(Font.DIALOG, Font.PLAIN, 12).getFamily()
        }
    }

    private fun warmSkikoAndCompose() {
        DesktopTrace.span("skiko compose warmup") {
            Class.forName("org.jetbrains.skiko.SkiaLayer")
            Class.forName("org.jetbrains.skiko.Library")
            Class.forName("androidx.compose.ui.awt.ComposePanel")
            Class.forName("com.screamingyellowfish.media.applet.desktop.WebRadioContentKt")
        }
    }
}
