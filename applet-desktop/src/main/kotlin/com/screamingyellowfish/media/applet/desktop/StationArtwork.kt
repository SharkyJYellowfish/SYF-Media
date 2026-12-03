package com.screamingyellowfish.media.applet.desktop

import java.net.HttpURLConnection
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Loads one station logo off the UI thread. A newer request drops an older
 * result and closes its connection. A failed or missing image delivers null
 * and does not throw.
 */
internal class StationArtwork<T>(
    private val resolve: (
        StationLogoRequest,
        () -> Boolean,
        AtomicReference<HttpURLConnection?>,
    ) -> ResolvedLogo?,
    private val decode: (ByteArray, String) -> T?,
    private val onUi: (Runnable) -> Unit,
    private val worker: Executor,
) {
    private val newest = AtomicLong()
    private val active = AtomicReference<AtomicReference<HttpURLConnection?>?>()

    fun load(request: StationLogoRequest, onResult: (T?) -> Unit) {
        val token = newest.incrementAndGet()
        val slot = AtomicReference<HttpURLConnection?>()
        active.getAndSet(slot)?.getAndSet(null)?.disconnect()
        worker.execute {
            val decoded = try {
                resolve(request, { token != newest.get() }, slot)?.let { logo ->
                    decode(logo.bytes, logo.source)
                }
            } catch (ex: Throwable) {
                DesktopTrace.event("playback logo", "result=io error=${ex.javaClass.simpleName}")
                null
            } finally {
                slot.getAndSet(null)?.disconnect()
            }
            deliver(token, decoded, onResult)
        }
    }

    fun cancel() {
        newest.incrementAndGet()
        active.get()?.getAndSet(null)?.disconnect()
    }

    private fun deliver(token: Long, value: T?, onResult: (T?) -> Unit) {
        onUi {
            if (token == newest.get()) {
                onResult(value)
            }
        }
    }
}

internal fun fetchStationLogo(url: String): ByteArray? {
    return logoImageBytes(httpFetch(url, { false }, null))
}

internal val stationArtworkExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "station-artwork").apply { isDaemon = true }
}

internal val trackArtworkExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "track-artwork").apply { isDaemon = true }
}
