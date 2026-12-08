/**
 * Character jumps for the station list.
 * Keys are ordered space, symbol, ASCII digit, other digit, ASCII letter, then other letter. Scrolling to a key is clamped to the rows that fit the viewport.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/**
 * Time the pointer must stay down before the second character step.
 * [StationCharacterCursor.press] still moves one character immediately.
 */
internal const val STATION_CHARACTER_HOLD_DELAY_MS = 1000L

/** Five character changes per second after [STATION_CHARACTER_HOLD_DELAY_MS]. */
internal const val STATION_CHARACTER_REPEAT_MS = 200L

/**
 * Leading character of a station name. An ordinary leading space is its own stop,
 * shown as SPC. Other leading whitespace is still skipped. ASCII letters are
 * grouped with their uppercase form. Other Unicode letters and non-ASCII digits
 * stay in the sequence so those stations can still be reached.
 *
 * Order is [StationJumpKind] ordinal, then code point. ASCII letters use their uppercase code point.
 */
internal data class StationJumpKey(
    /** Which group this stop belongs to. Compared before [codePoint]. */
    val kind: StationJumpKind,
    /** Code point used for the glyph and for ordering inside [kind]. */
    val codePoint: Int,
) : Comparable<StationJumpKey> {
    /**
     * Label drawn beside the arrows.
     * The space stop is `SPC`. Every other stop is the code point as a string.
     */
    val glyph: String
        get() = if (kind == StationJumpKind.Space) "SPC" else String(Character.toChars(codePoint))

    /**
     * Compares kind ordinal, then code point.
     *
     * @param other key to compare with.
     * @return a negative value, zero, or a positive value, following [Comparable].
     */
    override fun compareTo(other: StationJumpKey): Int {
        val byKind = kind.ordinal - other.kind.ordinal
        return if (byKind != 0) byKind else codePoint - other.codePoint
    }
}

/**
 * Groups for [StationJumpKey], in jump order.
 * [stationJumpSequence] sorts by this ordinal.
 */
internal enum class StationJumpKind {
    /** An ordinary leading space. Shown as `SPC`. */
    Space,

    /** A leading character that is not a letter, digit, or that space. */
    Symbol,

    /** An ASCII digit, `0` through `9`. */
    AsciiDigit,

    /** A digit that is not ASCII, such as a fullwidth digit. */
    OtherDigit,

    /** An ASCII letter, stored as its uppercase code point. */
    AsciiLetter,

    /** A letter that is not ASCII, stored as its uppercase code point. */
    OtherLetter,
}

/**
 * Jump key for the leading character of [name].
 * A first code point that is an ordinary space is the space stop, before any other trimming.
 * After that, leading whitespace is skipped. An empty result has no key.
 * ASCII letters and other letters use their uppercase code point. ASCII digits, other digits, and symbols keep the code point.
 *
 * @param name station name.
 * @return the key, or null when [name] has no leading stop. A tab-only name is null. A name of ordinary spaces is the space stop.
 */
internal fun stationJumpKey(name: String): StationJumpKey? {
    if (name.isNotEmpty() && name.codePointAt(0) == ' '.code) {
        return StationJumpKey(StationJumpKind.Space, ' '.code)
    }
    val trimmed = name.trimStart()
    if (trimmed.isEmpty()) return null
    val codePoint = trimmed.codePointAt(0)
    return when {
        codePoint in 'A'.code..'Z'.code || codePoint in 'a'.code..'z'.code ->
            StationJumpKey(StationJumpKind.AsciiLetter, Character.toUpperCase(codePoint))
        codePoint in '0'.code..'9'.code ->
            StationJumpKey(StationJumpKind.AsciiDigit, codePoint)
        Character.isLetter(codePoint) ->
            StationJumpKey(StationJumpKind.OtherLetter, Character.toUpperCase(codePoint))
        Character.isDigit(codePoint) ->
            StationJumpKey(StationJumpKind.OtherDigit, codePoint)
        else -> StationJumpKey(StationJumpKind.Symbol, codePoint)
    }
}

