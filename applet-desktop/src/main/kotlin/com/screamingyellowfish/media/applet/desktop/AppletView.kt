/**
 * Swing panel that hosts the Web Radio Compose tree.
 * The presenter created here keeps navigation while the panel is hidden and shown.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.ui.awt.ComposePanel
import com.screamingyellowfish.media.engine.Engine
import javax.swing.JComponent

/**
 * Swing-facing host for the Web Radio Compose screens.
 * Kotlin owns the view, controls, input, and browse state. HWND parenting
 * lives in NativeWindows. The presenter keeps navigation across hide/show.
 *
 * @param engine shared engine used for navigation and the station catalog. Defaults to [DesktopRuntime.engine].
 */
class AppletView(engine: Engine = DesktopRuntime.engine) {
    /** Navigation and playback state for this panel. Lives as long as the view does. */
    private val presenter = WebRadioPresenter(engine, DesktopRuntime.stationLoader)

    /** Swing component the embedder adds. Its Compose content is [WebRadioApp]. */
    val component: JComponent = ComposePanel().apply {
        setContent {
            WebRadioApp(presenter)
        }
    }
}
