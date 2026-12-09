/**
 * Track-cover identity and the MusicBrainz / Cover Art Archive lookup.
 * Playback asks this path after player artwork is rejected. Station logos are
 * resolved by [resolveStationLogo], not here. Catalog requests reuse
 * [StationLogoRequest]: artist in `name`, title in `faviconUrl`, homepage `catalog`.
 */
package com.screamingyellowfish.media.applet.desktop

import com.screamingyellowfish.media.applet.desktop.radio.HttpStatusException
import com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.HttpURLConnection
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

/**
 * Avatar trace gate. 0 emits nothing. Any positive value emits the existing artwork lines.
 * Station logos, playback, and profiling do not read this.
 */
internal var avatarTraceLevel: Int = 0

/**
 * Player artwork bound to the current title. An ICY StreamUrl is not album art,
 * including when the player repeats that same address as its artwork field.
 *
 * @param text Now-playing text currently shown. Empty returns an empty string.
 * @param playerArtwork Artwork URL from the player. Empty returns an empty string.
 * @param playerArtworkTitle Text stored with [playerArtwork]. Compared to [text] with case-sensitive equality.
 * @param streamUrl ICY stream address. When it is not blank and equals [playerArtwork] ignoring case, the result is empty.
 * @return [playerArtwork] when the title matches and the URL is not that stream address. Otherwise empty.
 */



internal fun verifiedPlayerArtwork(
    text: String,
    playerArtwork: String,
    playerArtworkTitle: String,
    streamUrl: String,
): String {
    if (text.isEmpty() || playerArtwork.isEmpty() || playerArtworkTitle != text) {
        return ""
    }
    if (streamUrl.isNotBlank() && playerArtwork.equals(streamUrl, ignoreCase = true)) {
        return ""
    }
    return playerArtwork
}
/**
 * Artist and title a catalog search is allowed to use.
 *
 * @property artist Trimmed artist, at least two characters, with no address token.
 * @property title Trimmed title, at least two characters, with no address token. May itself contain ` - `.
 */


internal data class TrackIdentity(val artist: String, val title: String)
/**
 * Separate player fields are used as given, so a title may contain " - ".
 * A combined stream string is split only on one " - ". Any other shape is
 * left unmatched. Either side shorter than two characters, or either side
 * containing an address token ([containsAddress]), is also unmatched.
 *
 * @param artist Separate artist. Used with [song] when both trim to something.
 * @param song Separate title. A ` - ` inside it is kept.
 * @param combined Used only when [artist] or [song] trims to empty. Must split into exactly two parts on ` - `.
 * @return The identity, or null.
 */



internal fun trackIdentity(artist: String, song: String, combined: String): TrackIdentity? {
    val separateArtist = artist.trim()
    val separateSong = song.trim()
    if (separateArtist.isNotEmpty() && separateSong.isNotEmpty()) {
        return identityOrNull(separateArtist, separateSong)
    }
    val parts = combined.trim().split(" - ")
    if (parts.size != 2) {
        return null
    }
    return identityOrNull(parts[0], parts[1])
}
/**
 * Why [trackIdentity] returned null, for the playback trace.
 * Null when an identity was parsed. When [artist] or [song] is not blank, the
 * result is `insufficient` and [combined] is not consulted. When both are blank,
 * a [combined] value that contains ` - ` is `ambiguous-separator`, including a
 * two-part split that [identityOrNull] rejected. Every other failure is `insufficient`.
 *
 * @param artist Separate artist field.
 * @param song Separate title field.
 * @param combined Stream string used when the separate fields are blank.
 * @return Null, `insufficient`, or `ambiguous-separator`.
 */


internal fun catalogSkipReason(artist: String, song: String, combined: String): String? {
    if (trackIdentity(artist, song, combined) != null) {
        return null
    }
    if (artist.isNotBlank() || song.isNotBlank()) {
        return "insufficient"
    }
    return if (combined.contains(" - ")) "ambiguous-separator" else "insufficient"
}
/**
 * Request the playing screen hands to [StationArtwork].
 * A non-blank [artworkUrl] is stored in [StationLogoRequest.faviconUrl] with homepage `verified`.
 * Otherwise a parsed [trackIdentity] is stored with the artist in [StationLogoRequest.name],
 * the title in [StationLogoRequest.faviconUrl], and homepage `catalog`. The playing
 * screen treats homepage `catalog` as a catalog lookup and any other homepage as a direct image URL.
 *
 * @param stationUuid Copied to [StationLogoRequest.uuid]. Not the catalog cache id.
 * @param artist Separate artist field.
 * @param song Separate title field.
 * @param nowPlaying Combined stream string.
 * @param artworkUrl Direct image URL. When not blank, identity parsing is skipped.
 * @return The request, or null when there is no direct URL and no identity.
 */


internal fun playingArtworkRequest(
    stationUuid: String,
    artist: String,
    song: String,
    nowPlaying: String,
    artworkUrl: String,
): StationLogoRequest? {
    if (artworkUrl.isNotBlank()) {
        return StationLogoRequest(stationUuid, "", artworkUrl, "verified")
    }
    val identity = trackIdentity(artist, song, nowPlaying) ?: return null
    return StationLogoRequest(stationUuid, identity.artist, identity.title, "catalog")
}
/**
 * One MusicBrainz release attached to a recording. Blank ids are not parsed.
 */


internal data class CatalogRelease(
/** Release MBID. [selectRecording] drops a blank id. */

    val id: String,
/** Release title. An acoustic token here can mark the recording acoustic. */

    val title: String,
/** Release status, compared with `Official` ignoring case. */

    val status: String,
/** Release-group secondary types, such as `Live` or `Compilation`. */

    val secondaryTypes: List<String>,
)
/**
 * One MusicBrainz recording and the releases returned with it.
 * [mergeRecordings] unions releases that share [id].
 */


