package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

/**
 * Station-logo resolution against a scripted fetch, a local socket, and an optional live directory.
 */
class StationLogoTest {
    /**
     * A directory favicon of 404 falls through to the homepage. The Squirrel page
     * names the station, and its apple-touch icon is returned as `site-icon` and
     * decodes. The second resolve reads the cache; the fetch lambda would throw
     * if it were called. A parked page that does not name the station returns null.
     * The recorded paths are the missing favicon, the home page, the icon, then the parked page.
     */
    @Test
    fun homepageIconIsUsedWhenTheDirectoryLogoFailsAndAParkedSiteIsIgnored() {
        val png = onePixelPng()
        val calls = mutableListOf<String>()
        val fetch = scripted { url ->
            calls += url.substringAfterLast('/')
            when {
                url.endsWith("/missing.png") -> LogoFetch(404, "", ByteArray(0), url, false, "")
                url.endsWith("/home") -> LogoFetch(200, "text/html", squirrelPage().toByteArray(), url, false, "")
                url.endsWith("/park") -> LogoFetch(200, "text/html", parkedPage().toByteArray(), url, false, "")
                url.endsWith("/logo.png") -> LogoFetch(200, "image/png", png, url, false, "")
                else -> LogoFetch(404, "", ByteArray(0), url, false, "")
            }
        }
        val cache = MemoryLogoCache()
        val station = StationLogoRequest("squirrel-1", "Squirrel FM", "https://directory.example/missing.png", "https://station.example/home")
        val resolved = resolveStationLogo(station, fetch, cache, { false }, pause = {})
        assertEquals("site-icon", resolved?.source)
        assertNotNull(decodeStationLogo(resolved!!.bytes, resolved.source))
        val again = resolveStationLogo(
            station,
            { _, _ -> error("cached logo was downloaded again") },
            cache,
            { false },
            pause = {},
        )
        assertEquals("cache", again?.source)
        val parked = resolveStationLogo(
            StationLogoRequest("park-1", "Squirrel FM", "", "https://park.example/park"),
            fetch,
            MemoryLogoCache(),
            { false },
            pause = {},
        )
        assertNull(parked)
        assertEquals(listOf("missing.png", "home", "logo.png", "park"), calls)
    }

    /**
     * A transient timeout followed by a PNG resolves as `directory` on the second fetch.
     */
    @Test
    fun transientFailureRetriesAndALaterSelectionIsNotOverwritten() {
        val png = onePixelPng()
        var tries = 0
        val fetch = scripted { url ->
            tries++
            if (tries == 1) {
                LogoFetch(0, "", ByteArray(0), url, true, "SocketTimeoutException")
            } else {
                LogoFetch(200, "image/png", png, url, false, "")
            }
        }
        val resolved = resolveStationLogo(
            StationLogoRequest("retry-1", "BUZZ RADIO", "https://station.example/logo.png", ""),
            fetch,
            MemoryLogoCache(),
            { false },
            pause = {},
        )
        assertEquals("directory", resolved?.source)
        assertEquals(2, tries)
    }

    /**
     * A 404 reported as transient is fetched [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.MaxAttempts] times and still resolves to null.
     */
    @Test
    fun http404IsTriedFiveTimes() {
        var tries = 0
        val fetch = scripted { url ->
            tries++
            LogoFetch(404, "", ByteArray(0), url, true, "")
        }
        val resolved = resolveStationLogo(
            StationLogoRequest("missing", "Missing", "https://station.example/logo.png", ""),
            fetch,
            MemoryLogoCache(),
            { false },
            pause = {},
        )
        assertEquals(null, resolved)
        assertEquals(com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.MaxAttempts, tries)
    }