/**
 * SPC, then symbols, then ASCII digits, then other digits, then A–Z, then other letters.
 *
 * @param names station names, in list order.
 * @return the distinct keys, sorted by [StationJumpKey.compareTo].
 */
internal fun stationJumpSequence(names: Iterable<String>): List<StationJumpKey> {
    return names.mapNotNull(::stationJumpKey).toSet().sorted()
}

/**
 * First list index whose name has [key].
 *
 * @param names station names, in list order.
 * @param key stop to find.
 * @return the index, or -1 when no name has that key.
 */
internal fun firstStationIndex(names: List<String>, key: StationJumpKey): Int {
    return names.indexOfFirst { stationJumpKey(it) == key }
}

/**
 * Character shown beside the single arrows. The list index is produced only
 * by [release]. [cancel] leaves the list where it is.
 */
internal class StationCharacterCursor {
    /** Station names in list order. [replaceStations] is the writer. */
    var names: List<String> = emptyList()
        private set

    /** True from [press] or [beginEdge] until [settle], [cancel], [finishEdgeScroll], or [cancelEdge]. */
    var held by mutableStateOf(false)
        private set

    /**
     * True after the user has stepped, jumped, scrolled, or the list-return path calls [engage] once its row is loaded.
     * A pointer press that is not accepted can restore the previous value in [endListPointer].
     */
    var engaged by mutableStateOf(false)
        private set

    /** Label for [selected], or empty when nothing is selected. The space stop is `SPC`. */
    var glyph by mutableStateOf("")
        private set

    /**
     * The last character jump could not put its station at the top. The character
     * stays on that key until a user scroll or an edge jump shows a different row.
     */
    var pinned by mutableStateOf(false)
        private set

    /**
     * Station name last observed at the top of the list.
     * The UI writes it. [adoptVisible] writes it too. Other methods only read it.
     */
    var visibleName: String? = null

    /** Distinct jump keys for [names], in jump order. */
    private var sequence: List<StationJumpKey> = emptyList()

    /** Key shown by [glyph], or null when nothing is selected. */
    private var selected: StationJumpKey? = null

    /** When true, [followVisible] may copy the top station's key. [replaceStations] clears it while the user has not engaged. */
    private var followingVisible = false

    /** Direction last passed to [press]. [step] adds it to the selected index. */
    private var direction = 0

    /** True between [beginListPointer] and [endListPointer]. */
    private var pointerOpen = false

    /** Value of [engaged] captured by [beginListPointer], restored when the press is not accepted. */
    private var engagedBeforePointer = false

    /** Set when the open pointer press steps, jumps, scrolls, or otherwise calls [engage]. */
    private var pointerAccepted = false

    /** True after [beginEdge] until [cancelEdge] or [finishEdgeScroll]. */
    private var edgeArmed = false

    /** [selected] saved by [beginEdge] so [cancelEdge] can restore it. */
    private var savedSelected: StationJumpKey? = null

    /** [followingVisible] saved by [beginEdge] so [cancelEdge] can restore it. */
    private var savedFollowing = false

    /**
     * The bottom arrow was released. Later directory pages keep the final station
     * on the bottom edge until the user scrolls or steps to a character.
     *
     * Set by [anchorEnd]. Cleared by [releaseEndAnchor], [press], and [followUserScroll].
     */
    var endAnchored by mutableStateOf(false)
        private set

    /** Nested [programmaticScroll] sets still in progress. The getter is true while this is positive. */
    private var programmaticHolds = 0

    /**
     * Set around an opening or arrow scroll so that scroll is not treated as user input.
     * Setting true increments a counter. Setting false decrements it and does not go below zero, so nested scrolls stay programmatic until each one ends.
     */
    var programmaticScroll: Boolean
        get() = programmaticHolds > 0
        set(value) {
            programmaticHolds = if (value) {
                programmaticHolds + 1
            } else {
                (programmaticHolds - 1).coerceAtLeast(0)
            }
        }

