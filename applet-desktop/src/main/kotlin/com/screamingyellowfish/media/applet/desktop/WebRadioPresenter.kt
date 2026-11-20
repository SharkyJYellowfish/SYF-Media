package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine

/**
 * Compose-facing navigation over the shared engine instance.
 * Engine owns directory behavior; this class only publishes the current screen.
 */
internal class WebRadioPresenter(private val engine: Engine) {
    var screen: AppScreen by mutableStateOf(engine.currentScreen())
        private set

    val countryGridState = LazyGridState()

    init {
        ensureBrowseRoot()
    }

    fun select(itemId: String) {
        val result = engine.select(itemId)
        DesktopTrace.event("navigation select", "id=$itemId success=${result.success} ${result.message}")
        screen = result.screen
    }

    fun back() {
        val result = engine.back()
        DesktopTrace.event("navigation back", "success=${result.success}")
        screen = result.screen
        ensureBrowseRoot()
    }

    fun ensureBrowseRoot() {
        val current = engine.currentScreen()
        if (current is AppScreen.Tiles && current.title == "Source") {
            val result = engine.select("web-radio")
            DesktopTrace.event("navigation select", "id=web-radio success=${result.success}")
            screen = result.screen
            return
        }
        screen = current
    }
}
