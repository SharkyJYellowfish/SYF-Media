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
 * Listeners for the same station share one [LogoJob]. A row leaving the screen
 * drops its listener and does not cancel that request, so the five attempts
 * can finish and the decoded image can be reused. [clear] invalidates the job
 * instead of cancelling the thread. A completion writes the cache and removes
 * the registration only while that same job is still current. The disk cache
 * and the five-attempt fetch stay in [resolveStationLogo].
 */
internal class StationListLogoLoader<T>(
    /** Same fetch contract as [StationArtwork]. Cancellation follows [LogoJob.cancelled] or [LogoJob.invalidated]. */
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
    /** Guards [images], [jobs], [resolves], and [pendingDelivery]. Callbacks run after it is released. */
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
     * Jobs whose listeners have not yet been accepted or dropped.
     *
     * [clear] invalidates every entry here, including a job already removed from
     * [jobs] because its result is waiting on [onUi].
     */
    private val pendingDelivery = HashSet<LogoJob>()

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

    /**
     * Drops decoded images, in-flight subscriptions, and diagnostic counts.
     *
     * Does not interrupt a worker and does not disconnect its HTTP call. Every job
     * created by this loader and not yet delivered is marked [LogoJob.invalidated],
     * including one whose result is already queued on [onUi]. A worker for an
     * invalidated job may finish, but it does not cache, does not remove a job
     * registered later for the same key, and does not notify listeners. The next
     * [load] for that key starts a new job.
     */
    fun clear() {
        synchronized(lock) {
            images.clear()
            jobs.clear()
            resolves.clear()
            pendingDelivery.forEach { it.invalidated = true }
            pendingDelivery.clear()
        }
    }

    /**
     * Subscribes [onResult] to the shared load for [request].
     *
     * A memory-cache hit calls [onResult] on this thread after [lock] is released.
     * The returned unsubscribe is a no-op for a hit. Otherwise the listener joins
     * the current [LogoJob] or a new one. Joining clears [LogoJob.cancelled]. This
     * class sets that flag only by leaving it false; [clear] uses [LogoJob.invalidated]
     * instead. [Executor.execute] runs after the lock is released.
     *
     * When [execute] throws an [Exception] and the task has not already finished,
     * that job is removed and its listeners receive null on this thread. An inline
     * executor whose task throws is handled inside [fetch]. That exception is not
     * a second completion. An [Error] from the task is left to propagate after the
     * job has been removed.
     *
     * The returned function removes this listener from the job it joined. It does
     * not stop the shared fetch, and it cannot drop a listener list [fetch] has
     * already copied. [clear] can still suppress a copied list whose [onUi] runnable
     * has not started.
     *
     * @param request Station whose logo is needed.
     * @param onResult Receives the bitmap, or null when this job finishes without one.
     *        A cache hit and an executor rejection run on the caller. A worker
     *        completion runs from the [onUi] runnable. A throw from the cache-hit
     *        callback propagates to the caller. Rejection and worker delivery
     *        catch a listener [Exception] and continue with the other listeners.
     * @return Unsubscribe for this listener only. Calling it does not cancel the shared request.
     */
    fun load(request: StationLogoRequest, onResult: (T?) -> Unit): () -> Unit {
        val key = logoKey(request)
        var hit: T? = null
        var shared: LogoJob? = null
        var started: LogoJob? = null
        synchronized(lock) {
            val cached = images[key]
            if (cached != null) {
                hit = cached
            } else {
                val existing = jobs[key]
                if (existing != null) {
                    existing.listeners += onResult
                    // Joining the shared job clears cancelled. Unsubscribe does not set it,
                    // so a row leaving the list does not stop the fetch already running.
                    existing.cancelled = false
                    shared = existing
                } else {
                    val job = LogoJob()
                    job.listeners += onResult
                    jobs[key] = job
                    pendingDelivery += job
                    resolves[key] = (resolves[key] ?: 0) + 1
                    started = job
                }
            }
        }
        val image = hit
        if (image != null) {
            onResult(image)
            return { }
        }
        val joined = shared
        if (joined != null) {
            return { unsubscribe(joined, onResult) }
        }
        val job = started ?: return { }
        try {
            executor.execute { fetch(key, request, job) }
        } catch (ex: Exception) {
            rejectSubmission(key, job, ex)
        }
        return { unsubscribe(job, onResult) }
    }

    /**
     * Runs the shared fetch for [job] on the loader executor.
     *
     * [resolve] and [decode] exceptions are caught here. An ordinary [Exception],
     * including [InterruptedException], removes [job] when it is still current,
     * caches nothing, and delivers null. [InterruptedException] also sets the
     * worker's interrupt status. An [Error] removes the current job, does not
     * deliver a null image, and is rethrown. [decodeStationLogo] already turns a
     * Skia [Exception] into null; an [Error] from that decoder still arrives here.
     *
     * A throw from [DesktopTrace.event] is discarded after this method has noted
     * an [InterruptedException] from the trace itself. A throw from
     * [HttpURLConnection.disconnect] is traced and does not skip the completion.
     * An [Error] from disconnect is the failure that propagates. An ordinary
     * disconnect failure leaves a logo that [resolve] already returned eligible
     * for [decode].
     *
     * Completion reads [jobs] under [lock] and acts only when [job] is still the
     * mapped instance and is not [LogoJob.invalidated]. Listeners are copied
     * there and invoked later, outside the lock.
     */
    private fun fetch(key: String, request: StationLogoRequest, job: LogoJob) {
        val slot = AtomicReference<HttpURLConnection?>()
        var logo: ResolvedLogo? = null
        var failure: Throwable? = null
        try {
            logo = resolve(request, { isCancelled(job) }, slot)
        } catch (ex: Throwable) {
            failure = ex
            traceLogo("io", ex)
        } finally {
            try {
                slot.getAndSet(null)?.disconnect()
            } catch (ex: Throwable) {
                traceLogo("io", ex)
                failure = when {
                    ex is Error -> ex
                    failure == null && (logo == null || ex is InterruptedException) -> ex
                    ex is InterruptedException -> {
                        Thread.currentThread().interrupt()
                        failure
                    }
                    else -> failure
                }
            }
        }
        val fatal = failure as? Error
        if (fatal != null) {
            releaseJob(key, job, image = null, deliver = false)
            throw fatal
        }
        if (failure is InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val image = if (failure != null || logo == null) {
            null
        } else {
            try {
                decode(logo.bytes, logo.source)
            } catch (ex: Exception) {
                traceLogo("io", ex)
                if (ex is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                null
            } catch (ex: Error) {
                releaseJob(key, job, image = null, deliver = false)
                throw ex
            }
        }
        val listeners = releaseJob(key, job, image, deliver = true) ?: return
        if (listeners.isEmpty()) {
            synchronized(lock) { pendingDelivery.remove(job) }
            return
        }
        deliver(job, listeners, image)
    }

    /**
     * Removes [job] after [Executor.execute] rejects it, then delivers null.
     *
     * No-ops when [fetch] already finished [job], which is how an inline executor
     * avoids a second completion. Listeners run on the caller, outside [lock].
     * The trace records the exception class only.
     */
    private fun rejectSubmission(key: String, job: LogoJob, ex: Exception) {
        traceLogo("rejected", ex)
        val listeners = releaseJob(key, job, image = null, deliver = true) ?: return
        notify(job, listeners, null)
    }

    /**
     * Cache and drop [job] when it is still the current registration.
     *
     * Returns null when the job already finished, was invalidated, or is no longer
     * the job stored for [key]. In that case the map entry for a newer job is left
     * in place and nothing is cached. A non-null return is the listener list to
     * notify. The job stays in [pendingDelivery] until [notify] or [clear].
     *
     * @param key Cache and job key this worker was started with.
     * @param job Worker identity. Compared with the registration, not with the key alone.
     * @param image Bitmap to cache. Null is not inserted.
     * @param deliver False for an [Error] exit, which removes the current job and
     *        notifies nobody.
     */
    private fun releaseJob(key: String, job: LogoJob, image: T?, deliver: Boolean): List<(T?) -> Unit>? {
        synchronized(lock) {
            if (job.finished) {
                return null
            }
            val current = !job.invalidated && jobs[key] === job
            job.finished = true
            if (!current || !deliver) {
                pendingDelivery.remove(job)
                if (current) {
                    jobs.remove(key)
                }
                return null
            }
            if (image != null) {
                images[key] = image
            }
            jobs.remove(key)
            return job.listeners.toList()
        }
    }

    /**
     * Posts [listeners] through [onUi], then rechecks [LogoJob.invalidated].
     *
     * A throw from [onUi] removes the pending delivery, traces `dispatch`, and
     * does not call the listeners on this thread. Listener [Exception]s are
     * traced and the remaining listeners still run. An [Error] from a listener
     * is not caught.
     */
    private fun deliver(job: LogoJob, listeners: List<(T?) -> Unit>, image: T?) {
        try {
            onUi { notify(job, listeners, image) }
        } catch (ex: Exception) {
            synchronized(lock) { pendingDelivery.remove(job) }
            traceLogo("dispatch", ex)
        }
    }

    /**
     * Invokes [listeners] outside [lock] when [job] has not been invalidated.
     *
     * The invalidation check is the first action of a queued UI runnable, so
     * [clear] after [deliver] returns and before the runnable starts drops the result.
     */
    private fun notify(job: LogoJob, listeners: List<(T?) -> Unit>, image: T?) {
        val accepted = synchronized(lock) {
            val current = !job.invalidated
            pendingDelivery.remove(job)
            current
        }
        if (!accepted) {
            return
        }
        listeners.forEach { listener ->
            try {
                listener(image)
            } catch (ex: Exception) {
                traceLogo("listener", ex)
            }
        }
    }

    /**
     * Traces [kind] and the exception class. A throw from the trace is ignored so
     * the caller can still finish the job. An [InterruptedException] from the
     * trace sets the interrupt status. No station address is included.
     */
    private fun traceLogo(kind: String, ex: Throwable) {
        try {
            DesktopTrace.event("playback logo", "result=$kind error=${ex.javaClass.simpleName}")
        } catch (trace: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
        }
    }

    /**
     * Removes one listener from [job]. The job and its HTTP call continue when
     * other listeners remain, and also when this was the last listener.
     * [LogoJob.cancelled] is not set. A listener already copied by [releaseJob]
     * is still invoked unless [clear] invalidates the job before [notify].
     */
    private fun unsubscribe(job: LogoJob, onResult: (T?) -> Unit) {
        synchronized(lock) {
            job.listeners.remove(onResult)
        }
    }

    /**
     * True when [job] was invalidated or its cancelled flag is set.
     * Unsubscribe alone does not set either one.
     */
    private fun isCancelled(job: LogoJob): Boolean {
        synchronized(lock) {
            return job.cancelled || job.invalidated
        }
    }

    /** Cache key: uuid, a NUL, then the logo signature so a changed URL is a different entry. */
    private fun logoKey(request: StationLogoRequest): String {
        return request.uuid + "\u0000" + logoSignature(request)
    }

    /**
     * One shared fetch. Identity is the instance: a worker completes only this object.
     *
     * [listeners] are copied together when the job finishes while it is still current.
     */
    private inner class LogoJob {
        /** Callbacks still interested in the result. Unsubscribe removes one entry. */
        val listeners = mutableListOf<(T?) -> Unit>()
        /** When true, [isCancelled] tells the resolver to stop. Not set by unsubscribe or [clear]. */
        var cancelled = false
        /** Set by [clear]. A stale worker and a queued UI runnable both observe it. */
        var invalidated = false
        /** Set when a completion or a rejected submission has owned this job. A second path no-ops. */
        var finished = false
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