    /**
     * Replaces [names] and rebuilds the jump sequence.
     * Equal lists return without changes. A held or engaged key that disappeared moves to [nearest].
     * Before the user has engaged, the selection returns to [initialJumpKey] and a pin is cleared.
     * An engaged key that is still present stays selected.
     *
     * @param next station names in list order.
     * @param openingKey Chooses the key before the user engages. The station list
     * passes [initialJumpKey]. The country grid passes the first visible country's key.
     */
    fun replaceStations(
        next: List<String>,
        openingKey: (List<StationJumpKey>) -> StationJumpKey? = ::initialJumpKey,
    ) {
        if (next == names) return
        names = next
        sequence = stationJumpSequence(next)
        val current = selected
        when {
            // A held key that the new list does not contain moves to the nearest remaining stop.
            held && current != null && current !in sequence -> select(nearest(sequence, current))
            !engaged -> {
                followingVisible = false
                pinned = false
                select(openingKey(sequence))
            }
            current != null && current !in sequence -> select(nearest(sequence, current))
        }
    }

    /**
     * First loaded station for [glyph] while the user has not interacted.
     * Null after interaction, or when the list has no jump target.
     *
     * @return the index from [firstStationIndex], or null when [engaged] is set, nothing is selected, or the key matches no row.
     */
    fun initialAnchor(): Int? {
        if (engaged) return null
        val key = selected ?: return null
        return firstStationIndex(names, key).takeIf { it >= 0 }
    }

    /**
     * A list or navigator gesture. Does not itself move the list or change playback.
     * An open pointer press is marked accepted, so [endListPointer] will not revert [engaged].
     */
    fun engage() {
        engaged = true
        if (pointerOpen) {
            pointerAccepted = true
        }
    }

    /**
     * Pointer down on the station list. A press that does not scroll, step, or
     * jump can be reversed by [endListPointer] so a boundary arrow does nothing.
     * A pointer that is already open is left as it is.
     */
    fun beginListPointer() {
        if (pointerOpen) return
        engagedBeforePointer = engaged
        pointerAccepted = false
        pointerOpen = true
    }

    /**
     * Closes the pointer press opened by [beginListPointer].
     * When the press was not accepted, [engaged] returns to the value from before the press.
     */
    fun endListPointer() {
        if (!pointerOpen) return
        pointerOpen = false
        if (!pointerAccepted) {
            engaged = engagedBeforePointer
        }
        pointerAccepted = false
    }

    /**
     * Scroll that puts the first station at the top, or the last station on the bottom edge.
     * Null when the list is empty or that alignment is already showing.
     * The character becomes the key of the station that will be first visible.
     *
     * @param toEnd true jumps toward the last station. False jumps to the first station.
     * @param visibleIndex first visible row before the jump.
     * @param visibleOffset pixel offset of that row.
     * @param rowHeightPx row height in pixels, passed through when [toEnd] is true.
     * @param viewportPx viewport height in pixels, passed through when [toEnd] is true.
     * @param target Scroll to apply. Null uses the single-column station edge.
     * The country grid passes [gridBottomScroll] or the top position.
     * @param alreadyThere When set, replaces the station-list alignment check.
     * The country grid passes its own edge check because a two-column row is not one list index.
     * @return the scroll to apply, or null when the list is empty or that alignment is already showing.
     */
    fun beginEdge(
        toEnd: Boolean,
        visibleIndex: Int,
        visibleOffset: Int,
        rowHeightPx: Int,
        viewportPx: Int,
        target: StationListScroll? = null,
        alreadyThere: Boolean? = null,
    ): StationListScroll? {
        if (names.isEmpty()) return null
        val edge = target ?: if (toEnd) {
            bottomEdgeScroll(names.size, rowHeightPx, viewportPx)
        } else {
            StationListScroll(0, 0)
        }
        val atEdge = alreadyThere ?: if (toEnd) {
            visibleIndex == edge.index && visibleOffset == edge.offset
        } else {
            visibleIndex <= 0 && visibleOffset == 0
        }
        if (atEdge) return null
        savedSelected = selected
        savedFollowing = followingVisible
        edgeArmed = true
        pointerAccepted = true
        engaged = true
        followingVisible = true
        pinned = false
        held = true
        select(names.getOrNull(edge.index)?.let(::stationJumpKey))
        return edge
    }

