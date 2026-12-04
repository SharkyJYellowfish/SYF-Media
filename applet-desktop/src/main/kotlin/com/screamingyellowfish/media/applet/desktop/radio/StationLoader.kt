package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.engine.StationCatalog
import com.screamingyellowfish.media.engine.StationDirectory
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Background country loader. One page request is in flight at a time. Further
 * batches continue without scroll events. Country changes cancel the previous
 * generation; station details do not.
 */
internal class StationLoader(
    private val catalog: StationCatalog,
    private val directory: StationDirectory,
    private val trace: (String, String) -> Unit,
    private val onUi: (Runnable) -> Unit,
) {
    private val executor = Executors.newFixedThreadPool(2) { runnable ->
        Thread(runnable, "station-directory").apply { isDaemon = true }
    }
    private var cancelFlag = AtomicBoolean(false)
    private var inFlight: Future<*>? = null
    private var activeCountry: String? = null

    fun request(countryCode: String, retry: Boolean = false) {
        val previous = activeCountry
        if (previous != null && previous != countryCode) {
            catalog.abandon(previous)
            trace("directory country change", "from=$previous to=$countryCode")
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
                trace(
                    "directory operation skipped",
                    "country=$countryCode retry=$retry status=${snap.status} inFlight=${snap.inFlight}",
                )
            }
            return
        }
        trace(
            "directory operation",
            "country=$countryCode retry=$retry recover=$recover generation=${work.generation} offset=${work.offset}",
        )
        cancelFlag.set(true)
        inFlight?.cancel(true)
        val token = AtomicBoolean(false)
        cancelFlag = token
        inFlight = executor.submit {
            runBatches(work, token)
        }
    }

    private fun runBatches(initial: StationCatalog.Work, token: AtomicBoolean) {
        var work: StationCatalog.Work? = initial
        while (true) {
            val current = work ?: return
            if (token.get()) {
                catalog.releaseCancelled(current.generation, current.countryCode)
                trace(
                    "directory cancelled",
                    "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber}",
                )
                return
            }
            trace(
                "directory batch start",
                "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} offset=${current.offset} limit=${current.limit}",
            )
            val started = System.nanoTime()
            try {
                val result = directory.fetchPage(current.countryCode, current.offset, current.limit) { token.get() }
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                val applied = catalog.applySuccess(
                    current.generation,
                    current.countryCode,
                    result.stations,
                    result.rawCount,
                    current.limit,
                )
                if (!applied.applied) {
                    trace(
                        "directory cancelled",
                        "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} stale=true",
                    )
                    return
                }
                trace(
                    "directory batch result",
                    "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} host=${result.server} raw=${applied.rawCount} added=${applied.addedUnique} total=${applied.total} firstPublished=${applied.firstBatchPublished} complete=${applied.complete} durationMs=$durationMs",
                )
                if (applied.firstBatchPublished) {
                    trace(
                        "directory first batch published",
                        "country=${current.countryCode} total=${applied.total}",
                    )
                }
                if (applied.complete) {
                    trace("directory complete", "country=${current.countryCode} total=${applied.total}")
                    onUi { }
                    return
                }
                work = catalog.nextBatch(current.countryCode, current.generation)
                onUi { }
            } catch (_: CancellationException) {
                catalog.releaseCancelled(current.generation, current.countryCode)
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                trace(
                    "directory cancelled",
                    "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} durationMs=$durationMs",
                )
                return
            } catch (ex: Exception) {
                onUi {
                    if (catalog.wasStale(current.generation, current.countryCode)) {
                        trace(
                            "directory cancelled",
                            "country=${current.countryCode} generation=${current.generation} stale=true",
                        )
                    } else {
                        catalog.applyFailure(
                            current.generation,
                            current.countryCode,
                            DirectoryUnreachable,
                        )
                        trace(
                            "directory terminal failure",
                            "country=${current.countryCode} generation=${current.generation} batch=${current.batchNumber} ${RadioBrowserDirectory.safe(ex)}",
                        )
                    }
                }
                return
            }
        }
    }
}

/** Shown on the station list. The exception text stays in the directory trace. */
internal const val DirectoryUnreachable = "The station directory could not be reached."
