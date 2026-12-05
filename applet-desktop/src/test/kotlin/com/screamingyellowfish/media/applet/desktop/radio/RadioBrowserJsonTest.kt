/**
 * Direct tests of [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserJson.parse].
 *
 * Purpose: check field mapping, dropped rows, duplicate uuids, empty strings, and an empty array.
 * Two tests also call [com.screamingyellowfish.media.applet.desktop.stationGenreLine] on tag text.
 *
 * Role: each test passes a literal JSON array. There is no socket and no catalog.
 *
 * Collaborators: [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserJson],
 * [com.screamingyellowfish.media.applet.desktop.radio.ParsedStationPage], and
 * [com.screamingyellowfish.media.engine.Station]. [stationGenreLine][com.screamingyellowfish.media.applet.desktop.stationGenreLine]
 * is asserted only in the tag tests.
 *
 * Threading: assertions run on the JUnit thread. [RadioBrowserJson.parse] keeps no static state.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.applet.desktop.stationGenreLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JSON fixtures for [RadioBrowserJson]. The default constructor has no setup.
 */
class RadioBrowserJsonTest {
    /**
     * One object with the fields [RadioBrowserJson] reads, plus `unknown_field`, becomes one station.
     *
     * The fixture sets uuid `aaa-1`, name `Alpha FM`, country code `US`, original URL
     * `http://example.invalid/original`, resolved URL `http://example.invalid/stream`, homepage
     * `http://example.invalid`, favicon `http://example.invalid/icon.png`, codec `MP3`, bitrate 128,
     * tags `jazz`, country `United States`, language `english`, and `unknown_field` true.
     * Asserts raw count 1, those station fields except favicon, and stream URL equal to the resolved URL.
     * Favicon is present in the fixture and is not asserted here.
     */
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

    /**
     * A tags string is stored whole, and [com.screamingyellowfish.media.applet.desktop.stationGenreLine]
     * joins split tags with a comma and a space.
     *
     * The JSON tags value is `90s, Pop general, 80s`. The station's tags equal that same string.
     * `stationGenreLine("90s,Pop general, 80s")` equals `90s, Pop general, 80s`.
     * `stationGenreLine(" , , ")` equals an empty string.
     */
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

    /**
     * Empty uuid or empty name is counted in [com.screamingyellowfish.media.applet.desktop.radio.ParsedStationPage.rawCount]
     * and omitted from the station list. An empty `url_resolved` leaves the stream URL as `url`.
     *
     * The array has three objects: uuid empty, name empty, then uuid `c` with name `Kept`,
     * url `http://c`, and `url_resolved` empty. Raw count is 3. The only uuid is `c`.
     * That station's stream URL is `http://c`.
     */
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

    /**
     * Two objects with uuid `dup` count as two raw rows and one station, and the kept name is `First`.
     *
     * The first object is name `First` and url `http://one`. The second is name `Second` and url `http://two`.
     */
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

    /**
     * Empty tags and favicon stay empty, and a later object's values stay as written.
     *
     * The first uuid is `169367bf-2335-4e7e-9f73-574ffae50ab0`, name `Be One - Xmas`, codec `MP3`,
     * tags empty, favicon empty. Its tags, favicon URL, and [com.screamingyellowfish.media.applet.desktop.stationGenreLine]
     * of those tags are all empty. The second uuid is `with-art`, name `Night Shift`, tags
     * `christmas, pop`, favicon `https://example.invalid/logo.png`. Those tags, the genre line of
     * those tags, and the favicon URL equal the fixture strings.
     */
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

    /**
     * [RadioBrowserJson.parse] of `[]` has an empty station list and raw count 0.
     */
    @Test
    fun emptyArrayIsValid() {
        val parsed = RadioBrowserJson.parse("[]")
        assertTrue(parsed.stations.isEmpty())
        assertEquals(0, parsed.rawCount)
    }
}