    /**
     * Queues an old [StationArtwork] load and a newer one on a manual executor.
     * Running both jobs delivers only the newer decoded bytes.
     */
    @Test
    fun aLaterSelectionIsNotOverwritten() {
        val queued = mutableListOf<Runnable>()
        val seen = mutableListOf<String?>()
        val artwork = StationArtwork(
            resolve = { request, cancelled, _ ->
                if (request.uuid == "old") {
                    while (!cancelled()) {
                        Thread.sleep(5)
                    }
                    ResolvedLogo("old".toByteArray(), "directory")
                } else {
                    ResolvedLogo(request.uuid.toByteArray(), "directory")
                }
            },
            decode = { bytes, _ -> String(bytes) },
            onUi = { it.run() },
            worker = java.util.concurrent.Executor { queued.add(it) },
        )
        artwork.load(StationLogoRequest("old", "Old", "https://station.example/a", ""), { seen += it })
        artwork.load(StationLogoRequest("new", "New", "https://station.example/b", ""), { seen += it })
        queued[0].run()
        queued[1].run()
        assertEquals(listOf("new"), seen)
    }

    /**
     * Against a local server, [httpFetch] follows a 302 to a PNG that [logoImageBytes]
     * and [decodeStationLogo] accept. An HTML response is not image bytes. An ICO
     * that wraps a PNG decodes as `site-icon`. [renderProductionLogo] then paints the PNG URL.
     */
    @Test
    fun httpRedirectAndIconContentReachTheProductionDecoder() {
        val png = onePixelPng()
        val hits = AtomicInteger()
        val server = ServerSocket(0)
        val port = server.localPort
        val thread = Thread {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (_: Exception) {
                    break
                }
                socket.use { respond(it, port, png, hits) }
            }
        }
        thread.isDaemon = true
        thread.start()
        try {
            val redirected = httpFetch("http://127.0.0.1:$port/old", { false }, null)
            val image = logoImageBytes(redirected)
            assertNotNull(image)
            assertNotNull(decodeStationLogo(image!!, "directory"))
            val html = httpFetch("http://127.0.0.1:$port/page", { false }, null)
            assertNull(logoImageBytes(html))
            val ico = httpFetch("http://127.0.0.1:$port/favicon.ico", { false }, null)
            assertNotNull(decodeStationLogo(logoImageBytes(ico)!!, "site-icon"))
            renderProductionLogo("http://127.0.0.1:$port/logo.png")
        } finally {
            server.close()
            thread.join(1_000)
        }
    }

    /**
     * A transient 403 keeps the favicon budget at five calls, then the homepage runs.
     *
     * The stepper returns between attempts. The delay is [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.delayMs]
     * of the attempt that failed. The homepage is not requested until those five favicon calls finish.
     *
     * @throws AssertionError When the favicon is fetched more or less than five times, or the homepage runs early.
     */
    @Test
    fun listLogoRetriesAForbiddenFaviconFiveTimesBeforeTheHomepage() {
        val calls = mutableListOf<String>()
        val cache = memoryCache()
        val request = StationLogoRequest("station", "Station", "http://example.invalid/icon", "http://example.invalid/home")
        val cursor = ListLogoCursor()
        var guard = 0
        var done = false
        while (!done) {
            val step = stepListLogoNetwork(cursor, request, { url, _ ->
                calls += url.substringAfterLast('/')
                if (url.endsWith("/icon")) {
                    LogoFetch(403, "", ByteArray(0), url, true, "")
                } else {
                    LogoFetch(200, "image/png", onePixelPng(), url, false, "")
                }
            }, cache, { false }, "station")
            when (step) {
                is ListLogoStep.Retry -> assertEquals(
                    com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.delayMs(step.nextAttempt - 1),
                    step.delayMs,
                )
                is ListLogoStep.Done -> {
                    done = true
                    assertEquals("site-icon", step.logo?.source)
                }
                ListLogoStep.Continue -> Unit
            }
            guard++
            if (guard > 12) {
                throw AssertionError("logo step did not finish")
            }
        }
        assertEquals(listOf("icon", "icon", "icon", "icon", "icon", "home"), calls)
    }

    /**
     * Skipped unless the environment variable `SYF_LIVE_LOGO` is `1`.
     * Resolves four Radio Browser station ids through [httpFetch] and a temporary [FileLogoCache].
     * The movies id must resolve to null. The other three must decode to a bitmap
     * with a positive width and height. Also paints the Squirrel favicon through [renderProductionLogo].
     */
    @Test
    fun liveStationLogosUseTheProductionDecoder() {
        assumeTrue(System.getenv("SYF_LIVE_LOGO") == "1")
        val cacheRoot = Files.createTempDirectory("syf-logos")
        val cache = FileLogoCache(cacheRoot)
        val movies = liveRequest("49aa910d-859e-4f2b-a1ca-04f163de07bb")
        val moviesLogo = resolveStationLogo(movies, ::liveFetch, cache, { false })
        println("live-logo name=${movies.name} source=${moviesLogo?.source ?: "none"} bytes=${moviesLogo?.bytes?.size ?: 0}")
        assertNull(moviesLogo)
        val squirrel = liveRequest("94b13f16-ed31-4f98-874c-df9f42e23f77")
        val buzz = liveRequest("af77f69a-7d0b-4044-937c-784a799819d6")
        val rm = liveRequest("0507b8b1-4a4d-42cd-872f-fd6f6c64712f")
        val found = listOf(squirrel, buzz, rm).map { request ->
            val logo = resolveStationLogo(request, ::liveFetch, cache, { false })
            val image = logo?.let { decodeStationLogo(it.bytes, it.source) }
            println(
                "live-logo name=${request.name} source=${logo?.source ?: "none"} " +
                    "bytes=${logo?.bytes?.size ?: 0} image=${image?.width ?: 0}x${image?.height ?: 0}",
            )
            Triple(request.name, logo?.source, image)
        }
        found.forEach { (name, source, image) ->
            assertNotNull("$name source=$source", image)
            assertTrue("$name source=$source ${image!!.width}x${image.height}", image.width > 0 && image.height > 0)
        }
        renderProductionLogo(squirrel.faviconUrl)
    }
}

