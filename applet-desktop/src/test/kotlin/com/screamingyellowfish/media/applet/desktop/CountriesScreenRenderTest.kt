package com.screamingyellowfish.media.applet.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import kotlinx.coroutines.runBlocking
import org.jetbrains.skia.EncodedImageFormat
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
        presenter.select("countries")
        val menu = presenter.screen as AppScreen.Menu
        assertTrue(menu.items.size > 8)
        val top = render(presenter, "countries.png")
        val topImage = read(top)
        assertEquals(655, topImage.width)
        assertEquals(306, topImage.height)
        assertTrue("Radio eyebrow is gold", containsGold(topImage, 160, 24, 340, 48))
        assertTrue("search mark is drawn", containsInk(topImage, 108, 30, 158, 70))
        assertTrue("gear mark is drawn", containsInk(topImage, 572, 30, 622, 70))
        assertEquals("gap under the header stays clear", 0x1C1C1C, topImage.getRGB(200, 84) and 0xFFFFFF)
        val rowTops = intArrayOf(99, 145, 191, 237)
        rowTops.forEach { y ->
            assertEquals("row border at $y", 0x5C5C5C, topImage.getRGB(100, y) and 0xFFFFFF)
        }
        assertEquals("fifth row is outside the viewport", 0x1C1C1C, topImage.getRGB(100, 283) and 0xFFFFFF)
        assertEquals("short label is centered, not flush left", 0x2A2A2A, topImage.getRGB(110, 120) and 0xFFFFFF)

        val longIndex = menu.items.indexOfFirst { it.label.length >= 34 }
        assertTrue(longIndex >= 8)
        runBlocking { presenter.countryGridState.scrollToItem(longIndex) }
        val scrolled = render(presenter, "countries-scrolled.png")
        val scrolledImage = read(scrolled)
        assertEquals("label does not cross the column gap", 0x1C1C1C, scrolledImage.getRGB(350, 120) and 0xFFFFFF)
        assertTrue("long label reaches the truncation area", containsInk(scrolledImage, 280, 108, 330, 132))
    }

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

    private fun read(file: Path) = ImageIO.read(file.toFile())

    private fun containsGold(image: java.awt.image.BufferedImage, left: Int, top: Int, right: Int, bottom: Int) =
        contains(image, left, top, right, bottom) { color ->
            val red = color shr 16 and 0xFF
            val green = color shr 8 and 0xFF
            val blue = color and 0xFF
            red > 180 && green > 150 && blue < 100
        }

    private fun containsInk(image: java.awt.image.BufferedImage, left: Int, top: Int, right: Int, bottom: Int) =
        contains(image, left, top, right, bottom) { color -> color and 0xFFFFFF == 0xF3F3F3 }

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