internal data class CatalogRecording(
/** Recording MBID. Selection sorts supported recordings by this. */

    val id: String,
/** Recording title. Version words here are removed to form the core. */

    val title: String,
/** Disambiguation comment. Included when the title core or versions are computed. */

    val disambiguation: String,
/** Joined artist-credit string, including join phrases. */

    val artist: String,
/** True when the JSON `video` boolean is true. Adds the version `video`. */

    val video: Boolean,
/** Releases parsed for this recording. May be empty. */

    val releases: List<CatalogRelease>,
/** Credit `name` values and nested artist names. Exact artist match uses these plus [artist]. */

    val creditedNames: List<String> = emptyList(),
/** Documented artist aliases. Matched only as a whole normalized name. */

    val aliases: List<String> = emptyList(),
)
/**
 * One release [AlbumCatalog] may ask the Cover Art Archive about.
 */


internal data class CoverCandidate(
/** Recording MBID this release was taken from. */

    val recordingId: String,
/** Recording title copied onto a match. */

    val recordingTitle: String,
/** Release whose id is requested. The id is non-blank. */

    val release: CatalogRelease,
/** `exact`, `alias`, or `collaboration`, from [artistMatch]. */

    val match: String,
)
/**
 * Result of [selectRecording]. Either a capped release list or a reject reason.
 */


internal sealed class RecordingSelection {
/**
     * Releases to try, already ordered and limited to [MAX_RELEASE_TRIES].
     *
     * @property candidates Non-empty when [selectRecording] returns this type.
     */

    data class Chosen(val candidates: List<CoverCandidate>) : RecordingSelection()
/**
     * No cover will be requested.
     * [selectRecording] uses `no-match`, `version`, or `no-release`.
     *
     * @property reason Machine token stored and traced by the caller.
     */


    data class Rejected(val reason: String) : RecordingSelection()
}
/**
 * A recording is supported when the title core and version set match and the
 * artist is an exact credit, a documented alias, or the named act in a
 * collaboration credit. Search score is not used. Several supported
 * recordings are ordered by id; a different artist or version is not included.
 *
 * Recordings that share an id are merged first. The core is [analyze] of the
 * title, also tried with the disambiguation appended. Versions are
 * [effectiveVersions]. When any exact recording has a release whose status is
 * `Official`, recordings with no such release are left out; otherwise every
 * exact recording stays. Each remaining release with a non-blank id is ordered
 * by [releaseRank], then by id. The flat list stops at [MAX_RELEASE_TRIES].
 * `no-match` means no same-core recording matched the artist. `version` means
 * the artist and core matched but the version set did not. `no-release` means
 * the exact pool had no release id left.
 *
 * @param recordings Search hits, possibly with the same recording on more than one row.
 * @param identity Artist and title to support. The raw title is analyzed, not compared as text.
 * @return [RecordingSelection.Chosen] or [RecordingSelection.Rejected].
 */



internal fun selectRecording(recordings: List<CatalogRecording>, identity: TrackIdentity): RecordingSelection {
    // Core, then artist, then version. Official releases replace the pool only
    // when at least one exact recording has one. Otherwise every exact recording stays.
    val query = analyze(identity.title)
    val merged = mergeRecordings(recordings)
    val titled = merged.filter { sameCore(it, query) }
    val supported = titled.mapNotNull { recording ->
        val match = artistMatch(recording, identity.artist) ?: return@mapNotNull null
        recording to match
    }
    val exact = supported.filter { (recording, _) -> effectiveVersions(recording) == query.versions }
    if (exact.isEmpty()) {
        val sameArtist = titled.filter { artistMatch(it, identity.artist) != null }
        return RecordingSelection.Rejected(if (sameArtist.isEmpty()) "no-match" else "version")
    }
    val official = exact.filter { (recording, _) ->
        recording.releases.any { it.status.equals("Official", ignoreCase = true) }
    }
    val pool = if (official.isNotEmpty()) official else exact
    val candidates = pool
        .sortedBy { it.first.id }
        .flatMap { (recording, match) ->
            recording.releases
                .filter { it.id.isNotBlank() }
                .distinctBy { it.id }
                .sortedWith(compareBy<CatalogRelease> { releaseRank(it) }.thenBy { it.id })
                .map { release -> CoverCandidate(recording.id, recording.title, release, match) }
        }
        .take(MAX_RELEASE_TRIES)
    if (candidates.isEmpty()) {
        return RecordingSelection.Rejected("no-release")
    }
    return RecordingSelection.Chosen(candidates)
}
/**
 * How [artist] matches [recording], or null. The query is [normalizeArtist].
 * A query shorter than two characters is null. `exact` is a normalized credit
 * name or the joined [CatalogRecording.artist]. `alias` is a normalized alias.
 * `collaboration` is the text before the first [COLLABORATION_MARKERS] hit in a
 * credit, when that head normalizes to the query. Exact wins over alias, and
 * alias over collaboration. A substring that is not one of those three is null.
 *
 * @param recording Credits, aliases, and joined artist to test.
 * @param artist Query artist.
 * @return `exact`, `alias`, `collaboration`, or null.
 */


internal fun artistMatch(recording: CatalogRecording, artist: String): String? {
    val query = normalizeArtist(artist)
    if (query.length < 2) {
        return null
    }
    val names = (recording.creditedNames + recording.artist).filter { it.isNotBlank() }
    if (names.any { normalizeArtist(it) == query }) {
        return "exact"
    }
    if (recording.aliases.any { normalizeArtist(it) == query }) {
        return "alias"
    }
    if (names.any { collaborationHead(it) == query }) {
        return "collaboration"
    }
    return null
}
/**
 * Recordings in a MusicBrainz JSON document. A body that does not parse, or a
 * root whose string `error` is not empty, returns an empty list. A recording
 * without an id or a title is skipped. A release without an id is skipped.
 * `video` is true only when that field is a JSON boolean true. Unknown keys
 * are ignored by [catalogJson]. A field read as a string or boolean that is a
 * JSON object or array throws from [JsonObject.string].
 *
 * @param body Response body.
 * @return Parsed recordings, or an empty list for a bad document or a root error.
 * @throws IllegalArgumentException when a string or boolean field is not a JSON primitive.
 */


