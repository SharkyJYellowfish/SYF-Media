package com.screamingyellowfish.media.engine

/**
 * In-memory station lists for this JVM session. Every page request uses
 * [StationBatchSize] (8). The UI only presents snapshots. Offsets advance by
 * raw server rows. UUID merge keeps the first-seen order. A generation token
 * drops stale responses after a country change or retry.
 */
class StationCatalog {
    /**
     * Immutable view of one country. Callers must not assume a later [snapshot]
     * returns the same instance. All fields are updated together under the catalog lock.
     */
    data class Snapshot(
        /** Country this snapshot belongs to. */
        val countryCode: String,
        /** Unique stations in first-seen order. Empty before the first applied page. */
        val stations: List<Station>,
        /** Load phase. [Status.Loading] can still carry earlier [stations]. */
        val status: Status,
        /** Failure text, or null when the last applied result was not a failure. */
        val error: String?,
        /** True when another page may exist. False for a short page or an idle empty country. */
        val hasMore: Boolean,
        /** Next raw server offset. Advances by [ApplyResult.rawCount], not by unique stations. */
        val nextOffset: Int,
        /** Token that must match an in-flight response. Zero only on the synthetic idle snapshot. */
        val generation: Long,
        /** One-based count of batches started for this generation. */
        val batchNumber: Int,
        /** Limit sent for the latest batch. Zero on the synthetic idle snapshot. */
        val lastLimit: Int,
        /** True after any non-empty station list has been stored for this country. */
        val firstBatchPublished: Boolean,
        /** True while a batch is outstanding. A complete list is not in flight. */
        val inFlight: Boolean,
    )

    /** Load phase stored on [Snapshot.status]. */
    enum class Status {
        /** No request has been stored, or a cancelled incomplete list was released. */
        Idle,
        /** A batch is running, or a page was stored and more pages remain. */
        Loading,
        /** The last page was shorter than its limit. Rows are kept. */
        Complete,
        /** The current generation failed. Earlier rows are kept. */
        Error,
    }

    /**
     * One page the loader should fetch. Discard it when [generation] no longer matches the snapshot.
     */
    data class Work(
        /** Generation the response must cite. */
        val generation: Long,
        /** Country to request. */
        val countryCode: String,
        /** Raw server offset. */
        val offset: Int,
        /** Page size. Production work uses [StationBatchSize]. */
        val limit: Int,
        /** Batch number that will be reported for this request. */
        val batchNumber: Int,
    )

    /**
     * What [applySuccess] did. [applied] is false for a stale or unknown country,
     * and the other counts still echo the call's raw size with totals left at zero.
     */
    data class ApplyResult(
        /** True when this generation was still current and the snapshot changed. */
        val applied: Boolean,
        /** Stations inserted because their uuid was new and non-empty. */
        val addedUnique: Int,
        /** Server row count passed by the caller. */
        val rawCount: Int,
        /** Unique stations stored after the merge. Zero when [applied] is false. */
        val total: Int,
        /** True only on the transition from unpublished to a non-empty list. */
        val firstBatchPublished: Boolean,
        /** True when [rawCount] is less than the requested limit. */
        val complete: Boolean,
    )

    /** Guards [generation], [snapshots], and [listeners]. Notifications run outside it. */
    private val lock = Any()
    /** Monotonic token. Increased by [begin] and [abandon], not by a successful page. */
    private var generation = 0L
    /** Country code to the latest snapshot. Absent means [idle]. */
    private val snapshots = mutableMapOf<String, Snapshot>()
    /** Called after a snapshot change, outside [lock]. There is no removal. */
    private val listeners = mutableListOf<() -> Unit>()

    /**
     * Registers [listener] for later snapshot changes. The listener may run on the
     * directory worker or the caller of [applySuccess]. It must not re-enter the catalog
     * in a way that waits for this same notification. There is no unregister.
     */
    fun addListener(listener: () -> Unit) {
        synchronized(lock) {
            listeners += listener
        }
    }

    /**
     * Current snapshot, or a zeroed idle snapshot when this country has never been stored.
     * The idle instance is not inserted into the map.
     */
    fun snapshot(countryCode: String): Snapshot {
        synchronized(lock) {
            return snapshots[countryCode] ?: idle(countryCode)
        }
    }

