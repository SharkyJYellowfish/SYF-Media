/**
 * Decoded images for one now-playing logo or cover, and the shared station-list
 * logo cache. Encoded bytes stay in the file cache used by [StationLogo].
 * [StationListLogoLoader.load] returns an unsubscribe for that listener. The
 * shared fetch continues, including after the last listener leaves.
 */
package com.screamingyellowfish.media.applet.desktop

import java.net.HttpURLConnection
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Loads one station logo off the UI thread. A newer request drops an older
 * result and closes its connection. A failed or missing image delivers null.
 * [load] itself can still throw: disconnecting the previous connection and
 * submitting the worker task both happen on the caller, outside the worker's catch.
 */
internal class StationArtwork<T>(
    /** Fetches bytes. The boolean returns true when this load is stale. The reference holds the open connection. */
    private val resolve: (
        StationLogoRequest,
        () -> Boolean,
        AtomicReference<HttpURLConnection?>,
    ) -> ResolvedLogo?,
    /** Turns fetched bytes into [T]. The string is a trace source, not a URL. */
    private val decode: (ByteArray, String) -> T?,
    /** Posts the result. Compose callers use the Swing EDT. */
    private val onUi: (Runnable) -> Unit,
    /** Runs resolution. Must not be the EDT. */
    private val worker: Executor,
) {
    /** Generation of the newest [load] or [cancel]. A delivery with an older token is dropped. */
    private val newest = AtomicLong()
    /** Connection slot of the current worker, so [cancel] can disconnect it. */
    private val active = AtomicReference<AtomicReference<HttpURLConnection?>?>()

    /**
     * Queues resolution of [request] on [worker]. The caller increments [newest],
     * disconnects the previous connection, then calls [Executor.execute]. That
     * disconnect and the submission are not inside the worker's catch, so either
     * can throw on the caller. [RejectedExecutionException] from a shut-down
     * executor is one such failure.
     *
     * Inside the task, [resolve] and [decode] share one catch of [Throwable].
     * A caught failure is traced and becomes a null image. A throw from that
     * trace, or from [HttpURLConnection.disconnect] in the finally block, leaves
     * the task before [deliver]. [deliver] then calls [onUi]. Whether [onResult]
     * runs now or later is up to that [onUi] implementation. The generation check
     * is inside the runnable [onUi] receives, so a stale token skips [onResult]
     * only when that runnable runs.
     *
     * @param request Logo or artwork identity.
     * @param onResult Invoked from the [onUi] runnable with the image, or null when
     *        resolution or decode produced nothing. Skipped when a newer token won
     *        before the runnable ran.
     */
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

    /**
     * Invalidates the current token and disconnects the tracked connection.
     * A delivery whose token no longer matches is skipped when its [onUi] runnable
     * runs. This does not wait for the worker task, and a task already past the
     * generation check can still call [onResult]. Safe to call from the EDT when
     * a composable leaves the tree. [disconnect] runs on the caller and can throw.
     */
    fun cancel() {
        newest.incrementAndGet()
        active.get()?.getAndSet(null)?.disconnect()
    }

    /**
     * Submits [onResult] to [onUi] when this method runs. The caller is the worker
     * task in [load]. The runnable [onUi] receives checks [token] against [newest]
     * and only then calls [onResult]. [onUi] chooses that runnable's thread.
     * The production lambda in [StationLogo] runs the runnable immediately when
     * it is already on the EDT, and otherwise uses [javax.swing.SwingUtilities.invokeLater].
     * The worker is not the EDT, so [onResult] is queued and is not running when
     * [deliver] returns. A throw from [onUi] itself is on the worker and is not
     * caught by [load]'s catch.
     *
     * @param token Generation captured at the start of [load].
     * @param value Decoded image, or null.
     * @param onResult Caller callback. Not invoked here.
     */
    private fun deliver(token: Long, value: T?, onResult: (T?) -> Unit) {
        onUi {
            if (token == newest.get()) {
                onResult(value)
            }
        }
    }
}

/**
 * Fetches one URL with cancellation ignored and no connection slot.
 * Returns image bytes, or null when the response is not a usable image.
 *
 * @param url Absolute HTTP(S) address.
 */
internal fun fetchStationLogo(url: String): ByteArray? {
    return logoImageBytes(httpFetch(url, { false }, null))
}