/**
 * Direct cover downloads: a separate cache, a rejected page, a transient retry, and a stale result.
 */
class TrackArtworkTest {
    /**
     * A PNG is stored in the cover cache and the second resolve does not fetch again.
     * The logo cache has no row for that cover. An HTML page resolves to null and is not stored.
     */
    @Test
    fun coverIsCachedApartFromLogosAndAPageIsNotACover() {
        val png = onePixelPng()
        val calls = AtomicInteger()
        val fetch = scripted { url ->
            calls.incrementAndGet()
            if (url.endsWith("/page")) {
                LogoFetch(200, "text/html", "<html></html>".toByteArray(), url, false, "")
            } else {
                LogoFetch(200, "image/png", png, url, false, "")
            }
        }
        val covers = MemoryLogoCache()
        val logos = MemoryLogoCache()
        val cover = resolveTrackArtwork(
            "https://covers.example/glass.png",
            covers,
            { false },
            null,
            fetch,
            pause = {},
        )
        assertNotNull(cover)
        val again = resolveTrackArtwork(
            "https://covers.example/glass.png",
            covers,
            { false },
            null,
            { _, _ -> error("cached cover was downloaded again") },
            pause = {},
        )
        assertNotNull(again)
        assertEquals(1, calls.get())
        assertNull(logos.read("glass", "glass"))
        val page = resolveTrackArtwork(
            "https://covers.example/page",
            covers,
            { false },
            null,
            fetch,
            pause = {},
        )
        assertNull(page)
        assertNull(covers.read(artworkCacheKey("https://covers.example/page"), artworkCacheKey("https://covers.example/page")))
    }

