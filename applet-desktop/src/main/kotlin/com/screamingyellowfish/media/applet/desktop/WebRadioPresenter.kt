package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import com.screamingyellowfish.media.applet.desktop.playback.RetryTicket
import com.screamingyellowfish.media.applet.desktop.playback.RetryTiming
import com.screamingyellowfish.media.applet.desktop.playback.StationPlayback
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.StationCatalog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/** Quiet time on the station list before it returns to the playing station. */
internal const val STATION_LIST_IDLE_MS = 20_000L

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
    private val listIdle: RetryTiming = ListIdleTiming(),
) {
    var screen: AppScreen by mutableStateOf(engine.currentScreen())
        private set

    var stationSnapshot: StationCatalog.Snapshot by mutableStateOf(engine.stationCatalog.snapshot(""))
        private set

    val countryGridState = LazyGridState()
    private val stationListStates = mutableMapOf<String, LazyListState>()
    private var listGestureDepth = 0
    private var listIdleArmed = false
    private var listIdleTicket: RetryTicket? = null

    init {
        playback.observeStatus { syncListIdle() }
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
        val detail = result.screen as? AppScreen.StationDetail
        val resumed = result.success &&
            detail != null &&
            playback.status is PlaybackStatus.Playing &&
            playback.stationId == detail.stationUuid
        DesktopTrace.event(
            "navigation select",
            "id=$itemId success=${result.success} resumed=$resumed ${result.message}",
        )
        screen = result.screen
        if (result.success && detail != null && !resumed) {
            val station = engine.stationCatalog.station(detail.stationUuid)
            if (station == null) {
                playback.unavailable(detail.stationUuid)
            } else {
                playback.replace(station)
            }
        }
        maybeLoadStations()
        refreshStations()
        syncListIdle()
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
        syncListIdle()
    }

    fun retryConnection() {
        playback.retryTimedOutConnection()
    }

    /** The station list that opened the current detail screen. Playback keeps running. */
    fun showOriginatingList() {
        val result = engine.showStationList()
        DesktopTrace.event("navigation list", "success=${result.success}")
        screen = result.screen
        refreshStations()
        syncListIdle()
    }

    /**
     * A press, drag, scroll, or key navigation is in progress on the station list.
     * The idle return waits until [endStationListGesture].
     */
    fun beginStationListGesture() {
        listGestureDepth += 1
        cancelListIdle()
    }

    /** The gesture finished. A playing list starts a new quiet interval. */
    fun endStationListGesture() {
        if (listGestureDepth > 0) {
            listGestureDepth -= 1
        }
        if (listGestureDepth == 0 && listReturnEligible()) {
            armListIdle()
        }
    }

    fun previousStation() {
        skipStation(-1)
    }

    fun nextStation() {
        skipStation(1)
    }

    fun toggleMute() {
        playback.toggleMute()
    }

    fun setVolume(level: Int) {
        playback.setVolume(level)
    }

    private fun skipStation(delta: Int) {
        val detail = screen as? AppScreen.StationDetail ?: return
        val stations = engine.stationCatalog.snapshot(detail.countryCode).stations
        if (stations.isEmpty()) {
            return
        }
        val index = stations.indexOfFirst { it.uuid == detail.stationUuid }
        if (index < 0) {
            return
        }
        val station = stations[(index + delta).mod(stations.size)]
        val result = engine.replaceStation(station.uuid)
        if (!result.success) {
            return
        }
        screen = result.screen
        refreshStations()
        playback.replace(station)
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
        syncListIdle()
    }

    private fun listReturnEligible(): Boolean {
        return screen is AppScreen.StationList &&
            playback.status is PlaybackStatus.Playing &&
            playback.stationId.isNotEmpty() &&
            listGestureDepth == 0
    }

    /** Arm when the list is showing a playing station. Leave the current wait alone otherwise. */
    private fun syncListIdle() {
        if (!listReturnEligible()) {
            cancelListIdle()
            return
        }
        if (!listIdleArmed) {
            armListIdle()
        }
    }

    private fun armListIdle() {
        cancelListIdle()
        listIdleArmed = true
        listIdleTicket = listIdle.schedule(STATION_LIST_IDLE_MS) {
            listIdleArmed = false
            listIdleTicket = null
            returnFromListIdle()
        }
    }

    private fun cancelListIdle() {
        listIdleTicket?.cancel()
        listIdleTicket = null
        listIdleArmed = false
    }

    private fun returnFromListIdle() {
        if (!listReturnEligible()) {
            return
        }
        val uuid = playback.stationId
        val result = engine.showStationFromList(uuid)
        if (!result.success) {
            return
        }
        DesktopTrace.event("navigation list-idle", "station=$uuid")
        screen = result.screen
        refreshStations()
        syncListIdle()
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

/** Posts the station-list idle return to the Swing thread that owns Compose state. */
private class ListIdleTiming : RetryTiming {
    private val scheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "station-list-idle").apply { isDaemon = true }
        }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        val future = scheduler.schedule({
            if (SwingUtilities.isEventDispatchThread()) {
                task()
            } else {
                SwingUtilities.invokeLater(task)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
        return RetryTicket { future.cancel(false) }
    }
}
