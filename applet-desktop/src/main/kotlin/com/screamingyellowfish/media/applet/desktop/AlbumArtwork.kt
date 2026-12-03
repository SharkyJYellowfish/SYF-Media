package com.screamingyellowfish.media.applet.desktop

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
 * Player artwork bound to the current title. An ICY StreamUrl is not album art,
 * including when the player repeats that same address as its artwork field.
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

internal data class TrackIdentity(val artist: String, val title: String)

/**
 * Separate player fields are used as given, so a title may contain " - ".
 * A combined stream string is split only on one " - ". Any other shape is
 * left unmatched.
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

internal fun catalogSkipReason(artist: String, song: String, combined: String): String? {
    if (trackIdentity(artist, song, combined) != null) {
        return null
    }
    if (artist.isNotBlank() || song.isNotBlank()) {
        return "insufficient"
    }
    return if (combined.contains(" - ")) "ambiguous-separator" else "insufficient"
}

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

internal data class CatalogRelease(
    val id: String,
    val title: String,
    val status: String,
    val secondaryTypes: List<String>,
)

internal data class CatalogRecording(
    val id: String,
    val title: String,
    val disambiguation: String,
    val artist: String,
    val video: Boolean,
    val releases: List<CatalogRelease>,
)

internal sealed class RecordingSelection {
    data class Chosen(
        val recordingId: String,
        val recordingTitle: String,
        val releases: List<CatalogRelease>,
    ) : RecordingSelection()

    data class Rejected(val reason: String) : RecordingSelection()
}

internal fun selectRecording(recordings: List<CatalogRecording>, identity: TrackIdentity): RecordingSelection {
    val query = analyze(identity.title)
    val artist = normalizeArtist(identity.artist)
    val merged = mergeRecordings(recordings).filter { recording ->
        normalizeArtist(recording.artist) == artist
    }
    val sameSong = merged.filter { sameCore(it, query) }
    val exact = sameSong.filter { effectiveVersions(it) == query.versions }
    if (exact.isEmpty()) {
        return RecordingSelection.Rejected(if (sameSong.isEmpty()) "no-match" else "version")
    }
    val official = exact.filter { recording ->
        recording.releases.any { it.status.equals("Official", ignoreCase = true) }
    }
    val pool = if (official.isNotEmpty()) official else exact
    val ids = pool.map { it.id }.distinct()
    if (ids.size != 1) {
        return RecordingSelection.Rejected("ambiguous-recording")
    }
    val chosen = pool.first { it.id == ids.single() }
    val releases = chosen.releases
        .filter { it.id.isNotBlank() }
        .distinctBy { it.id }
        .sortedBy { releaseRank(it) }
        .take(MAX_RELEASE_TRIES)
    if (releases.isEmpty()) {
        return RecordingSelection.Rejected("no-release")
    }
    return RecordingSelection.Chosen(chosen.id, chosen.title, releases)
}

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

internal sealed class CatalogDecision {
    data class Matched(
        val bytes: ByteArray,
        val recordingId: String,
        val recordingTitle: String,
        val releaseId: String,
        val releaseTitle: String,
    ) : CatalogDecision()

    data class Rejected(val reason: String) : CatalogDecision()
}

/**
 * MusicBrainz recording search, then a Cover Art Archive front image for one
 * release of the matched recording. Callers pace and cache through [AlbumCatalog].
 */