    /**
     * Reverses [beginEdge] when the pointer is cancelled before release.
     * Restores the saved key, the saved follow flag, and the engaged value from before the pointer. No-op when no edge is armed.
     */
    fun cancelEdge() {
        if (!edgeArmed) return
        edgeArmed = false
        held = false
        pointerAccepted = false
        followingVisible = savedFollowing
        engaged = engagedBeforePointer
        select(savedSelected)
    }

    /**
     * Marks an edge scroll finished.
     * Clears [held] and the armed edge. The key chosen by [beginEdge] stays selected.
     */
    fun finishEdgeScroll() {
        held = false
        edgeArmed = false
    }

    /**
     * After the user has interacted, the character follows the first visible station.
     * Before that, batches may still replace the initial choice.
     *
     * @param name station at the top of the list, or null.
     */
    fun followVisible(name: String?) {
        if (!engaged || held || pinned) return
        adoptVisible(name)
    }

    /**
     * Called with the station a character jump actually placed at the top.
     * When that station is a different key, later arrows continue from the key
     * the user stepped to instead of restarting from the clamped row.
     *
     * @param name station the jump placed at the top, or null.
     */
    fun noteLandedStation(name: String?) {
        val landed = name?.let(::stationJumpKey)?.takeIf { it in sequence }
        // Pinned when the row on screen is a different key than the one the user stepped to.
        pinned = landed != selected
    }

    /**
     * A real user scroll. The character may follow the first visible station again.
     * Also clears [endAnchored], so a later page does not keep the bottom edge.
     */
    fun followUserScroll() {
        pinned = false
        endAnchored = false
    }

    /**
     * The bottom arrow was released on a list that should stay on the bottom edge as later rows arrive.
     * This does not scroll. The UI observes [endAnchored].
     */
    fun anchorEnd() {
        endAnchored = true
    }

    /**
     * Clears [endAnchored]. Later pages are not pulled to the bottom edge by this flag.
     */
    fun releaseEndAnchor() {
        endAnchored = false
    }

    /**
     * The character matches the station now at the top, including after a jump that could not scroll that far.
     * A name whose key is not in [sequence] clears the selection.
     *
     * @param name station at the top, or null.
     */
    fun adoptVisible(name: String?) {
        followingVisible = true
        visibleName = name
        select(name?.let(::stationJumpKey)?.takeIf { it in sequence })
    }

    /**
     * Starts a hold in [direction] and steps once.
     * Clears [endAnchored]. When the character is following the list and is not pinned, the step starts from [visibleName].
     * The pointer press is accepted and [engaged] is set.
     *
     * @param direction added to the selected index by [step]. Callers pass -1 or 1. The walk clamps rather than wrapping.
     */
    fun press(direction: Int) {
        endAnchored = false
        // A held or pinned character stays. A followed list copies the top station before the step.
        if (!held && followingVisible && !pinned) {
            select(visibleName?.let(::stationJumpKey)?.takeIf { it in sequence })
        }
        pointerAccepted = true
        engaged = true
        held = true
        this.direction = direction
        step()
    }

    /**
     * Steps once when a hold is active. Does nothing when [held] is false.
     */
    fun repeat() {
        if (held) {
            step()
        }
    }

    /**
     * Index of the first station for the selected key.
     * Does not clear [held]. The caller scrolls, then [settle] or [cancel].
     *
     * @return the index, or null when nothing is selected or the key matches no row.
     */
    fun release(): Int? {
        val key = selected
        return if (key == null) null else firstStationIndex(names, key).takeIf { it >= 0 }
    }

