package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.file.Files
import java.nio.file.Path
import javax.imageio.ImageIO

/** Offscreen frames of the station-list indicator. No window is opened. */
class PlaybackIndicatorRenderTest {
    @Test
    fun triangleStaysPutAndBarsChangeHeight() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val stopped = frame(playing = false, times = listOf(0L), name = "indicator-stopped.png").single()
        val playing = frame(
            playing = true,
            times = listOf(0L, 200_000_000L, 500_000_000L, 900_000_000L),
            name = "indicator-bars.png",
        )
        val first = playing.first()
        val later = playing.last()
        assertEquals("triangle and bars share one width", stopped.width, first.width)
        assertEquals("triangle and bars share one height", stopped.height, first.height)
        assertTrue("stopped state is a right-pointing triangle", isTriangle(stopped))
        assertTrue("playing state is five bars", barCount(later) == 5)
        assertTrue("bars stand on one baseline", sharesBaseline(later))
        assertTrue("a later frame moves the bars", columnHeights(first) != columnHeights(later))
        assertTrue("the five bars are not the same height", columnHeights(later).distinct().size > 1)
    }

    @Test
    fun nowPlayingStatusRowShowsTheIndicatorOnTheTextColumn() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val playing = nowPlaying(
            PlaybackStatus.Playing,
            listOf(0L, 200_000_000L, 500_000_000L, 900_000_000L),
            "now-playing-status.png",
        )
        val opening = nowPlaying(PlaybackStatus.Opening, listOf(0L), "now-playing-opening.png").single()
        val playingFrame = playing.last()
        val nameLeft = bandLeft(playingFrame, 84, 110)
        val playingStatus = statusBand(playingFrame)
        val openingStatus = statusBand(opening)
        assertEquals("indicator uses the text column origin", 32, playingStatus.left)
        assertEquals("triangle uses the text column origin", 32, openingStatus.left)
        assertTrue("station name shares that column", nameLeft in 32..36)
        assertEquals("status text stays put", playingStatus.textLeft, openingStatus.textLeft)
        val bars = crop(playingFrame, playingStatus)
        assertEquals("playing status is five bars", listOf(5), listOf(columnHeights(bars).size))
        assertTrue("bars share one baseline", sameBaseline(bars))
        assertTrue("opening status is a triangle", isLeftAlignedTriangle(crop(opening, openingStatus)))
        assertTrue(
            "the now-playing bars change height",
            columnHeights(crop(playing[2], statusBand(playing[2]))) != columnHeights(bars),
        )
    }

    private fun frame(playing: Boolean, times: List<Long>, name: String): List<java.awt.image.BufferedImage> {
        val scene = ImageComposeScene(width = 18, height = 14, density = Density(1f)) {
            Box(Modifier.size(18.dp, 14.dp)) {
                PlaybackIndicator(playing, Modifier.fillMaxSize())
            }
        }
        val images = times.mapIndexed { index, time ->
            val image = scene.render(time)
            val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("indicator did not encode")
            val file = Path.of("build", "header-compare", name.replace(".png", "-$index.png"))
            Files.createDirectories(file.parent)
            Files.write(file, data.bytes)
            data.close()
            image.close()
            ImageIO.read(file.toFile())
        }
        scene.close()
        return images
    }

    private fun nowPlaying(status: PlaybackStatus, times: List<Long>, name: String): List<java.awt.image.BufferedImage> {
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            Box(Modifier.fillMaxSize().background(Color(0xFF1C1C1C))) {
                StationPlayingContent(
                    name = "Night Shift",
                    genres = "jazz, late night",
                    nowPlaying = "Ada Vega - Glass Hour",
                    status = status,
                    secondsRemaining = null,
                    logoUrl = "",
                    onBack = {},
                )
            }
        }
        val images = times.mapIndexed { index, time ->
            val image = scene.render(time)
            val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("now playing did not encode")
            val file = Path.of("build", "header-compare", name.replace(".png", "-$index.png"))
            Files.createDirectories(file.parent)
            Files.write(file, data.bytes)
            data.close()
            image.close()
            ImageIO.read(file.toFile())
        }
        scene.close()
        return images
    }

    private data class StatusBand(val top: Int, val bottom: Int, val left: Int, val textLeft: Int)

    private fun statusBand(image: java.awt.image.BufferedImage): StatusBand {
        var top = -1
        var bottom = -1
        var left = Int.MAX_VALUE
        var runTop = -1
        var runBottom = -1
        var runLeft = Int.MAX_VALUE
        for (y in 140 until 230) {
            val rowLeft = rowInk(image, y, 20, 220).first
            if (rowLeft >= 0) {
                if (runTop < 0) {
                    runTop = y
                    runLeft = Int.MAX_VALUE
                }
                runBottom = y
                runLeft = minOf(runLeft, rowLeft)
            } else if (runTop >= 0) {
                top = runTop
                bottom = runBottom
                left = runLeft
                runTop = -1
            }
        }
        if (runTop >= 0) {
            top = runTop
            bottom = runBottom
            left = runLeft
        }
        var textLeft = -1
        for (x in left + 16 until 220) {
            for (y in top..bottom) {
                if (isInk(image, x, y)) {
                    textLeft = x
                    break
                }
            }
            if (textLeft >= 0) {
                break
            }
        }
        return StatusBand(top, bottom, left, textLeft)
    }

    private fun bandLeft(image: java.awt.image.BufferedImage, top: Int, bottom: Int): Int {
        var left = Int.MAX_VALUE
        for (y in top..bottom) {
            val rowLeft = rowInk(image, y, 20, 220).first
            if (rowLeft >= 0) {
                left = minOf(left, rowLeft)
            }
        }
        return left
    }

    private fun crop(image: java.awt.image.BufferedImage, band: StatusBand): java.awt.image.BufferedImage {
        return image.getSubimage(band.left, band.top, 18, band.bottom - band.top + 1)
    }

    private fun rowInk(image: java.awt.image.BufferedImage, y: Int, start: Int, end: Int): Pair<Int, Int> {
        var left = -1
        var right = -1
        for (x in start until end) {
            if (isInk(image, x, y)) {
                if (left < 0) {
                    left = x
                }
                right = x
            }
        }
        return left to right
    }

    private fun sameBaseline(image: java.awt.image.BufferedImage): Boolean {
        val bottoms = mutableListOf<Int>()
        var bottom = -1
        for (x in 0 until image.width) {
            var lowest = -1
            for (y in 0 until image.height) {
                if (isInk(image, x, y)) {
                    lowest = y
                }
            }
            if (lowest >= 0) {
                bottom = lowest
            } else if (bottom >= 0) {
                bottoms += bottom
                bottom = -1
            }
        }
        if (bottom >= 0) {
            bottoms += bottom
        }
        return bottoms.size == 5 && bottoms.distinct().size == 1
    }

    private fun isLeftAlignedTriangle(image: java.awt.image.BufferedImage): Boolean {
        val left = inkCount(image, 0)
        val middle = inkCount(image, 3)
        val tip = inkCount(image, 6)
        val past = inkCount(image, 12)
        return left > middle && middle >= tip && tip > 0 && past == 0
    }

    private fun isTriangle(image: java.awt.image.BufferedImage): Boolean {
        val left = inkCount(image, 5)
        val middle = inkCount(image, 9)
        val right = inkCount(image, 13)
        return left > middle && middle > right && right > 0
    }

    private fun barCount(image: java.awt.image.BufferedImage): Int {
        var runs = 0
        var inside = false
        val y = image.height - 1
        for (x in 0 until image.width) {
            val on = isInk(image, x, y)
            if (on && !inside) {
                runs += 1
            }
            inside = on
        }
        return runs
    }

    private fun columnHeights(image: java.awt.image.BufferedImage): List<Int> {
        val heights = mutableListOf<Int>()
        var run = 0
        for (x in 0 until image.width) {
            var ink = 0
            for (y in 0 until image.height) {
                if (isInk(image, x, y)) {
                    ink += 1
                }
            }
            if (ink > 0) {
                run = maxOf(run, ink)
            } else if (run > 0) {
                heights += run
                run = 0
            }
        }
        if (run > 0) {
            heights += run
        }
        return heights
    }

    private fun sharesBaseline(image: java.awt.image.BufferedImage): Boolean {
        val bottom = image.height - 1
        var bars = 0
        for (x in 0 until image.width) {
            var ink = false
            for (y in 0 until image.height) {
                if (isInk(image, x, y)) {
                    ink = true
                    break
                }
            }
            if (ink) {
                if (!isInk(image, x, bottom)) {
                    return false
                }
                bars += 1
            }
        }
        return bars == 10
    }

    private fun inkCount(image: java.awt.image.BufferedImage, x: Int): Int {
        var count = 0
        for (y in 0 until image.height) {
            if (isInk(image, x, y)) {
                count += 1
            }
        }
        return count
    }

    private fun isInk(image: java.awt.image.BufferedImage, x: Int, y: Int): Boolean {
        val color = image.getRGB(x, y)
        val red = color shr 16 and 0xFF
        val green = color shr 8 and 0xFF
        val blue = color and 0xFF
        return red > 180 && green > 180 && blue > 180
    }
}
