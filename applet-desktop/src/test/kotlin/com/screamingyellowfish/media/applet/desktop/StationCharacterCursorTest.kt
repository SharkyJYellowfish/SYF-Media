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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.yield
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import javax.swing.SwingUtilities
import org.junit.Test
import java.io.ByteArrayInputStream
import javax.imageio.ImageIO

class StationCharacterCursorTest {
    @Test
    fun sequenceGroupsSymbolsDigitsAndLettersWithoutDroppingOtherScripts() {
        val names = listOf(
            "  zebra",
            "alpha",
            "Alpine",
            "+Plus",
            "# Hits",
            "101 FM",
            "90s Gold",
            "école",
            "Éclair",
            "中文台",
            "\uFF11FM",
            "Zulu",
            "   ",
            "",
        )
        val sequence = stationJumpSequence(names).map { it.glyph }
        assertEquals(listOf("SPC", "#", "+", "1", "9", "\uFF11", "A", "Z", "É", "中"), sequence)
        assertEquals(1, firstStationIndex(names, stationJumpKey("alpha")!!))
        assertEquals(7, firstStationIndex(names, stationJumpKey("école")!!))
        assertEquals("SPC", stationJumpKey("   ")!!.glyph)
        assertEquals(null, stationJumpKey(""))
        assertEquals(null, stationJumpKey("\t"))
        assertTrue(names.contains("   "))
    }

    @Test
    fun leadingSpaceIsSpcAndAnUnspacedNameKeepsItsLetter() {
        assertEquals("SPC", stationJumpKey(" Bruce-Radio")!!.glyph)
        assertEquals(StationJumpKind.Space, stationJumpKey(" Bruce-Radio")!!.kind)
        assertEquals("B", stationJumpKey("Bruce-Radio")!!.glyph)
        assertEquals("#", stationJumpKey("# Hits")!!.glyph)
        assertEquals("1", stationJumpKey("101 FM")!!.glyph)
        val names = listOf("!Noise", " Bruce-Radio", "Bruce-Radio", "101 FM")
        assertEquals(listOf("SPC", "!", "1", "B"), stationJumpSequence(names).map { it.glyph })
        assertEquals(1, firstStationIndex(names, stationJumpKey(" Bruce-Radio")!!))
        val cursor = StationCharacterCursor()
        cursor.replaceStations(names)
        assertEquals("1", cursor.glyph)
        cursor.engage()
        cursor.followVisible("!Noise")
        assertEquals("!", cursor.glyph)
        val jumps = mutableListOf<Int>()
        runBlocking {
            runCharacterArrow(
                cursor,
                direction = -1,
                repeats = { },
                awaitRelease = { true },
                jump = { jumps += it },
            )
        }
        assertEquals(listOf(1), jumps)
        assertEquals("SPC", cursor.glyph)
    }

