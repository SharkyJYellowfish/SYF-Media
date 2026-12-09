/**
 * Offscreen Countries and Web Radio menu frames at 655×306.
 * Uses the same [ImageComposeScene] path as [HeaderPreview]. No window is opened.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import java.awt.image.BufferedImage
import com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/**
 * Offscreen render of the production Countries screen, using the same
 * ImageComposeScene path as [HeaderPreview]. No window is opened.
 */
class CountriesScreenRenderTest {
    /**
     * The menu and the countries header draw the gold eyebrow, the search mark, and the gear.
     * Four row borders are sampled 46 px apart. The next sample, at y = 283, is the page background.
     * A short label leaves tile fill at (110, 120). A long label reaches the truncation area and does not cross the column gap.
     */
    @Test
    fun countriesHeaderAndGridMatchTheApprovedLayout() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val engine = Engine()
        val presenter = WebRadioPresenter(
            engine,
            StationLoader(
                catalog = engine.stationCatalog,
                directory = RadioBrowserDirectory(trace = { _, _ -> }),
                trace = { _, _ -> },
                onUi = { it.run() },
            ),
        )
        val online = render(presenter, "online-menu.png")
        val onlineImage = read(online)
        assertTrue(
            "Web Radio menu uses the gold Radio eyebrow",
            containsGold(onlineImage, 200, 28, 320, 50),
        )
        val menuArrow = returnArrowInkBox(onlineImage)
        presenter.select("countries")
        val menu = presenter.screen as AppScreen.Menu
        assertTrue(menu.items.size > 8)
        val top = render(presenter, "countries.png")
        val topImage = read(top)
        assertEquals(655, topImage.width)
        assertEquals(306, topImage.height)
        assertTrue("Radio eyebrow is gold", containsGold(topImage, 160, 24, 340, 48))
        assertArrayEquals("countries arrow matches the menu arrow", menuArrow, returnArrowInkBox(topImage))
        assertTrue("search mark is drawn", containsInk(topImage, 108, 30, 158, 70))
        assertTrue("gear mark is drawn", containsInk(topImage, 572, 30, 622, 70))
        assertEquals("gap under the header stays clear", 0x1C1C1C, topImage.getRGB(200, 84) and 0xFFFFFF)
        val rowTops = intArrayOf(99, 145, 191, 237)
        rowTops.forEach { y ->
            assertEquals("row border at $y", 0x5C5C5C, topImage.getRGB(100, y) and 0xFFFFFF)
        }
        assertEquals("fifth row is outside the viewport", 0x1C1C1C, topImage.getRGB(100, 283) and 0xFFFFFF)
        assertEquals("short label is centered, not flush left", 0x2A2A2A, topImage.getRGB(110, 120) and 0xFFFFFF)
        assertTrue("character strip is left of the grid", containsInk(topImage, 40, 105, 90, 130))

