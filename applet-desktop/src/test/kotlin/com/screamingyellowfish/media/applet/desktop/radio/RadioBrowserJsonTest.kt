package com.screamingyellowfish.media.applet.desktop.radio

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
    fun emptyArrayIsValid() {
        val parsed = RadioBrowserJson.parse("[]")
        assertTrue(parsed.stations.isEmpty())
        assertEquals(0, parsed.rawCount)
    }
}
