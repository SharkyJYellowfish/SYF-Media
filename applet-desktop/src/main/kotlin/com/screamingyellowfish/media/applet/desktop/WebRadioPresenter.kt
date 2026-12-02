package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.screamingyellowfish.media.applet.desktop.playback.StationPlayback
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.StationCatalog
import javax.swing.SwingUtilities

/**
 * Compose-facing navigation over the shared engine instance.
 * Directory fetches go through [StationLoader]; this class publishes screens.
 * Station selection also starts [playback]. Leaving the detail screen does not
 * stop it.
 */
internal class WebRadioPresenter(
    private val engine: Engine,
    private val loader: StationLoader,
    internal val playback: StationPlayback = DesktopRuntime.playback,
) {
    var screen: AppScreen by mutableStateOf(engine.currentScreen())
        private set

    var stationSnapshot: StationCatalog.Snapshot by mutableStateOf(engine.stationCatalog.snapshot(""))
        private set

    val countryGridState = LazyGridState()
    private val stationListStates = mutableMapOf<String, LazyListState>()

    init {
        engine.stationCatalog.addListener {
            if (SwingUtilities.isEventDispatchThread()) {
                refreshStations()
            } else {
                SwingUtilities.invokeLater { refreshStations() }
            }
        }
        ensureBrowseRoot()
    }

    fun stationListState(countryCode: String): LazyListState {
        return stationListStates.getOrPut(countryCode) { LazyListState() }
    }

    fun select(itemId: String) {
        val result = engine.select(itemId)
        DesktopTrace.event("navigation select", "id=$itemId success=${result.success} ${result.message}")
        screen = result.screen
        val detail = result.screen as? AppScreen.StationDetail
        if (result.success && detail != null) {
            val station = engine.stationCatalog.station(detail.stationUuid)
            if (station == null) {
                playback.unavailable(detail.stationUuid)
            } else {
                playback.replace(station)
            }
        }
        maybeLoadStations()
        refreshStations()
    }

    /** Online radio Back. Hides the surface and leaves this JVM and its screen in place. */
    fun returnToSource() {
        DesktopTrace.event("navigation back", "target=wpf-source")
        DesktopRuntime.requestHide()
    }

    fun back() {
        val result = engine.back()
        DesktopTrace.event("navigation back", "success=${result.success}")
        screen = result.screen
        ensureBrowseRoot()
        refreshStations()
    }

    fun retryStations() {
        val list = screen as? AppScreen.StationList ?: return
        loader.request(list.countryCode, retry = true)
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
        maybeLoadStations()
    }

    private fun maybeLoadStations() {
        val list = screen as? AppScreen.StationList ?: return
        loader.request(list.countryCode)
    }

    private fun refreshStations() {
        val list = when (val current = screen) {
            is AppScreen.StationList -> current.countryCode
            is AppScreen.StationDetail -> current.countryCode
            else -> ""
        }
        if (list.isNotEmpty()) {
            stationSnapshot = engine.stationCatalog.snapshot(list)
        }
    }
}
