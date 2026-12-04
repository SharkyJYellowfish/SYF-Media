package com.screamingyellowfish.media.applet.desktop

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/** Five character changes per second while an arrow is held. */
internal const val STATION_CHARACTER_REPEAT_MS = 200L

/**
 * Leading character of a station name. An ordinary leading space is its own stop,
 * shown as SPC. Other leading whitespace is still skipped. ASCII letters are
 * grouped with their uppercase form. Other Unicode letters and non-ASCII digits
 * stay in the sequence so those stations can still be reached.
 */
internal data class StationJumpKey(
    val kind: StationJumpKind,
    val codePoint: Int,
) : Comparable<StationJumpKey> {
    val glyph: String
        get() = if (kind == StationJumpKind.Space) "SPC" else String(Character.toChars(codePoint))

    override fun compareTo(other: StationJumpKey): Int {
        val byKind = kind.ordinal - other.kind.ordinal
        return if (byKind != 0) byKind else codePoint - other.codePoint
    }
}

internal enum class StationJumpKind {
    Space,
    Symbol,
    AsciiDigit,
    OtherDigit,
    AsciiLetter,
    OtherLetter,
}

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

/** SPC, then symbols, then ASCII digits, then other digits, then A–Z, then other letters. */
internal fun stationJumpSequence(names: Iterable<String>): List<StationJumpKey> {
    return names.mapNotNull(::stationJumpKey).toSet().sorted()
}

internal fun firstStationIndex(names: List<String>, key: StationJumpKey): Int {
    return names.indexOfFirst { stationJumpKey(it) == key }
}

/**
 * Character shown beside the single arrows. The list index is produced only
 * by [release]. [cancel] leaves the list where it is.
 */
internal class StationCharacterCursor {
    var names: List<String> = emptyList()
        private set
    var held by mutableStateOf(false)
        private set
    var engaged by mutableStateOf(false)
        private set
    var glyph by mutableStateOf("")
        private set

    /**
     * The last character jump could not put its station at the top. The character
     * stays on that key until a user scroll or an edge jump shows a different row.
     */
    var pinned by mutableStateOf(false)
        private set

    var visibleName: String? = null
    private var sequence: List<StationJumpKey> = emptyList()
    private var selected: StationJumpKey? = null
    private var followingVisible = false
    private var direction = 0
    private var pointerOpen = false
    private var engagedBeforePointer = false
    private var pointerAccepted = false
    private var edgeArmed = false
    private var savedSelected: StationJumpKey? = null
    private var savedFollowing = false

    /**
     * The bottom arrow was released. Later directory pages keep the final station
     * on the bottom edge until the user scrolls or steps to a character.
     */
    var endAnchored by mutableStateOf(false)
        private set

    private var programmaticHolds = 0

    /** Set around an opening or arrow scroll so that scroll is not treated as user input. */
    var programmaticScroll: Boolean
        get() = programmaticHolds > 0
        set(value) {
            programmaticHolds = if (value) {
                programmaticHolds + 1
            } else {
                (programmaticHolds - 1).coerceAtLeast(0)
            }
        }

    fun replaceStations(next: List<String>) {
        if (next == names) return
        names = next
        sequence = stationJumpSequence(next)
        val current = selected
        when {
            held && current != null && current !in sequence -> select(nearest(sequence, current))
            !engaged -> {
                followingVisible = false
                pinned = false
                select(initialJumpKey(sequence))
            }
            current != null && current !in sequence -> select(nearest(sequence, current))
        }
    }

    /**
     * First loaded station for [glyph] while the user has not interacted.
     * Null after interaction, or when the list has no jump target.
     */
    fun initialAnchor(): Int? {
        if (engaged) return null
        val key = selected ?: return null
        return firstStationIndex(names, key).takeIf { it >= 0 }
    }

    /** A list or navigator gesture. Does not itself move the list or change playback. */
    fun engage() {
        engaged = true
        if (pointerOpen) {
            pointerAccepted = true
        }
    }

    /**
     * Pointer down on the station list. A press that does not scroll, step, or
     * jump can be reversed by [endListPointer] so a boundary arrow does nothing.
     */
    fun beginListPointer() {
        if (pointerOpen) return
        engagedBeforePointer = engaged
        pointerAccepted = false
        pointerOpen = true
    }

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
     */
    fun beginEdge(
        toEnd: Boolean,
        visibleIndex: Int,
        visibleOffset: Int,
        rowHeightPx: Int,
        viewportPx: Int,
    ): StationListScroll? {
        if (names.isEmpty()) return null
        val target = if (toEnd) {
            bottomEdgeScroll(names.size, rowHeightPx, viewportPx)
        } else {
            StationListScroll(0, 0)
        }
        val alreadyThere = if (toEnd) {
            visibleIndex == target.index && visibleOffset == target.offset
        } else {
            visibleIndex <= 0 && visibleOffset == 0
        }
        if (alreadyThere) return null
        savedSelected = selected
        savedFollowing = followingVisible
        edgeArmed = true
        pointerAccepted = true
        engaged = true
        followingVisible = true
        pinned = false
        held = true
        select(names.getOrNull(target.index)?.let(::stationJumpKey))
        return target
    }