internal fun parseCatalogRecordings(body: String): List<CatalogRecording> {
    val root = try {
        catalogJson.parseToJsonElement(body) as? JsonObject
    } catch (_: Exception) {
        null
    } ?: return emptyList()
    if (root.string("error").isNotEmpty()) {
        return emptyList()
    }
    return root.array("recordings").mapNotNull { element ->
        val recording = element as? JsonObject ?: return@mapNotNull null
        val id = recording.string("id")
        val title = recording.string("title")
        if (id.isEmpty() || title.isEmpty()) {
            return@mapNotNull null
        }
        CatalogRecording(
            id = id,
            title = title,
            disambiguation = recording.string("disambiguation"),
            artist = artistCredit(recording),
            video = recording["video"]?.jsonPrimitive?.booleanOrNull == true,
            creditedNames = creditNames(recording),
            aliases = creditAliases(recording),
            releases = recording.array("releases").mapNotNull { releaseElement ->
                val release = releaseElement as? JsonObject ?: return@mapNotNull null
                val releaseId = release.string("id")
                if (releaseId.isEmpty()) {
                    return@mapNotNull null
                }
                val group = release["release-group"] as? JsonObject
                CatalogRelease(
                    id = releaseId,
                    title = release.string("title"),
                    status = release.string("status"),
                    secondaryTypes = group?.array("secondary-types")?.mapNotNull { type ->
                        (type as? kotlinx.serialization.json.JsonPrimitive)?.contentOrNull
                    }.orEmpty(),
                )
            },
        )
    }
}
/**
 * Outcome of [AlbumCatalog.resolve]. A match carries cover bytes. A rejection carries a reason.
 */


internal sealed class CatalogDecision {
/**
     * Cover bytes for one release, or a disk-cache hit.
     * A disk hit uses `cache` for [recordingId], [releaseId], and [match], and leaves the titles empty.
     */

    data class Matched(
/** Cover image bytes. */

        val bytes: ByteArray,
/** Recording MBID, or `cache` for a disk hit. */

        val recordingId: String,
/** Recording title, or empty for a disk hit. */

        val recordingTitle: String,
/** Release MBID, or `cache` for a disk hit. */

        val releaseId: String,
/** Release title, or empty for a disk hit. */

        val releaseTitle: String,
/** `exact`, `alias`, `collaboration`, or `cache`. */

        val match: String,
    ) : CatalogDecision()
/**
     * No cover was stored.
     * Reasons produced here include `cancelled`, `throttled`, `network`, `no-match`,
     * `version`, `no-release`, and `no-cover`.
     *
     * @property reason Machine token. `cancelled` is not remembered.
     * @property retryAfterMs Retry-After milliseconds for `throttled`, otherwise 0. The memory hold may clamp it.
     */


    data class Rejected(val reason: String, val retryAfterMs: Long = 0) : CatalogDecision()
}
/**
 * MusicBrainz recording search, then a Cover Art Archive front image for one
 * release of the matched recording. Callers pace and cache through [AlbumCatalog].
 *
 * [resolve] returns a remembered decision while [clock] is still before its hold.
 * A match is held until [Long.MAX_VALUE]. A rejection is held for [cooldownMs].
 * `cancelled` is not held. A disk hit is returned as [CatalogDecision.Matched]
 * with recording, release, and match set to `cache`, and is then held as a match.
 *
 * @param fetch One HTTP call. Production uses [httpFetch].
 * @param cache Disk store. The id is [catalogKey] and the signature is [CATALOG_SIGNATURE].
 * @param pause Wait for pacing and for a retry. The default is [Thread.sleep].
 * @param clock Milliseconds used for memory holds. The default is [System.currentTimeMillis]. Pacing uses [System.nanoTime] instead.
 */



