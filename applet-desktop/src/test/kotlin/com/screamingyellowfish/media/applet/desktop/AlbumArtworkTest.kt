package com.screamingyellowfish.media.applet.desktop

import com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

/**
 * Track identity, recording selection, catalog cache and cooldown, and an optional live lookup.
 */
class AlbumArtworkTest {
    /**
     * Separate artist and title keep a ` - ` inside the artist. A combined string
     * with one ` - ` splits into artist and title, including a parenthetical title.
     * Two separators, or no separator, return null. The skip reason is
     * `ambiguous-separator` for the two-separator string and `insufficient` for a
     * string with no separator. A parsed identity has a null skip reason.
     */
    @Test
    fun separateFieldsKeepADashAndACombinedStringSplitsOnlyOnce() {
        assertEquals(TrackIdentity("A - B", "Take It Easy"), trackIdentity("A - B", "Take It Easy", "ignored"))
        assertEquals(TrackIdentity("Eagles", "Take It Easy"), trackIdentity("", "", "Eagles - Take It Easy"))
        assertEquals(TrackIdentity("Eagles", "Take It Easy (Live)"), trackIdentity("", "", "Eagles - Take It Easy (Live)"))
        assertNull(trackIdentity("", "", "Eagles - Take It Easy - Live"))
        assertNull(trackIdentity("", "", "Take It Easy"))
        assertEquals("ambiguous-separator", catalogSkipReason("", "", "Eagles - Take It Easy - Live"))
        assertEquals("insufficient", catalogSkipReason("", "", "Take It Easy"))
        assertNull(catalogSkipReason("Eagles", "Take It Easy", "unused"))
    }

    /**
     * [verifiedPlayerArtwork] returns empty when the artwork URL equals the stream URL,
     * returns the artwork URL when it differs and the stored title equals the shown text,
     * and returns empty when the stored title is different.
     */
    @Test
    fun streamUrlIsNotVerifiedArtwork() {
        assertEquals(
            "",
            verifiedPlayerArtwork(
                "Eagles - Take It Easy",
                "https://covers.example/stream",
                "Eagles - Take It Easy",
                "https://covers.example/stream",
            ),
        )
        assertEquals(
            "https://covers.example/embedded",
            verifiedPlayerArtwork(
                "Eagles - Take It Easy",
                "https://covers.example/embedded",
                "Eagles - Take It Easy",
                "https://covers.example/stream",
            ),
        )
        assertEquals(
            "",
            verifiedPlayerArtwork("Eagles - Take It Easy", "https://covers.example/embedded", "Other", ""),
        )
    }

    /**
     * A plain title selects the studio recording and its compilation release.
     * A live title selects the live recording. A remix title selects the remix recording.
     * An instrumental title is rejected as `version`. The plain selection does not
     * include the acoustic, live, or remix recording ids.
     */
    @Test
    fun plainTitleMatchesTheStudioRecordingAndNotTheLiveOrRemixVersions() {
        val chosen = selectRecording(sampleRecordings(), TrackIdentity("Eagles", "Take It Easy")) as RecordingSelection.Chosen
        assertEquals("studio", chosen.candidates.first().recordingId)
        assertEquals("rel-comp", chosen.candidates.first().release.id)
        val live = selectRecording(sampleRecordings(), TrackIdentity("The Eagles", "Take It Easy (Live)")) as RecordingSelection.Chosen
        assertEquals("live", live.candidates.first().recordingId)
        val remix = selectRecording(sampleRecordings(), TrackIdentity("Eagles", "Take It Easy (Remix)")) as RecordingSelection.Chosen
        assertEquals("remix", remix.candidates.first().recordingId)
        assertEquals(
            "version",
            (selectRecording(sampleRecordings(), TrackIdentity("Eagles", "Take It Easy (Instrumental)")) as RecordingSelection.Rejected).reason,
        )
        val plain = selectRecording(sampleRecordings(), TrackIdentity("Eagles", "Take It Easy")) as RecordingSelection.Chosen
        assertEquals("studio", plain.candidates.first().recordingId)
        assertTrue(plain.candidates.none { it.recordingId == "acoustic" || it.recordingId == "live" || it.recordingId == "remix" })
    }

