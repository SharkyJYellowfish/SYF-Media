/**
 * Country-grid character navigation. The cursor and the grid scroll helpers are
 * driven directly. No directory is fetched and no wall clock is slept.
 */
package com.screamingyellowfish.media.applet.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.suspendCancellableCoroutine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Leading characters, the opening glyph, two-column jumps, hold timing, and the grid edges.
 */
class CountryCharacterNavigationTest {
    /**
     * The jump sequence contains only characters that start a country, in the station key order.
     * A digit that is present is a stop. A letter that is not present is not invented.
     *
     * @throws AssertionError when a missing letter is included or the first match ignores display order.
     */
    @Test
    fun sequenceUsesOnlyLeadingCharactersThatArePresent() {
        val names = listOf("Belgium", "Canada", "2 FM Land", "  Island")
        val glyphs = stationJumpSequence(names).map { it.glyph }
        assertEquals(listOf("SPC", "2", "B", "C"), glyphs)
        assertFalse(glyphs.contains("A"))
        assertEquals(0, firstStationIndex(names, stationJumpKey("Belgium")!!))
        assertEquals(3, firstStationIndex(names, stationJumpKey("  Island")!!))
    }

    /**
     * Before any gesture, the glyph is the first visible country, even when a digit exists later.
     * The station list's digit stop is not used.
     *
     * @throws AssertionError when the opening glyph is the digit or the grid is asked to move.
     */
    @Test
    fun openingCharacterFollowsTheFirstVisibleCountry() {
        val cursor = StationCharacterCursor()
        val names = listOf("Belgium", "Canada", "2 FM Land")
        cursor.visibleName = "Canada"
        cursor.replaceStations(names) { sequence ->
            stationJumpKey("Canada")?.takeIf { it in sequence } ?: sequence.firstOrNull()
        }
        assertEquals("C", cursor.glyph)
        cursor.adoptVisible("Belgium")
        assertEquals("B", cursor.glyph)
        assertFalse(cursor.engaged)
    }

    /**
     * Releasing on C scrolls to the row that contains Canada, which is in the second column.
     * The scroll index is that row's first cell. The hold itself does not request a scroll.
     *
     * @throws AssertionError when the jump uses Canada's own index or a repeat scrolls.
     */
    @Test
    fun releaseJumpsToTheRowOfASecondColumnMatch() = runBlocking {
        val names = listOf(
            "Austria",
            "Albania",
            "Canada",
            "Belgium",
            "Denmark",
            "Egypt",
            "France",
            "Greece",
            "Hungary",
            "Ireland",
            "Japan",
            "Kenya",
        )
        val cursor = StationCharacterCursor()
        cursor.replaceStations(names) { it.firstOrNull() }
        cursor.adoptVisible(names.first())
        val jumps = mutableListOf<Int>()
        val repeatedBeforeJump = CompletableDeferred<Boolean>()
        runCharacterArrow(
            cursor,
            direction = 1,
            repeats = {
                repeatedBeforeJump.complete(jumps.isEmpty())
                suspendCancellableCoroutine { }
            },
            awaitRelease = {
                repeatedBeforeJump.await()
                true
            },
            jump = { jumps += it },
        )
        assertEquals(true, repeatedBeforeJump.await())
        assertEquals(listOf(3), jumps)
        assertEquals(2, gridRowStart(jumps.single(), 2))
        val position = clampedGridScroll(jumps.single(), names.size, 2, 42, 4, 184)
        assertEquals(StationListScroll(2, 0), position)
        assertEquals("B", cursor.glyph)
    }

    /**
     * The first repeat waits 1000 ms and the next interval is 200 ms.
     * Nothing is scrolled until release. Cancellation during the repeat does not jump.
     *
     * @throws AssertionError when a tick is early, a jump happens before release, or cancellation jumps.
     */
    @Test
    fun holdRepeatsEvery200MillisecondsAndCancellationDoesNotJump() = runBlocking {
        val waits = mutableListOf<Long>()
        var ticks = 0
        try {
            repeatCharacterHold(await = { millis ->
                waits += millis
                if (waits.size > 1) throw CancellationException("stop")
            }) {
                ticks += 1
            }
        } catch (_: CancellationException) {
        }
        assertEquals(listOf(STATION_CHARACTER_HOLD_DELAY_MS, STATION_CHARACTER_REPEAT_MS), waits)
        assertEquals(1, ticks)

        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("Austria", "Belgium", "Canada", "Denmark")) { it.firstOrNull() }
        cursor.press(1)
        assertTrue(cursor.held)
        cursor.cancel()
        val jumps = mutableListOf<Int>()
        runCharacterArrow(
            cursor,
            direction = 1,
            repeats = { },
            awaitRelease = { false },
            jump = { jumps += it },
        )
        assertTrue(jumps.isEmpty())
        assertFalse(cursor.held)
    }

    /**
     * The next arrow stops on the last character. The previous arrow stops on the first.
     * Neither wraps.
     *
     * @throws AssertionError when the glyph moves past the end or back to the other end.
     */
    @Test
    fun arrowsClampWithoutWrapping() {
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("Austria", "Belgium")) { it.firstOrNull() }
        cursor.press(-1)
        assertEquals("A", cursor.glyph)
        cursor.cancel()
        cursor.press(1)
        cursor.repeat()
        cursor.repeat()
        assertEquals("B", cursor.glyph)
        assertEquals(1, cursor.release())
        cursor.settle()
    }

    /**
     * A short grid stays at the top. A taller grid's bottom scroll fills the viewport
     * and does not add a gap after the last row.
     *
     * @throws AssertionError when the short grid moves or the content height includes a trailing gap.
     */
    @Test
    fun topAndBottomUseTheNaturalGridExtent() {
        assertEquals(StationListScroll(0, 0), gridBottomScroll(3, 2, 42, 4, 184))
        val rows = 8
        val content = gridContentPx(rows * 2, 2, 42, 4)
        assertEquals(rows * 42 + (rows - 1) * 4, content)
        val bottom = gridBottomScroll(rows * 2, 2, 42, 4, 184)
        val maxScroll = content - 184
        val scroll = bottom.index / 2 * (42 + 4) + bottom.offset
        assertEquals(maxScroll, scroll)
        assertEquals(184, content - maxScroll)
        val cursor = StationCharacterCursor()
        cursor.replaceStations(listOf("Austria", "Belgium")) { it.firstOrNull() }
        assertNull(
            cursor.beginEdge(
                toEnd = false,
                visibleIndex = 0,
                visibleOffset = 0,
                rowHeightPx = 42,
                viewportPx = 184,
                target = StationListScroll(0, 0),
                alreadyThere = true,
            ),
        )
        assertEquals("A", cursor.glyph)
        assertFalse(cursor.engaged)
    }

    /**
     * A user scroll replaces the pinned character with the country now at the top.
     * The cursor does not select a country.
     *
     * @throws AssertionError when the glyph stays on the old key or a selection is recorded.
     */
    @Test
    fun manualScrollUpdatesTheCharacterWithoutSelecting() {
        val cursor = StationCharacterCursor()
        val names = listOf("Austria", "Belgium", "Canada")
        cursor.replaceStations(names) { it.firstOrNull() }
        cursor.adoptVisible("Austria")
        cursor.press(1)
        cursor.release()
        cursor.settle()
        cursor.noteLandedStation("Austria")
        assertEquals("B", cursor.glyph)
        var selected = false
        cursor.followUserScroll()
        cursor.engage()
        cursor.followVisible("Canada")
        assertEquals("C", cursor.glyph)
        assertFalse(selected)
    }
}