internal class AlbumCatalog(
/** One HTTP call. Production passes [httpFetch] with the catalog accept header and user agent. */

    private val fetch: (String, () -> Boolean, AtomicReference<HttpURLConnection?>?) -> LogoFetch,
/** Disk store. Reads and writes use [catalogKey] and [CATALOG_SIGNATURE]. */

    private val cache: LogoCache,
/** Wait for [pacedFetch] and for [fetchBudget]. The default is [Thread.sleep]. */

    private val pause: (Long) -> Unit = { Thread.sleep(it) },
/** Milliseconds for memory holds. The default is [System.currentTimeMillis]. Not used for pacing. */

    private val clock: () -> Long = { System.currentTimeMillis() },
) {
/** Decisions still inside their hold, keyed by [catalogKey]. */

    private val memory = ConcurrentHashMap<String, HeldDecision>()
/** [System.nanoTime] of the last catalog HTTP call. Zero means no call has been made yet. */

    private var lastRequestAt = 0L
/**
     * Memory, then disk, then [search]. A memory hit whose [HeldDecision.until] is still
     * ahead of [clock] is returned as stored. An expired entry is removed. A disk hit
     * is remembered as a match and returned without a catalog trace. A search result
     * other than `cancelled` is remembered. A match is also written to [cache].
     * A non-cancelled rejection is traced as `result=absent`. A match is traced with
     * the match token, recording id, and release id.
     *
     * @param identity Track to look up. The cache id is [catalogKey], not the raw strings.
     * @param cancelled Checked before the search and between cover candidates.
     * @param slot Connection slot passed to [fetch].
     * @return The remembered, cached, or freshly searched decision.
     * @throws InterruptedException when [pause] throws it during pacing or a retry.
     */


    fun resolve(
        identity: TrackIdentity,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): CatalogDecision {
        val key = catalogKey(identity)
        memory[key]?.let { held ->
            if (clock() < held.until) {
                return held.decision
            }
            memory.remove(key)
        }
        cache.read(key, CATALOG_SIGNATURE)?.let { bytes ->
            val cached = CatalogDecision.Matched(bytes, "cache", "", "cache", "", "cache")
            remember(key, cached)
            return cached
        }
        if (cancelled()) {
            return CatalogDecision.Rejected("cancelled")
        }
        val decision = search(identity, cancelled, slot)
        if (decision !is CatalogDecision.Rejected || decision.reason != "cancelled") {
            remember(key, decision)
        }
        when (decision) {
            is CatalogDecision.Matched -> {
                cache.write(key, CATALOG_SIGNATURE, decision.bytes)
                if (avatarTraceLevel > 0) {
                    DesktopTrace.event(
                        "playback artwork",
                        "result=matched source=catalog match=${decision.match} recording=${decision.recordingId} release=${decision.releaseId}",
                    )
                }
            }
            is CatalogDecision.Rejected -> {
                if (decision.reason != "cancelled" && avatarTraceLevel > 0) {
                    DesktopTrace.event(
                        "playback artwork",
                        "result=absent reason=${decision.reason} source=catalog",
                    )
                }
            }
        }
        return decision
    }
/**
     * One MusicBrainz page, then a second page at offset [SEARCH_LIMIT] only when
     * the first page has at least [SEARCH_LIMIT] recordings and [selectRecording]
     * rejected it as `no-match` or `version`. Cover candidates are tried in order.
     * Each release asks for `front-250`, then `front`. A missing front tries the
     * next candidate. `throttled` or `cancelled` stops the whole search. No image
     * from any candidate is `no-cover`.
     *
     * @param identity Track passed to the search query and to [selectRecording].
     * @param cancelled Checked before each cover.
     * @param slot Connection slot for the search and the cover fetches.
     * @return A match, or a rejection from the search, the selection, or the covers.
     * @throws InterruptedException when a paced or retried fetch's pause throws it.
     */


    private fun search(
        identity: TrackIdentity,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): CatalogDecision {
        val first = fetchRecordings(identity, 0, cancelled, slot)
        if (first.error != null) {
            return CatalogDecision.Rejected(first.error, first.retryAfterMs)
        }
        var recordings = first.recordings
        var selection = selectRecording(recordings, identity)
        val needsAnotherPage = selection is RecordingSelection.Rejected &&
            selection.reason in setOf("no-match", "version") &&
            first.recordings.size >= SEARCH_LIMIT
        if (needsAnotherPage) {
            val second = fetchRecordings(identity, SEARCH_LIMIT, cancelled, slot)
            if (second.error != null) {
                return CatalogDecision.Rejected(second.error, second.retryAfterMs)
            }
            recordings = first.recordings + second.recordings
            selection = selectRecording(recordings, identity)
        }
        val chosen = selection as? RecordingSelection.Chosen
            ?: return CatalogDecision.Rejected((selection as RecordingSelection.Rejected).reason)
        for (candidate in chosen.candidates) {
            if (cancelled()) {
                return CatalogDecision.Rejected("cancelled")
            }
            when (val front = fetchFront(candidate.release.id, cancelled, slot)) {
                is FrontResult.Image -> {
                    return CatalogDecision.Matched(
                        front.bytes,
                        candidate.recordingId,
                        candidate.recordingTitle,
                        candidate.release.id,
                        candidate.release.title,
                        candidate.match,
                    )
                }
                is FrontResult.Throttled -> return CatalogDecision.Rejected("throttled", front.retryAfterMs)
                FrontResult.Cancelled -> return CatalogDecision.Rejected("cancelled")
                FrontResult.Missing -> Unit
            }
        }
        return CatalogDecision.Rejected("no-cover")
    }
/**
     * Holds [decision] under [key]. A match is held until [Long.MAX_VALUE].
     * A rejection is held until [clock] plus [cooldownMs].
     *
     * @param key [catalogKey] for this track.
     * @param decision Decision to return from later [resolve] calls.
     */


    private fun remember(key: String, decision: CatalogDecision) {
        val until = when (decision) {
            is CatalogDecision.Matched -> Long.MAX_VALUE
            is CatalogDecision.Rejected -> clock() + cooldownMs(decision)
        }
        memory[key] = HeldDecision(decision, until)
    }
/**
     * One MusicBrainz recording query: the title and artist quoted, Lucene-escaped
     * by [lucene], with `limit` [SEARCH_LIMIT] and the given offset. `cancelled`
     * returns that reason. Status 503 or 429, or error `throttled`, returns
     * `throttled` with the response Retry-After. Any other non-2xx status, or an
     * empty body, returns `network`. A 2xx body is parsed by [recordingPage].
     *
     * @param identity Title and artist placed in the query.
     * @param offset Zero for the first page, [SEARCH_LIMIT] for the second.
     * @param cancelled Ends the budget as `cancelled`.
     * @param slot Connection slot.
     * @return A page, with [RecordingPage.error] set when the page is not usable.
     * @throws InterruptedException when the fetch pause throws it.
     */


    private fun fetchRecordings(
        identity: TrackIdentity,
        offset: Int,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): RecordingPage {
        val query = "recording:\"${lucene(identity.title)}\" AND artist:\"${lucene(identity.artist)}\""
        val encoded = URLEncoder.encode(query, Charsets.UTF_8)
        val url = "https://musicbrainz.org/ws/2/recording/?fmt=json&limit=$SEARCH_LIMIT&offset=$offset&query=$encoded"
        val fetched = fetchBudget("catalog-search", url, cancelled, slot)
        if (fetched.error == "cancelled" || cancelled()) {
            return RecordingPage(emptyList(), "cancelled", 0)
        }
        if (fetched.status == 503 || fetched.status == 429 || fetched.error == "throttled") {
            return RecordingPage(emptyList(), "throttled", fetched.retryAfterMs)
        }
        if (fetched.status !in 200..299 || fetched.bytes.isEmpty()) {
            return RecordingPage(emptyList(), "network", 0)
        }
        return recordingPage(fetched)
    }
/**
     * Parses a 2xx search body. An empty recording list whose body contains `"error"`
     * is returned as `throttled` with the fetch's Retry-After. Any other parse,
     * including an empty recording list without that text, is a page with a null error.
     *
     * @param fetched Search response already known to be 2xx and non-empty.
     * @return Parsed recordings, or a throttled page.
     */


    private fun recordingPage(fetched: LogoFetch): RecordingPage {
        val body = fetched.bytes.toString(Charsets.UTF_8)
        val parsed = parseCatalogRecordings(body)
        if (parsed.isEmpty() && body.contains("\"error\"")) {
            return RecordingPage(emptyList(), "throttled", fetched.retryAfterMs)
        }
        return RecordingPage(parsed, null, 0)
    }
/**
     * Cover Art Archive image for [releaseId]. An id that is not letters, digits,
     * and `-` is [FrontResult.Missing] and is not requested. `front-250` is tried
     * first. The `front` fallback logs `fallback=front` before the request.
     * The first body [logoImageBytes] accepts is returned. Status 503 or 429, or
     * error `throttled`, returns [FrontResult.Throttled] without trying a later leaf
     * or a later release. Cancellation returns [FrontResult.Cancelled].
     *
     * @param releaseId Release MBID.
     * @param cancelled Ends the current leaf as cancelled.
     * @param slot Connection slot.
     * @return An image, missing, throttled, or cancelled.
     * @throws InterruptedException when the fetch pause throws it.
     */


    private fun fetchFront(
        releaseId: String,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): FrontResult {
        if (!releaseId.all { it.isLetterOrDigit() || it == '-' }) {
            return FrontResult.Missing
        }
        for (leaf in listOf("front-250", "front")) {
            if (leaf == "front" && avatarTraceLevel > 0) {
                DesktopTrace.event("catalog artwork", "fallback=front")
            }
            val fetched = fetchBudget(
                "catalog-cover",
                "https://coverartarchive.org/release/$releaseId/$leaf",
                cancelled,
                slot,
            )
            if (fetched.error == "cancelled" || cancelled()) {
                return FrontResult.Cancelled
            }
            val image = logoImageBytes(fetched)
            if (image != null) {
                return FrontResult.Image(image)
            }
            if (fetched.status == 503 || fetched.status == 429 || fetched.error == "throttled") {
                return FrontResult.Throttled(fetched.retryAfterMs)
            }
        }
        return FrontResult.Missing
    }
/**
     * Up to [NetworkRetry.MaxAttempts] calls to [pacedFetch]. Another call is made
     * only when [catalogRetryable] is true and an attempt remains. The wait is
     * [NetworkRetry.waitMs] for an [HttpStatusException] carrying the status and,
     * when positive, [LogoFetch.retryAfterMs]. That wait is capped by
     * [NetworkRetry.MaxDelayMs]. Each non-cancelled attempt is logged as
     * `catalog attempt` with the operation, the attempt numbers, whether another
     * try will follow, and the error or status. The URL is not logged.
     * A retryable result on the last allowed attempt also logs one
     * `result=failed` line for that operation and then returns. A success, a
     * cancellation, and a non-retryable rejection return with the per-attempt
     * line only. [DesktopTrace.event] keeps its own stderr failure handling.
     *
     * @param operation `catalog-search` or `catalog-cover`, written on the attempt line.
     * @param url Address to pace and fetch.
     * @param cancelled Returns error `cancelled` before an attempt and is not logged as an attempt.
     * @param slot Connection slot.
     * @return The fetch that will not be retried, or a cancelled fetch.
     * @throws InterruptedException when [pause] throws it.
     */


    private fun fetchBudget(
        operation: String,
        url: String,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): LogoFetch {
        var last = LogoFetch(0, "", ByteArray(0), "", true, "IOException")
        for (attempt in 0 until NetworkRetry.MaxAttempts) {
            if (cancelled()) {
                return LogoFetch(0, "", ByteArray(0), "", false, "cancelled")
            }
            val fetched = pacedFetch(url, cancelled, slot)
            last = fetched
            val retry = catalogRetryable(fetched) && attempt + 1 < NetworkRetry.MaxAttempts
            if (avatarTraceLevel > 0) {
                val reason = fetched.error.ifBlank { "status=${fetched.status}" }
                DesktopTrace.event(
                    "catalog attempt",
                    "operation=$operation attempt=${attempt + 1}/${NetworkRetry.MaxAttempts} retry=$retry reason=$reason",
                )
            }
            if (!retry) {
                // The per-attempt line already recorded this try. The summary is
                // only for a retryable result that stopped because the budget ended.
                if (catalogRetryable(fetched) && avatarTraceLevel > 0) {
                    DesktopTrace.event(
                        "catalog attempt",
                        "operation=$operation result=failed attempts=${NetworkRetry.MaxAttempts}",
                    )
                }
                return fetched
            }
            val wait = NetworkRetry.waitMs(
                HttpStatusException(fetched.status, fetched.retryAfterMs.takeIf { it > 0L }),
                attempt,
            )
            pause(wait)
        }
        return last
    }
/**
     * Waits until [PACE_MS] has been accounted for since [lastRequestAt], then calls [fetch].
     * The first call on this instance does not wait, because a zero [lastRequestAt]
     * is treated as already elapsed. Later waits use the gap measured at entry and
     * advance it in steps of at most 50 ms. [cancelled] during the wait returns
     * error `cancelled` and does not record a request time. [lastRequestAt] is set
     * to [System.nanoTime] immediately before [fetch].
     *
     * @param url Address passed to [fetch].
     * @param cancelled Checked during the wait and once more before the request.
     * @param slot Connection slot.
     * @return The fetch, or a cancelled [LogoFetch].
     * @throws InterruptedException when [pause] throws it.
     */


    private fun pacedFetch(
        url: String,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): LogoFetch {
        val now = System.nanoTime()
        val elapsed = if (lastRequestAt == 0L) PACE_MS else (now - lastRequestAt) / 1_000_000
        if (elapsed < PACE_MS) {
            var waited = 0L
            while (waited < PACE_MS - elapsed) {
                if (cancelled()) {
                    return LogoFetch(0, "", ByteArray(0), "", false, "cancelled")
                }
                val step = minOf(50L, PACE_MS - elapsed - waited)
                pause(step)
                waited += step
            }
        }
        if (cancelled()) {
            return LogoFetch(0, "", ByteArray(0), "", false, "cancelled")
        }
        lastRequestAt = System.nanoTime()
        return fetch(url, cancelled, slot)
    }
}
/**
 * A [CatalogDecision] returned from memory while [clock] is strictly before [until].
 *
 * @property decision Match or rejection to replay.
 * @property until Exclusive expiry, in the same clock as [AlbumCatalog]'s clock. [Long.MAX_VALUE] for a match.
 */