    /**
     * A query for the named act before ` & ` matches the studio collaboration and not the live row.
     * The same name as an alias matches with `alias`. Two studio recordings of one
     * plain title both stay eligible, ordered by recording id, and the match is `exact`.
     */
    @Test
    fun aCollaborationOrAliasMatchesAndSeveralRecordingsStayEligible() {
        val group = CatalogRecording(
            id = "feuer-studio",
            title = "Feuer",
            disambiguation = "",
            artist = "Ostbahn-Kurti & die Chefpartie",
            video = false,
            releases = listOf(release("rel-feuer", "Ostbahn-Kurti & Die Chefpartie", "Official", emptyList())),
            creditedNames = listOf("Ostbahn Kurti & Die Chefpartie", "Ostbahn-Kurti & die Chefpartie"),
        )
        val live = CatalogRecording(
            id = "feuer-live",
            title = "Feuer",
            disambiguation = "",
            artist = "Ostbahn Kurti & Die Chefpartie",
            video = false,
            releases = listOf(release("rel-live", "Live", "Official", listOf("Live"))),
            creditedNames = listOf("Ostbahn Kurti & Die Chefpartie"),
        )
        val chosen = selectRecording(listOf(group, live), TrackIdentity("Ostbahn Kurti", "Feuer")) as RecordingSelection.Chosen
        assertEquals("feuer-studio", chosen.candidates.first().recordingId)
        assertEquals("collaboration", chosen.candidates.first().match)
        val alias = group.copy(id = "alias-studio", artist = "Other Billing", creditedNames = listOf("Other Billing"), aliases = listOf("Ostbahn Kurti"))
        val aliased = selectRecording(listOf(alias), TrackIdentity("Ostbahn Kurti", "Feuer")) as RecordingSelection.Chosen
        assertEquals("alias", aliased.candidates.first().match)
        val several = selectRecording(
            sampleRecordings() + recording(
                "other-studio",
                "Take It Easy",
                releases = listOf(release("rel-other", "Another Compilation", "Official", listOf("Compilation"))),
            ),
            TrackIdentity("Eagles", "Take It Easy"),
        ) as RecordingSelection.Chosen
        assertEquals(listOf("other-studio", "studio"), several.candidates.map { it.recordingId }.distinct())
        assertEquals("exact", several.candidates.first().match)
    }

    /**
     * An Eagles selection does not include the other-artist or live recording.
     * Bee Gees, and an Eagles tribute name, are rejected as `no-match`.
     */
    @Test
    fun conflictingArtistsAndVersionsAreNotSelected() {
        val eagles = selectRecording(sampleRecordings(), TrackIdentity("Eagles", "Take It Easy")) as RecordingSelection.Chosen
        assertTrue(eagles.candidates.none { it.recordingId == "other-artist" || it.recordingId == "live" })
        assertEquals("no-match", (selectRecording(sampleRecordings(), TrackIdentity("Bee Gees", "Take It Easy")) as RecordingSelection.Rejected).reason)
        assertEquals(
            "no-match",
            (selectRecording(sampleRecordings(), TrackIdentity("Eagles Tribute", "Take It Easy")) as RecordingSelection.Rejected).reason,
        )
    }

    /**
     * The first resolve of a sample document matches the studio recording and
     * `rel-comp` after two fetches. The second resolve returns that same recording
     * id and does not fetch again. A catalog that always returns 503 with a
     * one-second Retry-After rejects as `throttled` without a cover request.
     * A second resolve at the same clock does not search again. Moving the clock
     * forward 60 seconds allows another search, which is still `throttled`.
     */
    @Test
    fun repeatedMetadataUsesTheCachedCoverAndAFailureDoesNotReplaceTheLogo() {
        val calls = AtomicInteger()
        val catalog = AlbumCatalog(
            fetch = { url, _, _ ->
                calls.incrementAndGet()
                when {
                    url.contains("musicbrainz.org") -> LogoFetch(200, "application/json", sampleJson().toByteArray(), url, false, "")
                    url.contains("/rel-comp/") -> LogoFetch(200, "image/png", byteArrayOf(1, 2, 3, 4), url, false, "")
                    else -> LogoFetch(404, "", ByteArray(0), url, false, "")
                }
            },
            cache = MemoryCatalogCache(),
            pause = {},
        )
        val first = catalog.resolve(TrackIdentity("Eagles", "Take It Easy"), { false }, null) as CatalogDecision.Matched
        val again = catalog.resolve(TrackIdentity("Eagles", "Take It Easy"), { false }, null) as CatalogDecision.Matched
        assertEquals("studio", first.recordingId)
        assertEquals("rel-comp", first.releaseId)
        assertEquals(first.recordingId, again.recordingId)
        assertEquals(2, calls.get())
        var coverCalls = 0
        var searches = 0
        var now = 0L
        val missed = AlbumCatalog(
            fetch = { url, _, _ ->
                if (url.contains("coverartarchive.org")) {
                    coverCalls++
                } else {
                    searches++
                }
                LogoFetch(503, "", ByteArray(0), url, true, "", 1_000)
            },
            cache = MemoryCatalogCache(),
            pause = {},
            clock = { now },
        )
        val rejected = missed.resolve(TrackIdentity("Eagles", "Take It Easy"), { false }, null) as CatalogDecision.Rejected
        assertEquals("throttled", rejected.reason)
        assertEquals(0, coverCalls)
        val duringCooldown = missed.resolve(TrackIdentity("Eagles", "Take It Easy"), { false }, null) as CatalogDecision.Rejected
        assertEquals("throttled", duringCooldown.reason)
        val searchesDuringCooldown = searches
        now += 60_000
        val afterCooldown = missed.resolve(TrackIdentity("Eagles", "Take It Easy"), { false }, null) as CatalogDecision.Rejected
        assertEquals("throttled", afterCooldown.reason)
        assertTrue(searches > searchesDuringCooldown)
    }

