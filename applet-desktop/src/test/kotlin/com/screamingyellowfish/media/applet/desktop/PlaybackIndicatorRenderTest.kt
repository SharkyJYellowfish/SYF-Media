/**
 * Offscreen frames of the station-list indicator and the now-playing status row.
 * No window is opened. Times are nanoseconds passed to the scene.
 */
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

/** Offscreen frames of the station-list indicator and the now-playing status row. No window is opened. */
class PlaybackIndicatorRenderTest {
    /**
     * A stopped indicator is a right-pointing triangle in the same slot as five playing bars.
     * A later playing frame changes the bar heights, and those five heights are not all equal.
     */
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

    /**
     * Playing and opening status indicators start at x = 32, the same column as the station name.
     * The status text's left edge matches between those two states. Playing ink is five bars on one baseline.
     */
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
        // The list wrapper makes a size mismatch print the measured heights.
        assertTrue("bars share one baseline", sameBaseline(bars))
        assertTrue("opening status is a triangle", isLeftAlignedTriangle(crop(opening, openingStatus)))
        assertTrue(
            "the now-playing bars change height",
            columnHeights(crop(playing[2], statusBand(playing[2]))) != columnHeights(bars),
        )
    }

    /**
     * Opening flashes the triangle: visible at 0 and 400 ms, hidden at 600 ms, visible again at 1 second.
     * The hidden frame keeps the status text in place. Idle, a non-timeout failure, and a timeout stay solid triangles.
     * The station-list triangle does not flash.
     */
    @Test
    fun connectingTriangleFlashesWithoutMovingTheStatusText() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val frames = nowPlaying(
            PlaybackStatus.Opening,
            listOf(0L, 400_000_000L, 600_000_000L, 1_000_000_000L),
            "now-playing-flash.png",
        )
        val first = statusBand(frames[0])
        val mid = statusBand(frames[1])
        val returned = statusBand(frames[3])
        val textTop = first.top
        val textBottom = first.bottom
        assertTrue("connecting starts as a triangle", isLeftAlignedTriangle(crop(frames[0], first)))
        assertTrue("the triangle is still visible at 400 ms", isLeftAlignedTriangle(crop(frames[1], mid)))
        assertEquals("the hidden frame keeps the text in place", textOrigin(frames[0], textTop, textBottom), textOrigin(frames[2], textTop, textBottom))
        assertEquals("the triangle slot has no ink while hidden", 0, inkIn(frames[2], first.left, first.left + 17, textTop, textBottom))
        assertTrue("the triangle returns after one second", isLeftAlignedTriangle(crop(frames[3], returned)))
        assertEquals("the status text does not move", first.textLeft, returned.textLeft)
        val idle = nowPlaying(PlaybackStatus.Idle, listOf(600_000_000L), "now-playing-idle.png").single()
        val failed = nowPlaying(PlaybackStatus.Failed("Playback failed."), listOf(600_000_000L), "now-playing-failed.png").single()
        val timedOut = nowPlaying(
            PlaybackStatus.Failed("Playback failed.", connectionTimeout = true),
            listOf(0L, 600_000_000L),
            "now-playing-timeout.png",
        )
        assertTrue("idle stays a solid triangle", isLeftAlignedTriangle(crop(idle, statusBand(idle))))
        assertTrue("another failure stays a solid triangle", isLeftAlignedTriangle(crop(failed, statusBand(failed))))
        assertTrue("timeout starts as a solid triangle", isLeftAlignedTriangle(crop(timedOut[0], statusBand(timedOut[0]))))
        assertTrue("timeout does not flash", isLeftAlignedTriangle(crop(timedOut[1], statusBand(timedOut[1]))))
        assertEquals("timeout keeps the status text put", first.textLeft, statusBand(timedOut[1]).textLeft)
        val listStopped = frame(playing = false, times = listOf(600_000_000L), name = "indicator-list-solid.png").single()
        assertTrue("the station list triangle does not flash", isTriangle(listStopped))
    }

    /**
     * Initializing uses the same `Ns` suffix as opening. A missing or spent countdown leaves the sentence alone.
     */
    @Test
    fun initializingStatusUsesTheOpeningCountdownSuffix() {
        assertEquals("Initializing audio player…", playbackStatusText(PlaybackStatus.Initializing, null))
        assertEquals("Initializing audio player…", playbackStatusText(PlaybackStatus.Initializing, 0))
        assertEquals("Initializing audio player… 12s", playbackStatusText(PlaybackStatus.Initializing, 12))
        assertEquals("Opening… 12s", playbackStatusText(PlaybackStatus.Opening, 12))
    }

    /**
     * Initializing draws `Initializing audio player…` with three dots in the indicator slot.
     * Frames are 100 ms apart through 800 ms. The text stays in one place. The bright dot
     * is the left dot at 0, the middle dot at 400 ms, and the right dot at 800 ms. Each
     * dot stays visible. The sentence is wider than `Opening…`.
     */
    @Test
    fun initializingStatusShowsThreeDotsAndKeepsTheTextStill() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val frames = nowPlaying(
            PlaybackStatus.Initializing,
            (0..8).map { it * 100_000_000L },
            "now-playing-initializing.png",
        )
        val start = frames[0]
        val middle = frames[4]
        val end = frames[8]
        val dots = listOf(statusDots(start), statusDots(middle), statusDots(end))
        assertEquals("three dots at the start $dots", 3, dots[0].size)
        assertEquals("three dots at 400 ms $dots", 3, dots[1].size)
        assertEquals("three dots at 800 ms $dots", 3, dots[2].size)
        assertTrue(
            "the dots stay in one place $dots",
            dots[0].indices.all { index ->
                kotlin.math.abs(dots[0][index].start - dots[1][index].start) <= 1 &&
                    kotlin.math.abs(dots[0][index].start - dots[2][index].start) <= 1
            },
        )
        assertEquals("the indicator uses the text column", 32, dots[0][0].start)
        assertTrue(
            "the status sentence stays on the same pixels",
            sameStatusSentence(start, middle) && sameStatusSentence(start, end),
        )
        val strengths = dots.map { row -> row.map { it.peak } }
        assertTrue("three dots are visible at the start $strengths", strengths[0].all { it > 70 })
        assertTrue("three dots are visible in the middle of the cycle $strengths", strengths[1].all { it > 70 })
        assertTrue("three dots are visible at the right pulse $strengths", strengths[2].all { it > 70 })
        assertTrue("the pulse starts on the left dot $strengths", strengths[0][0] > strengths[0][1] && strengths[0][0] > strengths[0][2])
        assertTrue("the pulse reaches the middle dot $strengths", strengths[1][1] > strengths[1][0] && strengths[1][1] > strengths[1][2])
        assertTrue("the pulse reaches the right dot $strengths", strengths[2][2] > strengths[2][0] && strengths[2][2] > strengths[2][1])
        val opening = nowPlaying(PlaybackStatus.Opening, listOf(0L), "now-playing-opening-width.png").single()
        assertTrue(
            "initializing text is wider than Opening",
            statusSentenceRight(start) > statusSentenceRight(opening),
        )
    }

    /**
     * Previous, mute, and next ink are about half of a 48 px cell. The volume track above them is cyan.
     * The transport row itself still has light ink.
     */
    @Test
    fun transportIconsFillHalfTheCellAndTheVolumeTrackSitsAboveThem() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val image = nowPlaying(PlaybackStatus.Playing, listOf(0L), "now-playing-volume.png").single()
        val previous = inkSpan(image, 230, 285, 244, 282)
        val mute = inkSpan(image, 310, 350, 244, 282)
        val next = inkSpan(image, 375, 425, 244, 282)
        val heights = listOf(previous, mute, next).map { it.second - it.first + 1 }
        assertTrue("previous, mute, and next graphics are about half the 48 px cell ($heights)", heights.all { it in 20..28 })
        assertTrue("the volume track is cyan", hasColor(image, 250, 420, 210, 230) { red, green, blue -> green > 160 && blue > 180 && red < 120 })
        assertEquals("the transport group stays on its row", true, hasColor(image, 220, 450, 234, 240) { red, green, blue -> red > 200 && green > 200 && blue > 200 })
    }

    /**
     * Renders [PlaybackIndicator] in an 18×14 scene at each time in [times].
     *
     * @param playing true draws bars. False draws the triangle.
     * @param times nanosecond timestamps passed to the scene.
     * @param name file name. The index is inserted before `.png`.
     * @return the decoded frames, in [times] order.
     */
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

    /**
     * Renders [StationPlayingContent] at 655×306 for [status] at each time in [times].
     *
     * @param status playback status passed to the content.
     * @param times nanosecond timestamps passed to the scene.
     * @param name file name. The index is inserted before `.png`.
     * @return the decoded frames, in [times] order.
     */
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

    /**
     * A horizontal ink run found in the now-playing status area.
     *
     * @property top first y of the run.
     * @property bottom last y of the run.
     * @property left leftmost ink in the run.
     * @property textLeft next ink to the right of the indicator slot, or -1 when none is found.
     */
    private data class StatusBand(val top: Int, val bottom: Int, val left: Int, val textLeft: Int)

    /**
     * First ink run in y 140 until 230, scanning x 20 until 220, plus the text ink to the right of the indicator.
     *
     * @param image now-playing frame.
     * @return the band. Coordinates stay at their initial -1 or max values when no ink is found.
     */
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

    /**
     * Leftmost ink between [top] and [bottom], scanning x 20 until 220.
     *
     * @param image frame to scan.
     * @param top first y, inclusive.
     * @param bottom last y, inclusive.
     * @return the leftmost x, or [Int.MAX_VALUE] when the band has no ink.
     */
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

    /**
     * Crops an 18 px-wide strip at [band]'s left, from its top through its bottom.
     *
     * @param image frame to crop.
     * @param band status band.
     * @return the strip.
     */
    private fun crop(image: java.awt.image.BufferedImage, band: StatusBand): java.awt.image.BufferedImage {
        return image.getSubimage(band.left, band.top, 18, band.bottom - band.top + 1)
    }

    /**
     * Leftmost and rightmost ink on row [y] from [start] until [end].
     *
     * @param image frame to scan.
     * @param y row.
     * @param start first x, inclusive.
     * @param end last x, exclusive.
     * @return the two x positions, or -1 to -1 when the row has no ink.
     */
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

    /**
     * Whether five ink runs share one bottom row.
     *
     * @param image indicator crop.
     * @return true when the run bottoms are five equal values.
     */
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

    /**
     * Whether the crop is a triangle whose ink starts at the left and does not reach x = 12.
     * Column 0 is taller than column 3, which is at least as tall as column 6.
     *
     * @param image indicator crop.
     * @return true when those column counts match a left-aligned triangle.
     */
    private fun isLeftAlignedTriangle(image: java.awt.image.BufferedImage): Boolean {
        val left = inkCount(image, 0)
        val middle = inkCount(image, 3)
        val tip = inkCount(image, 6)
        val past = inkCount(image, 12)
        return left > middle && middle >= tip && tip > 0 && past == 0
    }

    /**
     * Whether columns 5, 9, and 13 get shorter in that order and column 13 still has ink.
     * That is the right-pointing list triangle, not the left-aligned status triangle.
     *
     * @param image indicator crop.
     * @return true when those column counts match.
     */
    private fun isTriangle(image: java.awt.image.BufferedImage): Boolean {
        val left = inkCount(image, 5)
        val middle = inkCount(image, 9)
        val right = inkCount(image, 13)
        return left > middle && middle > right && right > 0
    }

    /**
     * Ink runs on the bottom row.
     *
     * @param image indicator crop.
     * @return the number of runs.
     */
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

    /**
     * Tallest ink count in each horizontal run.
     *
     * @param image indicator crop.
     * @return one height per run.
     */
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

    /**
     * Whether every ink column reaches the bottom row, and the bottom row has ten ink columns.
     * Five bars at 1.4 dp can cover two pixels each, so the count is columns rather than bars.
     *
     * @param image indicator crop.
     * @return true when those columns all touch the bottom row.
     */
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

    /**
     * First ink x from 50 until 220 between [top] and [bottom].
     *
     * @param image frame to scan.
     * @param top first y, inclusive.
     * @param bottom last y, inclusive.
     * @return the x, or -1 when that band has no ink.
     */
    private fun textOrigin(image: java.awt.image.BufferedImage, top: Int, bottom: Int): Int {
        for (x in 50 until 220) {
            for (y in top..bottom) {
                if (isInk(image, x, y)) {
                    return x
                }
            }
        }
        return -1
    }

    /**
     * Ink pixels in the inclusive rectangle.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param right right edge, inclusive.
     * @param top top edge, inclusive.
     * @param bottom bottom edge, inclusive.
     * @return the count.
     */
    private fun inkIn(image: java.awt.image.BufferedImage, left: Int, right: Int, top: Int, bottom: Int): Int {
        var count = 0
        for (x in left..right) {
            for (y in top..bottom) {
                if (isInk(image, x, y)) {
                    count += 1
                }
            }
        }
        return count
    }

    /**
     * Ink pixels in column [x].
     *
     * @param image crop to scan.
     * @param x column.
     * @return the count.
     */
    private fun inkCount(image: java.awt.image.BufferedImage, x: Int): Int {
        var count = 0
        for (y in 0 until image.height) {
            if (isInk(image, x, y)) {
                count += 1
            }
        }
        return count
    }

    /**
     * First and last y that contain ink in the rectangle.
     * [right] and the range are the caller's scan. [bottom] is inclusive.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param right right edge, exclusive.
     * @param top top edge, inclusive.
     * @param bottom bottom edge, inclusive.
     * @return the two y positions, or -1 to -1 when the rectangle has no ink.
     */
    private fun inkSpan(image: java.awt.image.BufferedImage, left: Int, right: Int, top: Int, bottom: Int): Pair<Int, Int> {
        var first = -1
        var last = -1
        for (y in top..bottom) {
            for (x in left until right) {
                if (isInk(image, x, y)) {
                    if (first < 0) {
                        first = y
                    }
                    last = y
                    break
                }
            }
        }
        return first to last
    }

    /**
     * Whether [match] accepts any pixel in the rectangle.
     *
     * @param image frame to scan.
     * @param left left edge, inclusive.
     * @param right right edge, exclusive.
     * @param top top edge, inclusive.
     * @param bottom bottom edge, inclusive.
     * @param match red, green, and blue test.
     * @return true when a pixel matches.
     */
    private fun hasColor(
        image: java.awt.image.BufferedImage,
        left: Int,
        right: Int,
        top: Int,
        bottom: Int,
        match: (Int, Int, Int) -> Boolean,
    ): Boolean {
        for (y in top..bottom) {
            for (x in left until right) {
                val color = image.getRGB(x, y)
                if (match(color shr 16 and 0xFF, color shr 8 and 0xFF, color and 0xFF)) {
                    return true
                }
            }
        }
        return false
    }

    /**
     * Whether the pixel is light. Each channel must be greater than 180.
     *
     * @param image frame to sample.
     * @param x sample x.
     * @param y sample y.
     * @return true when the pixel is light.
     */
    /**
     * One status dot.
     *
     * @property start Left pixel of the dot.
     * @property peak Brightest red in the dot. Above 70 means it is visible on the dark surface.
     */
    private data class StatusDot(val start: Int, val peak: Int)

    /**
     * The three initializing dots on the status row.
     *
     * Scans x 28 through 55 and y 165 through 180, below the station name. A column
     * brighter than 70 continues the current dot. A darker column ends it.
     *
     * @param image now-playing frame.
     * @return The dots from left to right.
     */
    private fun statusDots(image: java.awt.image.BufferedImage): List<StatusDot> {
        val dots = mutableListOf<StatusDot>()
        var start = -1
        var peak = 0
        for (x in 28..55) {
            var column = 0
            for (y in 165..180) {
                column = maxOf(column, image.getRGB(x, y) shr 16 and 0xFF)
            }
            if (column > 70) {
                if (start < 0) {
                    start = x
                }
                peak = maxOf(peak, column)
            } else if (start >= 0) {
                dots += StatusDot(start, peak)
                start = -1
                peak = 0
            }
        }
        if (start >= 0) {
            dots += StatusDot(start, peak)
        }
        return dots
    }

    /**
     * Whether the initializing sentence matches between [left] and [right].
     *
     * The strip is x 58 through 280 and y 165 through 185. That is to the right of the dots.
     *
     * @param left first frame.
     * @param right later frame.
     * @return true when every pixel in that strip matches.
     */
    private fun sameStatusSentence(left: java.awt.image.BufferedImage, right: java.awt.image.BufferedImage): Boolean {
        for (x in 58..280) {
            for (y in 165..185) {
                if (left.getRGB(x, y) != right.getRGB(x, y)) {
                    return false
                }
            }
        }
        return true
    }

    /**
     * Rightmost light pixel on the status row.
     *
     * @param image now-playing frame.
     * @return the largest x with red above 180 between y 165 and 185, or -1 when none is found.
     */
    private fun statusSentenceRight(image: java.awt.image.BufferedImage): Int {
        var right = -1
        for (y in 165..185) {
            val row = rowInk(image, y, 58, image.width)
            if (row.second > right) {
                right = row.second
            }
        }
        return right
    }

    private fun isInk(image: java.awt.image.BufferedImage, x: Int, y: Int): Boolean {
        val color = image.getRGB(x, y)
        val red = color shr 16 and 0xFF
        val green = color shr 8 and 0xFF
        val blue = color and 0xFF
        return red > 180 && green > 180 && blue > 180
    }
}