    /**
     * First stored station with [uuid], searching every country in map order.
     * Null when the uuid is unknown. Empty uuid is not special-cased and will not match a stored station.
     */
    fun station(uuid: String): Station? {
        synchronized(lock) {
            snapshots.values.forEach { snap ->
                snap.stations.firstOrNull { it.uuid == uuid }?.let { return it }
            }
            return null
        }
    }

    /**
     * Start or resume a country. Complete caches return null. Incomplete lists
     * resume from [Snapshot.nextOffset]. Does not discard loaded rows.
     */
    fun start(countryCode: String): Work? {
        return begin(countryCode, retryFailedBatch = false)
    }

    /** Resume the failed offset without clearing earlier rows. */
    fun retry(countryCode: String): Work? {
        return begin(countryCode, retryFailedBatch = true)
    }

    /**
     * Arms the next page after a short-of-complete success. Null when the generation
     * changed, nothing remains, or the country is in [Status.Error].
     * Marks the snapshot in flight before returning.
     */
    fun nextBatch(countryCode: String, generation: Long): Work? {
        var notify = false
        val work = synchronized(lock) {
            val current = snapshots[countryCode] ?: return@synchronized null
            if (current.generation != generation || !current.hasMore || current.status == Status.Error) {
                return@synchronized null
            }
            snapshots[countryCode] = current.copy(
                status = Status.Loading,
                inFlight = true,
                batchNumber = current.batchNumber + 1,
                lastLimit = StationBatchSize,
            )
            notify = true
            Work(
                generation = generation,
                countryCode = countryCode,
                offset = current.nextOffset,
                limit = StationBatchSize,
                batchNumber = current.batchNumber + 1,
            )
        }
        if (notify) {
            notifyListeners()
        }
        return work
    }

    /**
     * Invalidates the current generation so an in-flight response cannot apply.
     * Keeps loaded rows. Error stays error; a list with more pages returns to [Status.Idle];
     * a finished non-empty list stays [Status.Complete].
     */
    fun abandon(countryCode: String) {
        var notify = false
        synchronized(lock) {
            val current = snapshots[countryCode] ?: return
            generation += 1
            snapshots[countryCode] = current.copy(
                generation = generation,
                inFlight = false,
                status = when {
                    current.status == Status.Error -> Status.Error
                    current.hasMore -> Status.Idle
                    current.stations.isEmpty() -> Status.Idle
                    else -> Status.Complete
                },
            )
            notify = true
        }
        if (notify) {
            notifyListeners()
        }
    }

    /**
     * Merges one page when [generation] is still current. Blank uuids are ignored.
     * Existing uuids keep the first-seen station. A page shorter than [requestedLimit]
     * completes the country and clears in-flight. Notifies listeners only when applied.
     *
     * @param page Stations parsed from this response.
     * @param rawCount Server rows, used for the next offset and the completion check.
     * @param requestedLimit Limit that was sent. Completion is [rawCount] &lt; this value.
     * @return Whether the page was stored. A stale generation returns applied false.
     */
    fun applySuccess(
        generation: Long,
        countryCode: String,
        page: List<Station>,
        rawCount: Int,
        requestedLimit: Int,
    ): ApplyResult {
        var result = ApplyResult(false, 0, rawCount, 0, firstBatchPublished = false, complete = false)
        val applied = synchronized(lock) {
            val current = snapshots[countryCode] ?: return@synchronized false
            if (current.generation != generation) {
                return@synchronized false
            }
            val merged = LinkedHashMap<String, Station>()
            current.stations.forEach { merged[it.uuid] = it }
            var added = 0
            page.forEach { station ->
                if (station.uuid.isNotEmpty() && merged.putIfAbsent(station.uuid, station) == null) {
                    added++
                }
            }
            val stations = merged.values.toList()
            val complete = rawCount < requestedLimit
            val firstPublished = !current.firstBatchPublished && stations.isNotEmpty()
            snapshots[countryCode] = current.copy(
                stations = stations,
                status = if (complete) Status.Complete else Status.Loading,
                error = null,
                hasMore = !complete,
                nextOffset = current.nextOffset + rawCount,
                batchNumber = current.batchNumber,
                lastLimit = requestedLimit,
                firstBatchPublished = current.firstBatchPublished || stations.isNotEmpty(),
                inFlight = !complete,
            )
            result = ApplyResult(
                applied = true,
                addedUnique = added,
                rawCount = rawCount,
                total = stations.size,
                firstBatchPublished = firstPublished,
                complete = complete,
            )
            true
        }
        if (applied) {
            notifyListeners()
        }
        return result
    }