private data class HeldDecision(val decision: CatalogDecision, val until: Long)
/**
 * One search page. A null [error] is a usable page, even when [recordings] is empty.
 */


private data class RecordingPage(
/** Recordings parsed from this page. */

    val recordings: List<CatalogRecording>,
/** `cancelled`, `throttled`, `network`, or null when the page can be selected. */

    val error: String?,
/** Retry-After milliseconds copied from a throttled response, otherwise 0. */

    val retryAfterMs: Long,
)
/**
 * How long [decision] stays in memory. `throttled` clamps [CatalogDecision.Rejected.retryAfterMs]
 * to [MIN_THROTTLE_COOLDOWN_MS]..[MAX_THROTTLE_COOLDOWN_MS]. `network` is
 * [NETWORK_COOLDOWN_MS]. Every other reason, including `no-match` and `no-cover`,
 * is [DECISION_COOLDOWN_MS].
 *
 * @param decision Rejection being remembered.
 * @return Hold time in milliseconds.
 */


private fun cooldownMs(decision: CatalogDecision.Rejected): Long {
    return when (decision.reason) {
        "throttled" -> decision.retryAfterMs.coerceIn(MIN_THROTTLE_COOLDOWN_MS, MAX_THROTTLE_COOLDOWN_MS)
        "network" -> NETWORK_COOLDOWN_MS
        else -> DECISION_COOLDOWN_MS
    }
}
/**
 * One cover-leaf attempt inside [AlbumCatalog.fetchFront].
 */


