/**
 * Decoded images for one now-playing logo or cover, and the shared station-list
 * logo cache. Encoded bytes stay in the file cache used by [StationLogo].
 * [StationListLogoLoader.load] returns an unsubscribe for that listener. The
 * shared fetch continues, including after the last listener leaves.
 * [StationListLogoLoader.syncVisit] queues the rest of the open country's loaded
 * stations without waiting for their rows to scroll on screen.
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

/**
 * At most this many station-list logo fetches run at once.
 * The loader keeps any further stations in its own queues and starts one when a slot opens.
 */
internal const val STATION_LIST_LOGO_REQUESTS = 4

/** Disk reads and decodes that do not take a [STATION_LIST_LOGO_REQUESTS] network slot. */
internal const val STATION_LIST_LOGO_DISK_REQUESTS = 2

/**
 * Pool for station-list logos. Sized to [STATION_LIST_LOGO_REQUESTS].
 * The loader does not submit more than that, so a long directory cannot sit ahead of a visible row.
 * This pool does not block playback or now-playing artwork.
 */
internal val stationListLogoExecutor: Executor = Executors.newFixedThreadPool(STATION_LIST_LOGO_REQUESTS) { runnable ->
    Thread(runnable, "station-list-logo").apply { isDaemon = true }
}

/** Disk and decode pool for list logos. It does not run HTTP. */
internal val stationListLogoDiskExecutor: Executor = Executors.newFixedThreadPool(STATION_LIST_LOGO_DISK_REQUESTS) { runnable ->
    Thread(runnable, "station-list-logo-disk").apply { isDaemon = true }
}

/** Disk phase. The job has not taken a network slot. */
private const val MODE_DISK = 0

/** Network phase. Counts against [STATION_LIST_LOGO_REQUESTS] only while an attempt is running. */
private const val MODE_NETWORK = 1

