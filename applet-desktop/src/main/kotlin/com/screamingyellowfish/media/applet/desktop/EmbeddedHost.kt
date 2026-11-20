package com.screamingyellowfish.media.applet.desktop

import com.sun.jna.platform.win32.User32
import java.awt.BorderLayout
import java.awt.Dimension
import java.awt.Toolkit
import javax.swing.JFrame
import javax.swing.WindowConstants

/**
 * Long-lived Compose surface. Direct3D into a foreign WS_CHILD does not paint;
 * skiko SOFTWARE is set before AWT starts. The same AppletView is reused so
 * browse navigation survives hide/show. Parenting happens on embed, not at process start.
 *
 * The peer is realized with addNotify so SetParent can run before a top-level
 * show. setVisible(true) on an unrealized JFrame with ComposePanel waits for
 * first layout on the EDT and was the work between content assignment and parenting.
 */
internal object EmbeddedHost {
    private var view: AppletView? = null
    private var frame: JFrame? = null
    private var childHwnd: Long = 0
    private var parentHwnd: Long = 0
    private var nativeReady = false

    fun ensureEmbedded(parent: Long): Long {
        ensureNativeAndAwt()
        val parentSize = NativeWindows.clientSize(parent)
        DesktopTrace.event(
            "AWT UI creation",
            "parent=$parent client=${parentSize.width}x${parentSize.height}",
        )
        if (parentSize.width < 32 || parentSize.height < 32) {
            throw IllegalStateException(
                "Host container is ${parentSize.width}x${parentSize.height}; refusing to embed a degenerate surface.",
            )
        }

        if (frame == null) {
            DesktopTrace.event("before ComposePanel creation")
            val created = DesktopTrace.span("AppletView construction") {
                AppletView()
            }
            view = created
            val panel = created.component
            DesktopTrace.event("after ComposePanel creation and content assignment")
            panel.preferredSize = Dimension(parentSize.width, parentSize.height)
            panel.size = Dimension(parentSize.width, parentSize.height)

            val window = DesktopTrace.span("JFrame construction") {
                JFrame().apply {
                    isUndecorated = true
                    isResizable = false
                    defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
                    focusableWindowState = true
                    isFocusable = true
                    layout = BorderLayout()
                }
            }
            DesktopTrace.span("JFrame add ComposePanel") {
                window.contentPane.add(panel, BorderLayout.CENTER)
                window.size = Dimension(parentSize.width, parentSize.height)
            }
            DesktopTrace.span("JFrame addNotify") {
                window.addNotify()
            }
            frame = window
            childHwnd = DesktopTrace.span("hwndOf") {
                NativeWindows.hwndOf(window)
            }
        }

        val window = frame ?: throw IllegalStateException("Compose frame was not created.")
        val panel = view?.component ?: throw IllegalStateException("Compose panel was not created.")
        DesktopTrace.span("describe before-parent") {
            DesktopTrace.event(NativeWindows.describe("before-parent", childHwnd))
        }
        DesktopTrace.event("before parenting", "child=$childHwnd parent=$parent")
        DesktopTrace.span("attachAsChild") {
            NativeWindows.attachAsChild(childHwnd, parent)
        }
        DesktopTrace.span("fitToParent") {
            NativeWindows.fitToParent(childHwnd, parent)
        }
        val fitted = NativeWindows.clientSize(parent)
        DesktopTrace.span("AWT size after parent") {
            window.size = Dimension(fitted.width, fitted.height)
            panel.size = Dimension(fitted.width, fitted.height)
            window.isVisible = true
            window.validate()
            panel.revalidate()
            panel.repaint()
            NativeWindows.setVisible(childHwnd, true)
        }
        parentHwnd = parent
        DesktopTrace.event("after parenting", NativeWindows.describe("after-parent", childHwnd))
        DesktopTrace.event(
            "compose layout",
            "panel=${panel.width}x${panel.height} frame=${window.width}x${window.height}",
        )

        val pid = ProcessHandle.current().pid()
        val owner = NativeWindows.processIdOf(childHwnd)
        if (owner.toLong() != pid) {
            throw IllegalStateException("Applet HWND $childHwnd belongs to pid $owner, not $pid.")
        }
        if (fitted.width < 32 || panel.width < 32) {
            throw IllegalStateException(
                "Compose surface is ${panel.width}x${panel.height} in a ${fitted.width}x${fitted.height} parent.",
            )
        }
        DesktopTrace.event("ready handshake sent", "child=$childHwnd parent=$parent pid=$pid")
        println("applet-desktop: ready child=$childHwnd parent=$parent pid=$pid")
        System.out.flush()
        return childHwnd
    }

    fun hide() {
        NativeWindows.setVisible(childHwnd, false)
        frame?.isVisible = false
    }

    fun show() {
        val window = frame ?: return
        window.isVisible = true
        NativeWindows.setVisible(childHwnd, true)
        if (parentHwnd != 0L) {
            NativeWindows.fitToParent(childHwnd, parentHwnd)
        }
        view?.component?.repaint()
    }

    fun shutdown() {
        DesktopTrace.event("EmbeddedHost shutdown")
        try {
            frame?.dispose()
        } catch (ex: Exception) {
            DesktopTrace.exception("frame dispose", ex)
        }
        frame = null
        view = null
        childHwnd = 0
        parentHwnd = 0
    }

    private fun ensureNativeAndAwt() {
        if (nativeReady) {
            return
        }
        DesktopTrace.event("before native library initialization")
        User32.INSTANCE.hashCode()
        DesktopTrace.event("after native library initialization")
        DesktopTrace.event("before AWT initialization")
        Toolkit.getDefaultToolkit()
        DesktopTrace.event("after AWT initialization")
        nativeReady = true
    }
}
