package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger

class AlbumArtworkTest {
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

private fun sampleRecordings(): List<CatalogRecording> {
    return parseCatalogRecordings(sampleJson())
}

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

private fun recording(id: String, title: String, releases: List<CatalogRelease>): CatalogRecording {
    return CatalogRecording(id, title, "", "Eagles", false, releases)
}

private fun release(id: String, title: String, status: String, types: List<String>): CatalogRelease {
    return CatalogRelease(id, title, status, types)
}

private class MemoryCatalogCache : LogoCache {
    private val values = mutableMapOf<String, Pair<String, ByteArray>>()

    override fun read(uuid: String, signature: String): ByteArray? {
        val stored = values[uuid] ?: return null
        return if (stored.first == signature) stored.second else null
    }

    override fun write(uuid: String, signature: String, bytes: ByteArray) {
        values[uuid] = signature to bytes
    }
}
