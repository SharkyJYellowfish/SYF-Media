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
 * Leading character of a station name, after leading whitespace is ignored.
 * ASCII letters are grouped with their uppercase form. Other Unicode letters
 * and non-ASCII digits stay in the sequence so those stations can still be reached.
 */
internal data class StationJumpKey(
    val kind: StationJumpKind,
    val codePoint: Int,
) : Comparable<StationJumpKey> {
    val glyph: String get() = String(Character.toChars(codePoint))

    override fun compareTo(other: StationJumpKey): Int {
        val byKind = kind.ordinal - other.kind.ordinal
        return if (byKind != 0) byKind else codePoint - other.codePoint
    }
}

internal enum class StationJumpKind {
    Symbol,
    AsciiDigit,
    OtherDigit,
    AsciiLetter,
    OtherLetter,
}

internal fun stationJumpKey(name: String): StationJumpKey? {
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

/** Symbols, then ASCII digits, then other digits, then A–Z, then other letters. */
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

    /** Set around the opening scroll so that scroll is not treated as user input. */
    var programmaticScroll: Boolean = false

    fun replaceStations(next: List<String>) {
        if (next == names) return
        names = next
        sequence = stationJumpSequence(next)
        val current = selected
        when {
            held && current != null && current !in sequence -> select(nearest(sequence, current))
            !engaged -> {
                followingVisible = false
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
     * Index of the first or last loaded station, to place at the top of the viewport.
     * Null when the list is empty or that station is already there.
     */
    fun beginEdge(toEnd: Boolean, visibleIndex: Int, visibleOffset: Int): Int? {
        if (names.isEmpty()) return null
        val index = if (toEnd) names.lastIndex else 0
        val alreadyThere = if (toEnd) {
            visibleIndex == index && visibleOffset == 0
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
        held = true
        select(stationJumpKey(names[index]))
        return index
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
        if (!engaged || held) return
        followingVisible = true
        visibleName = name
        select(name?.let(::stationJumpKey)?.takeIf { it in sequence })
    }

    fun press(direction: Int) {
        if (!held && followingVisible) {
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

/** First digit in jump order, or the first stop when the loaded list has no digits. */
internal fun initialJumpKey(sequence: List<StationJumpKey>): StationJumpKey? {
    return sequence.firstOrNull { it.kind == StationJumpKind.AsciiDigit || it.kind == StationJumpKind.OtherDigit }
        ?: sequence.firstOrNull()
}

private fun nearest(sequence: List<StationJumpKey>, old: StationJumpKey): StationJumpKey? {
    if (sequence.isEmpty()) return null
    return sequence.lastOrNull { it <= old } ?: sequence.first()
}