        // The long label must exist and must not be one of the first eight items, which the first frame already shows.
        val longIndex = menu.items.indexOfFirst { it.label.length >= 34 }
        assertTrue(longIndex >= 8)
        runBlocking { presenter.countryGridState.scrollToItem(longIndex) }
        val scrolled = render(presenter, "countries-scrolled.png")
        val scrolledImage = read(scrolled)
        assertEquals("label does not cross the column gap", 0x1C1C1C, scrolledImage.getRGB(355, 120) and 0xFFFFFF)
        assertTrue("long label reaches the truncation area", containsInk(scrolledImage, 280, 108, 330, 132))
    }

    /**
     * The menu, countries, station list, and Now Playing headers draw one return arrow.
     * The ink box is the shared path. The click cells stay 60 dp on the menu and 74 dp on the other three.
     */
    @Test
    fun returnArrowsUseTheMenuGraphicAndKeepTheirClickCells() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        assertEquals(1.25.dp, MenuReturnArrow.stroke)
        assertEquals(MenuReturnArrow.stroke, HeaderMetrics.ArrowStroke)
        assertEquals(14f, MenuReturnArrow.minX)
        assertEquals(16.5f, MenuReturnArrow.minY)
        assertEquals(45f, MenuReturnArrow.maxX)
        assertEquals(29f, MenuReturnArrow.maxY)
        assertEquals(60.dp, MockBackWidth)
        assertEquals(74.dp, HeaderMetrics.BackCellWidth)
        val menu = headerArrowBox {
            AppletHeader("Web Radio", showBack = true, showSettings = true, onBack = {}, kind = HeaderKind.OnlineMenu)
        }
        val countries = headerArrowBox {
            AppletHeader("Countries", showBack = true, showSettings = true, onBack = {}, kind = HeaderKind.Countries)
        }
        val stations = headerArrowBox {
            AppletHeader("United States", showBack = true, showSettings = true, onBack = {}, kind = HeaderKind.StationList)
        }
        val playing = headerArrowBox {
            NowPlayingHeader {}
        }
        assertTrue(menu[4] > 10)
        assertArrayEquals(menu, countries)
        assertArrayEquals(menu, stations)
        assertArrayEquals(menu, playing)
    }

    /**
     * Renders one header on the 655×306 surface and returns the return-arrow ink box.
     *
     * @param content header to draw at the shared origin.
     * @return the box from [returnArrowInkBox].
     */
    private fun headerArrowBox(content: @Composable () -> Unit): IntArray {
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            Box(Modifier.size(655.dp, 306.dp).background(Color(0xFF1C1C1C))) {
                content()
            }
        }
        val image = scene.render(System.nanoTime())
        val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Skia did not encode the header")
        val decoded = ImageIO.read(data.bytes.inputStream())
        image.close()
        scene.close()
        return returnArrowInkBox(decoded)
    }

    /**
     * Renders [presenter] once at 655×306 and writes `build/header-compare/[name]`.
     *
     * @param presenter presenter whose current screen is drawn.
     * @param name file name.
     * @return the written path.
     * @throws IllegalStateException when Skia returns no PNG bytes.
     */
    private fun render(presenter: WebRadioPresenter, name: String): Path {
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val image = scene.render(System.nanoTime())
        val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Skia did not encode the Countries screen")
        val file = Path.of("build", "header-compare", name)
        Files.createDirectories(file.parent)
        Files.write(file, data.bytes)
        image.close()
        scene.close()
        return file
    }

    /**
     * Decodes [file] with ImageIO.
     *
     * @param file PNG written by [render].
     * @return the image.
     */
    private fun read(file: Path) = ImageIO.read(file.toFile())

    /**
     * Whether the rectangle contains a gold-like pixel: red above 180, green above 150, and blue below 100.
     * This is not an exact match of the header gold constant.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param top top edge, inclusive.
     * @param right right edge, exclusive.
     * @param bottom bottom edge, exclusive.
     * @return true when such a pixel is found.
     */
    private fun containsGold(image: java.awt.image.BufferedImage, left: Int, top: Int, right: Int, bottom: Int) =
        contains(image, left, top, right, bottom) { color ->
            val red = color shr 16 and 0xFF
            val green = color shr 8 and 0xFF
            val blue = color and 0xFF
            red > 180 && green > 150 && blue < 100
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
    private fun containsInk(image: java.awt.image.BufferedImage, left: Int, top: Int, right: Int, bottom: Int) =
        contains(image, left, top, right, bottom) { color -> color and 0xFFFFFF == 0xF3F3F3 }

    /**
     * Whether [match] accepts any pixel in the rectangle. The right and bottom edges are excluded.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param top top edge, inclusive.
     * @param right right edge, exclusive.
     * @param bottom bottom edge, exclusive.
     * @param match pixel test. The argument is the raw [java.awt.image.BufferedImage.getRGB] value.
     * @return true when a pixel matches.
     */
    private fun contains(
        image: java.awt.image.BufferedImage,
        left: Int,
        top: Int,
        right: Int,
        bottom: Int,
        match: (Int) -> Boolean,
    ): Boolean {
        for (y in top until bottom) {
            for (x in left until right) {
                if (match(image.getRGB(x, y))) return true
            }
        }
        return false
    }
}

/**
 * Bounding box of bright pixels in the return-arrow area, plus the pixel count.
 * The scan stays left of the search mark and inside the header band.
 * Order is min x, min y, max x, max y, count.
 *
 * @param image a 655×306 frame.
 * @return the five values. Count is zero and the other values are -1 when no bright pixel was found.
 */
internal fun returnArrowInkBox(image: BufferedImage): IntArray {
    var minX = Int.MAX_VALUE
    var minY = Int.MAX_VALUE
    var maxX = -1
    var maxY = -1
    var count = 0
    for (y in 30 until 70) {
        for (x in 40 until 95) {
            val rgb = image.getRGB(x, y) and 0xFFFFFF
            val red = (rgb shr 16) and 0xFF
            val green = (rgb shr 8) and 0xFF
            val blue = rgb and 0xFF
            if (red > 180 && green > 180 && blue > 180) {
                count += 1
                if (x < minX) minX = x
                if (y < minY) minY = y
                if (x > maxX) maxX = x
                if (y > maxY) maxY = y
            }
        }
    }
    if (count == 0) {
        return intArrayOf(-1, -1, -1, -1, 0)
    }
    return intArrayOf(minX, minY, maxX, maxY, count)
}

/**
 * Ink box of the Web Radio menu return arrow, the graphic the other headers share.
 *
 * @return the box from [returnArrowInkBox].
 */
internal fun menuReturnArrowInkBox(): IntArray {
    val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
        Box(Modifier.size(655.dp, 306.dp).background(Color(0xFF1C1C1C))) {
            AppletHeader("Web Radio", showBack = true, showSettings = true, onBack = {}, kind = HeaderKind.OnlineMenu)
        }
    }
    val image = scene.render(System.nanoTime())
    val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Skia did not encode the menu arrow")
    val decoded = ImageIO.read(data.bytes.inputStream())
    image.close()
    scene.close()
    return returnArrowInkBox(decoded)
}