internal class AlbumCatalog(
    private val fetch: (String, () -> Boolean, AtomicReference<HttpURLConnection?>?) -> LogoFetch,
    private val cache: LogoCache,
    private val pause: (Long) -> Unit = { Thread.sleep(it) },
) {
    private val memory = ConcurrentHashMap<String, CatalogDecision>()
    private var lastRequestAt = 0L

    fun resolve(
        identity: TrackIdentity,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): CatalogDecision {
        val key = catalogKey(identity)
        memory[key]?.let { return it }
        cache.read(key, CATALOG_SIGNATURE)?.let { bytes ->
            val cached = CatalogDecision.Matched(bytes, "cache", "", "cache", "")
            memory[key] = cached
            return cached
        }
        if (cancelled()) {
            return CatalogDecision.Rejected("cancelled")
        }
        val decision = search(identity, cancelled, slot)
        if (decision !is CatalogDecision.Rejected || decision.reason != "cancelled") {
            memory[key] = decision
        }
        when (decision) {
            is CatalogDecision.Matched -> {
                cache.write(key, CATALOG_SIGNATURE, decision.bytes)
                DesktopTrace.event(
                    "playback artwork",
                    "result=matched source=catalog recording=${decision.recordingId} release=${decision.releaseId}",
                )
            }
            is CatalogDecision.Rejected -> {
                if (decision.reason != "cancelled") {
                    DesktopTrace.event(
                        "playback artwork",
                        "result=absent reason=${decision.reason} source=catalog",
                    )
                }
            }
        }
        return decision
    }

    private fun search(
        identity: TrackIdentity,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): CatalogDecision {
        val first = fetchRecordings(identity, 0, cancelled, slot)
        if (first.error != null) {
            return CatalogDecision.Rejected(first.error)
        }
        val firstSelection = selectRecording(first.recordings, identity)
        val selection = if (firstSelection is RecordingSelection.Rejected && first.recordings.size >= SEARCH_LIMIT) {
            if (firstSelection.reason == "ambiguous-recording") {
                firstSelection
            } else {
                val second = fetchRecordings(identity, SEARCH_LIMIT, cancelled, slot)
                if (second.error != null) {
                    return CatalogDecision.Rejected(second.error)
                }
                val combined = selectRecording(first.recordings + second.recordings, identity)
                if (combined is RecordingSelection.Chosen && second.recordings.size >= SEARCH_LIMIT) {
                    RecordingSelection.Rejected("ambiguous-recording")
                } else {
                    combined
                }
            }
        } else {
            firstSelection
        }
        val chosen = selection as? RecordingSelection.Chosen
            ?: return CatalogDecision.Rejected((selection as RecordingSelection.Rejected).reason)
        for (release in chosen.releases) {
            if (cancelled()) {
                return CatalogDecision.Rejected("cancelled")
            }
            when (val front = fetchFront(release.id, cancelled, slot)) {
                is FrontResult.Image -> {
                    return CatalogDecision.Matched(
                        front.bytes,
                        chosen.recordingId,
                        chosen.recordingTitle,
                        release.id,
                        release.title,
                    )
                }
                FrontResult.Throttled -> return CatalogDecision.Rejected("throttled")
                FrontResult.Cancelled -> return CatalogDecision.Rejected("cancelled")
                FrontResult.Missing -> Unit
            }
        }
        return CatalogDecision.Rejected("no-cover")
    }

    private fun fetchRecordings(
        identity: TrackIdentity,
        offset: Int,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): RecordingPage {
        val query = "recording:\"${lucene(identity.title)}\" AND artist:\"${lucene(identity.artist)}\""
        val encoded = URLEncoder.encode(query, Charsets.UTF_8)
        val url = "https://musicbrainz.org/ws/2/recording/?fmt=json&limit=$SEARCH_LIMIT&offset=$offset&query=$encoded"
        val fetched = pacedFetch(url, cancelled, slot)
        if (fetched.error == "cancelled" || cancelled()) {
            return RecordingPage(emptyList(), "cancelled")
        }
        if (fetched.transient || fetched.status == 503) {
            val retried = pacedFetch(url, cancelled, slot)
            if (retried.status !in 200..299 || retried.bytes.isEmpty()) {
                return RecordingPage(emptyList(), if (retried.status == 503) "throttled" else "network")
            }
            return RecordingPage(parseCatalogRecordings(retried.bytes.toString(Charsets.UTF_8)), null)
        }
        if (fetched.status !in 200..299 || fetched.bytes.isEmpty()) {
            return RecordingPage(emptyList(), "network")
        }
        val body = fetched.bytes.toString(Charsets.UTF_8)
        val parsed = parseCatalogRecordings(body)
        if (parsed.isEmpty() && body.contains("\"error\"")) {
            return RecordingPage(emptyList(), "throttled")
        }
        return RecordingPage(parsed, null)
    }

    private fun fetchFront(
        releaseId: String,
        cancelled: () -> Boolean,
        slot: AtomicReference<HttpURLConnection?>?,
    ): FrontResult {
        if (!releaseId.all { it.isLetterOrDigit() || it == '-' }) {
            return FrontResult.Missing
        }
        for (leaf in listOf("front-250", "front")) {
            val fetched = pacedFetch(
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
            if (fetched.transient || fetched.status == 503) {
                return FrontResult.Throttled
            }
        }
        return FrontResult.Missing
    }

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

private sealed class FrontResult {
    data class Image(val bytes: ByteArray) : FrontResult()
    data object Missing : FrontResult()
    data object Throttled : FrontResult()
    data object Cancelled : FrontResult()
}

internal val sharedAlbumCatalog: AlbumCatalog by lazy { productionAlbumCatalog() }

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

private data class RecordingPage(val recordings: List<CatalogRecording>, val error: String?)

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

private fun containsAddress(value: String): Boolean {
    val lower = value.lowercase()
    return lower.contains("://") || lower.contains("url=") || value.contains('@')
}

private fun mergeRecordings(recordings: List<CatalogRecording>): List<CatalogRecording> {
    return recordings.groupBy { it.id }.map { (_, group) ->
        val first = group.first()
        first.copy(releases = group.flatMap { it.releases }.distinctBy { it.id })
    }
}

private data class AnalyzedTitle(val core: String, val versions: Set<String>)

private fun sameCore(recording: CatalogRecording, query: AnalyzedTitle): Boolean {
    return analyze(recording.title).core == query.core ||
        analyze("${recording.title} ${recording.disambiguation}").core == query.core
}

private fun effectiveVersions(recording: CatalogRecording): Set<String> {
    val fromTitle = analyze("${recording.title} ${recording.disambiguation}").versions
    val versions = fromTitle + releaseVersions(recording)
    return if (recording.video) versions + "video" else versions
}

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

private fun releaseLooksAcoustic(release: CatalogRelease): Boolean {
    return release.secondaryTypes.any { it.equals("Acoustic", ignoreCase = true) } ||
        analyze(release.title).versions.contains("acoustic")
}

private fun releaseRank(release: CatalogRelease): Int {
    val official = release.status.equals("Official", ignoreCase = true)
    val live = release.secondaryTypes.any { it.equals("Live", ignoreCase = true) }
    return when {
        official && !live -> 0
        official -> 1
        else -> 2
    }
}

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
        else -> null
    }
}