/** Single daemon thread for now-playing station logos. Shared by every [StationArtwork] that uses it. */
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
    /** Same fetch contract as [StationArtwork]. Cancellation follows [LogoJob.cancelled]. */
    private val resolve: (
        StationLogoRequest,
        () -> Boolean,
        AtomicReference<HttpURLConnection?>,
    ) -> ResolvedLogo?,
    /** Decodes a successful fetch. Not called for a cache hit. */
    private val decode: (ByteArray, String) -> T?,
    /** Pool that runs [fetch]. List logos use four threads so one slow host does not block every row. */
    private val executor: Executor,
    /** Delivers listeners. Production uses the Swing EDT. */
    private val onUi: (Runnable) -> Unit,
    /** Maximum decoded bitmaps kept. The eldest access-order entry is dropped past this count. */
    private val maxEntries: Int = 64,
) {
    /** Guards [images], [jobs], and [resolves]. */
    private val lock = Any()
    /** Access-order decoded images. Failed loads are not inserted. */
    private val images = object : LinkedHashMap<String, T>(16, 0.75f, true) {
        /** Drops the least-recently used bitmap once the map grows past [maxEntries]. */
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, T>): Boolean {
            return size > maxEntries
        }
    }
    /** In-flight shared jobs, keyed like [images]. */
    private val jobs = HashMap<String, LogoJob>()
    /** How many times a key started a fetch. Tests read this. */
    private val resolves = HashMap<String, Int>()

    /**
     * Bitmap already decoded for [request], or null. Does not start a fetch.
     * Access updates the eviction order.
     */
    fun cached(request: StationLogoRequest): T? {
        synchronized(lock) {
            return images[logoKey(request)]
        }
    }

    /** Inserts [image] for [request], evicting the eldest entry past [maxEntries]. */
    fun store(request: StationLogoRequest, image: T) {
        synchronized(lock) {
            images[logoKey(request)] = image
        }
    }

    /** Times a fetch was started for [request] in this process. Zero when none. */
    fun resolveCount(request: StationLogoRequest): Int {
        synchronized(lock) {
            return resolves[logoKey(request)] ?: 0
        }
    }

    /** Drops decoded images, jobs, and counts. Does not disconnect an in-flight HTTP call.
     * A fetch already running still finishes. If it decoded an image, that completion
     * inserts the image again and removes whatever job is mapped to the key at that
     * moment, including a job [load] registered after this clear. */
    fun clear() {
        synchronized(lock) {
            images.clear()
            jobs.clear()
            resolves.clear()
        }
    }

    /**
     * Subscribes [onResult] to the shared load for [request].
     *
     * A memory-cache hit calls [onResult] on this thread before returning, and that
     * call is inside [lock]. The returned unsubscribe is a no-op for a hit.
     * Otherwise the listener joins the current job or a new one, still under [lock].
     * Joining clears [LogoJob.cancelled]. This class never sets that flag.
     * [Executor.execute] runs after the lock is released. A throw from [execute]
     * leaves the job registered and does not enter [fetch]'s catch. The returned
     * function removes this listener from the job currently stored for the key.
     * It does not stop the shared fetch, and it cannot drop a listener list that
     * [fetch] has already copied.
     *
     * @param request Station whose logo is needed.
     * @param onResult Receives the bitmap, or null when the shared job finishes without one.
     *        On a cache hit this runs on the caller, under [lock]. On completion it
     *        runs from the [onUi] runnable.
     * @return Unsubscribe for this listener only. Calling it does not cancel the shared request.
     */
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
                // Joining the shared job clears cancelled. This class never sets that flag,
                // so unsubscribe cannot stop the fetch that is already running.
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

    /**
     * Runs the shared fetch for [key] on the loader executor.
     *
     * [resolve] is inside a catch of [Throwable]. A caught failure is traced and
     * becomes a null logo. [decode] runs after that catch. A throw from [decode],
     * from [HttpURLConnection.disconnect] in the finally block, or from the trace
     * call skips both job removal and [onUi]. The production decoder
     * [decodeStationLogo] catches [Exception] around the Skia decode and returns
     * null; an [Error], or a throw from its own trace, still escapes this method.
     *
     * On the success path the lock is taken to insert a non-null image, remove
     * the job, and copy its listeners. [onUi] is called after the lock is released.
     * Those copied listeners are invoked even if [unsubscribe] or [clear] ran after
     * the copy. [onUi] is not inside the resolver catch.
     */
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

    /**
     * Removes one listener from the job currently stored for [key]. The job and its
     * HTTP call continue when other listeners remain, and also when this was the last
     * listener. [LogoJob.cancelled] is not set. A listener already copied by [fetch]
     * is still invoked.
     */
    private fun unsubscribe(key: String, onResult: (T?) -> Unit) {
        synchronized(lock) {
            jobs[key]?.listeners?.remove(onResult)
        }
    }

    /** True only when the job's cancelled flag is set. Unsubscribe alone does not set it. */
    private fun isCancelled(key: String): Boolean {
        synchronized(lock) {
            return jobs[key]?.cancelled == true
        }
    }

    /** Cache key: uuid, a NUL, then the logo signature so a changed URL is a different entry. */
    private fun logoKey(request: StationLogoRequest): String {
        return request.uuid + "\u0000" + logoSignature(request)
    }

    /** One shared fetch. [listeners] are invoked together when it finishes. */
    private inner class LogoJob {
        /** Callbacks still interested in the result. Unsubscribe removes one entry. */
        val listeners = mutableListOf<(T?) -> Unit>()
        /** When true, [isCancelled] tells the resolver to stop. Not set by unsubscribe. */
        var cancelled = false
    }
}

/** Process-wide list-logo loader. Rows share it so a decoded bitmap survives leaving and re-entering the list. */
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

/** Single daemon thread for track artwork, separate from the list-logo pool. */
internal val trackArtworkExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "track-artwork").apply { isDaemon = true }
}
