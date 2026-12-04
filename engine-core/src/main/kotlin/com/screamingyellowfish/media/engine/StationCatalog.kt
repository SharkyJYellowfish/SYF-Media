package com.screamingyellowfish.media.engine

/**
 * In-memory station lists for this JVM session. Every page request uses
 * [StationBatchSize] (8). The UI only presents snapshots. Offsets advance by
 * raw server rows. UUID merge keeps the first-seen order. A generation token
 * drops stale responses after a country change or retry.
 */
class StationCatalog {
    data class Snapshot(
        val countryCode: String,
        val stations: List<Station>,
        val status: Status,
        val error: String?,
        val hasMore: Boolean,
        val nextOffset: Int,
        val generation: Long,
        val batchNumber: Int,
        val lastLimit: Int,
        val firstBatchPublished: Boolean,
        val inFlight: Boolean,
    )

    enum class Status { Idle, Loading, Complete, Error }

    data class Work(
        val generation: Long,
        val countryCode: String,
        val offset: Int,
        val limit: Int,
        val batchNumber: Int,
    )

    data class ApplyResult(
        val applied: Boolean,
        val addedUnique: Int,
        val rawCount: Int,
        val total: Int,
        val firstBatchPublished: Boolean,
        val complete: Boolean,
    )

    private val lock = Any()
    private var generation = 0L
    private val snapshots = mutableMapOf<String, Snapshot>()
    private val listeners = mutableListOf<() -> Unit>()

    fun addListener(listener: () -> Unit) {
        synchronized(lock) {
            listeners += listener
        }
    }

    fun snapshot(countryCode: String): Snapshot {
        synchronized(lock) {
            return snapshots[countryCode] ?: idle(countryCode)
        }
    }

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

    fun wasStale(generation: Long, countryCode: String): Boolean {
        synchronized(lock) {
            return snapshots[countryCode]?.generation != generation
        }
    }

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

    private fun notifyListeners() {
        val copy = synchronized(lock) { listeners.toList() }
        copy.forEach { it() }
    }
}
