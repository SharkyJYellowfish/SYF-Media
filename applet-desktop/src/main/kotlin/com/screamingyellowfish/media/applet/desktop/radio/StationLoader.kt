package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.engine.StationCatalog
import com.screamingyellowfish.media.engine.StationDirectory
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Runs directory fetches off the UI thread and applies them only when the
 * catalog generation still matches the request.
 */
internal class StationLoader(
    private val catalog: StationCatalog,
    private val directory: StationDirectory,
    private val trace: (String, String) -> Unit,
    private val onUi: (Runnable) -> Unit,
) {
    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "station-directory").apply { isDaemon = true }
    }
    private var cancelFlag = AtomicBoolean(false)
    private var inFlight: Future<*>? = null

    fun request(countryCode: String, retry: Boolean = false, loadMore: Boolean = false) {
        val work = catalog.begin(countryCode, retry = retry, loadMore = loadMore) ?: return
        cancelFlag.set(true)
        inFlight?.cancel(true)
        val token = AtomicBoolean(false)
        cancelFlag = token
        inFlight = executor.submit {
            val started = System.nanoTime()
            try {
                val result = directory.fetchPage(work.countryCode, work.offset, work.limit) { token.get() }
                onUi {
                    val applied = catalog.applySuccess(work.generation, work.countryCode, result.stations, result.rawCount)
                    if (!applied) {
                        trace("directory cancelled", "country=${work.countryCode} page=${work.page} stale=true")
                    }
                }
            } catch (_: CancellationException) {
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                trace("directory cancelled", "country=${work.countryCode} page=${work.page} durationMs=$durationMs")
            } catch (ex: Exception) {
                onUi {
                    if (catalog.wasStale(work.generation, work.countryCode)) {
                        trace("directory cancelled", "country=${work.countryCode} page=${work.page} stale=true")
                    } else {
                        catalog.applyFailure(work.generation, work.countryCode, RadioBrowserDirectory.safe(ex))
                    }
                }
            }
        }
    }
}
