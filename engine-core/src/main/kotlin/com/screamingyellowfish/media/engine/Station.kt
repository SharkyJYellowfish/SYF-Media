package com.screamingyellowfish.media.engine

/**
 * One Radio Browser station. Stream URLs stay in this model for playback later
 * and are not written to traces.
 */
data class Station(
    val uuid: String,
    val name: String,
    val countryCode: String,
    val streamUrl: String,
    val originalUrl: String,
    val homepage: String,
    val faviconUrl: String,
    val codec: String,
    val bitrate: Int,
)

data class StationFetchResult(
    val server: String,
    val stations: List<Station>,
    val rawCount: Int,
)

/**
 * Blocking page fetch. Callers run this off the UI thread and honor [cancelled].
 */
interface StationDirectory {
    fun fetchPage(
        countryCode: String,
        offset: Int,
        limit: Int,
        cancelled: () -> Boolean,
    ): StationFetchResult
}

const val StationPageSize = 100