    /**
     * Clears [held] after a jump has been requested.
     * Does not change the selected key.
     */
    fun settle() {
        held = false
    }

    /**
     * Clears [held] without producing a list index.
     * The selected key stays. The caller does not scroll.
     */
    fun cancel() {
        held = false
    }

    /**
     * Moves [selected] by [direction], stopping on the first and last keys.
     * With no selection, a positive direction selects the first key and any other direction returns.
     */
    private fun step() {
        if (sequence.isEmpty()) return
        val index = selected?.let(sequence::indexOf)?.takeIf { it >= 0 }
        val next = if (index == null) {
            if (direction > 0) 0 else return
        } else {
            // The walk stops on the first and last keys. It does not wrap.
            (index + direction).coerceIn(0, sequence.lastIndex)
        }
        select(sequence[next])
    }

    /**
     * Stores [key] and updates [glyph]. Null clears both.
     *
     * @param key key to show, or null.
     */
    private fun select(key: StationJumpKey?) {
        selected = key
        glyph = key?.glyph.orEmpty()
    }
}

/**
 * Waits [STATION_CHARACTER_HOLD_DELAY_MS] before the first [step], then calls [step]
 * and waits [STATION_CHARACTER_REPEAT_MS] for each further step.
 * The loop does not stop on its own. A press that already stepped is not repeated here.
 *
 * @param await wait used before each step. Defaults to [kotlinx.coroutines.delay].
 * @param step work for each tick after its wait.
 * @throws CancellationException when the default delay is cancelled, or when [await] or [step] throws it.
 */
internal suspend fun repeatCharacterHold(
    await: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    step: () -> Unit,
) {
    await(STATION_CHARACTER_HOLD_DELAY_MS)
    while (true) {
        step()
        await(STATION_CHARACTER_REPEAT_MS)
    }
}

/**
 * Press steps immediately. Further steps come from [repeats]. A jump is requested
 * only when [awaitRelease] returns true. Cancellation and a false release do not jump.
 *
 * @param cursor cursor to press, repeat, and release.
 * @param direction passed to [StationCharacterCursor.press].
 * @param repeats invoked with a function that calls [StationCharacterCursor.repeat]. Cancelled when [awaitRelease] returns.
 * @param awaitRelease true requests the jump. False cancels a hold that is still down.
 * @param jump receives the index from [StationCharacterCursor.release] when that index is non-null.
 * @throws CancellationException after [StationCharacterCursor.cancel], when the coroutine is cancelled.
 */
internal suspend fun runCharacterArrow(
    cursor: StationCharacterCursor,
    direction: Int,
    repeats: suspend (step: () -> Unit) -> Unit,
    awaitRelease: suspend () -> Boolean,
    jump: suspend (Int) -> Unit,
) {
    var commit = false
    cursor.press(direction)
    try {
        coroutineScope {
            val ticks = launch {
                repeats { cursor.repeat() }
            }
            try {
                commit = awaitRelease()
            } finally {
                ticks.cancel()
            }
        }
    } catch (cancelled: CancellationException) {
        cursor.cancel()
        throw cancelled
    } finally {
        if (commit) {
            try {
                val index = cursor.release()
                if (index != null) {
                    jump(index)
                }
            } finally {
                cursor.settle()
            }
        } else if (cursor.held) {
            cursor.cancel()
        }
    }
}

/**
 * Scroll that places [stationIndex] at the top, limited to the real row content.
 * A target past the viewport stays on the last position that still fills the viewport.
 *
 * @param stationIndex row that should sit at the top before clamping.
 * @param stationCount number of rows.
 * @param rowHeightPx row height in pixels. Non-positive returns the top position.
 * @param viewportPx viewport height in pixels. Non-positive returns the top position.
 * @return the clamped index and pixel offset.
 */
