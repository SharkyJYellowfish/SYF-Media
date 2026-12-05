/**
 * Offscreen station-list frames at 655×306.
 * Logos are supplied by the test cache. The sort menu is opened with clicks. Pixel checks use the frames that are read back.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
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
import org.junit.Assert.assertArrayEquals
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
 * One logo is stored for the playing row. The other rows keep the fallback cell. No window is opened.
 *
 * The playing row's logo is stored before the frame, so the render does not fetch it.
 */
class StationListRenderTest {
    /**
     * Four station rows fit under the header, with logo, labels, badge, and playing mark.
     * Opening the sort menu and choosing a row does not change the catalog snapshot order.
     * The frame written after scrolling away and back is not decoded. The pixel checks use the first frame.
     */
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
                    /**
                     * Unused. The render list is already in the catalog.
                     *
                     * @param countryCode unused.
                     * @param offset unused.
                     * @param limit unused.
                     * @param cancelled unused.
                     * @throws IllegalStateException always.
                     */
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
            /** Timing that never runs the idle-return task, so the rendered list stays put. */
            object : RetryTiming {
                /**
                 * Does not wait and does not run [task].
                 *
                 * @param delayMs ignored.
                 * @param task ignored.
                 * @return a ticket whose cancel does nothing.
                 */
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
        // The logo was stored before the frame, so drawing it did not call resolve.
        assertEquals(0, stationListLogos.resolveCount(playingLogo))
        assertEquals("playing", presenter.stationSnapshot.stations.first().uuid)
        assertEquals("sixth", presenter.stationSnapshot.stations.last().uuid)

        // Samples on the first 655×306 frame. The assert messages name each region.
        val rendered = ImageIO.read(file.toFile())
        assertEquals(655, rendered.width)
        assertEquals(306, rendered.height)
        assertArrayEquals(
            "station-list arrow matches the menu arrow",
            menuReturnArrowInkBox(),
            returnArrowInkBox(rendered),
        )
        assertEquals(74.dp, HeaderMetrics.BackCellWidth)
        assertEquals(60.dp, MockBackWidth)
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

    /**
     * Press and release at ([x], [y]), then one frame.
     *
     * @param scene scene that receives the pointer.
     * @param x pointer x.
     * @param y pointer y.
     */
    private fun click(scene: ImageComposeScene, x: Float, y: Float) {
        val point = Offset(x, y)
        scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
        scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
        scene.render(System.nanoTime())
    }

    /**
     * Renders [scene] and writes `build/header-compare/[name]`.
     *
     * @param scene scene to render once.
     * @param name file name.
     * @return the written path.
     * @throws IllegalStateException when Skia returns no PNG bytes.
     */
    private fun write(scene: ImageComposeScene, name: String): Path {
        val image = scene.render(System.nanoTime())
        val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Skia did not encode the station list")
        val file = Path.of("build", "header-compare", name)
        Files.createDirectories(file.parent)
        Files.write(file, data.bytes)
        image.close()
        return file
    }

    /**
     * An 8×8 cyan PNG decoded as a station logo.
     *
     * @return the decoded bitmap.
     * @throws IllegalStateException when [decodeStationLogo] returns null.
     */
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

    /**
     * One US catalog row. Codec and bitrate are fixed. The address uses [uuid].
     *
     * @param uuid station id.
     * @param name station name.
     * @param country directory country text.
     * @param language directory language text.
     * @param tags directory tags.
     * @param faviconUrl logo address. Empty draws the fallback cell.
     * @return the row.
     */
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

    /**
     * RGB of ([x], [y]) without the alpha byte.
     *
     * @param image frame to sample.
     * @param x sample x.
     * @param y sample y.
     * @return the color masked with `0xFFFFFF`.
     */
    private fun color(image: BufferedImage, x: Int, y: Int) = image.getRGB(x, y) and 0xFFFFFF

    /**
     * Whether any pixel in the rectangle equals [expected].
     * The right and bottom edges are excluded.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param top top edge, inclusive.
     * @param right right edge, exclusive.
     * @param bottom bottom edge, exclusive.
     * @param expected RGB without alpha.
     * @return true when a matching pixel is found.
     */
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

    /**
     * Whether the rectangle contains header ink `0xF3F3F3`.
     * The right and bottom edges are excluded.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param top top edge, inclusive.
     * @param right right edge, exclusive.
     * @param bottom bottom edge, exclusive.
     * @return true when that ink is found.
     */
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

    /**
     * Whether the rectangle contains a pixel whose red, green, and blue are each at least `0xA0`.
     * The right and bottom edges are excluded.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param top top edge, inclusive.
     * @param right right edge, exclusive.
     * @param bottom bottom edge, exclusive.
     * @return true when such a pixel is found.
     */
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

/** Session that reports playing as soon as [play] is called. */
private class ReadySession : AudioSession {
    /** Listener stored by [setListener]. [play] calls [AudioSessionListener.onPlaying]. */
    private var listener: AudioSessionListener? = null

    /**
     * No startup error.
     *
     * @return null.
     */
    override fun ensureStarted(): String? = null

    /**
     * Reports [generation] as playing.
     *
     * @param streamUrl unused.
     * @param generation passed to [AudioSessionListener.onPlaying].
     * @param stationName unused.
     */
    override fun play(streamUrl: String, generation: Long, stationName: String) {
        listener?.onPlaying(generation)
    }

    /** Does not stop playback. */
    override fun stop() = Unit

    /**
     * Does not change volume.
     *
     * @param level unused.
     */
    override fun setVolume(level: Int) = Unit

    /**
     * Does not change mute.
     *
     * @param muted unused.
     */
    override fun setMuted(muted: Boolean) = Unit

    /** Does not release a device. */
    override fun release() = Unit

    /**
     * Stores [listener] for [play].
     *
     * @param listener callback that receives playing and failure reports.
     */
    override fun setListener(listener: AudioSessionListener) {
        this.listener = listener
    }
}
