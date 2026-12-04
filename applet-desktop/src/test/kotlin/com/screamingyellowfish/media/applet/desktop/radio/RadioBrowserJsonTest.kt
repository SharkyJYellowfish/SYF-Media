package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.applet.desktop.stationGenreLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RadioBrowserJsonTest {
    @Test
    fun mapsKnownFieldsAndIgnoresUnknown() {
        val json = """
            [
              {
                "stationuuid": "aaa-1",
                "name": "Alpha FM",
                "countrycode": "US",
                "url": "http://example.invalid/original",
                "url_resolved": "http://example.invalid/stream",
                "homepage": "http://example.invalid",
                "favicon": "http://example.invalid/icon.png",
                "codec": "MP3",
                "bitrate": 128,
                "tags": "jazz",
                "country": "United States",
                "language": "english",
                "unknown_field": true
              }
            ]
        """.trimIndent()
        val parsed = RadioBrowserJson.parse(json)
        assertEquals(1, parsed.rawCount)
        val station = parsed.stations.single()
        assertEquals("aaa-1", station.uuid)
        assertEquals("Alpha FM", station.name)
        assertEquals("US", station.countryCode)
        assertEquals("http://example.invalid/stream", station.streamUrl)
        assertEquals("http://example.invalid/original", station.originalUrl)
        assertEquals("http://example.invalid", station.homepage)
        assertEquals("MP3", station.codec)
        assertEquals(128, station.bitrate)
        assertEquals("jazz", station.tags)
        assertEquals("United States", station.country)
        assertEquals("english", station.language)
    }

    @Test
    fun keepsCombinedTagsForThePlayingScreen() {
        val json = """
            [
              {
                "stationuuid": "tags-1",
                "name": "Night Shift",
                "url": "http://example.invalid/night",
                "tags": "90s, Pop general, 80s"
              }
            ]
        """.trimIndent()
        assertEquals("90s, Pop general, 80s", RadioBrowserJson.parse(json).stations.single().tags)
        assertEquals(
            "90s, Pop general, 80s",
            stationGenreLine("90s,Pop general, 80s"),
        )
        assertEquals("", stationGenreLine(" , , "))
    }

    @Test
    fun usesOriginalUrlWhenResolvedIsEmptyAndSkipsIncompleteRows() {
        val json = """
            [
              {"stationuuid":"", "name":"No Id", "url":"http://a"},
              {"stationuuid":"b", "name":"", "url":"http://b"},
              {"stationuuid":"c", "name":"Kept", "url":"http://c", "url_resolved":""}
            ]
        """.trimIndent()
        val parsed = RadioBrowserJson.parse(json)
        assertEquals(3, parsed.rawCount)
        assertEquals(listOf("c"), parsed.stations.map { it.uuid })
        assertEquals("http://c", parsed.stations.single().streamUrl)
    }

    @Test
    fun deduplicatesByUuidInsideOneResponse() {
        val json = """
            [
              {"stationuuid":"dup","name":"First","url":"http://one"},
              {"stationuuid":"dup","name":"Second","url":"http://two"}
            ]
        """.trimIndent()
        val parsed = RadioBrowserJson.parse(json)
        assertEquals(2, parsed.rawCount)
        assertEquals(1, parsed.stations.size)
        assertEquals("First", parsed.stations.single().name)
    }

    @Test
    fun emptyTagsAndFaviconStayEmptyAndPresentValuesAreKept() {
        val json = """
            [
              {
                "stationuuid": "169367bf-2335-4e7e-9f73-574ffae50ab0",
                "name": "Be One - Xmas",
                "codec": "MP3",
                "tags": "",
                "favicon": ""
              },
              {
                "stationuuid": "with-art",
                "name": "Night Shift",
                "tags": "christmas, pop",
                "favicon": "https://example.invalid/logo.png"
              }
            ]
        """.trimIndent()
        val stations = RadioBrowserJson.parse(json).stations
        val beOne = stations.first()
        assertEquals("", beOne.tags)
        assertEquals("", beOne.faviconUrl)
        assertEquals("", stationGenreLine(beOne.tags))
        val withArt = stations.last()
        assertEquals("christmas, pop", withArt.tags)
        assertEquals("christmas, pop", stationGenreLine(withArt.tags))
        assertEquals("https://example.invalid/logo.png", withArt.faviconUrl)
    }

    @Test
    fun emptyArrayIsValid() {
        val parsed = RadioBrowserJson.parse("[]")
        assertTrue(parsed.stations.isEmpty())
        assertEquals(0, parsed.rawCount)
    }
}
