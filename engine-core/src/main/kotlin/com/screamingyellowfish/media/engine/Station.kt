package com.screamingyellowfish.media.engine

/**
 * One Radio Browser station kept by [StationCatalog] and played by the desktop applet.
 * Stream URLs stay in this model for playback and are not written to traces.
 * Empty strings mean the directory omitted that field. [bitrate] is kilobits per second, or 0 when omitted.
 */
data class Station(
    /** Stable Radio Browser station identifier. Empty is not a selectable station. */
    val uuid: String,
    /** Display name. Leading spaces are significant to the station-list jump keys. */
    val name: String,
    /** ISO country code used to group the station under a country list. May be empty. */
    val countryCode: String,
    /** URL opened for playback. Not logged. */
    val streamUrl: String,
    /** Directory-reported original stream URL. Not logged. May match [streamUrl]. */
    val originalUrl: String,
    /** Station home page. Empty when omitted. Used as a logo fallback, not as the stream. */
    val homepage: String,
    /** Favicon URL from the directory. Empty when omitted. */
    val faviconUrl: String,
    /** Codec label such as MP3. Empty when omitted. */
    val codec: String,
    /** Bitrate in kbps. Zero when the directory omitted it or sent a non-positive value. */
    val bitrate: Int,
    /** Radio Browser tags, comma-separated. Empty when the directory omitted them. */
    val tags: String = "",
    /** Radio Browser country name. Empty when the directory omitted it. */
    val country: String = "",
    /** Radio Browser language name. Empty when the directory omitted it. */
    val language: String = "",
)

/**
 * One directory page. [rawCount] is the number of server rows, which can exceed
 * [stations] after blank-uuid rows are dropped. A short page means the country is complete.
 */
data class StationFetchResult(
    /** Host that answered, without a scheme. Empty only for a test double that does not name one. */
    val server: String,
    /** Unique stations parsed from this page, in server order. */
    val stations: List<Station>,
    /** Rows returned by the server before unique-uuid filtering. */
    val rawCount: Int,
)

/**
 * Blocking page fetch. Callers run this off the UI thread and honor [cancelled].
 * Implementations own their sockets and must not retain the caller's thread after return or throw.
 */
interface StationDirectory {
    /**
     * Fetches one country page. Called by [com.screamingyellowfish.media.applet.desktop.radio.StationLoader]
     * on a directory worker, never on the Swing thread.
     *
     * @param countryCode Country code already chosen by the engine. Not re-validated here.
     * @param offset Raw server-row offset, not a unique-station index.
     * @param limit Page size. Production calls pass [StationBatchSize].
     * @param cancelled Returns true when this generation was cancelled. Checked around network work.
     * @return The page from the host that answered.
     * @throws java.util.concurrent.CancellationException when [cancelled] becomes true.
     * @throws java.io.IOException when every attempt fails.
     */
    fun fetchPage(
        countryCode: String,
        offset: Int,
        limit: Int,
        cancelled: () -> Boolean,
    ): StationFetchResult

    /**
     * Drops operation-specific failure state before a retry or a country change.
     * The default does nothing. Radio Browser uses it to clear a cached host and a negative DNS result.
     */
    fun prepareFreshAttempt() {}
}

/**
 * Rows that fit in the station-list viewport. The desktop list is four 46 dp rows.
 * Page size does not depend on this fitting exactly after density rounding.
 */
const val StationVisibleRows = 4

/** Extra rows requested beyond [StationVisibleRows] so the next page is already buffered. */
const val StationFirstBatchExtraRows = 4

/**
 * Every station request uses this page size: four visible full-width rows
 * plus four extra. First, subsequent, retry, and resume requests all send
 * limit=8. Offsets still advance by raw server rows.
 */
const val StationBatchSize = StationVisibleRows + StationFirstBatchExtraRows
