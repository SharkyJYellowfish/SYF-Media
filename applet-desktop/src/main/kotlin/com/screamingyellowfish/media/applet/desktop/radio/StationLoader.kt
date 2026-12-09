/**
 * Sequential country-page loader for the desktop station list.
 *
 * Purpose: submit catalog work to a background pool and apply each
 * [com.screamingyellowfish.media.engine.StationDirectory.fetchPage] result until the catalog
 * reports the country complete, the generation is cancelled or stale, or the fetch throws.
 *
 * Role: [com.screamingyellowfish.media.applet.desktop.WebRadioPresenter] calls [StationLoader.request]
 * from the station list, including [com.screamingyellowfish.media.applet.desktop.WebRadioPresenter.retryStations].
 * This class has no station-detail method. [com.screamingyellowfish.media.applet.desktop.DesktopRuntime]
 * builds the production instance lazily and passes `SwingUtilities.invokeLater` as [StationLoader.onUi].
 * [com.screamingyellowfish.media.applet.desktop.HeaderPreview] builds a separate instance whose [onUi] runs inline.
 *
 * Collaborators: [com.screamingyellowfish.media.engine.StationCatalog] decides offsets, generations,
 * and completion. [com.screamingyellowfish.media.engine.StationDirectory] performs the fetch.
 * [RadioBrowserDirectory.safe] formats failure traces. [DirectoryUnreachable] is the catalog error text.
 *
 * Threading: [request] reads and writes [cancelFlag], [inFlight], and [activeCountry] with no lock
 * of its own. [executor] is a fixed pool of two daemon threads named `station-directory`. [runBatches]
 * runs on that pool. [request] keeps one current [inFlight] future and, after the catalog returns work,
 * sets the previous token and calls [java.util.concurrent.Future.cancel] with interrupt. The pool size
 * lets that cancelled task and the new task run together until the old task leaves [runBatches].
 * Catalog success is applied on the worker. The failure branch runs inside [onUi]. Production [onUi]
 * posts to Swing. An empty [onUi] runnable also runs after a kept page.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.applet.desktop.directoryTraceLevel
import com.screamingyellowfish.media.engine.StationCatalog
import com.screamingyellowfish.media.engine.StationDirectory
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background country loader.
 *
 * A [request] that receives [StationCatalog.Work] replaces [cancelFlag], cancels the previous
 * future with interrupt, and submits [runBatches]. A [request] that receives null does not cancel
 * the current future. [runBatches] then calls [StationCatalog.nextBatch] in the same task, so later
 * pages are not waiting on another [request]. Changing [activeCountry] calls [StationCatalog.abandon]
 * on the previous code before the new work is started.
 *
 * @param catalog Session catalog this loader updates.
 * @param directory Page source. Production passes [RadioBrowserDirectory].
 * @param trace Event name and detail. Called on the worker, and also on the [onUi] thread in the failure branch.
 * @param onUi Receives a [Runnable] after a kept page and receives the failure branch. The runnable's thread is chosen by the caller.
 */