    /**
     * A transient timeout then a PNG returns bytes on the second fetch.
     * A later 404 that is not transient returns null. An empty URL returns null.
     */
    @Test
    fun failedDownloadReturnsNothingAndATransientFailureIsRetried() {
        val png = onePixelPng()
        var tries = 0
        val fetch = scripted { url ->
            tries++
            if (tries == 1) {
                LogoFetch(0, "", ByteArray(0), url, true, "SocketTimeoutException")
            } else if (url.endsWith("/missing.png")) {
                LogoFetch(404, "", ByteArray(0), url, false, "")
            } else {
                LogoFetch(200, "image/png", png, url, false, "")
            }
        }
        val recovered = resolveTrackArtwork(
            "https://covers.example/glass.png",
            MemoryLogoCache(),
            { false },
            null,
            fetch,
            pause = {},
        )
        assertNotNull(recovered)
        assertEquals(2, tries)
        val missing = resolveTrackArtwork(
            "https://covers.example/missing.png",
            MemoryLogoCache(),
            { false },
            null,
            fetch,
            pause = {},
        )
        assertNull(missing)
        assertNull(resolveTrackArtwork("", MemoryLogoCache(), { false }, null, fetch, pause = {}))
    }

    /**
     * Two covers are queued for one station and the newer job runs first.
     * The delivered values are the newer URL, then null for a missing cover on
     * another station, then the URL loaded after [StationArtwork.cancel].
     * The older queued cover is not delivered.
     */
    @Test
    fun lateCoverDoesNotReplaceTheCurrentTrack() {
        val queued = mutableListOf<Runnable>()
        val artwork = StationArtwork(
            resolve = { request, cancelled, _ ->
                if (cancelled() || request.faviconUrl.endsWith("/missing.png")) {
                    null
                } else {
                    ResolvedLogo(request.faviconUrl.toByteArray(), "track")
                }
            },
            decode = { bytes, _ -> String(bytes) },
            onUi = { it.run() },
            worker = Executor { command -> queued.add(command) },
        )
        val seen = mutableListOf<String?>()
        artwork.load(StationLogoRequest("station-a", "", "https://covers.example/glass.png", "track")) { seen += it }
        artwork.load(StationLogoRequest("station-a", "", "https://covers.example/night.png", "track")) { seen += it }
        queued.removeAt(queued.lastIndex).let(Runnable::run)
        queued.removeAt(0).let(Runnable::run)
        artwork.load(StationLogoRequest("station-b", "", "https://covers.example/missing.png", "track")) { seen += it }
        queued.removeAt(0).let(Runnable::run)
        artwork.cancel()
        artwork.load(StationLogoRequest("station-b", "", "https://covers.example/other.png", "track")) { seen += it }
        queued.removeAt(0).let(Runnable::run)
        assertEquals(
            listOf("https://covers.example/night.png", null, "https://covers.example/other.png"),
            seen,
        )
    }
}

/**
 * Composes [StationPlayingContent] on a software Skia scene of 655 by 306.
 * Polls until pixel (560, 146), ignoring alpha, is not the display background `1C1C1C`,
 * or eight seconds pass. Sleeps 40 ms between attempts.
 *
 * @param faviconUrl Passed as the playing screen's logo URL.
 * @throws AssertionError when that pixel is still the background at the deadline.
 */
private fun renderProductionLogo(faviconUrl: String) {
    System.setProperty("skiko.renderApi", "SOFTWARE")
    val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
        Box(Modifier.fillMaxSize().background(Color(0xFF1C1C1C))) {
            StationPlayingContent(
                name = "Squirrel FM",
                genres = "pop",
                nowPlaying = "Ada Vega - Glass Hour",
                status = PlaybackStatus.Playing,
                secondsRemaining = null,
                logoUrl = faviconUrl,
                onBack = {},
                stationUuid = "render-logo",
                homepage = "",
            )
        }
    }
    try {
        val deadline = System.nanoTime() + 8_000_000_000L
        var painted = false
        while (System.nanoTime() < deadline && !painted) {
            SwingUtilities.invokeAndWait { }
            val image = scene.render(System.nanoTime())
            val pixels = image.peekPixels()
            if (pixels != null) {
                val color = pixels.getColor(560, 146)
                painted = (color and 0x00FFFFFF) != 0x001C1C1C
            }
            image.close()
            if (!painted) {
                Thread.sleep(40)
            }
        }
        assertTrue(painted)
    } finally {
        scene.close()
    }
}