    /**
     * Two catalog requests are queued and the newer job runs first.
     * The only delivered value is the newer title. The older queued result is dropped.
     */
    @Test
    fun aLateCatalogResultDoesNotReplaceTheCurrentTrack() {
        val queued = mutableListOf<Runnable>()
        val artwork = StationArtwork(
            resolve = { request, cancelled, _ ->
                if (cancelled() || request.homepage != "catalog") {
                    null
                } else {
                    ResolvedLogo(request.faviconUrl.toByteArray(), "catalog")
                }
            },
            decode = { bytes, _ -> String(bytes) },
            onUi = { it.run() },
            worker = Executor { command -> queued.add(command) },
        )
        val seen = mutableListOf<String?>()
        artwork.load(playingArtworkRequest("station", "Eagles", "Take It Easy", "Eagles - Take It Easy", "")!!) { seen += it }
        artwork.load(playingArtworkRequest("station", "", "", "Bee Gees - Night", "")!!) { seen += it }
        queued.removeAt(queued.lastIndex).let(Runnable::run)
        queued.removeAt(0).let(Runnable::run)
        assertEquals(listOf("Night"), seen)
    }

    /**
     * Five 503 responses with a one-second Retry-After exhaust the search budget.
     * The trace has one `result=failed` summary for `catalog-search` and no address.
     * The four waits between attempts are 1000 ms. The rejection is `throttled`
     * and no cover is fetched.
     */
    @Test
    fun exhaustedSearchAttemptsLogOneFailureSummary() {
        val calls = AtomicInteger()
        val pauses = mutableListOf<Long>()
        val catalog = AlbumCatalog(
            fetch = { _, _, _ ->
                calls.incrementAndGet()
                LogoFetch(503, "", ByteArray(0), "", true, "", 1_000)
            },
            cache = MemoryCatalogCache(),
            pause = { pauses += it },
            clock = { 0L },
        )
        val lines = catalogAttemptLines {
            val rejected = catalog.resolve(TrackIdentity("Eagles", "Take It Easy"), { false }, null) as CatalogDecision.Rejected
            assertEquals("throttled", rejected.reason)
        }
        assertEquals(NetworkRetry.MaxAttempts, calls.get())
        assertEquals(NetworkRetry.MaxAttempts - 1, pauses.count { it == 1_000L })
        assertEquals(
            1,
            lines.count { "operation=catalog-search result=failed attempts=${NetworkRetry.MaxAttempts}" in it },
        )
        assertTrue(lines.none { "://" in it })
    }

    /**
     * A cached studio match logs catalog attempts and does not log `result=failed`.
     * The search and the cover each finish on the first response.
     */
    @Test
    fun aSuccessfulCatalogFetchDoesNotLogTheFailureSummary() {
        val catalog = AlbumCatalog(
            fetch = { url, _, _ ->
                when {
                    url.contains("musicbrainz.org") -> LogoFetch(200, "application/json", sampleJson().toByteArray(), url, false, "")
                    else -> LogoFetch(200, "image/png", byteArrayOf(1, 2, 3, 4), url, false, "")
                }
            },
            cache = MemoryCatalogCache(),
            pause = {},
        )
        val lines = catalogAttemptLines {
            val matched = catalog.resolve(TrackIdentity("Eagles", "Take It Easy"), { false }, null) as CatalogDecision.Matched
            assertEquals("studio", matched.recordingId)
        }
        assertTrue(lines.any { "operation=catalog-search" in it && "retry=false" in it })
        assertTrue(lines.none { "result=failed" in it })
    }

