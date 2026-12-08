/**
 * Character-jump behavior, including offscreen list frames for centering and arrow clicks.
 * Pixel crops compare the character cell. They do not read the glyph.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerButton
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import com.screamingyellowfish.media.applet.desktop.playback.AudioSession
import com.screamingyellowfish.media.applet.desktop.playback.AudioSessionListener
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import com.screamingyellowfish.media.applet.desktop.playback.RetryTicket
import com.screamingyellowfish.media.applet.desktop.playback.RetryTiming
import com.screamingyellowfish.media.applet.desktop.playback.StationPlayback
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationCatalog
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

/** Jump order, hold and release, edge clamping, and the list frames that use those rules. */
class StationCharacterCursorTest {
    /**
     * Symbols, digits, ASCII letters, and other letters all stay in the sequence.
     * An ordinary leading space is `SPC`. An empty name and a tab-only name have no key.
     * Fullwidth `１` sorts after the ASCII digits. `É` and `中` sort after `Z`.
     */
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
        // "alpha" is the first A. "école" is the first É. A name of spaces is SPC. Tab and empty are not stops.
        assertEquals(1, firstStationIndex(names, stationJumpKey("alpha")!!))
        assertEquals(7, firstStationIndex(names, stationJumpKey("école")!!))
        assertEquals("SPC", stationJumpKey("   ")!!.glyph)
        assertEquals(null, stationJumpKey(""))
        assertEquals(null, stationJumpKey("\t"))
        // The space-only name is in the fixture, so SPC comes from that entry.
        assertTrue(names.contains("   "))
    }

    /**
     * A leading space is its own stop. The same name without that space keeps its letter.
     * Before any gesture the cursor shows the first digit. After it follows `!`, one step backward lands on the space.
     */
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
        // The step from "!" lands on the leading-space name, which is the row at index 1.
        assertEquals("SPC", cursor.glyph)
    }

    /**
     * One step and a true release jump to the first row of that key.
     * With no digit, the initial key is `#`. Stepping backward stays there. Following `Beta` and stepping backward lands on the first `A`.
     */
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

    /**
     * The press steps once, [repeats] steps twice more, and one release jumps to `Alpha`.
     * The release waits until both repeat steps have been counted.
     */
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

    /**
     * A quick release keeps the one character from the press. The repeat loop's first
     * wait is [STATION_CHARACTER_HOLD_DELAY_MS], and that wait is cancelled before a second step.
     *
     * @throws AssertionError when a repeat step runs or the jump is not the first letter.
     */
    @Test
    fun quickTapAdvancesOneCharacterAndDoesNotRepeatBeforeTheHoldDelay() = runBlocking {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("# Hits", "Alpha", "Beta"))
        val waits = mutableListOf<Long>()
        var repeats = 0
        val jumps = mutableListOf<Int>()
        runCharacterArrow(
            cursor,
            direction = 1,
            repeats = { step ->
                repeatCharacterHold(await = { millis ->
                    waits += millis
                    suspendCancellableCoroutine<Unit> { }
                }) {
                    repeats += 1
                    step()
                }
            },
            awaitRelease = {
                while (waits.isEmpty()) {
                    yield()
                }
                true
            },
            jump = { jumps += it },
        )
        assertEquals(listOf(STATION_CHARACTER_HOLD_DELAY_MS), waits)
        assertEquals(0, repeats)
        assertEquals("A", cursor.glyph)
        assertEquals(listOf(1), jumps)
    }

    /**
     * The first repeated step waits [STATION_CHARACTER_HOLD_DELAY_MS].
     * Each step after that waits [STATION_CHARACTER_REPEAT_MS].
     * Cancelling on the initial wait performs no repeated step.
     * Cancelling on a later wait keeps the steps that already ran.
     *
     * @throws AssertionError when a wait is the wrong length or a cancelled delay still steps.
     */
    @Test
    fun holdRepeatsAfterOneSecondThenEveryTwoHundredMilliseconds() = runBlocking {
        val initialWaits = mutableListOf<Long>()
        var initialTicks = 0
        try {
            repeatCharacterHold(await = { millis ->
                initialWaits += millis
                throw CancellationException("initial")
            }) {
                initialTicks += 1
            }
        } catch (_: CancellationException) {
        }
        assertEquals(listOf(STATION_CHARACTER_HOLD_DELAY_MS), initialWaits)
        assertEquals(0, initialTicks)

        val waits = mutableListOf<Long>()
        var ticks = 0
        try {
            repeatCharacterHold(await = { millis ->
                waits += millis
                if (waits.size == 4) throw CancellationException("repeating")
            }) {
                ticks += 1
            }
        } catch (_: CancellationException) {
        }
        assertEquals(
            listOf(
                STATION_CHARACTER_HOLD_DELAY_MS,
                STATION_CHARACTER_REPEAT_MS,
                STATION_CHARACTER_REPEAT_MS,
                STATION_CHARACTER_REPEAT_MS,
            ),
            waits,
        )
        assertEquals(3, ticks)
    }

    /**
     * Two repeated steps after the hold delay, then a release, land on the last key.
     * The press supplies the first step. The list does not move inside the repeat loop.
     *
     * @throws AssertionError when the glyph or the landing index skips a key.
     */
    @Test
    fun releaseAfterRepeatedAdvancementLandsOnTheSteppedCharacter() = runBlocking {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("# Hits", "Alpha", "Beta"))
        val waits = mutableListOf<Long>()
        val ready = kotlinx.coroutines.CompletableDeferred<Unit>()
        val jumps = mutableListOf<Int>()
        runCharacterArrow(
            cursor,
            direction = 1,
            repeats = { step ->
                var steps = 0
                repeatCharacterHold(await = {
                    if (steps >= 2) {
                        ready.complete(Unit)
                        suspendCancellableCoroutine<Unit> { }
                    }
                    waits += it
                }) {
                    step()
                    steps += 1
                }
            },
            awaitRelease = {
                ready.await()
                true
            },
            jump = { jumps += it },
        )
        assertEquals(listOf(STATION_CHARACTER_HOLD_DELAY_MS, STATION_CHARACTER_REPEAT_MS), waits)
        assertEquals("B", cursor.glyph)
        assertEquals(listOf(2), jumps)
    }

    /**
     * Cancelling the hold before release records no jump and clears the held flag.
     */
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

    /**
     * Cancelling during the initial wait, and cancelling after two repeated steps, records no landing.
     *
     * @throws AssertionError when a cancelled hold still returns a station index or keeps the pointer held.
     */
    @Test
    fun cancellationDuringTheInitialDelayAndDuringRepetitionDoesNotJump() = runBlocking {
        suspend fun cancelAfter(afterSteps: Int) {
            val cursor = StationCharacterCursor()
            cursor.replaceStations(listOf("# Hits", "Alpha", "Beta", "Canada"))
            val jumps = mutableListOf<Int>()
            val parked = kotlinx.coroutines.CompletableDeferred<Unit>()
            var steps = 0
            val job = launch {
                runCharacterArrow(
                    cursor,
                    direction = 1,
                    repeats = { step ->
                        repeatCharacterHold(await = {
                            if (steps >= afterSteps) {
                                if (!parked.isCompleted) parked.complete(Unit)
                                suspendCancellableCoroutine<Unit> { }
                            }
                        }) {
                            step()
                            steps += 1
                        }
                    },
                    awaitRelease = { suspendCancellableCoroutine { } },
                    jump = { jumps += it },
                )
            }
            parked.await()
            job.cancelAndJoin()
            assertTrue(jumps.isEmpty())
            assertFalse(cursor.held)
            assertEquals(afterSteps, steps)
        }
        cancelAfter(0)
        cancelAfter(2)
    }

    /**
     * Steps at either end stay on that key. A later batch keeps a held key, and removing that key moves to the nearest remaining stop.
     */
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
        // Beta is gone while the hold is on B, so the nearest earlier stop is A. Its first row is Alpha.
        assertEquals("A", cursor.glyph)
        assertEquals(1, cursor.release())
        cursor.settle()
    }

    /**
     * Centering row 6 in a 184 px viewport of 46 px rows is index 4, offset 23.
     * Centering the last row is clamped to the last offset that still fills the viewport.
     */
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
        // The unclamped center of the last row is past the content, so the clamp is what the result uses.
        val unclamped = 11 * row - (viewport - row) / 2
        assertTrue(unclamped > maxScroll)
        assertEquals(maxScroll, end.index * row + end.offset)
    }

    /**
     * Before a gesture, the anchor is the first digit row. [StationCharacterCursor.engage] clears it.
     */
    @Test
    fun initialAnchorIsTheFirstDigitUntilTheUserInteracts() {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("Bruce-Radio", "101 FM", "90s Gold"))
        assertEquals("1", cursor.glyph)
        assertEquals(1, cursor.initialAnchor())
        cursor.engage()
        assertEquals(null, cursor.initialAnchor())
    }

    /**
     * With no digit, the initial key is the first stop. [followVisible] does not change it until the user has engaged.
     * A later batch that adds digits replaces that initial key with the first digit.
     */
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

    /**
     * The outer arrows target the top and the bottom edge. An edge that is already showing returns null.
     * A press that does not move, closed with [StationCharacterCursor.endListPointer], does not leave the cursor engaged.
     * Eight rows of 46 px in a 184 px viewport put the bottom edge at index 4.
     */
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

    /**
     * After a jump that lands on an earlier row, the stepped character stays until a user scroll.
     * Landing on `école` while the stepped key is `Z` pins `Z`. The next backward step then starts from `Z`, not from `école`.
     */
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

    /**
     * A list shorter than the viewport stays at the top. Longer lists put the last row on the bottom edge.
     * For 67 rows the first visible index is 63, and the last row's bottom meets the 184 px viewport.
     */
    @Test
    fun bottomEdgeFillsTheViewportAndAShortListStaysAtTheTop() {
        assertEquals(StationListScroll(0, 0), bottomEdgeScroll(3, 46, 184))
        assertEquals(StationListScroll(8, 0), bottomEdgeScroll(12, 46, 184))
        val angola = bottomEdgeScroll(67, 46, 184)
        assertEquals(StationListScroll(63, 0), angola)
        val lastTop = 66 * 46 - (angola.index * 46 + angola.offset)
        // The last row's top plus one row height fills the 184 px viewport.
        assertEquals(184, lastTop + 46)
        assertEquals(StationListScroll(2, 0), clampedStationScroll(2, 12, 46, 184))
        assertEquals(StationListScroll(8, 0), clampedStationScroll(11, 12, 46, 184))
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf(" Bruce-Radio", "Alpha", "Beta"))
        assertEquals(null, cursor.beginEdge(toEnd = true, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals("SPC", stationJumpKey(cursor.names[0])!!.glyph)
    }

    /**
     * An empty list does not move and does not become engaged.
     */
    @Test
    fun emptyListEdgesDoNothing() {
        val cursor = StationCharacterCursor()
        assertEquals(null, cursor.beginEdge(toEnd = false, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals(null, cursor.beginEdge(toEnd = true, visibleIndex = 0, visibleOffset = 0, rowHeightPx = 46, viewportPx = 184))
        assertEquals("", cursor.glyph)
        assertFalse(cursor.engaged)
    }

    /**
     * A release on an empty list does not call the jump and leaves the glyph empty.
     */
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

    /**
     * Opening the list for a playing station centers that row and does not start another play.
     * A later row keeps that center. Scrolling to the top afterwards changes the character-cell pixels.
     */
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
        // The play count from the original selection is unchanged by opening the list.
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
        // The added row did not start playback. plays was already greater than zero from the selection.
        assertEquals(plays, counting.plays)
        assertTrue(plays > 0)
        runBlocking { list.scrollToItem(0) }
        settle(scene) { list.firstVisibleItemIndex == 0 }
        assertEquals(0, list.firstVisibleItemIndex)
        val digit = scene.render(System.nanoTime())
        val digitInk = characterInk(digit)
        digit.close()
        // The crop is the character cell, so a different glyph fails this comparison.
        assertFalse(centeredInk.contentEquals(digitInk))

        scene.close()
        playing.release()
    }

    /**
     * Now Playing's return arrow uses the same list-return center as List….
     * The playing row is centered, a later page leaves that center, and playback is not opened again.
     * Back with nothing playing does not arm that target.
     */
    @Test
    fun nowPlayingBackCentersThePlayingStation() {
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
        assertTrue(playing.status is PlaybackStatus.Playing)
        val plays = counting.plays
        presenter.back()
        assertTrue(presenter.listReturnPending("US"))
        assertEquals(6, presenter.listReturnIndex("US", presenter.stationSnapshot.stations))
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val list = presenter.stationListState("US")
        val centered = centeredStationScroll(6, 46, 184, 12 * 46)
        settle(scene) {
            list.firstVisibleItemIndex == centered.index && list.firstVisibleItemScrollOffset == centered.offset
        }
        assertEquals(centered.index, list.firstVisibleItemIndex)
        assertEquals(centered.offset, list.firstVisibleItemScrollOffset)
        assertEquals(plays, counting.plays)
        engine.stationCatalog.applySuccess(work.generation, "US", listOf(listedStation("digit", "101 Later")), 1, 2)
        SwingUtilities.invokeAndWait { }
        settle(scene) { presenter.stationSnapshot.stations.size == 13 }
        assertEquals(centered.index, list.firstVisibleItemIndex)
        assertEquals(centered.offset, list.firstVisibleItemScrollOffset)
        assertEquals(plays, counting.plays)
        scene.close()
        playing.release()

        val idleEngine = Engine()
        val idleWork = idleEngine.stationCatalog.start("US") ?: error("US catalog did not start")
        idleEngine.stationCatalog.applySuccess(idleWork.generation, "US", stations, stations.size, stations.size + 1)
        val idlePlayback = StationPlayback(sessions = { IdleSession() }, onUi = { it.run() })
        val idle = listPresenter(idleEngine, idlePlayback)
        idle.select("countries")
        idle.select("country-US")
        idle.select("station-s6")
        idlePlayback.awaitIdle()
        assertFalse(idlePlayback.status is PlaybackStatus.Playing)
        idle.back()
        assertTrue(idle.screen is AppScreen.StationList)
        assertFalse(idle.listReturnPending("US"))
        idlePlayback.release()
    }

    /**
     * Opening the playing station's origin country centers that station with the list-return path.
     * The first page has a digit that is not at the top, and the list stays there until the playing
     * station arrives. A later page does not move the centered row. Clearing the return, which is
     * what a scroll, arrow, or list key does, keeps the next page from recentering. Playback is one play.
     */
    @Test
    fun selectingThePlayingStationsCountryCentersThatStation() {
        System.setProperty("skiko.renderApi", "SOFTWARE")
        val engine = Engine()
        storeCountry(
            engine,
            "CA",
            listOf(listedStation("s6", "Station 6", "US")),
            complete = true,
        )
        val firstPage = listOf("Alpha", "Beta", "101 FM", "Gamma", "Delta", "Echo")
            .mapIndexed { index, name -> listedStation("p$index", name) }
        val firstWork = storeCountry(engine, "US", firstPage, complete = false)
        val counting = CountingSession()
        val playing = StationPlayback(sessions = { counting }, onUi = { it.run() })
        val presenter = listPresenter(engine, playing)
        presenter.select("countries")
        presenter.select("country-CA")
        presenter.select("station-s6")
        playing.awaitIdle()
        val plays = counting.plays
        presenter.back()
        presenter.back()
        presenter.select("country-US")
        assertTrue(presenter.listReturnPending("US"))
        assertEquals(null, presenter.listReturnIndex("US", presenter.stationSnapshot.stations))
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val list = presenter.stationListState("US")
        repeat(3) { scene.render(System.nanoTime()) }
        assertEquals(0, list.firstVisibleItemIndex)
        assertEquals(0, list.firstVisibleItemScrollOffset)
        assertEquals(plays, counting.plays)

        val rest = listOf(
            listedStation("s6", "Station 6"),
            listedStation("p6", "Foxtrot"),
            listedStation("p7", "Golf"),
            listedStation("p8", "Hotel"),
            listedStation("p9", "India"),
            listedStation("p10", "Juliet"),
        )
        engine.stationCatalog.applySuccess(firstWork.generation, "US", rest, rest.size, rest.size + 1)
        SwingUtilities.invokeAndWait { }
        val centered = centeredStationScroll(6, 46, 184, 12 * 46)
        settle(scene) {
            list.firstVisibleItemIndex == centered.index && list.firstVisibleItemScrollOffset == centered.offset
        }
        assertEquals(centered.index, list.firstVisibleItemIndex)
        assertEquals(centered.offset, list.firstVisibleItemScrollOffset)
        assertEquals(plays, counting.plays)
        assertTrue(plays > 0)

        presenter.clearListReturn()
        assertFalse(presenter.listReturnPending("US"))
        engine.stationCatalog.applySuccess(firstWork.generation, "US", listOf(listedStation("later", "Kilo")), 1, 2)
        SwingUtilities.invokeAndWait { }
        settle(scene) { presenter.stationSnapshot.stations.size == 13 }
        assertEquals(centered.index, list.firstVisibleItemIndex)
        assertEquals(centered.offset, list.firstVisibleItemScrollOffset)
        assertEquals(plays, counting.plays)
        scene.close()
        playing.release()
    }

    /**
     * A different country, a list with nothing playing, and a finished list that lacks the
     * playing station keep the normal list position. None of them starts playback again.
     */
    @Test
    fun otherCountriesAndAMissingStationKeepTheDefaultListPosition() {
        val engine = Engine()
        storeCountry(engine, "CA", listOf(listedStation("s6", "Station 6", "US")), complete = true)
        storeCountry(engine, "US", listOf(listedStation("other", "Alpha")), complete = true)
        storeCountry(engine, "FR", listOf(listedStation("fr", "Paris", "FR")), complete = true)
        val counting = CountingSession()
        val playing = StationPlayback(sessions = { counting }, onUi = { it.run() })
        val presenter = listPresenter(engine, playing)
        presenter.select("countries")
        presenter.select("country-CA")
        presenter.select("station-s6")
        playing.awaitIdle()
        val plays = counting.plays
        presenter.back()
        presenter.back()
        presenter.select("country-FR")
        assertFalse(presenter.listReturnPending("FR"))
        assertFalse(presenter.listReturnPending("US"))
        assertEquals(plays, counting.plays)

        presenter.back()
        presenter.select("country-US")
        assertFalse(presenter.listReturnPending("US"))
        assertEquals(plays, counting.plays)
        playing.release()

        val idleEngine = Engine()
        storeCountry(idleEngine, "US", listOf(listedStation("other", "Alpha")), complete = true)
        val idleCounting = CountingSession()
        val idlePlayback = StationPlayback(sessions = { idleCounting }, onUi = { it.run() })
        val idle = listPresenter(idleEngine, idlePlayback)
        idle.select("countries")
        idle.select("country-US")
        assertFalse(idle.listReturnPending("US"))
        assertEquals(0, idleCounting.plays)
        idlePlayback.release()
    }

    /**
     * Arrow clicks scroll the list and do not start playback or leave the station list.
     * The strip is at (32, 78) and is 64 dp wide. At density 1 the click x is the strip center.
     * Y 95 is the top edge, 129 the previous character, 197 the next character, and 231 the bottom edge.
     * The bottom edge of these nine 46 px rows in a 184 px viewport is first-visible index 5.
     * The character-cell crop changes between the digit row and the letter row.
     */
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
                    /**
                     * Unused. The jump list is already in the catalog.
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
                        error("the jump list is already loaded")
                    }
                },
                trace = { _, _ -> },
                onUi = { it.run() },
            ),
            playback,
            /** Timing that never runs the idle-return task, so a jump is not undone by the return timer. */
            object : RetryTiming {
                /**
                 * Does not wait and does not run [task]. The idle return cannot fire in this test.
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
        val scene = ImageComposeScene(width = 655, height = 306, density = Density(1f)) {
            WebRadioApp(presenter)
        }
        val list = presenter.stationListState("US")
        var frames = 0
        while (list.firstVisibleItemIndex != 1 && frames < 8) {
            scene.render(System.nanoTime())
            frames += 1
        }
        // The list opens on the first digit, 101 FM, with no playback.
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
        // The crop is the character cell. The digit glyph and the letter glyph are not the same pixels.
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
        // The arrows never selected a station, and the loaded names are unchanged.
        assertEquals("", playback.stationId)
        assertEquals(names, presenter.stationSnapshot.stations.map { it.name })

        scene.close()
        playback.release()
    }

    /**
     * A bottom-edge click on a partial Angola-named list stays on the bottom after the remaining rows arrive.
     * The same click on a list that is already complete lands on that same bottom edge.
     * The catalog key is `US`. The names are the 67-row fixture, whose tail includes Zango FM.
     */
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
        // 64 rows of 46 px in a 184 px viewport: the first visible row is 60, so the last loaded name is on the bottom.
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

    /**
     * The last visible row is the last name, and its bottom equals the viewport end.
     *
     * @param list list after a bottom-edge scroll.
     * @param names fixture names in list order.
     */
    private fun assertFinalStationAtBottom(list: androidx.compose.foundation.lazy.LazyListState, names: List<String>) {
        val info = list.layoutInfo
        assertEquals(names.size, info.totalItemsCount)
        val last = info.visibleItemsInfo.last()
        assertEquals(names.lastIndex, last.index)
        assertEquals("Zango FM 98.1", names[last.index])
        assertEquals(info.viewportEndOffset, last.offset + last.size)
    }

    /**
     * Renders until [ready] is true, and at most eight frames.
     * It does not fail on its own when [ready] stays false. The caller's assertion does.
     *
     * @param scene scene to render.
     * @param ready condition checked before each extra frame.
     */
    private fun settle(scene: ImageComposeScene, ready: () -> Boolean) {
        var frames = 0
        while (!ready() && frames < 8) {
            scene.render(System.nanoTime())
            frames += 1
        }
    }

    /**
     * Presenter whose directory throws if asked to fetch and whose idle timer does not run.
     * The tests load the catalog themselves.
     *
     * @param engine engine whose catalog is already filled.
     * @param playback playback under test.
     * @return the presenter.
     */
    private fun listPresenter(engine: Engine, playback: StationPlayback): WebRadioPresenter {
        return WebRadioPresenter(
            engine,
            StationLoader(
                catalog = engine.stationCatalog,
                directory = object : StationDirectory {
                    /**
                     * Unused. The return list is already in the catalog.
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
                        error("the return list is already loaded")
                    }
                },
                trace = { _, _ -> },
                onUi = { it.run() },
            ),
            playback,
            /** Timing that never runs the idle-return task. */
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
    }

    /**
     * Pixels from the character cell, x 48 until 80 and y 156 until 184, after a PNG round-trip.
     *
     * @param image rendered list frame.
     * @return the 32×28 crop, row by row.
     * @throws IllegalStateException when Skia returns no PNG bytes.
     */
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

    /**
     * Primary-button press, one frame, release, then two frames.
     *
     * @param scene scene that receives the pointer.
     * @param x pointer x.
     * @param y pointer y.
     */
    private fun click(scene: ImageComposeScene, x: Float, y: Float) {
        val point = Offset(x, y)
        scene.sendPointerEvent(PointerEventType.Press, point, button = PointerButton.Primary)
        scene.render(System.nanoTime())
        scene.sendPointerEvent(PointerEventType.Release, point, button = PointerButton.Primary)
        scene.render(System.nanoTime())
        scene.render(System.nanoTime())
    }
}

/**
 * One catalog row with a fixed stream address. The uuid is also the address suffix.
 *
 * @param uuid station id.
 * @param name station name.
 * @param countryCode origin stored on the station. Defaults to `US`.
 * @return the row.
 */
private fun listedStation(uuid: String, name: String, countryCode: String = "US"): Station {
    return Station(
        uuid = uuid,
        name = name,
        countryCode = countryCode,
        streamUrl = "http://example.invalid/$uuid",
        originalUrl = "http://example.invalid/$uuid",
        homepage = "",
        faviconUrl = "",
        codec = "MP3",
        bitrate = 128,
    )
}

/**
 * Stores [stations] for [code]. A complete page is shorter than its limit.
 * An incomplete page keeps the catalog in flight so a later [StationCatalog.applySuccess] can append.
 *
 * @param engine catalog owner.
 * @param code catalog country key.
 * @param stations rows in this page.
 * @param complete true when this page finishes the country.
 * @return the work whose generation later pages must cite.
 */
private fun storeCountry(
    engine: Engine,
    code: String,
    stations: List<Station>,
    complete: Boolean,
): StationCatalog.Work {
    val work = engine.stationCatalog.start(code) ?: error("$code catalog did not start")
    val limit = if (complete) stations.size + 1 else stations.size.coerceAtLeast(1)
    val raw = if (complete) stations.size else limit
    engine.stationCatalog.applySuccess(work.generation, code, stations, raw, limit)
    return work
}

/** Session that counts [play] calls and reports that generation as playing. */
private class CountingSession : AudioSession {
    /** Number of [play] calls. */
    var plays = 0

    /** Listener stored by [setListener]. [play] calls [AudioSessionListener.onPlaying]. */
    private var listener: AudioSessionListener? = null

    /**
     * No startup error.
     *
     * @return null.
     */
    override fun ensureStarted(): String? = null

    /**
     * Counts one play and reports [generation] as playing.
     *
     * @param streamUrl unused.
     * @param generation passed to [AudioSessionListener.onPlaying].
     * @param stationName unused.
     */
    override fun play(streamUrl: String, generation: Long, stationName: String) {
        plays += 1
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

/** Session that accepts every call and never reports playback. */
private class IdleSession : AudioSession {
    /**
     * No startup error.
     *
     * @return null.
     */
    override fun ensureStarted(): String? = null

    /**
     * Does not play and does not notify a listener.
     *
     * @param streamUrl unused.
     * @param generation unused.
     * @param stationName unused.
     */
    override fun play(streamUrl: String, generation: Long, stationName: String) = Unit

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
     * Ignores [listener].
     *
     * @param listener unused.
     */
    override fun setListener(listener: AudioSessionListener) = Unit
}