    fun cancelEdge() {
        if (!edgeArmed) return
        edgeArmed = false
        held = false
        pointerAccepted = false
        followingVisible = savedFollowing
        engaged = engagedBeforePointer
        select(savedSelected)
    }

    fun finishEdgeScroll() {
        held = false
        edgeArmed = false
    }

    /**
     * After the user has interacted, the character follows the first visible station.
     * Before that, batches may still replace the initial choice.
     */
    fun followVisible(name: String?) {
        if (!engaged || held || pinned) return
        adoptVisible(name)
    }

    /**
     * Called with the station a character jump actually placed at the top.
     * When that station is a different key, later arrows continue from the key
     * the user stepped to instead of restarting from the clamped row.
     */
    fun noteLandedStation(name: String?) {
        val landed = name?.let(::stationJumpKey)?.takeIf { it in sequence }
        pinned = landed != selected
    }

    /** A real user scroll. The character may follow the first visible station again. */
    fun followUserScroll() {
        pinned = false
        endAnchored = false
    }

    fun anchorEnd() {
        endAnchored = true
    }

    fun releaseEndAnchor() {
        endAnchored = false
    }

    /** The character matches the station now at the top, including after a jump that could not scroll that far. */
    fun adoptVisible(name: String?) {
        followingVisible = true
        visibleName = name
        select(name?.let(::stationJumpKey)?.takeIf { it in sequence })
    }

    fun press(direction: Int) {
        endAnchored = false
        if (!held && followingVisible && !pinned) {
            select(visibleName?.let(::stationJumpKey)?.takeIf { it in sequence })
        }
        pointerAccepted = true
        engaged = true
        held = true
        this.direction = direction
        step()
    }

    fun repeat() {
        if (held) {
            step()
        }
    }

    fun release(): Int? {
        val key = selected
        return if (key == null) null else firstStationIndex(names, key).takeIf { it >= 0 }
    }

    fun settle() {
        held = false
    }

    fun cancel() {
        held = false
    }

    private fun step() {
        if (sequence.isEmpty()) return
        val index = selected?.let(sequence::indexOf)?.takeIf { it >= 0 }
        val next = if (index == null) {
            if (direction > 0) 0 else return
        } else {
            (index + direction).coerceIn(0, sequence.lastIndex)
        }
        select(sequence[next])
    }

    private fun select(key: StationJumpKey?) {
        selected = key
        glyph = key?.glyph.orEmpty()
    }
}

internal suspend fun repeatCharacterHold(
    await: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    step: () -> Unit,
) {
    while (true) {
        await(STATION_CHARACTER_REPEAT_MS)
        step()
    }
}

/**
 * Press steps immediately. Further steps come from [repeats]. A jump is requested
 * only when [awaitRelease] returns true. Cancellation and a false release do not jump.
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
    val scroll = (stationIndex * rowHeightPx).coerceAtMost(maxScroll)
    return StationListScroll(scroll / rowHeightPx, scroll % rowHeightPx)
}

/**
 * Last station on the bottom edge of the full [stationCount] collection.
 * The returned index is the first visible row, so the final station is the last
 * row inside the viewport. A list shorter than the viewport stays at the top.
 */
internal fun bottomEdgeScroll(stationCount: Int, rowHeightPx: Int, viewportPx: Int): StationListScroll {
    if (rowHeightPx <= 0 || viewportPx <= 0) {
        return StationListScroll(0, 0)
    }
    val maxScroll = stationScrollLimit(stationCount, rowHeightPx, viewportPx)
    return StationListScroll(maxScroll / rowHeightPx, maxScroll % rowHeightPx)
}

private fun stationScrollLimit(stationCount: Int, rowHeightPx: Int, viewportPx: Int): Int {
    val contentPx = stationCount.coerceAtLeast(0) * rowHeightPx
    return (contentPx - viewportPx).coerceAtLeast(0)
}

/** First digit in jump order, or the first stop when the loaded list has no digits. */
internal fun initialJumpKey(sequence: List<StationJumpKey>): StationJumpKey? {
    return sequence.firstOrNull { it.kind == StationJumpKind.AsciiDigit || it.kind == StationJumpKind.OtherDigit }
        ?: sequence.firstOrNull()
}

private fun nearest(sequence: List<StationJumpKey>, old: StationJumpKey): StationJumpKey? {
    if (sequence.isEmpty()) return null
    return sequence.lastOrNull { it <= old } ?: sequence.first()
}