    /**
     * A cancel before the first request, and a cancel after two 503 responses,
     * both reject as `cancelled` and neither logs `result=failed`.
     * The second case makes two requests and does not reach the attempt limit.
     */
    @Test
    fun cancellationIsNotAnExhaustedCatalogFailure() {
        val idle = AlbumCatalog(
            fetch = { _, _, _ -> error("cancel returns before fetch") },
            cache = MemoryCatalogCache(),
            pause = {},
        )
        val idleLines = catalogAttemptLines {
            val rejected = idle.resolve(TrackIdentity("Eagles", "Take It Easy"), { true }, null) as CatalogDecision.Rejected
            assertEquals("cancelled", rejected.reason)
        }
        assertTrue(idleLines.none { "result=failed" in it })

        val calls = AtomicInteger()
        val stopped = AlbumCatalog(
            fetch = { _, _, _ ->
                calls.incrementAndGet()
                LogoFetch(503, "", ByteArray(0), "", true, "", 1_000)
            },
            cache = MemoryCatalogCache(),
            pause = {},
            clock = { 0L },
        )
        val stoppedLines = catalogAttemptLines {
            val rejected = stopped.resolve(
                TrackIdentity("Eagles", "Take It Easy"),
                { calls.get() >= 2 },
                null,
            ) as CatalogDecision.Rejected
            assertEquals("cancelled", rejected.reason)
        }
        assertEquals(2, calls.get())
        assertTrue(stoppedLines.none { "result=failed" in it })
    }

    /**
     * Skipped unless the environment variable `SYF_LIVE_ART` is `1`.
     * Resolves three fixed identities through [httpFetch] and an empty memory cache.
     * A match must decode to a bitmap with a positive width. A rejection is printed and not failed.
     */
    @Test
    fun liveLookupExamples() {
        assumeTrue(System.getenv("SYF_LIVE_ART") == "1")
        val catalog = AlbumCatalog(
            fetch = { url, cancelled, slot ->
                val json = url.contains("musicbrainz.org")
                val fetched = httpFetch(
                    url,
                    cancelled,
                    slot,
                    accept = if (json) "application/json" else "image/*,*/*;q=0.1",
                    userAgent = CATALOG_USER_AGENT,
                )
                if (fetched.status !in 200..299) {
                    println("live-art fetch status=${fetched.status} error=${fetched.error} retryMs=${fetched.retryAfterMs}")
                }
                fetched
            },
            cache = MemoryCatalogCache(),
            pause = { Thread.sleep(it) },
        )
        listOf(
            "feuer" to TrackIdentity("Ostbahn Kurti", "Feuer"),
            "drag" to TrackIdentity("One Direction", "Drag Me Down"),
            "eagles" to TrackIdentity("Eagles", "Take It Easy"),
        ).forEach { (name, identity) ->
            val decision = catalog.resolve(identity, { false }, null)
            when (decision) {
                is CatalogDecision.Matched -> {
                    val decoded = decodeStationLogo(decision.bytes, "catalog")
                    println(
                        "live-art example=$name decision=matched match=${decision.match} " +
                            "recording=${decision.recordingId} title=${decision.recordingTitle} " +
                            "release=${decision.releaseId} releaseTitle=${decision.releaseTitle} " +
                            "bytes=${decision.bytes.size} decoded=${decoded != null} width=${decoded?.width ?: 0}",
                    )
                    assertTrue(decoded != null && decoded.width > 0)
                }
                is CatalogDecision.Rejected -> println("live-art example=$name decision=${decision.reason}")
            }
        }
    }
}

/**
 * Runs [block] while stderr is captured and returns the `catalog attempt` lines.
 *
 * The previous stderr stream is restored before this returns, including when [block] throws.
 * The lines still contain the trace prefix. They do not include other events.
 *
 * @param block Catalog work whose attempt traces should be collected.
 * @return Lines that contain `catalog attempt`, in write order.
 */