private sealed class FrontResult {
/**
     * Bytes [logoImageBytes] accepted.
     *
     * @property bytes Cover image.
     */

    data class Image(val bytes: ByteArray) : FrontResult()
/** No accepted image from the leaves that were tried. The search may try another release. */

    data object Missing : FrontResult()
/**
     * A leaf returned 503, 429, or error `throttled`. The search stops.
     *
     * @property retryAfterMs Retry-After from that response, or 0.
     */

    data class Throttled(val retryAfterMs: Long) : FrontResult()
/** [cancelled] fired or the fetch returned error `cancelled`. */

    data object Cancelled : FrontResult()
}
/**
 * Catalog the playing screen resolves against. Built on first use by [productionAlbumCatalog].
 */


internal val sharedAlbumCatalog: AlbumCatalog by lazy { productionAlbumCatalog() }
/**
 * Catalog that fetches through [httpFetch] into [productionArtworkCache].
 * A MusicBrainz URL sends `Accept: application/json`. Any other URL sends the image accept value.
 * Both use [CATALOG_USER_AGENT]. Pacing and the memory clock keep their defaults.
 *
 * @return A new [AlbumCatalog]. The shared one is [sharedAlbumCatalog].
 */


internal fun productionAlbumCatalog(): AlbumCatalog {
    return AlbumCatalog(
        fetch = { url, cancelled, slot ->
            val json = url.contains("musicbrainz.org")
            httpFetch(
                url,
                cancelled,
                slot,
                accept = if (json) "application/json" else "image/*,*/*;q=0.1",
                userAgent = CATALOG_USER_AGENT,
            )
        },
        cache = productionArtworkCache(),
    )
}
/**
 * Builds a [TrackIdentity] when both trimmed values are at least two characters
 * and neither [containsAddress].
 *
 * @param artist Artist text, trimmed here.
 * @param title Title text, trimmed here.
 * @return The identity, or null.
 */


private fun identityOrNull(artist: String, title: String): TrackIdentity? {
    val cleanArtist = artist.trim()
    val cleanTitle = title.trim()
    if (cleanArtist.length < 2 || cleanTitle.length < 2) {
        return null
    }
    if (containsAddress(cleanArtist) || containsAddress(cleanTitle)) {
        return null
    }
    return TrackIdentity(cleanArtist, cleanTitle)
}
/**
 * True when [value] contains `://` or `url=` ignoring case, or contains `@`.
 *
 * @param value Artist or title text.
 * @return True when [identityOrNull] should reject it.
 */


private fun containsAddress(value: String): Boolean {
    val lower = value.lowercase()
    return lower.contains("://") || lower.contains("url=") || value.contains('@')
}
/**
 * Groups [recordings] by id. The first row keeps its recording fields.
 * Releases from the group are concatenated and then kept distinct by release id.
 *
 * @param recordings Search rows, in page order.
 * @return One row per recording id.
 */


private fun mergeRecordings(recordings: List<CatalogRecording>): List<CatalogRecording> {
    return recordings.groupBy { it.id }.map { (_, group) ->
        val first = group.first()
        first.copy(releases = group.flatMap { it.releases }.distinctBy { it.id })
    }
}
/**
 * Title after [normalize], split into words that are not version tokens and the version tokens that were removed.
 *
 * @property core Remaining words joined by a single space. This is what recording titles must share.
 * @property versions Version tokens found in the title, including a removed `radio edit` phrase.
 */


private data class AnalyzedTitle(val core: String, val versions: Set<String>)
/**
 * True when [analyze] of the recording title, or of the title plus the disambiguation, has [query]'s core.
 *
 * @param recording Recording whose title is compared.
 * @param query Analyzed requested title.
 * @return True when the cores are equal.
 */