/** Fires list-logo retry continuations. The callback only enqueues. It does not fetch. */
private val stationListLogoRetryTimer = Executors.newSingleThreadScheduledExecutor { runnable ->
    Thread(runnable, "station-list-logo-retry").apply { isDaemon = true }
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
 *
 * The open station list owns one visit. [syncVisit] queues that country's loaded
 * stations, and later pages add only stations that are not already cached, queued,
 * running, succeeded, or failed during this visit. At most [maxInFlight] fetches
 * are handed to [executor]. Visible [load] calls sit ahead of background work that
 * has not started. Leaving the list or opening another country drops that pending
 * work. A fetch that has already started runs to completion and may fill the caches.
 * Success is remembered after the decoded bitmap is evicted, so a later snapshot
 * does not fetch that station again. A failure is remembered only until the visit
 * ends, and it is not stored as a missing image.
 *
 * When [networkStep] is set, each network attempt releases its slot before the
 * retry delay. The delay is not slept on the network pool. A visible row whose
 * bitmap was evicted reads [diskRead] on [diskExecutor] and does not wait for a
 * network slot. Now-playing artwork keeps [resolveStationLogo], which still waits
 * inside its own call.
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
    /** Pool that runs [fetch]. The loader submits at most [maxInFlight] tasks. */
    private val executor: Executor,
    /** Delivers listeners. Production uses the Swing EDT. */
    private val onUi: (Runnable) -> Unit,
    /** Maximum decoded bitmaps kept. The eldest access-order entry is dropped past this count. */
    private val maxEntries: Int = 64,
    /** How many logo network attempts may run at once. A retry wait does not hold one of these. */
    private val maxInFlight: Int = STATION_LIST_LOGO_REQUESTS,
    /** How many disk reads may run at once. They do not count against [maxInFlight]. */
    private val maxDisk: Int = STATION_LIST_LOGO_DISK_REQUESTS,
    /**
     * Reads a signature-checked disk image, or null on a miss. Null disables the disk path
     * and every job goes straight to [resolve] or [networkStep].
     */
    private val diskRead: ((StationLogoRequest) -> ByteArray?)? = null,
    /** Pool for [diskRead] and the decode that follows a hit. Null uses [executor] for disk work. */
    private val diskExecutor: Executor? = null,
    /**
     * One network attempt. Null keeps [resolve] as a single call that may sleep inside itself.
     * Now-playing artwork does not use this loader.
     */
    private val networkStep: ((
        ListLogoCursor,
        StationLogoRequest,
        () -> Boolean,
        AtomicReference<HttpURLConnection?>,
        String,
    ) -> ListLogoStep)? = null,
    /** Clock for retry eligibility. Tests advance this. Production uses the wall clock. */
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    /**
     * Runs [task] later. The returned function cancels that callback.
     * The task must only enqueue. It must not fetch or sleep.
     */
    private val scheduleRetry: (Long, () -> Unit) -> () -> Unit = { _, _ -> { } },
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
     * Visible subscriptions waiting for a free slot. Drained before [backgroundWaiting].
     * A job here has not been submitted to [executor].
     */
    private val visibleWaiting = ArrayDeque<LogoJob>()
    /**
     * Background stations for the current visit that have not started.
     * [syncVisit] appends here. A visible [load] moves a matching job onto [visibleWaiting].
     */
    private val backgroundWaiting = ArrayDeque<LogoJob>()
    /** Network attempts submitted and not yet finished or yielded. Never above [maxInFlight]. */
    private var inFlight = 0
    /** Disk reads submitted and not yet finished. Never above [maxDisk]. */
    private var diskInFlight = 0
    /** Jobs whose next attempt is waiting for [LogoJob.dueMs]. They are not in the ready queues. */
    private val retryWaiting = HashSet<LogoJob>()
    /**
     * Keys that decoded successfully in this process.
     * Survives eviction of [images], so a later snapshot does not fetch those stations again.
     * A visible [load] can still decode from the disk cache when the bitmap is gone.
     */
    private val succeeded = HashSet<String>()
    /**
     * Keys that failed during [visitGeneration]. Not a permanent miss.
     * [syncVisit] will not enqueue them again until the visit changes. [load] still may.
     */
    private val failedThisVisit = HashSet<String>()
    /** Country whose pending background work is kept, or null when no list visit is open. */
    private var visitCountry: String? = null
    /**
     * Identity of the open visit. Incremented by [syncVisit] on a country change,
     * by [endVisit], and by [clear]. A late failure records itself only when this
     * still matches the generation stored on its job.
     */
    private var visitGeneration = 0L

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
            visibleWaiting.clear()
            backgroundWaiting.clear()
            retryWaiting.forEach { it.cancelRetry?.invoke() }
            retryWaiting.clear()
            succeeded.clear()
            failedThisVisit.clear()
            visitCountry = null
            visitGeneration++
        }
    }

    /**
     * Queue [requests] for [countryCode] and start as many as [maxInFlight] allows.
     *
     * The presenter calls this when the station list is showing and the catalog snapshot
     * changes, including the first page and each later page. The same country keeps the
     * visit: completed keys and keys that already failed in this visit are not enqueued
     * again. A different country drops work that has not started, then queues the new
     * rows. A memory-cache hit is not resolved or decoded. A previous success whose
     * bitmap was evicted is not fetched again from here. [load] of a visible row still
     * shares a queued or running job and can retry a failure itself.
     *
     * @param countryCode Catalog country of the open list.
     * @param requests Stations loaded for that country so far, in list order.
     */
    fun syncVisit(countryCode: String, requests: List<StationLogoRequest>) {
        var endTrace: String? = null
        var startTrace: String? = null
        val ready = synchronized(lock) {
            if (visitCountry != countryCode) {
                if (visitCountry != null) {
                    endTrace = "visit end " + countsLocked() + " reason=country-changed"
                }
                visitGeneration++
                failedThisVisit.clear()
                retireWaitingLocked()
                visitCountry = countryCode
                startTrace = "visit start " + countsLocked() + " reason=open"
            }
            for (request in requests) {
                offerBackgroundLocked(request)
            }
            takeReadyLocked()
        }
        endTrace?.let { traceList(it) }
        startTrace?.let { traceList(it) }
        submit(ready)
    }

    /**
     * Drop pending logo work for the open list visit.
     *
     * Called when the station list is no longer showing. Jobs already submitted keep
     * running, may fill [images] and [succeeded], and do not notify a listener that
     * has unsubscribed. The next [syncVisit] may retry failures from this visit.
     * Does not clear decoded images or successes.
     */
    fun endVisit() {
        val trace = synchronized(lock) {
            if (visitCountry == null) {
                return@synchronized null
            }
            val line = "visit end " + countsLocked() + " reason=left-list"
            visitGeneration++
            failedThisVisit.clear()
            retireWaitingLocked()
            visitCountry = null
            line
        }
        trace?.let { traceList(it) }
    }

    /**
     * Subscribes [onResult] to the shared load for [request].
     *
     * A memory-cache hit calls [onResult] on this thread after [lock] is released.
     * The returned unsubscribe is a no-op for a hit. Otherwise the listener joins
     * the current [LogoJob] or a new one. Joining clears [LogoJob.cancelled] and,
     * when that job is still waiting behind background work, moves it ahead of that
     * background work. This class sets [LogoJob.cancelled] only by leaving it false;
     * [clear] uses [LogoJob.invalidated] instead. A new job starts immediately when
     * fewer than [maxInFlight] fetches are running, and otherwise waits in front of
     * background stations. [Executor.execute] runs after the lock is released.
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
        val ready = synchronized(lock) {
            val cached = images[key]
            if (cached != null) {
                hit = cached
                emptyList()
            } else {
                val existing = jobs[key]
                if (existing != null && !existing.finished && !existing.invalidated) {
                    existing.listeners += onResult
                    // Joining the shared job clears cancelled. Unsubscribe does not set it,
                    // so a row leaving the list does not stop the fetch already running.
                    existing.cancelled = false
                    promoteLocked(existing)
                    shared = existing
                    takeReadyLocked()
                } else {
                    retireReplacedIdentityLocked(request.uuid, key)
                    val job = newJob(key, request, visitGeneration)
                    job.listeners += onResult
                    jobs[key] = job
                    pendingDelivery += job
                    visibleWaiting.addLast(job)
                    started = job
                    takeReadyLocked()
                }
            }
        }
        val image = hit
        if (image != null) {
            onResult(image)
            return { }
        }
        submit(ready)
        val joined = shared
        if (joined != null) {
            return { unsubscribe(joined, onResult) }
        }
        val job = started ?: return { }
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
        if (job.mode == MODE_DISK) {
            runDisk(job)
            return
        }
        if (networkStep != null) {
            runStep(job)
            return
        }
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
            val released = releaseJob(key, job, image = null, deliver = false)
            submit(released.ready)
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
                val released = releaseJob(key, job, image = null, deliver = false)
                submit(released.ready)
                throw ex
            }
        }
        val released = releaseJob(key, job, image, deliver = true)
        submit(released.ready)
        val listeners = released.listeners ?: return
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
        val released = releaseJob(key, job, image = null, deliver = true)
        submit(released.ready)
        val listeners = released.listeners ?: return
        notify(job, listeners, null)
    }

    /**
     * Cache and drop [job] when it is still the current registration.
     *
     * [Released.listeners] is null when the job already finished, was invalidated, or
     * is no longer the job stored for [key]. In that case the map entry for a newer
     * job is left in place and nothing is cached. A non-null list is the listeners
     * to notify. The job stays in [pendingDelivery] until [notify] or [clear].
     * A dispatched job frees its slot, and [Released.ready] is the next work that
     * fits in [maxInFlight]. The caller submits that work outside [lock].
     *
     * A stored image is also recorded in [succeeded]. A null image for the current
     * visit is recorded in [failedThisVisit] so the next snapshot does not enqueue
     * it again. Neither record is a decoded bitmap.
     *
     * @param key Cache and job key this worker was started with.
     * @param job Worker identity. Compared with the registration, not with the key alone.
     * @param image Bitmap to cache. Null is not inserted.
     * @param deliver False for an [Error] exit, which removes the current job and
     *        notifies nobody.
     */
    private fun releaseJob(key: String, job: LogoJob, image: T?, deliver: Boolean): Released {
        synchronized(lock) {
            if (job.finished) {
                return Released(null, emptyList())
            }
            val current = !job.invalidated && jobs[key] === job
            job.finished = true
            val ready = freeAndPumpLocked(job)
            if (!current || !deliver) {
                pendingDelivery.remove(job)
                if (current) {
                    jobs.remove(key)
                }
                return Released(null, ready)
            }
            if (image != null) {
                images[key] = image
                succeeded += key
                failedThisVisit.remove(key)
            } else if (job.generation == visitGeneration) {
                failedThisVisit += key
            }
            jobs.remove(key)
            return Released(job.listeners.toList(), ready)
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
            if (job.listeners.isEmpty() && backgroundWaiting.contains(job).not() && visibleWaiting.remove(job)) {
                backgroundWaiting.addLast(job)
            }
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
     * Add [request] to the background queue when this visit still needs it.
     *
     * Caller holds [lock]. Skips a memory-cache hit, a previous success, a failure
     * already recorded for this visit, and a key that already has a job. A waiting
     * job for the same station with a different favicon or homepage is dropped.
     */
    private fun offerBackgroundLocked(request: StationLogoRequest) {
        val key = logoKey(request)
        retireReplacedIdentityLocked(request.uuid, key)
        if (key in succeeded || key in failedThisVisit || images.containsKey(key) || jobs.containsKey(key)) {
            return
        }
        val job = newJob(key, request, visitGeneration)
        jobs[key] = job
        pendingDelivery += job
        backgroundWaiting.addLast(job)
    }

    /**
     * Move [job] from the background queue to the end of the visible queue.
     * Caller holds [lock]. A job that has already been submitted stays where it is.
     */
    private fun promoteLocked(job: LogoJob) {
        if (job.dispatched) {
            return
        }
        if (backgroundWaiting.remove(job)) {
            visibleWaiting.addLast(job)
        }
    }

    /**
     * Drop every job that has not been submitted.
     * Caller holds [lock]. Running jobs are left registered so they can finish.
     */
    private fun retireWaitingLocked() {
        retireQueueLocked(visibleWaiting)
        retireQueueLocked(backgroundWaiting)
        retryWaiting.filter { it.listeners.isEmpty() }.toList().forEach { dropWaitingJobLocked(it) }
    }

    /** Mark each waiting job finished and forget it. Caller holds [lock]. */
    private fun retireQueueLocked(queue: ArrayDeque<LogoJob>) {
        while (queue.isNotEmpty()) {
            val job = queue.removeFirst()
            if (job.dispatched || job.finished) {
                continue
            }
            dropWaitingJobLocked(job)
        }
    }

    /** Forget a job that has not started its current attempt. Caller holds [lock]. */
    private fun dropWaitingJobLocked(job: LogoJob) {
        job.cancelRetry?.invoke()
        job.cancelRetry = null
        retryWaiting.remove(job)
        visibleWaiting.remove(job)
        backgroundWaiting.remove(job)
        job.finished = true
        job.invalidated = true
        if (jobs[job.key] === job) {
            jobs.remove(job.key)
        }
        pendingDelivery.remove(job)
    }

    /**
     * Drop waiting jobs for [uuid] whose logo identity is not [key].
     * Caller holds [lock]. A fetch that has already started is left running.
     */
    private fun retireReplacedIdentityLocked(uuid: String, key: String) {
        retireMatchingLocked(visibleWaiting, uuid, key)
        retireMatchingLocked(backgroundWaiting, uuid, key)
        retryWaiting.filter { it.request.uuid == uuid && it.key != key }.toList().forEach { dropWaitingJobLocked(it) }
    }

    /** Remove waiting jobs for [uuid] except [key]. Caller holds [lock]. */
    private fun retireMatchingLocked(queue: ArrayDeque<LogoJob>, uuid: String, key: String) {
        val kept = ArrayDeque<LogoJob>()
        while (queue.isNotEmpty()) {
            val job = queue.removeFirst()
            val replaced = !job.dispatched && !job.finished && job.request.uuid == uuid && job.key != key
            if (!replaced) {
                kept.addLast(job)
                continue
            }
            dropWaitingJobLocked(job)
        }
        queue.addAll(kept)
    }

    /**
     * Mark as many waiting jobs as [maxInFlight] allows as dispatched.
     * Caller holds [lock]. Visible jobs are taken before background jobs.
     * The caller submits the returned jobs outside the lock.
     */
    private fun takeReadyLocked(): List<LogoJob> {
        val ready = ArrayList<LogoJob>(maxInFlight + maxDisk)
        while (diskRead != null && diskInFlight < maxDisk) {
            val job = removeReadyLocked { it.mode == MODE_DISK } ?: break
            holdLocked(job, disk = true)
            ready.add(job)
        }
        while (inFlight < maxInFlight) {
            val job = removeReadyLocked { it.mode == MODE_NETWORK } ?: break
            holdLocked(job, disk = false)
            ready.add(job)
        }
        return ready
    }

    /** First matching ready job, visible queue before background. Caller holds [lock]. */
    private fun removeReadyLocked(accept: (LogoJob) -> Boolean): LogoJob? {
        fun scan(queue: ArrayDeque<LogoJob>): LogoJob? {
            val items = queue.iterator()
            while (items.hasNext()) {
                val job = items.next()
                if (job.finished || job.invalidated || jobs[job.key] !== job) {
                    items.remove()
                    continue
                }
                if (accept(job)) {
                    items.remove()
                    return job
                }
            }
            return null
        }
        return scan(visibleWaiting) ?: scan(backgroundWaiting)
    }

    /** Count [job] against the disk or network cap. Caller holds [lock]. */
    private fun holdLocked(job: LogoJob, disk: Boolean) {
        job.dispatched = true
        job.slotReleased = false
        if (disk) {
            diskInFlight++
        } else {
            inFlight++
            resolves[job.key] = (resolves[job.key] ?: 0) + 1
        }
    }

    /**
     * Free [job]'s slot when this completion owns it, then take the next waiting jobs.
     * Caller holds [lock].
     */
    private fun freeAndPumpLocked(job: LogoJob): List<LogoJob> {
        releaseHoldLocked(job)
        return takeReadyLocked()
    }

    /** Return the slot [job] holds. Caller holds [lock]. A second call does nothing. */
    private fun releaseHoldLocked(job: LogoJob) {
        if (!job.dispatched || job.slotReleased) {
            return
        }
        job.slotReleased = true
        if (job.mode == MODE_DISK) {
            diskInFlight--
        } else {
            inFlight--
        }
    }

    /**
     * Return the slot and allow [job] to be dispatched again.
     * Caller holds [lock]. The job stays registered.
     */
    private fun yieldHoldLocked(job: LogoJob): List<LogoJob> {
        releaseHoldLocked(job)
        job.dispatched = false
        job.slotReleased = false
        return takeReadyLocked()
    }

    /** Put [job] at the tail of the queue its listeners select. Caller holds [lock]. */
    private fun enqueueReadyLocked(job: LogoJob) {
        if (job.listeners.isNotEmpty()) {
            visibleWaiting.addLast(job)
        } else {
            backgroundWaiting.addLast(job)
        }
    }

    /**
     * True when another attempt is still wanted. A listener keeps it wanted after
     * the visit ends. A background job is wanted only while its visit is current.
     */
    private fun mayContinueLocked(job: LogoJob): Boolean {
        if (job.listeners.isNotEmpty()) {
            return true
        }
        return visitCountry != null && job.generation == visitGeneration
    }

    /** Submit [ready]. Disk jobs use [diskExecutor] when one was supplied. */
    private fun submit(ready: List<LogoJob>) {
        for (job in ready) {
            val pool = if (job.mode == MODE_DISK) diskExecutor ?: executor else executor
            try {
                pool.execute { fetch(job.key, job.request, job) }
            } catch (ex: Exception) {
                rejectSubmission(job.key, job, ex)
            }
        }
    }

    /** Read the disk cache. A hit decodes here. A miss or a bad image becomes a network job. */
    private fun runDisk(job: LogoJob) {
        val started = System.nanoTime()
        val counts = synchronized(lock) { countsLocked() }
        traceList("cache start job=${job.label} $counts")
        val bytes = try {
            diskRead?.invoke(job.request)
        } catch (ex: Exception) {
            traceLogo("io", ex)
            null
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000L
        if (bytes != null && bytes.isNotEmpty()) {
            val image = try {
                decode(bytes, "cache")
            } catch (ex: Exception) {
                traceLogo("io", ex)
                null
            } catch (ex: Error) {
                val released = releaseJob(job.key, job, image = null, deliver = false)
                traceList("cache end job=${job.label} outcome=error elapsedMs=$elapsed dispatched=${released.ready.isNotEmpty()}")
                submit(released.ready)
                throw ex
            }
            if (image != null) {
                val released = releaseJob(job.key, job, image, deliver = true)
                traceList(
                    "cache end job=${job.label} outcome=hit elapsedMs=$elapsed " +
                        "shown=${released.listeners?.isNotEmpty() == true} dispatched=${released.ready.isNotEmpty()}",
                )
                submit(released.ready)
                deliverReleased(job, released, image)
                return
            }
            traceList("cache end job=${job.label} outcome=unusable elapsedMs=$elapsed")
        } else {
            traceList("cache end job=${job.label} outcome=miss elapsedMs=$elapsed")
        }
        val ready = synchronized(lock) {
            if (job.finished) {
                emptyList()
            } else if (job.invalidated || jobs[job.key] !== job || !mayContinueLocked(job)) {
                releaseJob(job.key, job, image = null, deliver = true).ready
            } else {
                releaseHoldLocked(job)
                job.dispatched = false
                job.slotReleased = false
                job.mode = MODE_NETWORK
                enqueueReadyLocked(job)
                takeReadyLocked()
            }
        }
        submit(ready)
    }

    /**
     * One network attempt. A retry or a later source releases the slot before
     * the next station runs. The attempt that is inside [networkStep] still
     * holds the slot, including a lookup that has not returned.
     */
    private fun runStep(job: LogoJob) {
        val counts = synchronized(lock) { countsLocked() }
        traceList("network enter job=${job.label} $counts")
        val started = System.nanoTime()
        val slot = AtomicReference<HttpURLConnection?>()
        var step: ListLogoStep? = null
        var failure: Throwable? = null
        try {
            step = networkStep?.invoke(job.cursor, job.request, { isCancelled(job) }, slot, job.label)
        } catch (ex: Throwable) {
            failure = ex
            traceLogo("io", ex)
        } finally {
            try {
                slot.getAndSet(null)?.disconnect()
            } catch (ex: Throwable) {
                traceLogo("io", ex)
                if (ex is Error) {
                    failure = ex
                } else if (failure == null && ex is InterruptedException) {
                    failure = ex
                }
            }
        }
        val elapsed = (System.nanoTime() - started) / 1_000_000L
        val fatal = failure as? Error
        if (fatal != null) {
            val released = releaseJob(job.key, job, image = null, deliver = false)
            traceList("attempt end job=${job.label} outcome=error elapsedMs=$elapsed dispatched=${released.ready.isNotEmpty()}")
            submit(released.ready)
            throw fatal
        }
        if (failure != null || step == null) {
            if (failure is InterruptedException) {
                Thread.currentThread().interrupt()
            }
            val released = releaseJob(job.key, job, image = null, deliver = true)
            traceList("job end job=${job.label} outcome=failed elapsedMs=$elapsed shown=false dispatched=${released.ready.isNotEmpty()}")
            submit(released.ready)
            deliverReleased(job, released, null)
            return
        }
        when (val outcome = step) {
            is ListLogoStep.Done -> finishStep(job, outcome.logo, elapsed)
            is ListLogoStep.Retry -> scheduleStep(job, outcome.delayMs, outcome.nextAttempt, outcome.source, elapsed)
            ListLogoStep.Continue -> continueStep(job, elapsed)
            null -> Unit
        }
    }

    /** Decode a finished network step and deliver it once. */
    private fun finishStep(job: LogoJob, logo: ResolvedLogo?, elapsed: Long) {
        val image = if (logo == null) {
            null
        } else {
            try {
                decode(logo.bytes, logo.source)
            } catch (ex: Exception) {
                traceLogo("io", ex)
                null
            } catch (ex: Error) {
                val released = releaseJob(job.key, job, image = null, deliver = false)
                traceList("job end job=${job.label} outcome=error elapsedMs=$elapsed dispatched=${released.ready.isNotEmpty()}")
                submit(released.ready)
                throw ex
            }
        }
        val released = releaseJob(job.key, job, image, deliver = true)
        val outcome = if (image != null) "decoded" else "missing"
        traceList(
            "job end job=${job.label} outcome=$outcome elapsedMs=$elapsed " +
                "shown=${released.listeners?.isNotEmpty() == true} dispatched=${released.ready.isNotEmpty()}",
        )
        submit(released.ready)
        deliverReleased(job, released, image)
    }

    /** Release the slot and remember the next attempt time. Ready work is pumped first. */
    private fun scheduleStep(job: LogoJob, delayMs: Long, nextAttempt: Int, source: String, elapsed: Long) {
        var arm = false
        val ready = synchronized(lock) {
            if (job.finished) {
                emptyList()
            } else if (job.invalidated || jobs[job.key] !== job || !mayContinueLocked(job)) {
                releaseJob(job.key, job, image = null, deliver = true).ready
            } else {
                arm = true
                job.dueMs = nowMs() + delayMs
                retryWaiting.add(job)
                yieldHoldLocked(job)
            }
        }
        traceList(
            "retry schedule job=${job.label} source=$source attempt=$nextAttempt delayMs=$delayMs " +
                "elapsedMs=$elapsed dispatched=${ready.isNotEmpty()}",
        )
        submit(ready)
        if (!arm) {
            return
        }
        val cancel = try {
            scheduleRetry(delayMs) { onRetryDue(job) }
        } catch (ex: Exception) {
            traceLogo("rejected", ex)
            onRetryDue(job)
            return
        }
        synchronized(lock) {
            if (job.finished || !retryWaiting.contains(job)) {
                cancel()
            } else {
                job.cancelRetry = cancel
            }
        }
    }

    /** The next source is ready now. It waits behind work already in the queues. */
    private fun continueStep(job: LogoJob, elapsed: Long) {
        val ready = synchronized(lock) {
            if (job.finished) {
                emptyList()
            } else if (job.invalidated || jobs[job.key] !== job || !mayContinueLocked(job)) {
                releaseJob(job.key, job, image = null, deliver = true).ready
            } else {
                val already = yieldHoldLocked(job)
                enqueueReadyLocked(job)
                already + takeReadyLocked()
            }
        }
        traceList("attempt end job=${job.label} outcome=continue elapsedMs=$elapsed dispatched=${ready.isNotEmpty()}")
        submit(ready)
    }

    /** Move a due retry onto its priority queue. An early callback waits for the remaining delay. */
    private fun onRetryDue(job: LogoJob) {
        var again = 0L
        val ready = synchronized(lock) {
            if (job.finished || job.invalidated || jobs[job.key] !== job || !retryWaiting.contains(job)) {
                emptyList()
            } else if (nowMs() < job.dueMs) {
                again = job.dueMs - nowMs()
                emptyList()
            } else if (!mayContinueLocked(job)) {
                retryWaiting.remove(job)
                releaseJob(job.key, job, image = null, deliver = true).ready
            } else {
                retryWaiting.remove(job)
                job.cancelRetry = null
                enqueueReadyLocked(job)
                takeReadyLocked()
            }
        }
        submit(ready)
        if (again <= 0L) {
            return
        }
        val cancel = try {
            scheduleRetry(again) { onRetryDue(job) }
        } catch (ex: Exception) {
            traceLogo("rejected", ex)
            return
        }
        synchronized(lock) {
            if (job.finished || !retryWaiting.contains(job) || nowMs() >= job.dueMs) {
                cancel()
            } else {
                job.cancelRetry = cancel
            }
        }
    }

    /** Deliver [released] when it still has listeners. */
    private fun deliverReleased(job: LogoJob, released: Released, image: T?) {
        val listeners = released.listeners ?: return
        if (listeners.isEmpty()) {
            synchronized(lock) { pendingDelivery.remove(job) }
            return
        }
        deliver(job, listeners, image)
    }

    /** A job id with no address. The signature prefix changes when the favicon or homepage changes. */
    private fun newJob(key: String, request: StationLogoRequest, generation: Long): LogoJob {
        val job = LogoJob(key, request, generation)
        job.label = logoJobLabel(request)
        job.mode = if (diskRead != null) MODE_DISK else MODE_NETWORK
        return job
    }

    /**
     * Identifier safe to log. A uuid made of letters, digits, hyphens, and underscores
     * is kept. Anything else is replaced with a signature prefix, so a URL cannot appear.
     */
    private fun logoJobLabel(request: StationLogoRequest): String {
        val uuid = request.uuid
        val safe = uuid.isNotEmpty() && uuid.all { it.isLetterOrDigit() || it == '-' || it == '_' }
        val prefix = logoSignature(request).take(8)
        return if (safe) "$uuid-$prefix" else "h$prefix"
    }

    /** Queue counts. Caller holds [lock]. The text has no URL. */
    private fun countsLocked(): String {
        return "country=${visitCountry ?: "-"} generation=$visitGeneration " +
            "pendingVisible=${visibleWaiting.size} pendingBackground=${backgroundWaiting.size} " +
            "delayed=${retryWaiting.size} active=$inFlight"
    }

    /** [DesktopTrace] for the scheduler. A failure here does not change the queues. */
    private fun traceList(message: String) {
        try {
            DesktopTrace.event("list logo", message)
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
        } catch (_: Throwable) {
        }
    }

    /** Listeners to notify, and jobs that now have a free slot. [listeners] null means notify nobody. */
    private inner class Released(
        val listeners: List<(T?) -> Unit>?,
        val ready: List<LogoJob>,
    )

    /**
     * One shared fetch. Identity is the instance: a worker completes only this object.
     *
     * [listeners] are copied together when the job finishes while it is still current.
     *
     * @param key Cache key this job was registered under.
     * @param request Station this job resolves.
     * @param generation Visit that created this job. A late failure uses it to avoid marking a newer visit.
     */
    private inner class LogoJob(
        val key: String,
        val request: StationLogoRequest,
        val generation: Long,
    ) {
        /** Callbacks still interested in the result. Unsubscribe removes one entry. */
        val listeners = mutableListOf<(T?) -> Unit>()
        /** When true, [isCancelled] tells the resolver to stop. Not set by unsubscribe or [clear]. */
        var cancelled = false
        /** Set by [clear] or by dropping a job that has not started. A stale worker and a queued UI runnable both observe it. */
        var invalidated = false
        /** Set when a completion, a rejected submission, or a discarded wait has owned this job. A second path no-ops. */
        var finished = false
        /** True after the job has been counted against a slot and handed to [submit]. */
        var dispatched = false
        /** True after the current slot for this job has been returned. */
        var slotReleased = false
        /** [MODE_DISK] or [MODE_NETWORK]. Disk does not consume a network slot. */
        var mode: Int = MODE_NETWORK
        /** Resume point for [networkStep]. Unused by the one-shot [resolve] path. */
        val cursor = ListLogoCursor()
        /** Trace token. Not a URL. */
        var label: String = ""
        /** Cancels the pending retry callback. Null when none is armed. */
        var cancelRetry: (() -> Unit)? = null
        /** Earliest [nowMs] at which the retry may run. */
        var dueMs: Long = 0L
    }
}

/** Process-wide list-logo loader. Rows share it so a decoded bitmap survives leaving and re-entering the list. */
internal val stationListLogos = StationListLogoLoader(
    resolve = ::productionResolve,
    decode = { bytes, source -> decodeStationLogo(bytes, source, trace = false) },
    executor = stationListLogoExecutor,
    onUi = { runnable ->
        if (javax.swing.SwingUtilities.isEventDispatchThread()) {
            runnable.run()
        } else {
            javax.swing.SwingUtilities.invokeLater(runnable)
        }
    },
    diskRead = { request ->
        productionLogoCache().read(request.uuid, logoSignature(request))
    },
    diskExecutor = stationListLogoDiskExecutor,
    networkStep = { cursor, request, cancelled, slot, label ->
        stepListLogoNetwork(
            cursor,
            request,
            { url, stop -> httpFetch(url, stop, slot) },
            productionLogoCache(),
            cancelled,
            label,
        )
    },
    scheduleRetry = { delayMs, task ->
        val future = stationListLogoRetryTimer.schedule(task, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
        val cancel: () -> Unit = { future.cancel(false) }
        cancel
    },
)

/** Single daemon thread for track artwork, separate from the list-logo pool. */
internal val trackArtworkExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "track-artwork").apply { isDaemon = true }
}
