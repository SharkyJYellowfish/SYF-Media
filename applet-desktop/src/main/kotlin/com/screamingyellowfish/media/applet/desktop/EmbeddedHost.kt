package com.screamingyellowfish.media.applet.desktop

import java.awt.BorderLayout
import java.awt.Dimension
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
    /** Compose content. Null until the first successful embed creates it. Reused after hide. */
    private var view: AppletView? = null

    /** Undecorated child frame. Null until the first embed. Disposed on [shutdown]. */
    private var frame: JFrame? = null

    /** HWND of [frame]. Zero before creation and after [shutdown]. */
    private var childHwnd: Long = 0

    /** Last parent passed to [ensureEmbedded]. Zero before the first embed and after [shutdown]. */
    private var parentHwnd: Long = 0

    /**
     * Creates the Compose child on first call and parents it under [parent].
     * Later calls reuse the same frame and reparent it. Must run on the EDT.
     * Refuses a parent whose client area is under 32 pixels on either axis.
     * After parenting, checks that the child HWND belongs to this process and
     * that the panel is at least 32 pixels wide. The ready line is printed here,
     * on the EDT, with [println] and [System.out.flush], and without
     * `synchronized(System.out)`. The normal caller is [DesktopRuntime.embed],
     * which is waiting in [DesktopRuntime.invokeUi]. That wait ends only after
     * this method returns, and the protocol thread writes the embed JSON after
     * that. The ready line therefore precedes that request's JSON response by
     * call order, not because this method holds the stdout lock.
     * [DesktopRuntime.requestHide] is a different stdout writer. It locks
     * [System.out] and can print `applet-desktop: request-hide` after this line
     * and before the embed JSON if it runs in that gap. It cannot run on the EDT
     * during this method, because the EDT is inside this method.
     * [DesktopTrace] writes stderr, not this stream.
     *
     * @param parent Host container HWND.
     * @return The child HWND now parented under [parent].
     * @throws IllegalStateException when the parent or the resulting surface is degenerate, or the HWND owner is wrong.
     */
    fun ensureEmbedded(parent: Long): Long {
        StartupWarmup.ensureNativeAndAwt()
        val parentSize = NativeWindows.clientSize(parent)
        traceStartup("AWT UI creation") { "parent=$parent client=${parentSize.width}x${parentSize.height}" }
        if (parentSize.width < 32 || parentSize.height < 32) {
            throw IllegalStateException(
                "Host container is ${parentSize.width}x${parentSize.height}; refusing to embed a degenerate surface.",
            )
        }

        // Create the frame once. addNotify realizes the peer so SetParent can run before a top-level show.
        if (frame == null) {
            traceStartup("before ComposePanel creation")
            val created = DesktopTrace.span("AppletView construction", trace = startupTraceLevel > 0) {
                AppletView()
            }
            view = created
            val panel = created.component
            traceStartup("after ComposePanel creation and content assignment")
            panel.preferredSize = Dimension(parentSize.width, parentSize.height)
            panel.size = Dimension(parentSize.width, parentSize.height)

            val window = DesktopTrace.span("JFrame construction", trace = startupTraceLevel > 0) {
                JFrame().apply {
                    isUndecorated = true
                    isResizable = false
                    defaultCloseOperation = WindowConstants.DO_NOTHING_ON_CLOSE
                    focusableWindowState = true
                    isFocusable = true
                    layout = BorderLayout()
                }
            }
            DesktopTrace.span("JFrame add ComposePanel", trace = startupTraceLevel > 0) {
                window.contentPane.add(panel, BorderLayout.CENTER)
                window.size = Dimension(parentSize.width, parentSize.height)
            }
            DesktopTrace.span("JFrame addNotify", trace = startupTraceLevel > 0) {
                window.addNotify()
            }
            StartupProfiler.finishAsync()
            frame = window
            childHwnd = DesktopTrace.span("hwndOf", trace = startupTraceLevel > 0) {
                NativeWindows.hwndOf(window)
            }
        }

        val window = frame ?: throw IllegalStateException("Compose frame was not created.")
        val panel = view?.component ?: throw IllegalStateException("Compose panel was not created.")
        if (startupTraceLevel > 0) {
            DesktopTrace.span("describe before-parent") {
                DesktopTrace.event(NativeWindows.describe("before-parent", childHwnd))
            }
        }
        traceStartup("before parenting") { "child=$childHwnd parent=$parent" }
        DesktopTrace.span("attachAsChild", trace = startupTraceLevel > 0) {
            NativeWindows.attachAsChild(childHwnd, parent)
        }
        DesktopTrace.span("fitToParent", trace = startupTraceLevel > 0) {
            NativeWindows.fitToParent(childHwnd, parent)
        }
        val fitted = NativeWindows.clientSize(parent)
        DesktopTrace.span("AWT size after parent", trace = startupTraceLevel > 0) {
            window.size = Dimension(fitted.width, fitted.height)
            panel.size = Dimension(fitted.width, fitted.height)
            window.isVisible = true
            window.validate()
            panel.revalidate()
            panel.repaint()
            NativeWindows.setVisible(childHwnd, true)
        }
        parentHwnd = parent
        if (startupTraceLevel > 0) {
            DesktopTrace.event("after parenting", NativeWindows.describe("after-parent", childHwnd))
        }
        traceStartup("compose layout") { "panel=${panel.width}x${panel.height} frame=${window.width}x${window.height}" }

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
        traceStartup("ready handshake sent") { "child=$childHwnd parent=$parent pid=$pid" }
        println("applet-desktop: ready child=$childHwnd parent=$parent pid=$pid")
        System.out.flush()
        return childHwnd
    }

    /**
     * Hides the child without destroying it. Browse state in [view] stays.
     * A zero [childHwnd] is passed through to the native helper. Must run on the EDT.
     */
    fun hide() {
        NativeWindows.setVisible(childHwnd, false)
        frame?.isVisible = false
    }

    /**
     * Shows the existing child again and refits it to [parentHwnd] when one was stored.
     * Does nothing if [ensureEmbedded] has never created the frame. Must run on the EDT.
     */
    fun show() {
        val window = frame ?: return
        window.isVisible = true
        NativeWindows.setVisible(childHwnd, true)
        if (parentHwnd != 0L) {
            NativeWindows.fitToParent(childHwnd, parentHwnd)
        }
        view?.component?.repaint()
    }

    /**
     * Disposes the frame, drops the HWND fields, and closes the trace.
     * Called from the protocol thread after stdin closes, not from the EDT.
     * A dispose failure is traced and does not stop the rest of the cleanup.
     */
    fun shutdown() {
        traceStartup("EmbeddedHost shutdown")
        ProfileSession.finish()
        StartupProfiler.shutdown()
        try {
            frame?.dispose()
        } catch (ex: Exception) {
            DesktopTrace.exception("frame dispose", ex)
        }
        frame = null
        view = null
        childHwnd = 0
        parentHwnd = 0
        DesktopTrace.shutdown()
    }
}