private fun catalogAttemptLines(block: () -> Unit): List<String> {
    val previous = System.err
    val previousLevel = avatarTraceLevel
    avatarTraceLevel = 1
    val buffer = ByteArrayOutputStream()
    System.setErr(PrintStream(buffer, true, StandardCharsets.UTF_8))
    try {
        block()
    } finally {
        System.setErr(previous)
        avatarTraceLevel = previousLevel
    }
    return buffer.toString(StandardCharsets.UTF_8).lineSequence().filter { "catalog attempt" in it }.toList()
}

/**
 * Recordings parsed from [sampleJson].
 *
 * @return The fixture recordings.
 */
private fun sampleRecordings(): List<CatalogRecording> {
    return parseCatalogRecordings(sampleJson())
}

/**
 * MusicBrainz-shaped document with five Take It Easy recordings: a studio
 * compilation, a live album, a release titled Acoustic Sessions, a remix, and
 * Eagles of Death Metal. The acoustic row's secondary type is Compilation;
 * the acoustic token is in the release title.
 *
 * @return The JSON text.
 */
private fun sampleJson(): String {
    return """
        {"recordings":[
          {"id":"studio","title":"Take It Easy","disambiguation":"","video":false,
           "artist-credit":[{"name":"Eagles","joinphrase":"","artist":{"name":"Eagles"}}],
           "releases":[{"id":"rel-comp","title":"Legacy","status":"Official","release-group":{"primary-type":"Album","secondary-types":["Compilation"]}}]},
          {"id":"live","title":"Take It Easy","disambiguation":"","video":false,
           "artist-credit":[{"name":"Eagles","joinphrase":"","artist":{"name":"Eagles"}}],
           "releases":[{"id":"rel-live","title":"Hell Freezes Over","status":"Official","release-group":{"primary-type":"Album","secondary-types":["Live"]}}]},
          {"id":"acoustic","title":"Take It Easy","disambiguation":"","video":false,
           "artist-credit":[{"name":"Eagles","joinphrase":"","artist":{"name":"Eagles"}}],
           "releases":[{"id":"rel-acoustic","title":"Acoustic Sessions","status":"Official","release-group":{"primary-type":"Album","secondary-types":["Compilation"]}}]},
          {"id":"remix","title":"Take It Easy (Remix)","disambiguation":"","video":false,
           "artist-credit":[{"name":"Eagles","joinphrase":"","artist":{"name":"Eagles"}}],
           "releases":[{"id":"rel-remix","title":"Edits","status":"Official","release-group":{"primary-type":"Album","secondary-types":[]}}]},
          {"id":"other-artist","title":"Take It Easy","disambiguation":"","video":false,
           "artist-credit":[{"name":"Eagles of Death Metal","joinphrase":"","artist":{"name":"Eagles of Death Metal"}}],
           "releases":[{"id":"rel-other-artist","title":"Other","status":"Official","release-group":{"primary-type":"Album","secondary-types":[]}}]}
        ]}
    """.trimIndent()
}

/**
 * Recording credited to Eagles, with an empty disambiguation and video false.
 *
 * @param id Recording id.
 * @param title Recording title.
 * @param releases Releases attached to it.
 * @return The recording.
 */
private fun recording(id: String, title: String, releases: List<CatalogRelease>): CatalogRecording {
    return CatalogRecording(id, title, "", "Eagles", false, releases)
}

/**
 * Release whose secondary types are [types].
 *
 * @param id Release id.
 * @param title Release title.
 * @param status Release status.
 * @param types Secondary types.
 * @return The release.
 */
private fun release(id: String, title: String, status: String, types: List<String>): CatalogRelease {
    return CatalogRelease(id, title, status, types)
}

/**
 * In-memory [LogoCache] for catalog tests. A read returns bytes only when the stored signature matches.
 */
private class MemoryCatalogCache : LogoCache {
    /** Signature and bytes stored for each cache id. */
    private val values = mutableMapOf<String, Pair<String, ByteArray>>()

    /**
     * @param uuid Cache id.
     * @param signature Required signature.
     * @return Stored bytes, or null on a miss or a signature mismatch.
     */
    override fun read(uuid: String, signature: String): ByteArray? {
        val stored = values[uuid] ?: return null
        return if (stored.first == signature) stored.second else null
    }

    /**
     * Replaces any previous row for [uuid].
     *
     * @param uuid Cache id.
     * @param signature Signature required by a later read.
     * @param bytes Bytes returned by that read.
     */
    override fun write(uuid: String, signature: String, bytes: ByteArray) {
        values[uuid] = signature to bytes
    }
}