private fun sameCore(recording: CatalogRecording, query: AnalyzedTitle): Boolean {
    return analyze(recording.title).core == query.core ||
        analyze("${recording.title} ${recording.disambiguation}").core == query.core
}
/**
 * Version set a recording must equal. Starts from [analyze] of the title plus
 * the disambiguation, adds [releaseVersions], and adds `video` when [CatalogRecording.video] is true.
 *
 * @param recording Recording to classify.
 * @return Version tokens. Empty for a plain studio title with no video flag.
 */


private fun effectiveVersions(recording: CatalogRecording): Set<String> {
    val fromTitle = analyze("${recording.title} ${recording.disambiguation}").versions
    val versions = fromTitle + releaseVersions(recording)
    return if (recording.video) versions + "video" else versions
}
/**
 * Versions implied only when every release agrees. An empty release list adds nothing.
 * `live` is added when every release has secondary type `Live`. `acoustic` is added
 * when every release passes [releaseLooksAcoustic]. One release that disagrees adds neither.
 *
 * @param recording Recording whose releases are inspected.
 * @return `live`, `acoustic`, both, or empty.
 */


private fun releaseVersions(recording: CatalogRecording): Set<String> {
    if (recording.releases.isEmpty()) {
        return emptySet()
    }
    val versions = mutableSetOf<String>()
    if (recording.releases.all { release -> release.secondaryTypes.any { it.equals("Live", ignoreCase = true) } }) {
        versions += "live"
    }
    if (recording.releases.all { releaseLooksAcoustic(it) }) {
        versions += "acoustic"
    }
    return versions
}
/**
 * True when a secondary type equals `Acoustic`, ignoring case, or the release title's version set contains `acoustic`.
 *
 * @param release Release to inspect.
 * @return True when this release counts as acoustic.
 */


private fun releaseLooksAcoustic(release: CatalogRelease): Boolean {
    return release.secondaryTypes.any { it.equals("Acoustic", ignoreCase = true) } ||
        analyze(release.title).versions.contains("acoustic")
}
/**
 * Sort key for releases of one recording. 0 is `Official` and not `Live`.
 * 1 is any other `Official` release, including a live one. 2 is everything else.
 * Status and `Live` are compared ignoring case. Equal ranks are then ordered by release id.
 *
 * @param release Release to rank.
 * @return 0, 1, or 2.
 */


private fun releaseRank(release: CatalogRelease): Int {
    val official = release.status.equals("Official", ignoreCase = true)
    val live = release.secondaryTypes.any { it.equals("Live", ignoreCase = true) }
    return when {
        official && !live -> 0
        official -> 1
        else -> 2
    }
}
/**
 * Normalizes [value], pulls the phrase `radio edit` out as a version, then
 * drops tokens [canonicalVersion] recognizes from the core. Parentheses do not
 * survive [normalize], so `(Live)` becomes the token `live`.
 *
 * @param value Title, disambiguation, or release title.
 * @return Core words and the version set found in them.
 */


private fun analyze(value: String): AnalyzedTitle {
    var text = normalize(value)
    val versions = mutableSetOf<String>()
    if (text.contains("radio edit")) {
        versions += "radio edit"
        text = text.replace("radio edit", " ")
    }
    val tokens = text.split(' ').filter { it.isNotEmpty() }
    val core = tokens.filter { canonicalVersion(it) == null }
    versions += tokens.mapNotNull { canonicalVersion(it) }
    return AnalyzedTitle(core.joinToString(" "), versions)
}
/**
 * Version token, or null when [token] stays in the title core.
 * `remix` and `rmx` become `remix`. `remaster` and `remastered` become `remaster`.
 * The other accepted tokens are `live`, `acoustic`, `instrumental`, `demo`,
 * `unplugged`, `extended`, `karaoke`, `reprise`, `dub`, and `cover`.
 *
 * @param token One normalized word.
 * @return The canonical version, or null.
 */


private fun canonicalVersion(token: String): String? {
    return when (token) {
        "live" -> "live"
        "remix", "rmx" -> "remix"
        "acoustic" -> "acoustic"
        "instrumental" -> "instrumental"
        "demo" -> "demo"
        "remaster", "remastered" -> "remaster"
        "unplugged" -> "unplugged"
        "extended" -> "extended"
        "karaoke" -> "karaoke"
        "reprise" -> "reprise"
        "dub" -> "dub"
        "cover" -> "cover"
        else -> null
    }
}
/**
 * [normalize], then a leading `the ` is removed when the result is longer than four characters.
 * The word `the` alone is kept. Title cores do not use this.
 *
 * @param value Artist or credit text.
 * @return The comparison key.
 */


private fun normalizeArtist(value: String): String {
    val text = normalize(value)
    return if (text.startsWith("the ") && text.length > 4) text.removePrefix("the ") else text
}
/**
 * NFD, marks removed, lowercased, `&` turned into a space, then every other
 * run that is not ASCII letters or digits turned into a single space.
 *
 * @param value Raw title or name.
 * @return Collapsed comparison text, possibly empty.
 */


private fun normalize(value: String): String {
    val stripped = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
    return stripped.lowercase()
        .replace('&', ' ')
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
        .replace(Regex(" +"), " ")
}
/**
 * Escapes `\` and `"` so [value] can sit inside a quoted Lucene term.
 * No other Lucene character is escaped.
 *
 * @param value Title or artist placed in the MusicBrainz query.
 * @return The escaped text.
 */


private fun lucene(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}
/**
 * Normalized text before the earliest [COLLABORATION_MARKERS] hit whose index is greater than zero.
 * A marker at the start does not count. The head is null when it normalizes to fewer than two characters.
 *
 * @param credit One credited name.
 * @return The head artist, or null when no marker applies.
 */