internal fun clampedStationScroll(
    stationIndex: Int,
    stationCount: Int,
    rowHeightPx: Int,
    viewportPx: Int,
): StationListScroll {
    if (stationIndex <= 0 || rowHeightPx <= 0 || viewportPx <= 0) {
        return StationListScroll(0, 0)
    }
    val maxScroll = stationScrollLimit(stationCount, rowHeightPx, viewportPx)
    // A key whose first station is past the last full viewport stays on that last position.
    val scroll = (stationIndex * rowHeightPx).coerceAtMost(maxScroll)
    return StationListScroll(scroll / rowHeightPx, scroll % rowHeightPx)
}

/**
 * Last station on the bottom edge of the full [stationCount] collection.
 * The returned index is the first visible row, so the final station is the last
 * row inside the viewport. A list shorter than the viewport stays at the top.
 *
 * @param stationCount number of rows.
 * @param rowHeightPx row height in pixels. Non-positive returns the top position.
 * @param viewportPx viewport height in pixels. Non-positive returns the top position.
 * @return the first visible row and its pixel offset.
 */
internal fun bottomEdgeScroll(stationCount: Int, rowHeightPx: Int, viewportPx: Int): StationListScroll {
    if (rowHeightPx <= 0 || viewportPx <= 0) {
        return StationListScroll(0, 0)
    }
    val maxScroll = stationScrollLimit(stationCount, rowHeightPx, viewportPx)
    return StationListScroll(maxScroll / rowHeightPx, maxScroll % rowHeightPx)
}

/**
 * Largest scroll offset that still fills [viewportPx], or 0 when the rows are shorter than the viewport.
 *
 * @param stationCount number of rows. Negative is treated as zero.
 * @param rowHeightPx row height in pixels.
 * @param viewportPx viewport height in pixels.
 * @return `stationCount * rowHeightPx - viewportPx`, and at least 0.
 */
/**
 * Pixel height of a fixed-column grid.
 * [rowGapPx] is inserted between rows only. The last row does not add a trailing gap,
 * so the bottom edge does not invent a blank row.
 *
 * @param itemCount Cells in display order.
 * @param columns Cells in one row. A value below 1 yields 0.
 * @param rowHeightPx Cell height in pixels.
 * @param rowGapPx Gap between rows in pixels.
 * @return The content height, or 0 when there are no rows.
 */
internal fun gridContentPx(itemCount: Int, columns: Int, rowHeightPx: Int, rowGapPx: Int): Int {
    if (itemCount <= 0 || columns <= 0 || rowHeightPx <= 0) return 0
    val rows = (itemCount + columns - 1) / columns
    return rows * rowHeightPx + (rows - 1) * rowGapPx.coerceAtLeast(0)
}

/**
 * First cell of the row that contains [itemIndex].
 * Column 0 of that row is the cell a top-aligned scroll should use.
 *
 * @param itemIndex Cell in display order.
 * @param columns Cells in one row.
 * @return The index of column 0, or 0 when [itemIndex] is not positive.
 */
internal fun gridRowStart(itemIndex: Int, columns: Int): Int {
    if (itemIndex <= 0 || columns <= 0) return 0
    return itemIndex - itemIndex % columns
}

/**
 * Scroll that puts the row containing [itemIndex] at the top, then stops at the
 * real content bottom. A match in a later column uses that row's first cell.
 * The returned index is a cell index, not a row number.
 *
 * @param itemIndex Cell that should sit in the top row before clamping.
 * @param itemCount Cells in the grid.
 * @param columns Cells in one row.
 * @param rowHeightPx Cell height in pixels.
 * @param rowGapPx Gap between rows in pixels.
 * @param viewportPx Visible height in pixels.
 * @return The cell index and the pixel offset of that cell.
 */
