package com.screamingyellowfish.media.engine

/**
 * In-memory station lists for this JVM session. Merge is UUID-stable, pages
 * of [StationPageSize] advertise Load more, and a generation token drops
 * late responses from a previous country or retry.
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
    )

    enum class Status { Idle, Loading, Ready, Error }

    data class Work(
        val generation: Long,
        val countryCode: String,
        val offset: Int,
        val limit: Int,
        val append: Boolean,
        val page: Int,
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
     * Returns network work, or null when a successful session cache should be shown.
     * Retry always fetches page 0 again. Load more uses the next offset.
     */
    fun begin(countryCode: String, retry: Boolean, loadMore: Boolean): Work? {
        var notify = false
        val work = synchronized(lock) {
            val current = snapshots[countryCode]
            if (!retry && !loadMore && current?.status == Status.Ready) {
                return@synchronized null
            }
            generation += 1
            val gen = generation
            val append = loadMore && !retry && current != null && current.stations.isNotEmpty()
            val offset = if (append) current!!.nextOffset else 0
            val stations = if (append) current.stations else emptyList()
            snapshots[countryCode] = Snapshot(
                countryCode = countryCode,
                stations = stations,
                status = Status.Loading,
                error = null,
                hasMore = if (append) current.hasMore else false,
                nextOffset = offset,
                generation = gen,
            )
            notify = true
            Work(
                generation = gen,
                countryCode = countryCode,
                offset = offset,
                limit = StationPageSize,
                append = append,
                page = offset / StationPageSize + 1,
            )
        }
        if (notify) {
            notifyListeners()
        }
        return work
    }

    fun applySuccess(generation: Long, countryCode: String, page: List<Station>, rawCount: Int): Boolean {
        val applied = synchronized(lock) {
            val current = snapshots[countryCode] ?: return@synchronized false
            if (current.generation != generation) {
                return@synchronized false
            }
            val merged = LinkedHashMap<String, Station>()
            current.stations.forEach { merged[it.uuid] = it }
            page.forEach { station ->
                if (station.uuid.isNotEmpty()) {
                    merged.putIfAbsent(station.uuid, station)
                }
            }
            val stations = merged.values.toList()
            snapshots[countryCode] = Snapshot(
                countryCode = countryCode,
                stations = stations,
                status = Status.Ready,
                error = null,
                hasMore = rawCount >= StationPageSize,
                nextOffset = current.nextOffset + rawCount,
                generation = generation,
            )
            true
        }
        if (applied) {
            notifyListeners()
        }
        return applied
    }

    fun applyFailure(generation: Long, countryCode: String, message: String): Boolean {
        val applied = synchronized(lock) {
            val current = snapshots[countryCode] ?: return@synchronized false
            if (current.generation != generation) {
                return@synchronized false
            }
            snapshots[countryCode] = current.copy(status = Status.Error, error = message)
            true
        }
        if (applied) {
            notifyListeners()
        }
        return applied
    }

    fun wasStale(generation: Long, countryCode: String): Boolean {
        synchronized(lock) {
            return snapshots[countryCode]?.generation != generation
        }
    }

    private fun idle(countryCode: String): Snapshot {
        return Snapshot(countryCode, emptyList(), Status.Idle, null, false, 0, 0)
    }

    private fun notifyListeners() {
        val copy = synchronized(lock) { listeners.toList() }
        copy.forEach { it() }
    }
}
