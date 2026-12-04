package com.screamingyellowfish.media.applet.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.screamingyellowfish.media.applet.desktop.playback.AudioSession
import com.screamingyellowfish.media.applet.desktop.playback.AudioSessionListener
import com.screamingyellowfish.media.applet.desktop.playback.RetryTicket
import com.screamingyellowfish.media.applet.desktop.playback.RetryTiming
import com.screamingyellowfish.media.applet.desktop.playback.StationPlayback
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationDirectory
import com.screamingyellowfish.media.engine.StationFetchResult
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * Offscreen render of the production station list at the 655×306 surface.
 * Logos are omitted so the fallback cell is what gets drawn. No window is opened.
 */
class StationListRenderTest {
    @Test
    fun fourRowsFitWithLogosLabelsAndThePlayingMark() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val engine = Engine()
        val longName = "A Very Long Station Name That Must Stay Inside The Text Column"
        val stations = listOf(
            row("playing", longName, "United States", "english", "90s, Pop general, 80s", "memory://playing"),
            row("bobo", "Bobo 103.1 FM", "United States", "english, english", "bbc world service"),
            row("plain", "Plain FM", "", "", ""),
            row("news", "News Talk", "United States", "english", "news, talk"),
            row("fifth", "Fifth Station Should Stay Below The Viewport", "United States", "english", "pop"),
            row("sixth", "Sixth Station", "United States", "english", "jazz"),
        )
        stationListLogos.clear()
        val playingLogo = StationLogoRequest("playing", longName, "memory://playing", "")
        stationListLogos.store(playingLogo, cyanLogo())
        val work = engine.stationCatalog.start("US") ?: error("US catalog did not start")
        engine.stationCatalog.applySuccess(work.generation, "US", stations, stations.size, 8)
        val playback = StationPlayback(sessions = { ReadySession() }, onUi = { it.run() })
        val presenter = WebRadioPresenter(
            engine,
            StationLoader(
                catalog = engine.stationCatalog,
                directory = object : StationDirectory {
                    override fun fetchPage(
                        countryCode: String,
                        offset: Int,
                        limit: Int,
                        cancelled: () -> Boolean,
                    ): StationFetchResult {
                        error("the render list is already complete")
                    }
                },
                trace = { _, _ -> },
                onUi = { it.run() },
            ),
            playback,
            object : RetryTiming {
                override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket = RetryTicket { }
            },
        )
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-playing")
        playback.awaitIdle()
        presenter.showOriginatingList()
        assertTrue(presenter.screen is AppScreen.StationList)

        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val file = write(scene, "station-list.png")
        click(scene, 514f, 48f)
        val opened = write(scene, "station-list-sort-open.png")
        click(scene, 500f, 174f)
        val chosen = write(scene, "station-list-sort-genre.png")
        val list = presenter.stationListState("US")
        runBlocking { list.scrollToItem(stations.lastIndex) }
        scene.render(System.nanoTime())
        runBlocking { list.scrollToItem(0) }
        write(scene, "station-list-returned.png")
        scene.close()
        playback.release()
        assertEquals(0, stationListLogos.resolveCount(playingLogo))
        assertEquals("playing", presenter.stationSnapshot.stations.first().uuid)
        assertEquals("sixth", presenter.stationSnapshot.stations.last().uuid)

        val rendered = ImageIO.read(file.toFile())
        assertEquals(655, rendered.width)
        assertEquals(306, rendered.height)
        assertEquals("header rule stays put", 0x4A4A4A, color(rendered, 200, 73))
        assertEquals("gap under the header is clear", 0x1C1C1C, color(rendered, 200, 75))
        assertEquals("loaded logo fills its cell", 0x3DDCFF, color(rendered, 120, 99))
        assertEquals("missing logo keeps its cell", 0x2A2A2A, color(rendered, 110, 130))
        assertEquals("fifth row stays outside the viewport", 0x1C1C1C, color(rendered, 180, 270))
        assertTrue("sort label is drawn", containsInk(rendered, 470, 34, 560, 64))
        assertTrue("jump control is drawn", containsInk(rendered, 50, 84, 80, 110))
        assertTrue("preview character is drawn", containsInk(rendered, 46, 156, 82, 186))
        assertTrue("first station name is drawn", containsInk(rendered, 168, 84, 500, 104))
        assertTrue("fourth station name is drawn", containsInk(rendered, 168, 220, 340, 242))
        assertTrue("station count sits under the bottom arrow", containsColor(rendered, 36, 248, 96, 262, 0x737373))
        assertEquals("count does not cover the station column", 0x1C1C1C, color(rendered, 180, 280))
        assertTrue("wrapped badge is drawn", containsInk(rendered, 470, 128, 560, 168))
        assertTrue("playing mark is drawn", containsLight(rendered, 584, 98, 604, 110))
        assertTrue("Bobo keeps a play mark", containsInk(rendered, 586, 142, 600, 152))