    @Test
    fun clickStepsOnceAndReleaseJumpsToTheFirstMatch() = runBlocking {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("Beta", "alpha", "alpine", "# Hits"))
        assertEquals("#", cursor.glyph)
        val jumps = mutableListOf<Int>()
        runCharacterArrow(
            cursor,
            direction = -1,
            repeats = { },
            awaitRelease = { true },
            jump = { jumps += it },
        )
        assertEquals(listOf(3), jumps)
        assertFalse(cursor.held)
        assertEquals("#", cursor.glyph)
        cursor.visibleName = "Beta"
        cursor.followVisible("Beta")
        assertEquals("B", cursor.glyph)
        jumps.clear()
        runCharacterArrow(
            cursor,
            direction = -1,
            repeats = { },
            awaitRelease = { true },
            jump = { jumps += it },
        )
        assertEquals(listOf(1), jumps)
        assertEquals("A", cursor.glyph)
    }

    @Test
    fun holdRepeatsThenReleaseJumpsOnce() = runBlocking {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("# Hits", "101 FM", "90s Gold", "Alpha"))
        assertEquals("1", cursor.glyph)
        cursor.visibleName = "# Hits"
        val jumps = mutableListOf<Int>()
        var stepped = 0
        runCharacterArrow(
            cursor,
            direction = 1,
            repeats = { step ->
                step()
                step()
                stepped = 2
            },
            awaitRelease = {
                while (stepped < 2) {
                    yield()
                }
                true
            },
            jump = { jumps += it },
        )
        assertEquals("A", cursor.glyph)
        assertEquals(listOf(3), jumps)
    }

    @Test
    fun repeatIntervalIsTwoHundredMilliseconds() = runBlocking {
        val waits = mutableListOf<Long>()
        val job = launch {
            repeatCharacterHold(await = { millis ->
                waits += millis
                throw CancellationException()
            }) { }
        }
        job.join()
        assertEquals(listOf(STATION_CHARACTER_REPEAT_MS), waits)
    }

    @Test
    fun cancelledHoldDoesNotJump() = runBlocking {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("# Hits", "Alpha"))
        cursor.visibleName = "# Hits"
        val jumps = mutableListOf<Int>()
        val job = launch {
            runCharacterArrow(
                cursor,
                direction = 1,
                repeats = { suspendCancellableCoroutine { } },
                awaitRelease = { suspendCancellableCoroutine { } },
                jump = { jumps += it },
            )
        }
        while (job.isActive && !cursor.held) {
            yield()
        }
        job.cancelAndJoin()
        assertTrue(jumps.isEmpty())
        assertFalse(cursor.held)
    }

    @Test
    fun arrowsClampAndALaterBatchKeepsTheHeldCharacter() = runBlocking {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("# Hits", "Alpha", "Beta"))
        assertEquals("#", cursor.glyph)
        cursor.press(-1)
        assertEquals("#", cursor.glyph)
        cursor.cancel()

        cursor.followVisible("Beta")
        assertEquals("B", cursor.glyph)
        cursor.press(1)
        assertEquals("B", cursor.glyph)
        cursor.repeat()
        assertEquals("B", cursor.glyph)
        cursor.replaceStations(listOf("# Hits", "Alpha", "Beta", "Cocoa"))
        assertEquals("B", cursor.glyph)
        cursor.replaceStations(listOf("# Hits", "Alpha", "Cocoa"))
        assertEquals("A", cursor.glyph)
        assertEquals(1, cursor.release())
        cursor.settle()
    }

    @Test
    fun centeredReturnClampsAgainstTheRealRows() {
        val row = 46
        val viewport = 184
        val natural = 12 * row
        assertEquals(StationListScroll(0, 0), centeredStationScroll(0, row, viewport, natural))
        assertEquals(StationListScroll(4, 23), centeredStationScroll(6, row, viewport, natural))
        val end = centeredStationScroll(11, row, viewport, natural)
        val maxScroll = natural - viewport
        assertEquals(StationListScroll(maxScroll / row, maxScroll % row), end)
        val unclamped = 11 * row - (viewport - row) / 2
        assertTrue(unclamped > maxScroll)
        assertEquals(maxScroll, end.index * row + end.offset)
    }

    @Test
    fun initialAnchorIsTheFirstDigitUntilTheUserInteracts() {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("Bruce-Radio", "101 FM", "90s Gold"))
        assertEquals("1", cursor.glyph)
        assertEquals(1, cursor.initialAnchor())
        cursor.engage()
        assertEquals(null, cursor.initialAnchor())
    }

    @Test
    fun initialCharacterUsesTheFirstDigitAndIgnoresTheVisibleRow() {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("Beta", "alpha"))
        assertEquals("A", cursor.glyph)
        cursor.visibleName = "Beta"
        cursor.followVisible("Beta")
        assertEquals("A", cursor.glyph)

        cursor.replaceStations(listOf("Beta", "alpha", "90s Gold", "# Hits", "101 FM", "\uFF11FM"))
        assertEquals("1", cursor.glyph)
        cursor.followVisible("Beta")
        assertEquals("1", cursor.glyph)
        assertEquals(listOf("#", "1", "9", "\uFF11", "A", "B"), stationJumpSequence(cursor.names).map { it.glyph })
    }

    @Test
    fun outerArrowsJumpToTheEndsAndClamp() {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("# Hits", "101 FM", "Alpha", "zebra", "Echo", "Foxtrot", "Golf", "Hotel"))
        assertEquals("1", cursor.glyph)
        cursor.beginListPointer()
        assertEquals(null, cursor.beginEdge(toEnd = false, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        cursor.endListPointer()
        assertFalse(cursor.engaged)
        assertEquals("1", cursor.glyph)

        assertEquals(StationListScroll(4, 0), cursor.beginEdge(toEnd = true, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals("E", cursor.glyph)
        assertTrue(cursor.engaged)
        cursor.finishEdgeScroll()
        assertEquals(StationListScroll(4, 0), cursor.beginEdge(toEnd = true, visibleIndex = 4, visibleOffset = 12, rowHeightPx = 46, viewportPx = 184))
        cursor.finishEdgeScroll()
        assertEquals(null, cursor.beginEdge(toEnd = true, visibleIndex = 4, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals("E", cursor.glyph)

        assertEquals(StationListScroll(0, 0), cursor.beginEdge(toEnd = false, visibleIndex = 4, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals("#", cursor.glyph)
        cursor.finishEdgeScroll()
        assertEquals(null, cursor.beginEdge(toEnd = false, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
    }

    @Test
    fun clampedJumpKeepsTheSteppedCharacter() {
        val cursor = StationCharacterCursor()
        val names = listOf("# Hits", "101 FM", "90s Gold", "alpha", "Beta Radio", "école", "中文台", "   ", "zebra")
        cursor.replaceStations(names)
        cursor.engage()
        cursor.visibleName = "# Hits"
        cursor.followVisible("# Hits")
        repeat(4) {
            cursor.press(1)
            val index = cursor.release() ?: error("jump")
            cursor.settle()
            cursor.noteLandedStation(names[index])
            cursor.visibleName = names[index]
            cursor.followVisible(names[index])
        }
        cursor.press(1)
        cursor.release()
        cursor.settle()
        assertEquals("Z", cursor.glyph)
        cursor.noteLandedStation("école")
        cursor.visibleName = "école"
        cursor.followVisible("école")
        assertEquals("Z", cursor.glyph)
        cursor.press(-1)
        assertEquals("B", cursor.glyph)
        assertEquals(4, cursor.release())
        cursor.settle()

        cursor.followUserScroll()
        cursor.followVisible("école")
        assertEquals("É", cursor.glyph)
    }

    @Test
    fun bottomEdgeFillsTheViewportAndAShortListStaysAtTheTop() {
        assertEquals(StationListScroll(0, 0), bottomEdgeScroll(3, 46, 184))
        assertEquals(StationListScroll(8, 0), bottomEdgeScroll(12, 46, 184))
        val angola = bottomEdgeScroll(67, 46, 184)
        assertEquals(StationListScroll(63, 0), angola)
        val lastTop = 66 * 46 - (angola.index * 46 + angola.offset)
        assertEquals(184, lastTop + 46)
        assertEquals(StationListScroll(2, 0), clampedStationScroll(2, 12, 46, 184))
        assertEquals(StationListScroll(8, 0), clampedStationScroll(11, 12, 46, 184))
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf(" Bruce-Radio", "Alpha", "Beta"))
        assertEquals(null, cursor.beginEdge(toEnd = true, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals("SPC", stationJumpKey(cursor.names[0])!!.glyph)
    }

    @Test
    fun emptyListEdgesDoNothing() {
        val cursor = StationCharacterCursor()
        assertEquals(null, cursor.beginEdge(toEnd = false, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals(null, cursor.beginEdge(toEnd = true, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals("", cursor.glyph)
        assertFalse(cursor.engaged)
    }

    @Test
    fun emptyListDoesNothing() = runBlocking {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(emptyList())
        cursor.visibleName = null
        var jumped = false
        runCharacterArrow(
            cursor,
            direction = 1,
            repeats = { suspendCancellableCoroutine { } },
            awaitRelease = { true },
            jump = { jumped = true },
        )
        assertFalse(jumped)
        assertEquals("", cursor.glyph)
    }

    @Test
    fun listReturnCentersThePlayingStationAndKeepsItThroughALaterDigit() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val names = (0 until 12).map { index ->
            when (index) {
                0 -> "Alpha"
                4 -> "Quartz"
                else -> "Station $index"
            }
        }
        val engine = Engine()
        val stations = names.mapIndexed { index, name -> listedStation("s$index", name) }
        val work = engine.stationCatalog.start("US") ?: error("US catalog did not start")
        engine.stationCatalog.applySuccess(work.generation, "US", stations, stations.size, stations.size + 1)
        val counting = CountingSession()
        val playing = StationPlayback(sessions = { counting }, onUi = { it.run() })
        val presenter = listPresenter(engine, playing)
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-s6")
        playing.awaitIdle()
        val plays = counting.plays
        val stationId = playing.stationId
        presenter.showOriginatingList()
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val list = presenter.stationListState("US")
        settle(scene) { list.firstVisibleItemIndex == 4 && list.firstVisibleItemScrollOffset == 23 }
        assertEquals(4, list.firstVisibleItemIndex)
        assertEquals(23, list.firstVisibleItemScrollOffset)
        assertEquals(stationId, playing.stationId)
        assertEquals(plays, counting.plays)
        val centered = scene.render(System.nanoTime())
        val centeredInk = characterInk(centered)
        centered.close()

        engine.stationCatalog.applySuccess(work.generation, "US", listOf(listedStation("digit", "101 Later")), 1, 2)
        SwingUtilities.invokeAndWait { }
        settle(scene) { presenter.stationSnapshot.stations.size == 13 }
        assertEquals(4, list.firstVisibleItemIndex)
        assertEquals(23, list.firstVisibleItemScrollOffset)
        assertEquals(plays, counting.plays)
        assertTrue(plays > 0)
        runBlocking { list.scrollToItem(0) }
        settle(scene) { list.firstVisibleItemIndex == 0 }
        assertEquals(0, list.firstVisibleItemIndex)
        val digit = scene.render(System.nanoTime())
        val digitInk = characterInk(digit)
        digit.close()
        assertFalse(centeredInk.contentEquals(digitInk))

        scene.close()
        playing.release()
    }

    @Test
    fun releaseScrollsTheFirstMatchToTheTopWithoutStartingPlayback() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val names = listOf(
            "# Hits",
            "101 FM",
            "90s Gold",
            "alpha",
            "Beta Radio",
            "école",
            "中文台",
            "   ",
            "zebra",
        )
        val engine = Engine()
        val stations = names.mapIndexed { index, name ->
            Station(
                uuid = "s$index",
                name = name,
                countryCode = "US",
                streamUrl = "http://example.invalid/$index",
                originalUrl = "http://example.invalid/$index",
                homepage = "",
                faviconUrl = "",
                codec = "MP3",
                bitrate = 128,
            )
        }
        val work = engine.stationCatalog.start("US") ?: error("US catalog did not start")
        engine.stationCatalog.applySuccess(work.generation, "US", stations, stations.size, stations.size + 1)
        val playback = StationPlayback(sessions = { IdleSession() }, onUi = { it.run() })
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
                        error("the jump list is already loaded")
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
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val list = presenter.stationListState("US")
        var frames = 0
        while (list.firstVisibleItemIndex != 1 && frames < 8) {
            scene.render(System.nanoTime())
            frames += 1
        }
        assertEquals(1, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
        assertEquals("", playback.stationId)

        click(scene, 64f, 197f)
        assertEquals(2, list.firstVisibleItemIndex)
        val digit = scene.render(System.nanoTime())
        val digitInk = characterInk(digit)
        digit.close()
        runBlocking { list.scrollToItem(4) }
        val letter = scene.render(System.nanoTime())
        assertEquals(4, list.firstVisibleItemIndex)
        val letterInk = characterInk(letter)
        letter.close()
        assertFalse(digitInk.contentEquals(letterInk))

        runBlocking { list.scrollToItem(0) }
        scene.render(System.nanoTime())
        repeat(5) { click(scene, 64f, 197f) }
        assertEquals(5, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
        assertTrue(presenter.screen is AppScreen.StationList)
        assertEquals("", playback.stationId)
        assertEquals(names, presenter.stationSnapshot.stations.map { it.name })

        click(scene, 64f, 129f)
        assertEquals(4, list.firstVisibleItemIndex)
        click(scene, 64f, 129f)
        click(scene, 64f, 129f)
        click(scene, 64f, 129f)
        click(scene, 64f, 129f)
        assertEquals(0, list.firstVisibleItemIndex)
        click(scene, 64f, 129f)
        assertEquals(5, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
        click(scene, 64f, 129f)
        assertEquals(5, list.firstVisibleItemIndex)

        click(scene, 64f, 95f)
        assertEquals(0, list.firstVisibleItemIndex)
        click(scene, 64f, 231f)
        assertEquals(5, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
        click(scene, 64f, 231f)
        assertEquals(5, list.firstVisibleItemIndex)
        click(scene, 64f, 95f)
        assertEquals(0, list.firstVisibleItemIndex)
        assertTrue(presenter.screen is AppScreen.StationList)
        assertEquals("", playback.stationId)
        assertEquals(names, presenter.stationSnapshot.stations.map { it.name })

        scene.close()
        playback.release()
    }

    @Test
    fun bottomJumpKeepsZangoOnTheBottomAfterAngolaFinishesLoading() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val tail = listOf(
            "Rádio Vibrar Angola",
            "RNA - Rádio Ngola Yetu",
            "RNA Canal Internacional",
            "Zango FM 98.1",
        )
        val names = (0 until 63).map { "Rádio $it" } + tail
        assertEquals(67, names.size)
        val partial = names.take(64)
        val engine = Engine()
        val work = engine.stationCatalog.start("US") ?: error("US catalog did not start")
        engine.stationCatalog.applySuccess(work.generation, "US", partial.mapIndexed { index, name ->
            listedStation("p$index", name)
        }, partial.size, partial.size)
        val playback = StationPlayback(sessions = { IdleSession() }, onUi = { it.run() })
        val presenter = listPresenter(engine, playback)
        presenter.select("countries")
        presenter.select("country-US")
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val list = presenter.stationListState("US")
        repeat(3) { scene.render(System.nanoTime()) }
        click(scene, 64f, 231f)
        settle(scene) { list.firstVisibleItemIndex == 60 && list.firstVisibleItemScrollOffset == 0 }
        assertEquals(60, list.firstVisibleItemIndex)
        assertEquals("Rádio Vibrar Angola", partial[list.layoutInfo.visibleItemsInfo.last().index])

        engine.stationCatalog.applySuccess(
            work.generation,
            "US",
            names.drop(64).mapIndexed { index, name -> listedStation("z$index", name) },
            names.size - 64,
            names.size - 63,
        )
        SwingUtilities.invokeAndWait { }
        settle(scene) { list.firstVisibleItemIndex == 63 && list.firstVisibleItemScrollOffset == 0 }
        assertFinalStationAtBottom(list, names)

        scene.close()
        val complete = Engine()
        val loaded = complete.stationCatalog.start("US") ?: error("US catalog did not start")
        complete.stationCatalog.applySuccess(
            loaded.generation,
            "US",
            names.mapIndexed { index, name -> listedStation("a$index", name) },
            names.size,
            names.size + 1,
        )
        val again = StationPlayback(sessions = { IdleSession() }, onUi = { it.run() })
        val finished = listPresenter(complete, again)
        finished.select("countries")
        finished.select("country-US")
        val finishedScene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(finished)
        }
        val finishedList = finished.stationListState("US")
        repeat(3) { finishedScene.render(System.nanoTime()) }
        click(finishedScene, 64f, 231f)
        settle(finishedScene) { finishedList.firstVisibleItemIndex == 63 && finishedList.firstVisibleItemScrollOffset == 0 }
        assertFinalStationAtBottom(finishedList, names)
        finishedScene.close()
        playback.release()
        again.release()
    }

    private fun assertFinalStationAtBottom(list: androidx.compose.foundation.lazy.LazyListState, names: List<String>) {
        val info = list.layoutInfo
        assertEquals(names.size, info.totalItemsCount)
        val last = info.visibleItemsInfo.last()
        assertEquals(names.lastIndex, last.index)
        assertEquals("Zango FM 98.1", names[last.index])
        assertEquals(info.viewportEndOffset, last.offset + last.size)
    }

    private fun settle(scene: ImageComposeScene, ready: () -> Boolean) {
        var frames = 0
        while (!ready() && frames < 8) {
            scene.render(System.nanoTime())
            frames += 1
        }
    }

    private fun listPresenter(engine: Engine, playback: StationPlayback): WebRadioPresenter {
        return WebRadioPresenter(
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
                        error("the return list is already loaded")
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
    }

    private fun characterInk(image: Image): IntArray {
        val data = image.encodeToData(EncodedImageFormat.PNG) ?: error("Skia did not encode the list")
        val rendered = ImageIO.read(ByteArrayInputStream(data.bytes))
        val pixels = IntArray(32 * 28)
        var index = 0
        for (y in 156 until 184) {
            for (x in 48 until 80) {
                pixels[index] = rendered.getRGB(x, y)
                index += 1
            }
        }
        return pixels
    }

    private fun click(scene: ImageComposeScene, x: Float, y: Float) {
        val point = Offset(x, y)
        scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
        scene.render(System.nanoTime())
        scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
        scene.render(System.nanoTime())
        scene.render(System.nanoTime())
    }
}

private fun listedStation(uuid: String, name: String): Station {
    return Station(
        uuid = uuid,
        name = name,
        countryCode = "US",
        streamUrl = "http://example.invalid/$uuid",
        originalUrl = "http://example.invalid/$uuid",
        homepage = "",
        faviconUrl = "",
        codec = "MP3",
        bitrate = 128,
    )
}

private class CountingSession : AudioSession {
    var plays = 0
    private var listener: AudioSessionListener? = null

    override fun ensureStarted(): String? = null

    override fun play(streamUrl: String, generation: Long, stationName: String) {
        plays += 1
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

private class IdleSession : AudioSession {
    override fun ensureStarted(): String? = null
    override fun play(streamUrl: String, generation: Long, stationName: String) = Unit
    override fun stop() = Unit
    override fun setVolume(level: Int) = Unit
    override fun setMuted(muted: Boolean) = Unit
    override fun release() = Unit
    override fun setListener(listener: AudioSessionListener) = Unit
}
