package com.screamingyellowfish.media.applet.desktop

import androidx.compose.ui.awt.ComposePanel
import com.screamingyellowfish.media.engine.Engine
import javax.swing.JComponent

/**
 * Swing-facing host for the Web Radio Compose screens.
 * Kotlin owns the view, controls, input, and browse state. HWND parenting
 * lives in NativeWindows. The presenter keeps navigation across hide/show.
 */
class AppletView(engine: Engine = DesktopRuntime.engine) {
    private val presenter = WebRadioPresenter(engine, DesktopRuntime.stationLoader)
    val component: JComponent = ComposePanel().apply {
        setContent {
            WebRadioApp(presenter)
        }
    }
}