internal class StationLoader(
    /** Catalog whose start, retry, apply, and cancel methods this loader calls. */
    private val catalog: StationCatalog,
    /** Directory used for each batch. [com.screamingyellowfish.media.engine.StationDirectory.fetchPage] receives the generation token. */
    private val directory: StationDirectory,
    /** Trace sink. The first argument is the event name and the second is the detail. */
    private val trace: (String, String) -> Unit,
    /**
     * Callback for a [Runnable]. Invoked with an empty body after a kept success, and with the
     * stale-or-failure body when [directory] throws something other than [CancellationException].
     */
    private val onUi: (Runnable) -> Unit,
) {
    /**
     * Forwards [name] to [trace]. [detail] runs only when [directoryTraceLevel] is positive,
     * or when [name] is the terminal directory failure.
     */
    private inline fun traced(name: String, detail: () -> String) {
        if (directoryTraceLevel <= 0 && name != "directory terminal failure") {
            return
        }
        trace(name, detail())
    }

    /**
     * Two daemon workers, each named `station-directory`. Created with the loader and not shut down
     * by any method in this class. [runBatches] is the only task submitted.
     */
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "station-directory").apply { isDaemon = true }
    }

    /**
     * Token of the current submission. [request] sets the previous instance to true, then replaces
     * this field with a new [AtomicBoolean] that starts false. [runBatches] treats true as cancellation.
     */
    private var cancelFlag = AtomicBoolean(false)

    /**
     * Future of the latest submitted [runBatches], or null before the first submission that gets work.
     * The previous future is cancelled with interrupt only after the catalog returns work.
     */
    private var inFlight: Future<*>? = null

    /**
     * Country passed to the latest [request], or null before that call. A different non-null previous
     * value is passed to [StationCatalog.abandon].
     */
    private var activeCountry: String? = null

    /**
     * Starts or resumes [countryCode].
     *
     * If [activeCountry] is non-null and different, [StationCatalog.abandon] runs on the previous
     * country and `directory country change` is traced. [activeCountry] is then set to [countryCode].
     * Recovery is true when [retry] is true or the current snapshot status is [StationCatalog.Status.Error].
     * Recovery calls [StationDirectory.prepareFreshAttempt] before the catalog call. [retry] true uses
     * [StationCatalog.retry]; otherwise [StationCatalog.start]. A null result traces
     * `directory operation skipped` only when recovery is true, then returns without cancelling [inFlight].
     * A non-null result traces `directory operation`, sets the previous token, cancels [inFlight] with
     * interrupt, installs a new token, and submits [runBatches].
     *
     * @param countryCode Catalog country and, when work is returned, the fetch country.
     * @param retry True selects [StationCatalog.retry]. False selects [StationCatalog.start]. Default false.
     */
    fun request(countryCode: String, retry: Boolean = false) {
        val previous = activeCountry
        if (previous != null && previous != countryCode) {
            catalog.abandon(previous)
            traced("directory country change") { "from=$previous to=$countryCode" }
        }
        activeCountry = countryCode
        val before = catalog.snapshot(countryCode)
        val recover = retry || before.status == StationCatalog.Status.Error
        if (recover) {
            directory.prepareFreshAttempt()
        }
        val work = if (retry) {
            catalog.retry(countryCode)
        } else {
            catalog.start(countryCode)
        }
        if (work == null) {
            if (recover) {
                val snap = catalog.snapshot(countryCode)
                traced("directory operation skipped") {
                    "country=$countryCode retry=$retry status=${snap.status} inFlight=${snap.inFlight}"
                }
            }
            return
        }
        traced("directory operation") {
            "country=$countryCode retry=$retry recover=$recover generation=${work.generation} offset=${work.offset}"
        }
        // A new generation supersedes the previous token. The old worker observes token.get()
        // or the interrupt. Null catalog work above returns before this point, so it does not cancel.
        cancelFlag.set(true)
        inFlight?.cancel(true)
        val token = AtomicBoolean(false)
        cancelFlag = token
        inFlight = executor.submit {
            runBatches(work, token)
        }
    }

    /**
     * Fetches [initial] and each following [StationCatalog.nextBatch] on this worker.
     *
     * Each iteration returns immediately when [work] is null. A true [token] calls
     * [StationCatalog.releaseCancelled], traces `directory cancelled`, and returns.
     * Otherwise [StationDirectory.fetchPage] is called with [token] as the cancelled callback.
     * [StationCatalog.applySuccess] receives the generation, country, stations, raw count, and limit.
     * `applied == false` traces `directory cancelled` with `stale=true` and returns.
     * A kept page traces `directory batch result`. [com.screamingyellowfish.media.engine.StationCatalog.ApplyResult.firstBatchPublished]
     * also traces `directory first batch published`. [com.screamingyellowfish.media.engine.StationCatalog.ApplyResult.complete]
     * traces `directory complete`, runs an empty [onUi] runnable, and returns. Otherwise [work]
     * becomes [StationCatalog.nextBatch] and an empty [onUi] runnable runs before the next iteration.
     * [CancellationException] releases the generation, traces `directory cancelled`, and returns.
     * Any other [Exception] is delivered through [onUi]: [StationCatalog.wasStale] traces
     * `directory cancelled` with `stale=true`; otherwise [StationCatalog.applyFailure] stores
     * [DirectoryUnreachable] and the trace detail includes [RadioBrowserDirectory.safe].
     *
     * @param initial Work returned by [request]. Its generation is the one later responses must match.
     * @param token The [cancelFlag] installed for this submission. True means a later [request] superseded it.
     */
    private fun runBatches(initial: StationCatalog.Work, token: AtomicBoolean) {
        var work: StationCatalog.Work? = initial
        // Pages advance by the catalog's next raw offset. Completion is ApplyResult.complete
        // (rawCount < limit), not a scroll callback. A set token or a stale apply stops this generation.
        while (true) {
            val current = work ?: return
            if (token.get()) {
                catalog.releaseCancelled(current.generation, current.countryCode)
                traced("directory cancelled") {
                    "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber}"
                }
                return
            }
            traced("directory batch start") {
                "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} offset=${current.offset} limit=${current.limit}"
            }
            val started = System.nanoTime()
            try {
                val result = directory.fetchPage(current.countryCode, current.offset, current.limit) { token.get() }
                val fetchedNs = System.nanoTime() - started
                val durationMs = fetchedNs / 1_000_000L
                val applied = catalog.applySuccess(
                    current.generation,
                    current.countryCode,
                    result.stations,
                    result.rawCount,
                    current.limit,
                )
                if (!applied.applied) {
                    traced("directory cancelled") {
                        "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} stale=true"
                    }
                    return
                }
                traced("directory batch result") {
                    "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} host=${result.server} raw=${applied.rawCount} added=${applied.addedUnique} total=${applied.total} firstPublished=${applied.firstBatchPublished} complete=${applied.complete} durationMs=$durationMs"
                }
                if (applied.firstBatchPublished) {
                    traced("directory first batch published") { "country=${current.countryCode} total=${applied.total}" }
                }
                if (applied.complete) {
                    traced("directory complete") { "country=${current.countryCode} total=${applied.total}" }
                    onUi { }
                    return
                }
                work = catalog.nextBatch(current.countryCode, current.generation)
                onUi { }
            } catch (_: CancellationException) {
                catalog.releaseCancelled(current.generation, current.countryCode)
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                traced("directory cancelled") {
                    "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} durationMs=$durationMs"
                }
                return
            } catch (ex: Exception) {
                onUi {
                    if (catalog.wasStale(current.generation, current.countryCode)) {
                        traced("directory cancelled") {
                            "country=${current.countryCode} generation=${current.generation} stale=true"
                        }
                    } else {
                        catalog.applyFailure(
                            current.generation,
                            current.countryCode,
                            DirectoryUnreachable,
                        )
                        traced("directory terminal failure") {
                            "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} ${RadioBrowserDirectory.safe(ex)}"
                        }
                    }
                }
                return
            }
        }
    }
}

/**
 * Shown on the station list. The exception text stays in the directory trace.
 *
 * [StationLoader.runBatches] passes this exact string to [StationCatalog.applyFailure].
 * The value is `The station directory could not be reached.`
 */
internal const val DirectoryUnreachable = "The station directory could not be reached."
