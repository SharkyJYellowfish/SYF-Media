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
    /** Radio Browser tags, comma-separated. Empty when the directory omitted them. */
    val tags: String = "",
    /** Radio Browser country name. Empty when the directory omitted it. */
    val country: String = "",
    /** Radio Browser language name. Empty when the directory omitted it. */
    val language: String = "",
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

    /** Drop operation-specific failure state before a new directory attempt. */
    fun prepareFreshAttempt() {}
}

/**
 * Every station request uses this page size: four visible full-width rows
 * plus four extra. First, subsequent, retry, and resume requests all send
 * limit=8. Offsets still advance by raw server rows.
 */
const val StationVisibleRows = 4
const val StationFirstBatchExtraRows = 4
const val StationBatchSize = StationVisibleRows + StationFirstBatchExtraRows