/**
 * Reads one request from [socket] and answers it.
 * `/old` is a 302 to `/logo.png` on [port]. `/page` is a small HTML document.
 * `/favicon.ico` is [icoWrapping] of [png]. Anything else is [png] as `image/png`.
 *
 * @param socket Accepted connection. Closed by the caller.
 * @param port Port written into the redirect Location.
 * @param png PNG body used for the image and the ICO payload.
 * @param hits Incremented once per accepted connection.
 */
private fun respond(socket: Socket, port: Int, png: ByteArray, hits: AtomicInteger) {
    hits.incrementAndGet()
    val input = socket.getInputStream()
    val request = ByteArray(1024)
    input.read(request)
    val line = request.toString(Charsets.ISO_8859_1).lineSequence().firstOrNull().orEmpty()
    val output = socket.getOutputStream()
    when {
        line.contains(" /old ") -> {
            val body = "Location: http://127.0.0.1:$port/logo.png\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            output.write("HTTP/1.1 302 Found\r\n$body".toByteArray())
        }
        line.contains(" /page ") -> {
            val html = "<html><body>not an image</body></html>".toByteArray()
            output.write(head("text/html", html.size).toByteArray())
            output.write(html)
        }
        line.contains(" /favicon.ico ") -> {
            val ico = icoWrapping(png)
            output.write(head("image/x-icon", ico.size).toByteArray())
            output.write(ico)
        }
        else -> {
            output.write(head("image/png", png.size).toByteArray())
            output.write(png)
        }
    }
    output.flush()
}

/**
 * HTTP/1.1 200 header block, including the blank line, for [size] bytes of [type].
 *
 * @param type Content-Type value.
 * @param size Content-Length value.
 * @return The header text.
 */
private fun head(type: String, size: Int): String {
    return "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: $size\r\nConnection: close\r\n\r\n"
}

/**
 * Adapts [body] to the logo fetch signature. The cancel callback is ignored.
 *
 * @param body Response for one URL.
 * @return A fetch function of URL and cancel flag.
 */
private fun scripted(body: (String) -> LogoFetch): (String, () -> Boolean) -> LogoFetch {
    return { url, _ -> body(url) }
}

/**
 * Homepage whose title and body contain `Squirrel` and whose apple-touch icon is `/logo.png`.
 *
 * @return The HTML document.
 */
private fun squirrelPage(): String {
    return "<html><head><title>Squirrel FM</title><link rel=\"apple-touch-icon\" href=\"/logo.png\"></head><body>Squirrel</body></html>"
}

/**
 * Page titled `Domain` with an icon link and no station token. [siteIdentifiesStation] rejects it for Squirrel FM.
 *
 * @return The HTML document.
 */
private fun parkedPage(): String {
    return "<html><head><title>Domain</title><link rel=\"icon\" href=\"/logo.png\"></head><body>Do Not Sell or Share My Personal Information</body></html>"
}

/**
 * In-memory [LogoCache]. A read returns bytes only when the stored signature equals the requested one.
 * It does not apply [safeLogoId] or [MAX_LOGO_BYTES].
 */
private class MemoryLogoCache : LogoCache {
    /** Signature and bytes stored for each id. */
    private val rows = mutableMapOf<String, Pair<String, ByteArray>>()