internal fun clampedGridScroll(
    itemIndex: Int,
    itemCount: Int,
    columns: Int,
    rowHeightPx: Int,
    rowGapPx: Int,
    viewportPx: Int,
): StationListScroll {
    if (itemIndex <= 0 || rowHeightPx <= 0 || viewportPx <= 0 || columns <= 0) {
        return StationListScroll(0, 0)
    }
    val stride = rowHeightPx + rowGapPx.coerceAtLeast(0)
    val maxScroll = (gridContentPx(itemCount, columns, rowHeightPx, rowGapPx) - viewportPx).coerceAtLeast(0)
    val desired = (itemIndex / columns) * stride
    return gridScrollPosition(desired.coerceAtMost(maxScroll), columns, stride, itemCount)
}

/**
 * First visible cell when the last row sits on the bottom of [viewportPx].
 * A grid shorter than the viewport stays at the top. The content height does not
 * include a gap after the last row.
 *
 * @param itemCount Cells in the grid.
 * @param columns Cells in one row.
 * @param rowHeightPx Cell height in pixels.
 * @param rowGapPx Gap between rows in pixels.
 * @param viewportPx Visible height in pixels.
 * @return The cell index and the pixel offset of that cell.
 */
internal fun gridBottomScroll(
    itemCount: Int,
    columns: Int,
    rowHeightPx: Int,
    rowGapPx: Int,
    viewportPx: Int,
): StationListScroll {
    if (rowHeightPx <= 0 || viewportPx <= 0 || columns <= 0) {
        return StationListScroll(0, 0)
    }
    val stride = rowHeightPx + rowGapPx.coerceAtLeast(0)
    val maxScroll = (gridContentPx(itemCount, columns, rowHeightPx, rowGapPx) - viewportPx).coerceAtLeast(0)
    return gridScrollPosition(maxScroll, columns, stride, itemCount)
}

/**
 * Turns a pixel scroll into [scrollToItem] arguments.
 * [StationListScroll.offset] may extend through the gap after the cell. That keeps the
 * requested pixels equal to [scroll] instead of jumping to a later row the viewport cannot reach.
 * The country screen reads the first visible country after the grid applies this scroll.
 *
 * @param scroll Pixel offset from the top of the grid, already clamped.
 * @param columns Cells in one row.
 * @param stride [rowHeightPx] plus the gap between rows. Unused values still need a positive stride.
 * @param itemCount Cells in the grid.
 * @return The cell index and the offset past that cell's top.
 */
private fun gridScrollPosition(
    scroll: Int,
    columns: Int,
    stride: Int,
    itemCount: Int,
): StationListScroll {
    if (scroll <= 0 || stride <= 0) return StationListScroll(0, 0)
    val row = scroll / stride
    val offset = scroll % stride
    val last = (itemCount - 1).coerceAtLeast(0)
    return StationListScroll((row * columns).coerceAtMost(last), offset)
}

private fun stationScrollLimit(stationCount: Int, rowHeightPx: Int, viewportPx: Int): Int {
    val contentPx = stationCount.coerceAtLeast(0) * rowHeightPx
    return (contentPx - viewportPx).coerceAtLeast(0)
}

/**
 * First digit in jump order, or the first stop when the loaded list has no digits.
 *
 * @param sequence keys in jump order.
 * @return the first ASCII or other digit, otherwise the first key, or null when [sequence] is empty.
 */
internal fun initialJumpKey(sequence: List<StationJumpKey>): StationJumpKey? {
    return sequence.firstOrNull { it.kind == StationJumpKind.AsciiDigit || it.kind == StationJumpKind.OtherDigit }
        ?: sequence.firstOrNull()
}

/**
 * Nearest remaining stop at or before [old].
 * Used when a held or engaged key is no longer in the list.
 *
 * @param sequence keys in jump order.
 * @param old key that disappeared.
 * @return the last key that sorts at or before [old], or the first key when [old] is before all of them. Null when [sequence] is empty.
 */
private fun nearest(sequence: List<StationJumpKey>, old: StationJumpKey): StationJumpKey? {
    if (sequence.isEmpty()) return null
    return sequence.lastOrNull { it <= old } ?: sequence.first()
}