    /**
     * Records [message] and clears in-flight when [generation] is current.
     * Loaded stations stay. Returns false for a stale or unknown country.
     */
    fun applyFailure(generation: Long, countryCode: String, message: String): Boolean {
        val applied = synchronized(lock) {
            val current = snapshots[countryCode] ?: return@synchronized false
            if (current.generation != generation) {
                return@synchronized false
            }
            snapshots[countryCode] = current.copy(
                status = Status.Error,
                error = message,
                inFlight = false,
            )
            true
        }
        if (applied) {
            notifyListeners()
        }
        return applied
    }

    /**
     * A cancelled batch that is still the current generation must not stay in flight.
     * A newer generation is left alone.
     */
    fun releaseCancelled(generation: Long, countryCode: String) {
        var notify = false
        synchronized(lock) {
            val current = snapshots[countryCode] ?: return
            if (current.generation != generation || !current.inFlight) {
                return
            }
            snapshots[countryCode] = current.copy(
                inFlight = false,
                status = when {
                    current.status == Status.Error -> Status.Error
                    current.hasMore -> Status.Idle
                    current.stations.isEmpty() -> Status.Idle
                    else -> Status.Complete
                },
            )
            notify = true
        }
        if (notify) {
            notifyListeners()
        }
    }

    /**
     * True when [countryCode] is unknown or its stored generation differs from [generation].
     * An equal generation is not stale, even if a newer request has not been started.
     */
    fun wasStale(generation: Long, countryCode: String): Boolean {
        synchronized(lock) {
            return snapshots[countryCode]?.generation != generation
        }
    }

    /**
     * Starts a generation. Returns null when a non-retry call finds a complete list,
     * an in-flight batch, or a loading list that already has rows.
     * Retry keeps the offset and rows, then still bumps [generation].
     * A fresh country starts at offset 0. Listeners run after the lock is released.
     */
    private fun begin(countryCode: String, retryFailedBatch: Boolean): Work? {
        var notify = false
        val work = synchronized(lock) {
            val current = snapshots[countryCode]
            if (!retryFailedBatch && current?.status == Status.Complete) {
                return@synchronized null
            }
            if (!retryFailedBatch && current?.inFlight == true) {
                return@synchronized null
            }
            if (!retryFailedBatch && current?.status == Status.Loading && current.stations.isNotEmpty()) {
                return@synchronized null
            }
            generation += 1
            val gen = generation
            val offset = if (retryFailedBatch || (current != null && current.nextOffset > 0 && current.stations.isNotEmpty())) {
                current?.nextOffset ?: 0
            } else {
                0
            }
            val stations = current?.stations ?: emptyList()
            val limit = StationBatchSize
            val batchNumber = if (offset == 0) 1 else (current?.batchNumber ?: 0) + 1
            snapshots[countryCode] = Snapshot(
                countryCode = countryCode,
                stations = stations,
                status = Status.Loading,
                error = null,
                hasMore = true,
                nextOffset = offset,
                generation = gen,
                batchNumber = batchNumber,
                lastLimit = limit,
                firstBatchPublished = current?.firstBatchPublished == true,
                inFlight = true,
            )
            notify = true
            Work(
                generation = gen,
                countryCode = countryCode,
                offset = offset,
                limit = limit,
                batchNumber = batchNumber,
            )
        }
        if (notify) {
            notifyListeners()
        }
        return work
    }

    /** Snapshot returned when a country has never been stored. Not inserted into the map. */
    private fun idle(countryCode: String): Snapshot {
        return Snapshot(
            countryCode = countryCode,
            stations = emptyList(),
            status = Status.Idle,
            error = null,
            hasMore = false,
            nextOffset = 0,
            generation = 0,
            batchNumber = 0,
            lastLimit = 0,
            firstBatchPublished = false,
            inFlight = false,
        )
    }

    /**
     * Invokes a copy of the listener list outside [lock]. A listener that calls back
     * into the catalog takes the lock itself. Exceptions from a listener propagate.
     */
    private fun notifyListeners() {
        val copy = synchronized(lock) { listeners.toList() }
        copy.forEach { it() }
    }
}
