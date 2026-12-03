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

class StationLogoTest {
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

class TrackArtworkTest {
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

private fun head(type: String, size: Int): String {
    return "HTTP/1.1 200 OK\r\nContent-Type: $type\r\nContent-Length: $size\r\nConnection: close\r\n\r\n"
}

private fun scripted(body: (String) -> LogoFetch): (String, () -> Boolean) -> LogoFetch {
    return { url, _ -> body(url) }
}

private fun squirrelPage(): String {
    return "<html><head><title>Squirrel FM</title><link rel=\"apple-touch-icon\" href=\"/logo.png\"></head><body>Squirrel</body></html>"
}

private fun parkedPage(): String {
    return "<html><head><title>Domain</title><link rel=\"icon\" href=\"/logo.png\"></head><body>Do Not Sell or Share My Personal Information</body></html>"
}

private class MemoryLogoCache : LogoCache {
    private val rows = mutableMapOf<String, Pair<String, ByteArray>>()

    override fun read(uuid: String, signature: String): ByteArray? {
        val row = rows[uuid] ?: return null
        return if (row.first == signature) row.second else null
    }

    override fun write(uuid: String, signature: String, bytes: ByteArray) {
        rows[uuid] = signature to bytes
    }
}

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

private fun liveFetch(url: String, cancelled: () -> Boolean): LogoFetch {
    return httpFetch(url, cancelled, null)
}

private fun liveRequest(uuid: String): StationLogoRequest {
    val body = java.net.URI("https://de1.api.radio-browser.info/json/stations/byuuid/$uuid").toURL().openStream().use {
        it.readBytes().toString(Charsets.UTF_8)
    }
    fun field(name: String): String {
        val match = Regex("\"$name\"\\s*:\\s*\"((?:\\\\.|[^\"])*)\"").find(body)
        return match?.groupValues?.get(1)?.replace("\\/", "/")?.replace("\\\"", "\"").orEmpty()
    }
    return StationLogoRequest(uuid, field("name"), field("favicon"), field("homepage"))
}
