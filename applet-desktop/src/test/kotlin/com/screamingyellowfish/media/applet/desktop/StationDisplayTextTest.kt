package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.concurrent.Executor

class StationDisplayTextTest {
    @Test
    fun prefersSeparateArtistAndTitleAndKeepsCombinedTextWhole() {
        assertEquals("Ada Vega - Glass Hour", streamNowPlaying("Ada Vega", "Glass Hour", "something else"))
        assertEquals("Ada Vega", streamNowPlaying("Ada Vega", "", "Ada Vega - Glass Hour"))
        assertEquals("Ada Vega - Glass Hour", streamNowPlaying(null, "Ada Vega - Glass Hour", null))
        assertEquals("Ada Vega - Glass Hour", streamNowPlaying(" ", null, "Ada Vega - Glass Hour"))
        assertEquals("", streamNowPlaying(" ", "", null))
    }

    @Test
    fun stationNameInTheTitleIsNotTheSongAndIsNotSplit() {
        assertEquals(
            "Wham - Last Christmas",
            streamNowPlaying(null, "Be One - Xmas", "Wham - Last Christmas", "Be One - Xmas"),
        )
        assertEquals("now-playing", streamTextSource(null, "Be One - Xmas", "Wham - Last Christmas", "Be One - Xmas"))
        assertEquals("", streamNowPlaying(null, "Be One - Xmas", "Be One - Xmas", "Be One - Xmas"))
        assertEquals("blank", streamTextSource(null, "be one - xmas", null, "Be One - Xmas"))
        assertEquals("Last Christmas", streamNowPlaying(null, "Last Christmas", null, "Be One - Xmas"))
        assertEquals("title", streamTextSource(null, "Last Christmas", null, "Be One - Xmas"))
        assertEquals(
            "Ada Vega - Glass Hour",
            streamNowPlaying("Ada Vega", "Glass Hour", "Be One - Xmas", "Be One - Xmas"),
        )
    }

    @Test
    fun streamFilenameIsNotTheSongAndIcyTitleIsKeptWhole() {
        assertEquals(
            "Adele - Rolling In The Deep",
            playbackTrackText(null, "radio.mp3", null, "Adele - Rolling In The Deep", "Antwerpen FM"),
        )
        assertEquals(
            "icy",
            playbackTrackSource(null, "radio.mp3", null, "Adele - Rolling In The Deep", "Antwerpen FM"),
        )
        assertEquals("", playbackTrackText(null, "radio.mp3", "radio.mp3", null, "Antwerpen FM"))
        assertEquals("", streamNowPlaying(null, "https://example.invalid/radio.mp3", null, "Antwerpen FM"))
        assertEquals("Adele - Rolling In The Deep", icyStreamTitle("StreamTitle='Adele - Rolling In The Deep';StreamUrl='';"))
        assertNull(icyStreamTitle("StreamUrl='';"))
    }
}

class StationArtworkTest {
    @Test
    fun laterLogoReplacesAnOlderResultAndAFailureDeliversNothing() {
        val queued = mutableListOf<Runnable>()
        val artwork = StationArtwork(
            fetch = { url -> if (url.endsWith("/missing")) null else url.toByteArray() },
            decode = { bytes -> String(bytes) },
            onUi = { it.run() },
            worker = Executor { command -> queued.add(command) },
        )
        val seen = mutableListOf<String?>()
        artwork.load("http://example.invalid/first", { seen += it })
        artwork.load("http://example.invalid/second", { seen += it })
        queued.removeAt(queued.lastIndex).let(Runnable::run)
        queued.removeAt(0).let(Runnable::run)
        artwork.load("http://example.invalid/missing", { seen += it })
        queued.removeAt(0).let(Runnable::run)
        artwork.load("", { seen += it })
        assertEquals(listOf("http://example.invalid/second", null, null), seen)
    }

    @Test
    fun refusesANonHttpLogoAddress() {
        assertNull(fetchStationLogo("ftp://example.invalid/logo.png"))
        assertNull(fetchStationLogo(""))
    }

    @Test
    fun decodesAPngFixtureAndRejectsNonImageBytes() {
        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
            0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41, 0x54,
            0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00, 0x05, 0x00, 0x01,
            0x0D, 0x0A, 0x2D, 0xB4.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        assertNotNull(decodeStationLogo(png))
        assertNull(decodeStationLogo("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))
    }
}