        val open = ImageIO.read(opened.toFile())
        assertEquals("open menu panel", 0x2A2A2A, color(open, 540, 130))
        assertTrue("open menu draws its choices", containsInk(open, 444, 158, 540, 190))
        assertTrue("character stays visible beside the menu", containsInk(open, 46, 156, 82, 186))
        assertEquals("open menu leaves the logo in place", 0x3DDCFF, color(open, 120, 99))

        val genre = ImageIO.read(chosen.toFile())
        assertEquals("menu closes over the logo", 0x3DDCFF, color(genre, 120, 99))
        assertTrue("selector shows the chosen sort", containsInk(genre, 470, 34, 560, 64))
    }

    private fun click(scene: ImageComposeScene, x: Float, y: Float) {
        val point = Offset(x, y)
        scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
        scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
        scene.render(System.nanoTime())
    }

    private fun write(scene: ImageComposeScene, name: String): Path {
        val image = scene.render(System.nanoTime())
        val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Skia did not encode the station list")
        val file = Path.of("build", "header-compare", name)
        Files.createDirectories(file.parent)
        Files.write(file, data.bytes)
        image.close()
        return file
    }

    private fun cyanLogo(): androidx.compose.ui.graphics.ImageBitmap {
        val painted = BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB)
        val graphics = painted.createGraphics()
        graphics.color = java.awt.Color(0x3D, 0xDC, 0xFF)
        graphics.fillRect(0, 0, 8, 8)
        graphics.dispose()
        val bytes = ByteArrayOutputStream()
        ImageIO.write(painted, "png", bytes)
        return decodeStationLogo(bytes.toByteArray()) ?: error("logo did not decode")
    }

    private fun row(
        uuid: String,
        name: String,
        country: String,
        language: String,
        tags: String,
        faviconUrl: String = "",
    ): Station {
        return Station(
            uuid = uuid,
            name = name,
            countryCode = "US",
            streamUrl = "http://example.invalid/$uuid",
            originalUrl = "http://example.invalid/$uuid",
            homepage = "",
            faviconUrl = faviconUrl,
            codec = "MP3",
            bitrate = 128,
            tags = tags,
            country = country,
            language = language,
        )
    }

    private fun color(image: BufferedImage, x: Int, y: Int) = image.getRGB(x, y) and 0xFFFFFF

    private fun containsColor(image: BufferedImage, left: Int, top: Int, right: Int, bottom: Int, expected: Int): Boolean {
        for (y in top until bottom) {
            for (x in left until right) {
                if (color(image, x, y) == expected) {
                    return true
                }
            }
        }
        return false
    }

    private fun containsInk(image: BufferedImage, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        for (y in top until bottom) {
            for (x in left until right) {
                if (color(image, x, y) == 0xF3F3F3) {
                    return true
                }
            }
        }
        return false
    }

    private fun containsLight(image: BufferedImage, left: Int, top: Int, right: Int, bottom: Int): Boolean {
        for (y in top until bottom) {
            for (x in left until right) {
                val pixel = image.getRGB(x, y)
                val red = (pixel shr 16) and 0xFF
                val green = (pixel shr 8) and 0xFF
                val blue = pixel and 0xFF
                if (red >= 0xA0 && green >= 0xA0 && blue >= 0xA0) {
                    return true
                }
            }
        }
        return false
    }
}

private class ReadySession : AudioSession {
    private var listener: AudioSessionListener? = null

    override fun ensureStarted(): String? = null

    override fun play(streamUrl: String, generation: Long, stationName: String) {
        listener?.onPlaying(generation)
    }

    override fun stop() = Unit

    override fun setVolume(level: Int) = Unit

    override fun setMuted(muted: Boolean) = Unit

    override fun release() = Unit

    override fun setListener(listener: AudioSessionListener) {
        this.listener = listener
    }
}