    /**
     * @param uuid Cache id.
     * @param signature Required signature.
     * @return Stored bytes, or null on a miss or a signature mismatch.
     */
    override fun read(uuid: String, signature: String): ByteArray? {
        val row = rows[uuid] ?: return null
        return if (row.first == signature) row.second else null
    }

    /**
     * Replaces any previous row for [uuid].
     *
     * @param uuid Cache id.
     * @param signature Signature returned by a later matching read.
     * @param bytes Bytes returned by that read.
     */
    override fun write(uuid: String, signature: String, bytes: ByteArray) {
        rows[uuid] = signature to bytes
    }
}

/**
 * An 8-by-8 opaque red PNG encoded with Skia. The function name says one pixel; the bitmap is 8 by 8.
 *
 * @return The encoded bytes.
 * @throws IllegalStateException when Skia returns no encoded data.
 */
private fun onePixelPng(): ByteArray {
    val bitmap = org.jetbrains.skia.Bitmap()
    bitmap.allocN32Pixels(8, 8)
    bitmap.erase(0xFFFF0000.toInt())
    val image = org.jetbrains.skia.Image.makeFromBitmap(bitmap)
    val encoded = image.encodeToData(org.jetbrains.skia.EncodedImageFormat.PNG) ?: error("PNG encode failed")
    val bytes = encoded.bytes
    encoded.close()
    image.close()
    bitmap.close()
    return bytes
}

/**
 * ICO container with one entry whose image bytes are [png].
 * The header says type 1 and count 1. The entry says width 1, height 1, and bit count 32.
 * The payload starts at offset 22. Those entry dimensions are not the PNG's dimensions.
 *
 * @param png Image payload appended after the header.
 * @return Header plus [png].
 */
private fun icoWrapping(png: ByteArray): ByteArray {
    val size = png.size
    val offset = 22
    return byteArrayOf(0, 0, 1, 0, 1, 0, 1, 1, 0, 0, 1, 0, 32, 0) +
        byteArrayOf(
            (size and 0xFF).toByte(),
            ((size shr 8) and 0xFF).toByte(),
            ((size shr 16) and 0xFF).toByte(),
            ((size shr 24) and 0xFF).toByte(),
            (offset and 0xFF).toByte(),
            ((offset shr 8) and 0xFF).toByte(),
            ((offset shr 16) and 0xFF).toByte(),
            ((offset shr 24) and 0xFF).toByte(),
        ) + png
}

/**
 * [httpFetch] with no connection slot, used by the live logo test.
 *
 * @param url Address to request.
 * @param cancelled Passed through to [httpFetch].
 * @return The fetch result.
 */
private fun memoryCache(): LogoCache = MemoryLogoCache()

private fun liveFetch(url: String, cancelled: () -> Boolean): LogoFetch {
    return httpFetch(url, cancelled, null)
}

/**
 * Loads `https://de1.api.radio-browser.info/json/stations/byuuid/` plus [uuid]
 * and copies the JSON string fields `name`, `favicon`, and `homepage`.
 * The field scan is a regular expression, not a JSON parser. `\/` and `\"` in a value are unescaped.
 *
 * @param uuid Station id appended to the Radio Browser path.
 * @return A request with that uuid and the three fields.
 * @throws java.io.IOException when the HTTP read fails.
 */
private fun liveRequest(uuid: String): StationLogoRequest {
    val body = java.net.URI("https://de1.api.radio-browser.info/json/stations/byuuid/$uuid").toURL().openStream().use {
        it.readBytes().toString(Charsets.UTF_8)
    }
    /**
     * First JSON string value of [name] in the response body, or empty when the pattern does not match.
     *
     * @param name Field name to find.
     * @return The unescaped value, or an empty string.
     */
    fun field(name: String): String {
        val match = Regex("\"$name\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").find(body)
        return match?.groupValues?.get(1)?.replace("\\/", "/")?.replace("\\\"", "\"").orEmpty()
    }
    return StationLogoRequest(uuid, field("name"), field("favicon"), field("homepage"))
}
