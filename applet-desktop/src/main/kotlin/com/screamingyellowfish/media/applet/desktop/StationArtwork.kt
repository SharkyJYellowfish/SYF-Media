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

/** Visible list rows load together. This pool does not block playback or now-playing artwork. */
internal val stationListLogoExecutor: Executor = Executors.newFixedThreadPool(4) { runnable ->
    Thread(runnable, "station-list-logo").apply { isDaemon = true }
}

/**
 * Decoded station-list logos for this process. A row that leaves the list and
 * comes back uses the bitmap it already decoded. Failed loads are not kept.
 * Listeners for the same station share one request. A row leaving the screen
 * drops its listener and does not cancel that request, so the five attempts
 * can finish and the decoded image can be reused. The disk cache and the
 * five-attempt fetch stay in [resolveStationLogo].
 */
internal class StationListLogoLoader<T>(
    private val resolve: (
        StationLogoRequest,
        () -> Boolean,
        AtomicReference<HttpURLConnection?>,
    ) -> ResolvedLogo?,
    private val decode: (ByteArray, String) -> T?,
    private val executor: Executor,
    private val onUi: (Runnable) -> Unit,
    private val maxEntries: Int = 64,
) {
    private val lock = Any()
    private val images = object : LinkedHashMap<String, T>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>): Boolean {
            return size > maxEntries
        }
    }
    private val jobs = HashMap<String, LogoJob>()
    private val resolves = HashMap<String, Int>()

    fun cached(request: StationLogoRequest): T? {
        synchronized(lock) {
            return images[logoKey(request)]
        }
    }

    fun store(request: StationLogoRequest, image: T) {
        synchronized(lock) {
            images[logoKey(request)] = image
        }
    }

    fun resolveCount(request: StationLogoRequest): Int {
        synchronized(lock) {
            return resolves[logoKey(request)] ?: 0
        }
    }

    fun clear() {
        synchronized(lock) {
            images.clear()
            jobs.clear()
            resolves.clear()
        }
    }

    /** Returns a cancel action. A cached logo is delivered immediately and does not fetch or decode. */
    fun load(request: StationLogoRequest, onResult: (T?) -> Unit): () -> Unit {
        val key = logoKey(request)
        synchronized(lock) {
            images[key]?.let { hit ->
                onResult(hit)
                return { }
            }
            val existing = jobs[key]
            if (existing != null) {
                existing.listeners += onResult
                existing.cancelled = false
                return { unsubscribe(key, onResult) }
            }
            val job = LogoJob()
            job.listeners += onResult
            jobs[key] = job
            resolves[key] = (resolves[key] ?: 0) + 1
        }
        executor.execute { fetch(key, request) }
        return { unsubscribe(key, onResult) }
    }

    private fun fetch(key: String, request: StationLogoRequest) {
        val slot = AtomicReference<HttpURLConnection?>()
        val logo = try {
            resolve(request, { isCancelled(key) }, slot)
        } catch (ex: Throwable) {
            DesktopTrace.event("playback logo", "result=io error=${ex.javaClass.simpleName}")
            null
        } finally {
            slot.getAndSet(null)?.disconnect()
        }
        val image = if (logo == null) null else decode(logo.bytes, logo.source)
        val listeners = synchronized(lock) {
            if (image != null) {
                images[key] = image
            }
            val job = jobs.remove(key)
            job?.listeners?.toList().orEmpty()
        }
        onUi {
            listeners.forEach { it(image) }
        }
    }

    private fun unsubscribe(key: String, onResult: (T?) -> Unit) {
        synchronized(lock) {
            jobs[key]?.listeners?.remove(onResult)
        }
    }

    private fun isCancelled(key: String): Boolean {
        synchronized(lock) {
            return jobs[key]?.cancelled == true
        }
    }

    private fun logoKey(request: StationLogoRequest): String {
        return request.uuid + "\u0000" + logoSignature(request)
    }

    private inner class LogoJob {
        val listeners = mutableListOf<(T?) -> Unit>()
        var cancelled = false
    }
}

internal val stationListLogos = StationListLogoLoader(
    resolve = ::productionResolve,
    decode = ::decodeStationLogo,
    executor = stationListLogoExecutor,
    onUi = { runnable ->
        if (javax.swing.SwingUtilities.isEventDispatchThread()) {
            runnable.run()
        } else {
            javax.swing.SwingUtilities.invokeLater(runnable)
        }
    },
)

internal val trackArtworkExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "track-artwork").apply { isDaemon = true }
}
