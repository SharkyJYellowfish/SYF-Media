/**
 * Compose navigation for Web Radio: screens, station snapshots, list-return centering, and the idle return.
 * Directory fetches go through [StationLoader]. Playback keeps running when the detail screen closes.
 */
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
import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationCatalog
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/** Quiet time on the station list before it returns to the playing station. Gestures cancel a wait that has not fired. */
internal const val STATION_LIST_IDLE_MS = 20_000L

/**
 * Compose-facing navigation over the shared engine instance.
 * Directory fetches go through [StationLoader]; this class publishes screens.
 * Station selection also starts [playback]. Leaving the detail screen does not
 * stop it.
 *
 * @param engine shared navigation and catalog.
 * @param loader directory fetch used when a station list is showing.
 * @param playback session for the selected station. Defaults to [DesktopRuntime.playback].
 * @param listIdle timer for the quiet return to the playing station. Defaults to a Swing-posted delay.
 */
internal class WebRadioPresenter(
    /** Shared navigation and catalog. */
    private val engine: Engine,
    /** Directory fetch used when a station list is showing. */
    private val loader: StationLoader,
    /** Session for the selected station. The screens read status, volume, and the playing station from it. */
    internal val playback: StationPlayback = DesktopRuntime.playback,
    /** Timer for the quiet return to the playing station. */
    private val listIdle: RetryTiming = ListIdleTiming(),
) {
    /** Screen last published from the engine. Compose reads this. */
    var screen: AppScreen by mutableStateOf(engine.currentScreen())
        private set

    /** Station rows for the list or detail country currently on screen. Other screens leave the previous snapshot. */
    var stationSnapshot: StationCatalog.Snapshot by mutableStateOf(engine.stationCatalog.snapshot(""))
        private set

    /** Countries-grid scroll position, kept for the life of this presenter. */
    val countryGridState = LazyGridState()

    /** One list scroll position per country code, created on first use. */
    private val stationListStates = mutableMapOf<String, LazyListState>()

    /**
     * Country whose list should center [listReturnUuid]. Empty when no return is pending.
     * Set by [showOriginatingList] and by [armPlayingCountryReturn]. The list-return center
     * takes precedence over the station list's initial digit position while this is set.
     */
    private var listReturnCountry by mutableStateOf("")

    /** Station the list should center. Empty when no return is pending. */
    private var listReturnUuid by mutableStateOf("")

    /** Nested presses, drags, scrolls, and key navigations. The idle return waits while this is positive. */
    private var listGestureDepth = 0

    /** True after the idle return is scheduled, until it fires or is cancelled. */
    private var listIdleArmed = false

    /** The scheduled idle return, or null when none is waiting. */
    private var listIdleTicket: RetryTicket? = null

    init {
        playback.observeStatus { syncListIdle() }
        engine.stationCatalog.addListener {
            // Catalog updates that arrive off the Swing thread are posted. Compose state is written on that thread.
            if (SwingUtilities.isEventDispatchThread()) {
                refreshStations()
            } else {
                SwingUtilities.invokeLater { refreshStations() }
            }
        }
        ensureBrowseRoot()
    }

    /**
     * Scroll state for [countryCode], created on first request and kept afterwards.
     *
     * @param countryCode catalog country key.
     * @return the list state for that country.
     */
    fun stationListState(countryCode: String): LazyListState {
        return stationListStates.getOrPut(countryCode) { LazyListState() }
    }

    /**
     * Navigates to [itemId] and publishes the resulting screen.
     * A station detail that is not already the playing station replaces playback. A missing catalog row is reported as unavailable.
     * An already-playing selection does not open the stream again.
     * Selecting a country does not start, stop, or replace playback. When the station that is
     * currently [PlaybackStatus.Playing] has [Station.countryCode] equal to that country, this
     * arms the same list-return center as [showOriginatingList]. That target takes precedence
     * over the list's initial digit position until the row is centered, the user navigates,
     * or [refreshStations] finds the completed directory does not contain the station.
     * Any previous list-return center is cleared before that decision.
     *
     * @param itemId engine selection id.
     */
    fun select(itemId: String) {
        clearListReturn()
        val result = engine.select(itemId)
        val detail = result.screen as? AppScreen.StationDetail
        // Already playing this station: keep the session instead of opening the stream again.
        val resumed = result.success &&
            detail != null &&
            playback.status is PlaybackStatus.Playing &&
            playback.stationId == detail.stationUuid
        traceNavigation("navigation select", failed = !result.success) {
            "id=$itemId success=${result.success} resumed=$resumed ${result.message}"
        }
        screen = result.screen
        ProfileSession.mark("screen", result.screen.javaClass.simpleName ?: "screen")
        if (result.success && detail != null && !resumed) {
            val station = engine.stationCatalog.station(detail.stationUuid)
            if (station == null) {
                playback.unavailable(detail.stationUuid)
            } else {
                playback.replace(station)
            }
        }
        armPlayingCountryReturn()
        maybeLoadStations()
        refreshStations()
        syncListIdle()
    }

    /**
     * Online radio Back. Hides the surface and leaves this JVM and its screen in place.
     */
    fun returnToSource() {
        traceNavigation("navigation back") { "target=wpf-source" }
        DesktopRuntime.requestHide()
    }

    /**
     * Engine back navigation. Clears a pending list-return center and reloads the browse root when the engine lands on Source.
     * When Now Playing returns to the station list of the station that is currently [PlaybackStatus.Playing],
     * this arms the same list-return center as [showOriginatingList]. That target takes precedence over the
     * initial digit position. A list with nothing [PlaybackStatus.Playing] keeps its normal position.
     * Playback is not started, stopped, or replaced.
     */
    fun back() {
        clearListReturn()
        val result = engine.back()
        traceNavigation("navigation back", failed = !result.success) { "success=${result.success}" }
        ProfileSession.mark("screen", "back")
        screen = result.screen
        armPlayingCountryReturn()
        ensureBrowseRoot()
        refreshStations()
        syncListIdle()
    }

    /**
     * Asks playback to retry a connection that timed out.
     */
    fun retryConnection() {
        playback.retryTimedOutConnection()
    }

    /**
     * The station list that opened the current detail screen. Playback keeps running.
     * When that detail has a station id, the list remembers it so later batches can center that row.
     * [select] and [back] use the same [listReturnCountry] and [listReturnUuid] when the playing
     * station's [Station.countryCode] is the list being opened. A user scroll, character arrow,
     * edge arrow, or list key clears it through [clearListReturn].
     */
    fun showOriginatingList() {
        val detail = screen as? AppScreen.StationDetail
        val result = engine.showStationList()
        // Remember the station so the list can center it once that row is loaded.
        if (result.success && detail != null && detail.stationUuid.isNotEmpty()) {
            listReturnCountry = detail.countryCode
            listReturnUuid = detail.stationUuid
        } else {
            clearListReturn()
        }
        traceNavigation("navigation list", failed = !result.success) { "success=${result.success}" }
        screen = result.screen
        ProfileSession.mark("screen", result.screen.javaClass.simpleName ?: "screen")
        refreshStations()
        syncListIdle()
    }

    /**
     * True while the list should keep the remembered station centered against later batches.
     * The remembered station is the one List… left, or the playing station whose origin country
     * was just opened. Later pages must not replace that center with the initial digit position.
     *
     * @param countryCode list being drawn.
     * @return true when this country is the remembered return and a station id is stored.
     */
    fun listReturnPending(countryCode: String): Boolean {
        return listReturnCountry == countryCode && listReturnUuid.isNotEmpty()
    }

    /**
     * Index of the station List is holding, once that row has been loaded.
     *
     * @param countryCode list being drawn.
     * @param stations rows loaded so far.
     * @return the row index, or null when no return is pending or the station is not in [stations] yet.
     */
    fun listReturnIndex(countryCode: String, stations: List<Station>): Int? {
        if (!listReturnPending(countryCode)) {
            return null
        }
        return stations.indexOfFirst { it.uuid == listReturnUuid }.takeIf { it >= 0 }
    }

    /**
     * The user moved the list. Later batches must not pull it back to the playing station.
     */
    fun clearListReturn() {
        listReturnCountry = ""
        listReturnUuid = ""
    }

    /**
     * A press, drag, scroll, or key navigation is in progress on the station list.
     * The idle return waits until [endStationListGesture].
     *
     * Nested calls increment a depth. Each one cancels a waiting idle return.
     */
    fun beginStationListGesture() {
        listGestureDepth += 1
        cancelListIdle()
    }

    /**
     * The gesture finished. A playing list starts a new quiet interval.
     * The interval is armed only when the matching [beginStationListGesture] calls have all finished and [listReturnEligible] is true.
     */
    fun endStationListGesture() {
        if (listGestureDepth > 0) {
            listGestureDepth -= 1
        }
        if (listGestureDepth == 0 && listReturnEligible()) {
            armListIdle()
        }
    }

    /**
     * Selects the previous station in the current country's loaded snapshot, wrapping from the first to the last.
     */
    fun previousStation() {
        skipStation(-1)
    }

    /**
     * Selects the next station in the current country's loaded snapshot, wrapping from the last to the first.
     */
    fun nextStation() {
        skipStation(1)
    }

    /**
     * Toggles playback mute.
     */
    fun toggleMute() {
        playback.toggleMute()
    }

    /**
     * Sets the playback volume.
     *
     * @param level volume passed to [StationPlayback.setVolume].
     */
    fun setVolume(level: Int) {
        playback.setVolume(level)
    }

    /**
     * Replaces the detail screen's station by [delta] rows in the loaded snapshot.
     * The index wraps with [Int.mod]. No-op when the screen is not a detail, the snapshot is empty, the current station is missing, or the engine rejects the replacement.
     *
     * @param delta row step. Callers pass -1 or 1.
     */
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

    /**
     * Asks [StationLoader] to fetch the current station list again.
     * No-op when the screen is not a station list.
     */
    fun retryStations() {
        val list = screen as? AppScreen.StationList ?: return
        loader.request(list.countryCode, retry = true)
    }

    /**
     * Publishes the engine's current screen.
     * A Source tile screen selects `web-radio` and returns. Any other screen is published, and a station list may start a fetch.
     */
    fun ensureBrowseRoot() {
        val current = engine.currentScreen()
        // A hosted start can still be on the Source tiles. Online radio opens Web Radio from there.
        if (current is AppScreen.Tiles && current.title == "Source") {
            val result = engine.select("web-radio")
            traceNavigation("navigation select", failed = !result.success) { "id=web-radio success=${result.success}" }
            screen = result.screen
            return
        }
        screen = current
        maybeLoadStations()
        syncListIdle()
    }

    /**
     * Whether the quiet return to the playing station may be armed.
     * Requires a station-list screen, a playing status, a non-empty playback station id, and no gesture in progress.
     *
     * @return true when those conditions hold.
     */
    private fun listReturnEligible(): Boolean {
        return screen is AppScreen.StationList &&
            playback.status is PlaybackStatus.Playing &&
            playback.stationId.isNotEmpty() &&
            listGestureDepth == 0
    }

    /**
     * Arm when the list is showing a playing station. Leave the current wait alone otherwise.
     * A screen that is no longer eligible cancels the wait instead of leaving it armed.
     */
    private fun syncListIdle() {
        if (!listReturnEligible()) {
            cancelListIdle()
            return
        }
        // An armed wait keeps its remaining time. Eligibility is what cancels it.
        if (!listIdleArmed) {
            armListIdle()
        }
    }

    /**
     * Cancels any current idle ticket and schedules a new one for [STATION_LIST_IDLE_MS].
     * The task clears the armed flag before it tries to open the playing station.
     */
    private fun armListIdle() {
        cancelListIdle()
        listIdleArmed = true
        listIdleTicket = listIdle.schedule(STATION_LIST_IDLE_MS) {
            listIdleArmed = false
            listIdleTicket = null
            returnFromListIdle()
        }
    }

    /**
     * Cancels the scheduled idle return and clears the armed flag.
     */
    private fun cancelListIdle() {
        listIdleTicket?.cancel()
        listIdleTicket = null
        listIdleArmed = false
    }

    /**
     * Opens the playing station from the list after the quiet interval.
     * No-op when the list is no longer eligible or the engine rejects the navigation. A success publishes that screen and rechecks the idle timer.
     */
    private fun returnFromListIdle() {
        if (!listReturnEligible()) {
            return
        }
        val uuid = playback.stationId
        val result = engine.showStationFromList(uuid)
        if (!result.success) {
            return
        }
        traceNavigation("navigation list-idle") { "station=$uuid" }
        screen = result.screen
        refreshStations()
        syncListIdle()
    }

    /**
     * Requests a directory page when the current screen is a station list.
     * No-op on any other screen.
     */
    private fun maybeLoadStations() {
        val list = screen as? AppScreen.StationList ?: return
        loader.request(list.countryCode)
    }

    /**
     * Copies the catalog snapshot for the station-list or station-detail country into [stationSnapshot].
     * Other screens leave the previous snapshot in place.
     * A station-list return whose directory is [StationCatalog.Status.Complete] and does not contain
     * [listReturnUuid] is released, so the list can use its normal initial position.
     * When the screen is a station list, the loaded rows are queued for logo retrieval.
     * Any other screen drops logo work that has not started.
     */
    private fun refreshStations() {
        val list = when (val current = screen) {
            is AppScreen.StationList -> current.countryCode
            is AppScreen.StationDetail -> current.countryCode
            else -> ""
        }
        if (list.isNotEmpty()) {
            stationSnapshot = engine.stationCatalog.snapshot(list)
            releaseUnresolvedListReturn()
        }
        syncStationLogos()
    }

    /**
     * Keep station-list logo retrieval on the list that is actually showing.
     *
     * A station list queues every station in the current snapshot, including rows that
     * are not on screen and rows that arrived in a later directory page. Leaving the
     * list, or opening a station, drops work that has not started. The loader ignores
     * a repeated snapshot for logos it has already finished or failed during this visit.
     */
    private fun syncStationLogos() {
        val list = screen as? AppScreen.StationList
        if (list == null) {
            stationListLogos.endVisit()
            return
        }
        val snapshot = stationSnapshot
        if (snapshot.countryCode != list.countryCode) {
            return
        }
        stationListLogos.syncVisit(
            list.countryCode,
            snapshot.stations.map { station ->
                StationLogoRequest(station.uuid, station.name, station.faviconUrl, station.homepage)
            },
        )
    }

    /**
     * Arms [listReturnCountry] when the open station list is the origin country of the station
     * that is currently [PlaybackStatus.Playing]. [select] uses this for a chosen country.
     * [back] uses it when Now Playing returns to that list. The origin is [Station.countryCode]
     * from the catalog row, not the station name or the list that last showed it.
     * Does not start, stop, or replace playback. No-op unless that status, id, and country all match.
     */
    private fun armPlayingCountryReturn() {
        val list = screen as? AppScreen.StationList ?: return
        if (playback.status !is PlaybackStatus.Playing) return
        val uuid = playback.stationId
        if (uuid.isEmpty()) return
        val station = engine.stationCatalog.station(uuid) ?: return
        if (station.countryCode.isEmpty() || station.countryCode != list.countryCode) return
        listReturnCountry = list.countryCode
        listReturnUuid = uuid
    }

    /**
     * Drops a list-return target whose country is already [StationCatalog.Status.Complete]
     * and whose station id is not among the loaded rows.
     * A directory that is still loading keeps the target so a later batch can center the row.
     * No-op when the station is present or the current screen is not that station list.
     */
    private fun releaseUnresolvedListReturn() {
        val list = screen as? AppScreen.StationList ?: return
        if (!listReturnPending(list.countryCode)) return
        val snapshot = stationSnapshot
        if (snapshot.countryCode != list.countryCode) return
        if (snapshot.status != StationCatalog.Status.Complete) return
        if (snapshot.stations.any { it.uuid == listReturnUuid }) return
        clearListReturn()
    }
}

/**
 * Posts the station-list idle return to the Swing thread that owns Compose state.
 * One daemon scheduler is created on first use. Cancelling a ticket does not interrupt a task that has already started.
 */
private class ListIdleTiming : RetryTiming {
    /** Daemon thread named `station-list-idle`. Created on the first [schedule]. */
    private val scheduler by lazy {
        Executors.newSingleThreadScheduledExecutor { runnable ->
            Thread(runnable, "station-list-idle").apply { isDaemon = true }
        }
    }

    /**
     * Runs [task] on the Swing EDT after [delayMs].
     * A task that is already on the EDT runs directly. [RetryTicket] cancels the future without interrupting it.
     *
     * @param delayMs delay before the task is posted.
     * @param task work to run on the EDT.
     * @return a ticket that cancels the scheduled future.
     */
    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        val future = scheduler.schedule({
            // Compose state is owned by the Swing EDT. The timer thread only posts there.
            if (SwingUtilities.isEventDispatchThread()) {
                task()
            } else {
                SwingUtilities.invokeLater(task)
            }
        }, delayMs, TimeUnit.MILLISECONDS)
        // cancel(false) drops a pending return and does not interrupt a return that has started.
        return RetryTicket { future.cancel(false) }
    }
}