private fun collaborationHead(credit: String): String? {
    val lower = credit.lowercase()
    val index = COLLABORATION_MARKERS.map { lower.indexOf(it) }.filter { it > 0 }.minOrNull() ?: return null
    val head = normalizeArtist(credit.substring(0, index))
    return head.takeIf { it.length >= 2 }
}
/**
 * Distinct non-empty credit `name` values and nested artist `name` values, in document order.
 *
 * @param recording Recording object.
 * @return Names used for an exact or collaboration match.
 * @throws IllegalArgumentException when a name field is not a JSON primitive.
 */


private fun creditNames(recording: JsonObject): List<String> {
    return recording.array("artist-credit").flatMap { element ->
        val credit = element as? JsonObject ?: return@flatMap emptyList()
        val artist = credit["artist"] as? JsonObject
        listOf(credit.string("name"), artist?.string("name").orEmpty()).filter { it.isNotEmpty() }
    }.distinct()
}
/**
 * Distinct non-empty `name` values under each artist-credit's `aliases` array.
 *
 * @param recording Recording object.
 * @return Alias strings. An artist with no aliases contributes nothing.
 * @throws IllegalArgumentException when an alias name is not a JSON primitive.
 */


private fun creditAliases(recording: JsonObject): List<String> {
    return recording.array("artist-credit").flatMap { element ->
        val credit = element as? JsonObject ?: return@flatMap emptyList()
        val artist = credit["artist"] as? JsonObject ?: return@flatMap emptyList()
        artist.array("aliases").mapNotNull { alias ->
            (alias as? JsonObject)?.string("name")?.takeIf { it.isNotEmpty() }
        }
    }.distinct()
}
/**
 * Artist-credit `name` values concatenated with each credit's `joinphrase`, with no extra separator.
 *
 * @param recording Recording object.
 * @return The joined credit, possibly empty.
 * @throws IllegalArgumentException when a name or join phrase is not a JSON primitive.
 */


private fun artistCredit(recording: JsonObject): String {
    return buildString {
        for (element in recording.array("artist-credit")) {
            val credit = element as? JsonObject ?: continue
            append(credit.string("name"))
            append(credit.string("joinphrase"))
        }
    }
}
/**
 * SHA-256 hex of the normalized artist, a zero byte, the title core, a zero byte,
 * and the version tokens sorted and joined by a newline. The raw title is not hashed.
 * `The Eagles` and `Eagles` share the artist half. A live title does not share a key with the plain title.
 * [AlbumCatalog] uses this as the memory key and as the disk-cache id.
 *
 * @param identity Track to key.
 * @return 64 hexadecimal characters.
 */


private fun catalogKey(identity: TrackIdentity): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    digest.update(normalizeArtist(identity.artist).toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(analyze(identity.title).core.toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(analyze(identity.title).versions.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
    return digest.digest().joinToString("") { "%02x".format(it) }
}
/**
 * Trimmed string value of [name], or empty when the member is absent or JSON null.
 *
 * @receiver Object to read.
 * @param name Member name.
 * @return The trimmed text, or an empty string.
 * @throws IllegalArgumentException when the member is a JSON object or array.
 */


private fun JsonObject.string(name: String): String {
    return this[name]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
}
/**
 * [name] when it is a JSON array. Any other member, including a missing one, is an empty array.
 *
 * @receiver Object to read.
 * @param name Member name.
 * @return The array, or an empty array.
 */


private fun JsonObject.array(name: String): JsonArray {
    return this[name] as? JsonArray ?: JsonArray(emptyList())
}
/** Parser for MusicBrainz recording documents. Unknown keys are ignored. */


private val catalogJson = Json { ignoreUnknownKeys = true }
/** Page size of the MusicBrainz recording query, and the offset of the optional second page. */


private const val SEARCH_LIMIT = 25
/** Most release covers [selectRecording] will hand to [AlbumCatalog], across every chosen recording. */

private const val MAX_RELEASE_TRIES = 4
/**
 * Whether [AlbumCatalog.fetchBudget] may spend another attempt on [fetched].
 * `cancelled`, `too-large`, and `rejected-scheme` are false. `throttled` and
 * [LogoFetch.transient] are true. Any other status outside 200..299 is true,
 * which includes a non-transient 4xx a caller constructed that way.
 *
 * @param fetched Response from one paced call.
 * @return True when an attempt remains and this result should be retried.
 */

private fun catalogRetryable(fetched: LogoFetch): Boolean {
    if (fetched.error == "cancelled" || fetched.error == "too-large" || fetched.error == "rejected-scheme") {
        return false
    }
    if (fetched.error == "throttled" || fetched.transient) {
        return true
    }
    return fetched.status !in 200..299
}
/** Minimum spacing between catalog HTTP calls, in milliseconds. The first call of an [AlbumCatalog] does not wait. */


private const val PACE_MS = 1_100L
/** Shortest memory hold for a `throttled` rejection. A smaller Retry-After is raised to this. */

private const val MIN_THROTTLE_COOLDOWN_MS = 5_000L
/** Longest memory hold for a `throttled` rejection. A larger Retry-After is cut to this. */

private const val MAX_THROTTLE_COOLDOWN_MS = 60_000L
/** Memory hold for a rejection whose reason is `network`. */

private const val NETWORK_COOLDOWN_MS = 20_000L
/** Memory hold for a rejection that is neither `throttled` nor `network`. */

private const val DECISION_COOLDOWN_MS = 120_000L
/**
 * Signature stored beside catalog cover bytes. The cache id is [catalogKey], not this constant.
 * A disk hit is reported with recording, release, and match `cache`.
 */

private const val CATALOG_SIGNATURE = "catalog"
/**
 * Substrings [collaborationHead] searches for in a lowercased credit.
 * The earliest hit whose index is greater than zero wins. The spaces are part of each marker.
 */


private val COLLABORATION_MARKERS = listOf(
    " & ",
    " and ",
    " feat. ",
    " feat ",
    " featuring ",
    " with ",
    " x ",
    " vs. ",
    " vs ",
)
/**
 * MusicBrainz requires an application name and version. This project has no
 * published contact address, so none is invented here.
 */



internal const val CATALOG_USER_AGENT = "SYF-Media-Desktop/1.0 (desktop media player)"