private fun normalizeArtist(value: String): String {
    val text = normalize(value)
    return if (text.startsWith("the ") && text.length > 4) text.removePrefix("the ") else text
}

private fun normalize(value: String): String {
    val stripped = java.text.Normalizer.normalize(value, java.text.Normalizer.Form.NFD)
        .replace(Regex("\\p{M}+"), "")
    return stripped.lowercase()
        .replace('&', ' ')
        .replace(Regex("[^a-z0-9]+"), " ")
        .trim()
        .replace(Regex(" +"), " ")
}

private fun lucene(value: String): String {
    return value.replace("\\", "\\\\").replace("\"", "\\\"")
}

private fun artistCredit(recording: JsonObject): String {
    return buildString {
        for (element in recording.array("artist-credit")) {
            val credit = element as? JsonObject ?: continue
            append(credit.string("name"))
            append(credit.string("joinphrase"))
        }
    }
}

private fun catalogKey(identity: TrackIdentity): String {
    val digest = java.security.MessageDigest.getInstance("SHA-256")
    digest.update(normalizeArtist(identity.artist).toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(analyze(identity.title).core.toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(analyze(identity.title).versions.sorted().joinToString("\n").toByteArray(Charsets.UTF_8))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun JsonObject.string(name: String): String {
    return this[name]?.jsonPrimitive?.contentOrNull?.trim().orEmpty()
}

private fun JsonObject.array(name: String): JsonArray {
    return this[name] as? JsonArray ?: JsonArray(emptyList())
}

private val catalogJson = Json { ignoreUnknownKeys = true }

private const val SEARCH_LIMIT = 25
private const val MAX_RELEASE_TRIES = 4
private const val PACE_MS = 1_100L
private const val CATALOG_SIGNATURE = "catalog"

/**
 * MusicBrainz requires an application name and version. This project has no
 * published contact address, so none is invented here.
 */
internal const val CATALOG_USER_AGENT = "SYF-Media-Desktop/1.0 (desktop media player)"
