/**
 * Compose screens for the desktop applet. Station-list scroll, character jumps,
 * the end anchor, and the idle return live here. Directory pages and playback
 * are owned by [WebRadioPresenter]. The station count is a fixed foot in the
 * navigation strip, not a list row, so list indexes stay station indexes.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.StartOffset
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed as lazyItemsIndexed
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.MenuItem
import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationCatalog
import kotlinx.coroutines.launch

/** Fill of the web-radio surface. */
private val DisplayBackground = Color(0xFF1C1C1C)
/** Fill of an enabled browse tile, a country cell, and the sort menu. */
private val TileBackground = Color(0xFF2A2A2A)
/** Border of an enabled browse tile, an unfocused country cell, and the sort menu. */
private val TileBorder = Color(0xFF5C5C5C)
/** Fill of a browse tile whose item is not enabled. */
private val DisabledTile = Color(0xFF232323)
/** Border of a browse tile whose item is not enabled. */
private val DisabledBorder = Color(0xFF3A3A3A)
/** Color of primary labels, station names, nav glyphs, and the play mark. */
private val TextPrimary = Color(0xFFF3F3F3)
/** Color of disabled tile content and the station-logo fallback letter. */
private val TextMuted = Color(0xFF737373)
/** Hairline drawn along the bottom of a station row that has another row after it. */
private val Divider = Color(0xFF4A4A4A)
/** Highlight under a selected browse tile, the Retry label, and a clickable nav-strip foot. */
private val Accent = Color(0xFFF0C400)
/** Border of a country cell while its click interaction is focused. */
private val FocusRing = Color(0xFF8A8A8A)

/**
 * Kotlin-drawn Web Radio browse flow on the 655×306 surface.
 * Layout matches the Online radio reference and the host Source tile grid.
 */
@Composable
internal fun WebRadioApp(presenter: WebRadioPresenter) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(DisplayBackground)
            .drawWithContent {
                drawContent()
                DesktopTrace.onFirstDraw()
            },
    ) {
        when (val screen = presenter.screen) {
            is AppScreen.Tiles -> OnlineRadioBoard(screen, presenter)
            is AppScreen.Menu -> CountryDirectory(screen, presenter)
            is AppScreen.Notice -> DirectoryNotice(screen, presenter)
            is AppScreen.StationList -> StationDirectory(screen, presenter)
            is AppScreen.StationDetail -> StationDetails(screen, presenter)
        }
    }
}

/**
 * Online radio tile board. Placeholder items are skipped. Each remaining item is
 * placed in row-major order at a fixed offset: four columns and two rows.
 * Back calls [WebRadioPresenter.returnToSource].
 *
 * @param screen Tile screen. [AppScreen.Tiles.items] supplies the tiles.
 * @param presenter Selection and the return to the source screen.
 */
@Composable
private fun OnlineRadioBoard(screen: AppScreen.Tiles, presenter: WebRadioPresenter) {
    AppletHeader(
        title = "Online radio",
        showBack = true,
        showSettings = true,
        onBack = { presenter.returnToSource() },
        kind = HeaderKind.OnlineMenu,
    )
    screen.items.forEachIndexed { index, item ->
        if (item.placeholder) {
            return@forEachIndexed
        }
        val column = index % 4
        val row = index / 4
        val x = listOf(32, 170, 308, 446)[column]
        val y = listOf(94, 182)[row]
        Box(Modifier.offset(x.dp, y.dp).size(120.dp, 80.dp)) {
            BrowseTile(item, onClick = { presenter.select(item.id) })
        }
    }
}

/**
 * Country menu as a two-column grid with the station-list character strip on its left.
 * The strip uses the same cells and gestures. Its opening character is the first visible
 * country, not the station list's digit stop, and this screen does not arm the idle return.
 * The scrollbar uses [WebRadioPresenter.countryGridState].
 *
 * @param screen Menu title and country items.
 * @param presenter Selection and back.
 */
@Composable
private fun CountryDirectory(screen: AppScreen.Menu, presenter: WebRadioPresenter) {
    val gridState = presenter.countryGridState
    val names = screen.items.map { it.label }
    // One cursor for this menu. Leaving the screen drops it, which also drops an active hold.
    val characterCursor = remember { StationCharacterCursor() }
    val visibleName = visibleCountryName(gridState, names)
    characterCursor.visibleName = visibleName
    characterCursor.replaceStations(names) { sequence ->
        visibleName?.let(::stationJumpKey)?.takeIf { it in sequence } ?: sequence.firstOrNull()
    }
    if (!characterCursor.held && !characterCursor.pinned) {
        if (characterCursor.engaged) {
            characterCursor.followVisible(visibleName)
        } else {
            characterCursor.adoptVisible(visibleName)
        }
    }
    val shownCharacter = if (characterCursor.held || !characterCursor.engaged || characterCursor.pinned) {
        characterCursor.glyph
    } else {
        stationJumpKey(visibleName.orEmpty())?.glyph.orEmpty()
    }
    // A scroll the user started updates the character. Programmatic jumps do not count as that scroll.
    LaunchedEffect(gridState, characterCursor) {
        snapshotFlow { gridState.isScrollInProgress }.collect { active ->
            if (active && !characterCursor.programmaticScroll) {
                characterCursor.followUserScroll()
                characterCursor.engage()
            }
        }
    }
    // Leaving the screen during a hold cancels the repeat and does not jump.
    DisposableEffect(characterCursor) {
        onDispose { characterCursor.cancel() }
    }
    val density = LocalDensity.current
    val rowPx = with(density) { CountryCellHeight.roundToPx() }
    val gapPx = with(density) { CountryRowGap.roundToPx() }
    val viewportPx = with(density) { CountryGridViewport.roundToPx() }
    AppletHeader(
        title = screen.title,
        showBack = true,
        showSettings = false,
        onBack = { presenter.back() },
        kind = HeaderKind.Countries,
    )
    Row(
        modifier = Modifier
            .offset(32.dp, 99.dp)
            .size(591.dp, CountryGridViewport),
    ) {
        StationNavStrip(
            character = shownCharacter,
            foot = "",
            onFoot = null,
            jumpTop = Modifier.countryEdgeArrow(presenter, characterCursor, gridState, toEnd = false, rowPx, gapPx, viewportPx),
            previous = Modifier.countryCharacterArrow(presenter, characterCursor, gridState, -1, rowPx, gapPx, viewportPx),
            next = Modifier.countryCharacterArrow(presenter, characterCursor, gridState, 1, rowPx, gapPx, viewportPx),
            jumpBottom = Modifier.countryEdgeArrow(presenter, characterCursor, gridState, toEnd = true, rowPx, gapPx, viewportPx),
            modifier = Modifier.width(StationNavWidth).fillMaxHeight(),
        )
        Spacer(Modifier.width(StationNavGap))
        LazyVerticalGrid(
            columns = GridCells.Fixed(CountryGridColumns),
            state = gridState,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            contentPadding = PaddingValues(0.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(CountryRowGap),
        ) {
            gridItems(screen.items, key = { it.id }) { item ->
                CountryCell(item, onClick = { presenter.select(item.id) })
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(gridState),
            modifier = Modifier.fillMaxHeight().width(12.dp).padding(start = 4.dp),
        )
    }
}

/**
 * Notice text under the screen title. The back control is shown only when
 * [AppScreen.Notice.allowsBack] is true.
 *
 * @param screen Title, message, and whether back is allowed.
 * @param presenter Back handler.
 */
@Composable
private fun DirectoryNotice(screen: AppScreen.Notice, presenter: WebRadioPresenter) {
    AppletHeader(
        title = screen.title,
        showBack = screen.allowsBack,
        showSettings = false,
        onBack = { presenter.back() },
    )
    Column(
        modifier = Modifier
            .offset(32.dp, 99.dp)
            .width(591.dp),
    ) {
        Text(
            text = screen.message,
            color = TextPrimary,
            fontSize = 16.sp,
        )
    }
}

/**
 * Country station list. Loaded stations are the lazy-list items, so item index
 * zero is the first station. The count, and Loading or Retry while rows are
 * already showing, are drawn in the nav-strip foot rather than as a list row.
 * That keeps character jumps, list-return centering, and the bottom edge on
 * station indexes and on a content height of station count times row height.
 * An empty directory is the exception: its loading text, error row, or
 * "No stations found." message is a list item, and the foot is blank.
 *
 * @param screen Country name and code for this directory.
 * @param presenter List state, the station snapshot, playback, and navigation.
 */
@Composable
private fun StationDirectory(screen: AppScreen.StationList, presenter: WebRadioPresenter) {
    val snapshot = presenter.stationSnapshot
    if (snapshot.stations.isNotEmpty()) {
        DesktopTrace.onFirstStationRows(snapshot.countryCode, snapshot.stations.size)
    }
    val listState = presenter.stationListState(screen.countryCode)
    // Unkeyed remembers. The sort label, the open menu, and the menu anchor survive
    // recomposition for as long as this list stays composed, including a country change.
    // Choosing a label does not reorder the rows. Leaving the list drops the remembered values.
    var sort by remember { mutableStateOf(StationListSort.Az) }
    var sortOpen by remember { mutableStateOf(false) }
    var sortAnchor by remember { mutableStateOf(IntOffset.Zero) }
    var sortAnchorSize by remember { mutableStateOf(IntSize.Zero) }
    // Keyed by country code. Another country starts a new cursor, still unengaged, on its initial jump key.
    val characterCursor = remember(screen.countryCode) { StationCharacterCursor() }
    val stationNames = snapshot.stations.map { it.name }
    characterCursor.replaceStations(stationNames)
    // List… and opening the playing station's country share this target. It takes precedence
    // over the initial digit position below. Engage only once the row is loaded, so a finished
    // directory that never contains the station can still fall back to that initial position.
    val returnPending = presenter.listReturnPending(screen.countryCode)
    val returnIndex = presenter.listReturnIndex(screen.countryCode, snapshot.stations)
    if (returnPending && returnIndex != null) {
        characterCursor.engage()
    }
    val visibleName = visibleStationName(listState, stationNames)
    characterCursor.visibleName = visibleName
    if (characterCursor.engaged && !characterCursor.held) {
        characterCursor.followVisible(visibleName)
    }
    // While the arrow is held, before any gesture, or while a jump is pinned, show the cursor's glyph.
    // Otherwise show the jump key of the first visible station.
    val shownCharacter = if (characterCursor.held || !characterCursor.engaged || characterCursor.pinned) {
        characterCursor.glyph
    } else {
        stationJumpKey(visibleName.orEmpty())?.glyph.orEmpty()
    }
    val initialAnchor = characterCursor.initialAnchor()
    // Initial scroll. The key is the first station index of the opening jump key, so a later
    // directory page runs this again when that index changes. A pending list-return target,
    // including one whose row has not arrived yet, skips this scroll. Releasing that target
    // runs it again. It also does nothing once the cursor is engaged, and nothing when that
    // row is already flush with the top. programmaticScroll is held across the scroll and one
    // frame so the idle collector does not treat it as a user scroll.
    LaunchedEffect(initialAnchor, returnPending) {
        if (returnPending) return@LaunchedEffect
        val index = initialAnchor ?: return@LaunchedEffect
        if (characterCursor.engaged) return@LaunchedEffect
        if (listState.firstVisibleItemIndex == index && listState.firstVisibleItemScrollOffset == 0) {
            return@LaunchedEffect
        }
        characterCursor.programmaticScroll = true
        try {
            listState.scrollToItem(index)
            withFrameNanos { }
        } finally {
            characterCursor.programmaticScroll = false
        }
    }
    val density = LocalDensity.current
    val rowPx = with(density) { StationRowHeight.roundToPx() }
    val viewportPx = with(density) { StationListViewport.roundToPx() }
    // List-return centering, shared by List… and by opening the playing station's country.
    // returnIndex is the station being held, once that row has loaded.
    // The loaded count is a key so a later page can place that station in the viewport center
    // again and does not return the list to its initial digit position. A user gesture clears
    // the return, which makes returnIndex null and stops this.
    // centeredStationScroll stops at the station rows; there is no trailing spacer.
    LaunchedEffect(returnIndex, stationNames.size, rowPx, viewportPx) {
        val index = returnIndex ?: return@LaunchedEffect
        val position = centeredStationScroll(
            stationIndex = index,
            rowHeightPx = rowPx,
            viewportPx = viewportPx,
            naturalContentPx = stationNames.size * rowPx,
        )
        if (
            listState.firstVisibleItemIndex == position.index &&
            listState.firstVisibleItemScrollOffset == position.offset
        ) {
            return@LaunchedEffect
        }
        characterCursor.programmaticScroll = true
        try {
            listState.scrollToItem(position.index, position.offset)
            withFrameNanos { }
        } finally {
            characterCursor.programmaticScroll = false
        }
    }
    // End anchor. After the bottom arrow is released, endAnchored stays set. The station
    // count is a key, so a later page scrolls again and the last loaded station stays on
    // the bottom edge. The scroll is programmatic, so it does not clear the anchor.
    LaunchedEffect(characterCursor.endAnchored, stationNames.size, rowPx, viewportPx) {
        if (!characterCursor.endAnchored) return@LaunchedEffect
        val target = bottomEdgeScroll(stationNames.size, rowPx, viewportPx)
        if (
            listState.firstVisibleItemIndex == target.index &&
            listState.firstVisibleItemScrollOffset == target.offset
        ) {
            return@LaunchedEffect
        }
        characterCursor.programmaticScroll = true
        try {
            listState.scrollToItem(target.index, target.offset)
            withFrameNanos { }
        } finally {
            characterCursor.programmaticScroll = false
        }
    }
    // An open sort menu holds the idle return. Closing the menu, or leaving composition, ends that gesture.
    DisposableEffect(sortOpen) {
        if (!sortOpen) {
            return@DisposableEffect onDispose { }
        }
        presenter.beginStationListGesture()
        onDispose { presenter.endStationListGesture() }
    }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .stationListIdle(presenter, listState, characterCursor),
    ) {
    AppletHeader(
        title = screen.countryName,
        showBack = true,
        showSettings = false,
        onBack = { presenter.back() },
        kind = HeaderKind.StationList,
        stationSort = {
            StationSortSelector(
                label = sort.label,
                onClick = { sortOpen = !sortOpen },
                onPlaced = { position, size ->
                    val next = IntOffset(position.x.toInt(), position.y.toInt())
                    if (next != sortAnchor) {
                        sortAnchor = next
                    }
                    if (size != sortAnchorSize) {
                        sortAnchorSize = size
                    }
                },
            )
        },
    )
    Box(
        modifier = Modifier
            .offset(32.dp, 78.dp)
            .size(591.dp, 184.dp),
    ) {
        Row(Modifier.fillMaxSize()) {
            // Foot text is the count, Loading, or Retry. It is not a lazy-list item. See stationStripFoot.
            StationNavStrip(
                character = shownCharacter,
                foot = stationStripFoot(snapshot),
                onFoot = if (snapshot.stations.isNotEmpty() && snapshot.status == StationCatalog.Status.Error) {
                    { presenter.retryStations() }
                } else {
                    null
                },
                jumpTop = Modifier.listEdgeArrow(
                    presenter,
                    characterCursor,
                    toEnd = false,
                    visibleIndex = { listState.firstVisibleItemIndex },
                    visibleOffset = { listState.firstVisibleItemScrollOffset },
                    rowPx = rowPx,
                    viewportPx = viewportPx,
                    scrollTo = { position ->
                        listState.scrollToItem(position.index, position.offset)
                    },
                ),
                previous = Modifier.stationCharacterArrow(presenter, characterCursor, listState, -1, rowPx, viewportPx),
                next = Modifier.stationCharacterArrow(presenter, characterCursor, listState, 1, rowPx, viewportPx),
                jumpBottom = Modifier.listEdgeArrow(
                    presenter,
                    characterCursor,
                    toEnd = true,
                    visibleIndex = { listState.firstVisibleItemIndex },
                    visibleOffset = { listState.firstVisibleItemScrollOffset },
                    rowPx = rowPx,
                    viewportPx = viewportPx,
                    scrollTo = { _ ->
                        // Bottom edge at the moment of the scroll, from the current station count.
                        val position = bottomEdgeScroll(characterCursor.names.size, rowPx, viewportPx)
                        listState.scrollToItem(position.index, position.offset)
                    },
                ),
                modifier = Modifier.width(StationNavWidth).fillMaxHeight(),
            )
            Spacer(Modifier.width(StationNavGap))
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) {
                when (snapshot.status) {
                    StationCatalog.Status.Loading, StationCatalog.Status.Idle -> if (snapshot.stations.isEmpty()) {
                        item {
                            Text("Loading stations…", color = TextPrimary, fontSize = 15.sp)
                        }
                    }
                    StationCatalog.Status.Error -> if (snapshot.stations.isEmpty()) {
                        item {
                            ErrorRow(snapshot.error ?: "Station directory failed.", onRetry = { presenter.retryStations() })
                        }
                    }
                    StationCatalog.Status.Complete -> if (snapshot.stations.isEmpty()) {
                        item {
                            Text("No stations found.", color = TextPrimary, fontSize = 15.sp)
                        }
                    }
                }
                val playingId = if (presenter.playback.status is PlaybackStatus.Playing) {
                    presenter.playback.stationId
                } else {
                    ""
                }
                lazyItemsIndexed(snapshot.stations, key = { _, station -> station.uuid }) { index, station ->
                    StationRow(
                        station,
                        listCountryName = screen.countryName,
                        playing = station.uuid == playingId,
                        divider = index < snapshot.stations.lastIndex,
                        onClick = { presenter.select("station-" + station.uuid) },
                    )
                }
            }
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(listState),
                modifier = Modifier.fillMaxHeight().width(12.dp).padding(start = 4.dp),
            )
        }
    }
        // The scrim sits under the menu. A tap on the scrim closes it. Menu taps hit the menu, which is drawn later.
        if (sortOpen) {
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(Unit) {
                        detectTapGestures { sortOpen = false }
                    },
            )
            StationSortMenu(
                selected = sort,
                onSelect = { chosen ->
                    sort = chosen
                    sortOpen = false
                },
                modifier = Modifier.offset {
                    val menuWidth = SortMenuWidth.roundToPx()
                    IntOffset(
                        sortAnchor.x + sortAnchorSize.width - menuWidth,
                        sortAnchor.y + sortAnchorSize.height,
                    )
                },
            )
        }
    }
}

/**
 * Presses, drags, scrolling, and keyboard navigation restart the quiet return.
 * Pointer movement without a press does not. An in-progress gesture holds the return.
 */
@Composable
private fun Modifier.stationListIdle(
    presenter: WebRadioPresenter,
    listState: LazyListState,
    characterCursor: StationCharacterCursor,
): Modifier {
    // Unkeyed. One mutable cell so a key callback can record a held navigation key without Compose state.
    val keyboardHeld = remember { intArrayOf(0) }
    // User scroll versus programmatic scroll. Opening, list-return, end-anchor, and arrow
    // scrolls set programmaticScroll around scrollToItem. That flag is a hold count: true
    // increments it and false decrements it, so overlapping programmatic scrolls stay flagged
    // until each one clears. Those scrolls do not clear list-return, do not unpin the character,
    // and do not restart the idle timer. A scroll that begins while the count is zero is the
    // user's. It unpins the character, clears the end anchor, engages the cursor, clears
    // list-return, and holds the idle return until the scroll stops. The presenter arms that
    // return for STATION_LIST_IDLE_MS when the gesture depth returns to zero and a station is playing.
    LaunchedEffect(listState, characterCursor) {
        var held = false
        try {
            snapshotFlow { listState.isScrollInProgress }.collect { active ->
                if (active && !held) {
                    if (characterCursor.programmaticScroll) {
                        return@collect
                    }
                    held = true
                    characterCursor.followUserScroll()
                    characterCursor.engage()
                    presenter.clearListReturn()
                    presenter.beginStationListGesture()
                } else if (!active && held) {
                    held = false
                    presenter.endStationListGesture()
                }
            }
        } finally {
            if (held) {
                presenter.endStationListGesture()
            }
        }
    }
    // If this modifier leaves composition while a navigation key is down, end that gesture
    // so the idle timer is not left held.
    DisposableEffect(presenter) {
        onDispose {
            if (keyboardHeld[0] == 1) {
                keyboardHeld[0] = 0
                presenter.endStationListGesture()
            }
        }
    }
    return this
        // Key down starts one idle gesture; key up ends it. The handler returns false, so the key is not consumed.
        .onPreviewKeyEvent { event ->
            if (event.key.isStationListNavigation()) {
                when (event.type) {
                    KeyEventType.KeyDown -> if (keyboardHeld[0] == 0) {
                        keyboardHeld[0] = 1
                        characterCursor.engage()
                        presenter.clearListReturn()
                        presenter.beginStationListGesture()
                    }
                    KeyEventType.KeyUp -> if (keyboardHeld[0] == 1) {
                        keyboardHeld[0] = 0
                        presenter.endStationListGesture()
                    }
                    else -> Unit
                }
            }
            false
        }
        // Press through release on the Initial pass. A move that never goes down does not start a gesture.
        .pointerInput(presenter, characterCursor) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                characterCursor.beginListPointer()
                presenter.beginStationListGesture()
                try {
                    var pressed = true
                    while (pressed) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        pressed = event.changes.any { it.pressed }
                    }
                } finally {
                    characterCursor.endListPointer()
                    presenter.endStationListGesture()
                }
            }
        }
}

/**
 * Keys that hold the station-list idle return while they are down.
 * Directional arrows, page up, page down, home, end, and tab.
 *
 * @receiver Key from the preview event.
 * @return True when a press of this key should start the idle gesture.
 */
private fun Key.isStationListNavigation(): Boolean {
    return this == Key.DirectionUp ||
        this == Key.DirectionDown ||
        this == Key.DirectionLeft ||
        this == Key.DirectionRight ||
        this == Key.PageUp ||
        this == Key.PageDown ||
        this == Key.MoveHome ||
        this == Key.MoveEnd ||
        this == Key.Tab
}

/**
 * Station detail screen. The playing layout is [StationPlaying].
 *
 * @param screen Detail the presenter is showing.
 * @param presenter Passed through to [StationPlaying].
 */
@Composable
private fun StationDetails(screen: AppScreen.StationDetail, presenter: WebRadioPresenter) {
    StationPlaying(screen, presenter)
}

/**
 * Local preview only. Choosing a label does not reorder the directory.
 *
 * @property label Caption drawn in the header control and in the menu.
 */
private enum class StationListSort(val label: String) {
    /** Ascending caption. The directory order is unchanged. */
    Az("A–Z"),
    /** Descending caption. The directory order is unchanged. */
    Za("Z–A"),
    /** Genre caption. The directory order is unchanged. */
    Genre("Genre"),
}

/** Menu order: A–Z, Z–A, then Genre. */
private val StationListSorts = listOf(StationListSort.Az, StationListSort.Za, StationListSort.Genre)

/** Cells in one country-grid row. */
private const val CountryGridColumns = 2

/** Country cell height. [gridContentPx] uses the same value, so the bottom edge matches the cells. */
private val CountryCellHeight = 42.dp

/** Gap between country rows. It is not added after the last row. */
private val CountryRowGap = 4.dp

/** Visible height of the country grid, shared with the navigation strip. */
private val CountryGridViewport = 184.dp

/** Width of the left navigator inside the station list and the country grid. */
private val StationNavWidth = 64.dp
/** Gap between the navigator and the station rows. */
private val StationNavGap = 4.dp
/** Canvas size of one nav chevron. */
private val StationNavIconSize = 24.dp
/** Fixed height of the count line under the five nav cells. The cells share the height that remains. */
private val StationNavFoot = 14.dp
/** Width of the sort control in the station-list header. */
private val StationSortWidth = 112.dp
/** Width of the open sort menu. Its right edge is aligned to the sort control. */
private val SortMenuWidth = 140.dp
/** Height of one sort-menu row. */
private val SortMenuRow = 40.dp
/** Type size of the sort label and of each menu row. */
private val SortCaptionSize = 16.sp
/** Fill of the sort-menu row that matches the remembered selection. */
private val SortSelected = Color(0xFF333333)
/** Type size of a nav glyph whose [String.length] is 1. Longer text, including SPC, uses 14.sp. */
private val NavCharacterSize = 22.sp

/**
 * Sort caption in the header. A tap toggles the menu. Placement reports the
 * control's position in the root and its size, and the caller stores them only
 * when the value changes.
 *
 * @param label Current [StationListSort.label].
 * @param onClick Invoked on a tap.
 * @param onPlaced Root position and pixel size of this control.
 */
@Composable
private fun StationSortSelector(
    label: String,
    onClick: () -> Unit,
    onPlaced: (Offset, IntSize) -> Unit,
) {
    Row(
        modifier = Modifier
            .width(StationSortWidth)
            .fillMaxHeight()
            .onGloballyPositioned { coordinates ->
                onPlaced(coordinates.positionInRoot(), coordinates.size)
            }
            .pointerInput(onClick) {
                detectTapGestures { onClick() }
            },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Text(
            text = label,
            color = TextPrimary,
            fontSize = SortCaptionSize,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
        )
        Spacer(Modifier.width(8.dp))
        SortCaret(Modifier.size(14.dp))
    }
}

/**
 * Downward chevron beside the sort caption.
 *
 * @param modifier Canvas size. The selector passes 14.dp.
 */
@Composable
private fun SortCaret(modifier: Modifier) {
    Canvas(modifier) {
        val stroke = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Miter)
        val inset = 1.5.dp.toPx()
        val path = Path().apply {
            moveTo(inset, size.height * 0.32f)
            lineTo(size.width / 2f, size.height * 0.72f)
            lineTo(size.width - inset, size.height * 0.32f)
        }
        drawPath(path, TextPrimary, style = stroke)
    }
}

/**
 * Left navigator. Five weighted cells — jump to top, previous character, the
 * current character, next character, jump to bottom — share the height left
 * after [StationNavFoot]. The foot is outside the lazy list. [stationStripFoot]
 * explains why the station count is drawn there.
 * A [character] with [String.length] greater than 1 is drawn at 14.sp.
 *
 * @param character Glyph in the center cell.
 * @param foot Count, Loading, Retry, or an empty string.
 * @param onFoot Invoked when the foot is clicked. Null leaves the foot unclickable and muted.
 * @param jumpTop Pointer handler for the top cell.
 * @param previous Pointer handler for the previous-character cell.
 * @param next Pointer handler for the next-character cell.
 * @param jumpBottom Pointer handler for the bottom cell.
 * @param modifier Applied to the column.
 */
@Composable
private fun StationNavStrip(
    character: String,
    foot: String,
    onFoot: (() -> Unit)?,
    jumpTop: Modifier,
    previous: Modifier,
    next: Modifier,
    jumpBottom: Modifier,
    modifier: Modifier = Modifier,
) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        StationNavButton(StationNavMark.JumpTop, Modifier.weight(1f), jumpTop)
        StationNavButton(StationNavMark.Previous, Modifier.weight(1f), previous)
        Box(
            Modifier.fillMaxWidth().weight(1f),
            contentAlignment = Alignment.Center,
        ) {
            val compact = character.length > 1
            Text(
                text = character,
                color = TextPrimary,
                fontSize = if (compact) 14.sp else NavCharacterSize,
                fontWeight = FontWeight.SemiBold,
                lineHeight = if (compact) 16.sp else NavCharacterSize,
                textAlign = TextAlign.Center,
                maxLines = 1,
                softWrap = false,
            )
        }
        StationNavButton(StationNavMark.Next, Modifier.weight(1f), next)
        StationNavButton(StationNavMark.JumpBottom, Modifier.weight(1f), jumpBottom)
        Text(
            text = foot,
            color = if (onFoot != null) Accent else TextMuted,
            fontSize = 11.sp,
            lineHeight = 12.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .fillMaxWidth()
                .height(StationNavFoot)
                .then(if (onFoot != null) Modifier.clickable(onClick = onFoot) else Modifier),
        )
    }
}

/**
 * Text under the nav buttons.
 *
 * The count is returned from here, not added to the lazy list. [StationDirectory]
 * puts a status row in the list only while [StationCatalog.Snapshot.stations] is
 * empty. Once rows exist, the lazy indexes are station indexes, and the scroll
 * helpers measure content as that count times the row height. A count row would
 * shift both. An empty snapshot returns an empty string so the list's own
 * loading text, error row, or "No stations found." line is the only message.
 *
 * @param snapshot Directory page currently shown for this country.
 * @return `stations.size` plus " stations" when the status is complete and the
 * page is not empty, `Retry` on error, `Loading` while loading or idle, or an
 * empty string when there are no stations.
 */
private fun stationStripFoot(snapshot: StationCatalog.Snapshot): String {
    if (snapshot.stations.isEmpty()) return ""
    return when (snapshot.status) {
        StationCatalog.Status.Complete -> "${snapshot.stations.size} stations"
        StationCatalog.Status.Error -> "Retry"
        StationCatalog.Status.Loading, StationCatalog.Status.Idle -> "Loading"
    }
}

/**
 * One nav cell. [gestures] is applied after the cell's width and the caller's weight.
 *
 * @param mark Icon drawn in the cell.
 * @param modifier Weight and width from [StationNavStrip].
 * @param gestures Pointer input for this cell.
 */
@Composable
private fun StationNavButton(mark: StationNavMark, modifier: Modifier, gestures: Modifier) {
    Box(
        modifier.fillMaxWidth().then(gestures),
        contentAlignment = Alignment.Center,
    ) {
        StationNavIcon(mark, Modifier.size(StationNavIconSize))
    }
}

/**
 * Station-list character arrow. The release scroll is one row per station.
 * [StationCharacterCursor.noteLandedStation] pins the glyph when that row is a different key.
 */
@Composable
private fun Modifier.stationCharacterArrow(
    presenter: WebRadioPresenter,
    cursor: StationCharacterCursor,
    listState: LazyListState,
    direction: Int,
    rowPx: Int,
    viewportPx: Int,
): Modifier = characterArrow(
    presenter,
    cursor,
    direction,
    positionOf = { index -> clampedStationScroll(index, cursor.names.size, rowPx, viewportPx) },
    scrollTo = { position ->
        // Pin before the scroll so a scroll observation cannot replace the stepped key.
        cursor.noteLandedStation(cursor.names.getOrNull(position.index))
        listState.scrollToItem(position.index, position.offset)
    },
    onLanded = { _, _ -> },
)

/**
 * Country-grid character arrow. The release scroll uses the row that contains the
 * first matching country, including a match in the second column.
 * When that row cannot sit at the top, the glyph follows the first visible country.
 */
@Composable
private fun Modifier.countryCharacterArrow(
    presenter: WebRadioPresenter,
    cursor: StationCharacterCursor,
    gridState: LazyGridState,
    direction: Int,
    rowPx: Int,
    gapPx: Int,
    viewportPx: Int,
): Modifier = characterArrow(
    presenter,
    cursor,
    direction,
    positionOf = { index ->
        clampedGridScroll(index, cursor.names.size, CountryGridColumns, rowPx, gapPx, viewportPx)
    },
    scrollTo = { position -> gridState.scrollToItem(position.index, position.offset) },
    onLanded = { index, position ->
        val rowStart = gridRowStart(index, CountryGridColumns)
        val aligned = position.index == rowStart && position.offset == 0 &&
            gridState.firstVisibleItemIndex == rowStart &&
            gridState.firstVisibleItemScrollOffset == 0
        if (aligned) {
            cursor.noteLandedStation(cursor.names.getOrNull(gridState.firstVisibleItemIndex))
        } else {
            cursor.followUserScroll()
            cursor.adoptVisible(cursor.names.getOrNull(gridState.firstVisibleItemIndex))
        }
    },
)

/**
 * Country top and bottom arrows. [gridBottomScroll] is the natural maximum.
 * A press that is already on that edge does not scroll. After a move, the glyph
 * is the first visible country.
 */
@Composable
private fun Modifier.countryEdgeArrow(
    presenter: WebRadioPresenter,
    cursor: StationCharacterCursor,
    gridState: LazyGridState,
    toEnd: Boolean,
    rowPx: Int,
    gapPx: Int,
    viewportPx: Int,
): Modifier = listEdgeArrow(
    presenter,
    cursor,
    toEnd = toEnd,
    visibleIndex = { gridState.firstVisibleItemIndex },
    visibleOffset = { gridState.firstVisibleItemScrollOffset },
    rowPx = rowPx,
    viewportPx = viewportPx,
    edgeTarget = { end ->
        if (end) {
            gridBottomScroll(cursor.names.size, CountryGridColumns, rowPx, gapPx, viewportPx)
        } else {
            StationListScroll(0, 0)
        }
    },
    atEdge = { if (toEnd) !gridState.canScrollForward else !gridState.canScrollBackward },
    scrollTo = { position -> gridState.scrollToItem(position.index, position.offset) },
    onLanded = {
        cursor.adoptVisible(cursor.names.getOrNull(gridState.firstVisibleItemIndex))
    },
)

/**
 * Name at [LazyGridState.firstVisibleItemIndex]. An index past the end uses the last name.
 *
 * @param gridState Scroll position read during composition.
 * @param names Country names in grid order.
 * @return That name, or null when [names] is empty.
 */
private fun visibleCountryName(gridState: LazyGridState, names: List<String>): String? {
    if (names.isEmpty()) return null
    return names.getOrNull(gridState.firstVisibleItemIndex) ?: names.last()
}

/**
 * Character-arrow gestures. The press steps once immediately. [repeatCharacterHold]
 * waits [STATION_CHARACTER_HOLD_DELAY_MS], then steps every [STATION_CHARACTER_REPEAT_MS].
 * Those later steps change the glyph only.
 * The list moves on release. A cancel, or a release with no index, does not scroll.
 * The scroll runs on the composition scope and is marked programmatic until it finishes.
 *
 * @receiver Modifier of the arrow cell.
 * @param presenter Clears list-return when the press begins.
 * @param cursor Character state the hold steps.
 * @param direction Negative steps toward the previous key. Positive steps toward the next key.
 * @param positionOf Scroll for the index from [StationCharacterCursor.release].
 * @param scrollTo Applies that scroll after the pointer is released.
 * @param onLanded Called after [scrollTo] with the release index and the requested position.
 * @return The receiver plus this pointer input.
 */
@Composable
private fun Modifier.characterArrow(
    presenter: WebRadioPresenter,
    cursor: StationCharacterCursor,
    direction: Int,
    positionOf: (Int) -> StationListScroll,
    scrollTo: suspend (StationListScroll) -> Unit,
    onLanded: suspend (Int, StationListScroll) -> Unit,
): Modifier {
    // Composition scope, not the gesture coroutine. Restarting this pointer input does not cancel the release scroll.
    val scope = rememberCoroutineScope()
    return pointerInput(cursor, direction) {
        awaitEachGesture {
            awaitFirstDown()
            // Hold and release. press and repeat change the glyph. The list scrolls only if the pointer goes up.
            presenter.clearListReturn()
            cursor.press(direction)
            val ticks = scope.launch { repeatCharacterHold { cursor.repeat() } }
            var commit = false
            try {
                commit = waitForUpOrCancellation() != null
            } finally {
                ticks.cancel()
                if (commit) {
                    val index = cursor.release()
                    if (index != null) {
                        // Clamp the character jump so the target row goes to the top only while the viewport stays filled. A later key stops on that last filled offset.
                        val position = positionOf(index)
                        cursor.programmaticScroll = true
                        scope.launch {
                            try {
                                scrollTo(position)
                                onLanded(index, position)
                            } finally {
                                cursor.settle()
                                cursor.programmaticScroll = false
                            }
                        }
                    } else {
                        cursor.settle()
                    }
                } else {
                    cursor.cancel()
                }
            }
        }
    }
}

/**
 * Top or bottom edge gestures. A press that is already on that edge does not
 * scroll. Releasing the bottom arrow in that case still calls
 * [StationCharacterCursor.anchorEnd], so later pages keep the last station on
 * the bottom edge. A press that can move arms the edge. Cancelling it restores
 * the previous character. A release scrolls to the top, or to [bottomEdgeScroll]
 * recomputed from the station count at scroll time. That scroll is programmatic
 * until it finishes. The press clears list-return.
 *
 * @receiver Modifier of the edge cell.
 * @param presenter Clears list-return when the press begins.
 * @param cursor Edge and character state.
 * @param toEnd True for the bottom edge. False for the top.
 * @param visibleIndex First visible cell or row before the press.
 * @param visibleOffset Pixel offset of that cell or row.
 * @param rowPx Row or cell height in pixels.
 * @param viewportPx Visible height in pixels.
 * @param edgeTarget Scroll [StationCharacterCursor.beginEdge] should apply.
 * Null uses the single-column station edge.
 * @param atEdge True when that edge is already showing. Null uses the station-list comparison.
 * @param scrollTo Applies the released edge. The station list recomputes the bottom from the current count.
 * @param onLanded Called after a committed scroll. The country grid copies the first visible country.
 * @return The receiver plus this pointer input.
 */
@Composable
private fun Modifier.listEdgeArrow(
    presenter: WebRadioPresenter,
    cursor: StationCharacterCursor,
    toEnd: Boolean,
    visibleIndex: () -> Int,
    visibleOffset: () -> Int,
    rowPx: Int,
    viewportPx: Int,
    edgeTarget: ((Boolean) -> StationListScroll)? = null,
    atEdge: (() -> Boolean)? = null,
    scrollTo: suspend (StationListScroll) -> Unit,
    onLanded: suspend () -> Unit = {},
): Modifier {
    // Composition scope, so the edge scroll is not cancelled by a restart of this pointer input.
    val scope = rememberCoroutineScope()
    return pointerInput(cursor, toEnd, rowPx, viewportPx) {
        awaitEachGesture {
            awaitFirstDown()
            presenter.clearListReturn()
            val target = cursor.beginEdge(
                toEnd,
                visibleIndex(),
                visibleOffset(),
                rowPx,
                viewportPx,
                target = edgeTarget?.invoke(toEnd),
                alreadyThere = atEdge?.invoke(),
            )
            if (target == null) {
                if (toEnd && cursor.names.isNotEmpty() && waitForUpOrCancellation() != null) {
                    cursor.anchorEnd()
                }
                return@awaitEachGesture
            }
            val released = waitForUpOrCancellation() != null
            if (!released) {
                cursor.cancelEdge()
                return@awaitEachGesture
            }
            if (toEnd) cursor.anchorEnd() else cursor.releaseEndAnchor()
            cursor.programmaticScroll = true
            scope.launch {
                try {
                    scrollTo(target)
                    onLanded()
                } finally {
                    cursor.finishEdgeScroll()
                    cursor.programmaticScroll = false
                }
            }
        }
    }
}

/**
 * Name at [LazyListState.firstVisibleItemIndex]. An index past the end uses the last name.
 *
 * @param listState Scroll position read during composition.
 * @param names Station names in list order.
 * @return That name, or null when [names] is empty.
 */
private fun visibleStationName(listState: LazyListState, names: List<String>): String? {
    if (names.isEmpty()) return null
    return names.getOrNull(listState.firstVisibleItemIndex) ?: names.last()
}

/**
 * The three [StationListSort] captions. The row that equals [selected] uses [SortSelected].
 * Choosing a row reports it and does not reorder the directory.
 *
 * @param selected Row to highlight.
 * @param onSelect Called with the tapped option.
 * @param modifier Position and chrome. The caller aligns the menu to the sort control.
 */
@Composable
private fun StationSortMenu(
    selected: StationListSort,
    onSelect: (StationListSort) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier
            .width(SortMenuWidth)
            .border(1.dp, TileBorder)
            .background(TileBackground),
    ) {
        StationListSorts.forEach { option ->
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(SortMenuRow)
                    .background(if (option == selected) SortSelected else Color.Transparent)
                    .pointerInput(option) {
                        detectTapGestures { onSelect(option) }
                    }
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    option.label,
                    color = TextPrimary,
                    fontSize = SortCaptionSize,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Navigator glyph. [JumpTop] is a bar above an up chevron. [Previous] is one up
 * chevron. [Next] is one down chevron. [JumpBottom] is a down chevron above a bar.
 */
private enum class StationNavMark { JumpTop, Previous, Next, JumpBottom }

/**
 * Draws [mark] with a 2.dp round stroke in [TextPrimary].
 *
 * @param mark Which glyph to draw.
 * @param modifier Canvas size. Callers pass [StationNavIconSize].
 */
@Composable
private fun StationNavIcon(mark: StationNavMark, modifier: Modifier) {
    Canvas(modifier) {
        val strokeWidth = 2.dp.toPx()
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Miter)
        val midX = size.width / 2f
        val chevronWidth = 16.dp.toPx()
        val chevronHeight = 8.dp.toPx()
        val gap = 3.dp.toPx()
        /** One chevron centered on [centerY]. [up] points it toward the top of the canvas. */
        fun chevron(up: Boolean, centerY: Float) {
            val top = centerY - chevronHeight / 2f
            val bottom = centerY + chevronHeight / 2f
            val path = Path().apply {
                moveTo(midX - chevronWidth / 2f, if (up) bottom else top)
                lineTo(midX, if (up) top else bottom)
                lineTo(midX + chevronWidth / 2f, if (up) bottom else top)
            }
            drawPath(path, TextPrimary, style = stroke)
        }
        /** Horizontal bar centered on [centerY], the same width as a chevron. */
        fun bar(centerY: Float) {
            drawLine(
                TextPrimary,
                Offset(midX - chevronWidth / 2f, centerY),
                Offset(midX + chevronWidth / 2f, centerY),
                strokeWidth,
                StrokeCap.Round,
            )
        }
        when (mark) {
            StationNavMark.Previous -> chevron(up = true, centerY = size.height / 2f)
            StationNavMark.Next -> chevron(up = false, centerY = size.height / 2f)
            StationNavMark.JumpTop, StationNavMark.JumpBottom -> {
                val groupHeight = strokeWidth + gap + chevronHeight
                val groupTop = (size.height - groupHeight) / 2f
                val barCenter = groupTop + strokeWidth / 2f
                val chevronCenter = groupTop + strokeWidth + gap + chevronHeight / 2f
                val up = mark == StationNavMark.JumpTop
                bar(if (up) barCenter else size.height - barCenter)
                chevron(up, if (up) chevronCenter else size.height - chevronCenter)
            }
        }
    }
}

/**
 * One directory row: logo, name, secondary line, badge, and playback mark.
 * A blank [Station.country] is shown as [listCountryName]. The secondary line
 * and badge come from [stationListSecondary] and [stationListBadge]. A true
 * [divider] draws a hairline on the bottom edge.
 *
 * @param station Directory station for this row.
 * @param listCountryName Country title of the list, used when the station country is blank.
 * @param playing True shows [PlaybackIndicator] in the playing state.
 * @param divider True when this row is not the last station.
 * @param onClick Invoked when the row is clicked.
 */
@Composable
private fun StationRow(
    station: Station,
    listCountryName: String,
    playing: Boolean,
    divider: Boolean,
    onClick: () -> Unit,
) {
    val country = station.country.ifBlank { listCountryName }
    val secondary = stationListSecondary(country, station.language, station.tags)
    val badge = stationListBadge(station.tags)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(StationRowHeight)
            .drawBehind {
                if (divider) {
                    drawLine(
                        Divider,
                        Offset(0f, size.height - 0.5f),
                        Offset(size.width, size.height - 0.5f),
                        strokeWidth = 1.dp.toPx(),
                    )
                }
            }
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(StationLogoSize), contentAlignment = Alignment.Center) {
            StationListLogo(station)
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Text(
                text = station.name,
                color = TextPrimary,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
                lineHeight = 18.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = secondary.ifEmpty { " " },
                color = ListSecondary,
                fontSize = 13.sp,
                lineHeight = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text = badge,
            color = TextPrimary,
            fontSize = 12.sp,
            lineHeight = 14.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.End,
            modifier = Modifier
                .padding(start = 8.dp)
                .width(StationBadgeWidth),
        )
        PlaybackIndicator(playing, Modifier.padding(start = 8.dp).size(18.dp, 14.dp))
    }
}

/**
 * Same 40 dp cell whether the logo is cached, still loading, or missing.
 * Subscribes this row to a logo the open list may already be fetching.
 * Disposal removes only this listener. The list visit, not this row, decides which stations are queued.
 */
@Composable
private fun StationListLogo(station: Station) {
    val request = StationLogoRequest(station.uuid, station.name, station.faviconUrl, station.homepage)
    // Keyed by the logo request. A new uuid or URL starts from that request's memory-cache image, or null.
    var image by remember(request) { mutableStateOf(stationListLogos.cached(request)) }
    DisposableEffect(request) {
        val stop = if (stationListLogos.cached(request) != null) {
            image = stationListLogos.cached(request)
            ({ })
        } else {
            stationListLogos.load(request) { image = it }
        }
        onDispose { stop() }
    }
    val mark = station.name.trim().firstOrNull()?.uppercaseChar()?.toString().orEmpty()
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(LogoFallback),
        contentAlignment = Alignment.Center,
    ) {
        if (mark.isNotEmpty()) {
            Text(text = mark, color = TextMuted, fontSize = 14.sp)
        }
        val current = image
        if (current != null) {
            Image(
                bitmap = current,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        }
    }
}

/** Height of one [StationRow]. The scroll helpers treat every station row as this tall. */
private val StationRowHeight = 46.dp
/** Viewport height assumed by the station-list scroll effects. The list box is also 184.dp. */
private val StationListViewport = 184.dp

/**
 * Lazy-list position passed to `scrollToItem`.
 *
 * @property index First visible item.
 * @property offset Pixel offset into that item.
 */
internal data class StationListScroll(val index: Int, val offset: Int)

/**
 * Place [stationIndex] in the vertical center of the viewport.
 * The scroll stops at the station rows. There is no trailing padding.
 */
internal fun centeredStationScroll(
    stationIndex: Int,
    rowHeightPx: Int,
    viewportPx: Int,
    naturalContentPx: Int,
): StationListScroll {
    if (stationIndex < 0 || rowHeightPx <= 0 || viewportPx <= 0) {
        return StationListScroll(0, 0)
    }
    val desired = stationIndex * rowHeightPx - (viewportPx - rowHeightPx) / 2
    val maxScroll = (naturalContentPx - viewportPx).coerceAtLeast(0)
    val scroll = desired.coerceIn(0, maxScroll)
    return StationListScroll(scroll / rowHeightPx, scroll % rowHeightPx)
}
/** Logo cell inside a station row. The fallback letter uses the same cell. */
private val StationLogoSize = 40.dp
/** Width reserved for the right-hand tag badge. */
private val StationBadgeWidth = 88.dp
/** Fill behind a station-list logo, shown with or without the bitmap. */
private val LogoFallback = Color(0xFF2A2A2A)
/** Color of the secondary line under the station name. */
private val ListSecondary = Color(0xFFD0D0D0)

/**
 * Fixed slot. Playing draws five bars. Connecting flashes the play triangle
 * on for 500 ms and off for 500 ms, starting visible. Every other state draws
 * a solid triangle. The clocks stop when this leaves composition or the
 * branch that owns them is no longer composed.
 */
@Composable
internal fun PlaybackIndicator(
    playing: Boolean,
    modifier: Modifier = Modifier,
    alignStart: Boolean = false,
    connecting: Boolean = false,
) {
    Box(modifier, contentAlignment = Alignment.BottomCenter) {
        when {
            playing -> EqualizerBars(Modifier.fillMaxSize(), alignStart)
            connecting -> FlashingPlayTriangle(Modifier.fillMaxSize(), alignStart)
            else -> PlayTriangle(Modifier.fillMaxSize(), alignStart)
        }
    }
}

/**
 * Play triangle for the connecting state. Each 1000 ms cycle holds the animated
 * value at 1 through 499 ms and at 0 from 500 ms through 999 ms, then restarts.
 * The triangle is drawn while the value is at least 0.5, and the value starts at 1.
 *
 * @param modifier Passed to [PlayTriangle] on the visible half of the cycle.
 * @param alignStart Passed through to [PlayTriangle].
 */
@Composable
private fun FlashingPlayTriangle(modifier: Modifier, alignStart: Boolean) {
    // The infinite transition is remembered for this composition and stops when the connecting branch leaves it.
    val transition = rememberInfiniteTransition()
    val shown = transition.animateFloat(
        initialValue = 1f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = keyframes {
                durationMillis = 1_000
                1f at 0
                1f at 499
                0f at 500
                0f at 999
            },
            repeatMode = RepeatMode.Restart,
        ),
    )
    if (shown.value >= 0.5f) {
        PlayTriangle(modifier, alignStart)
    }
}

/**
 * Five bars for the playing state. Bar `index` animates from 0.3 to 1 and back
 * over `380 + index * 110` milliseconds, with a start offset of `index * 160`
 * milliseconds. [alignStart] places the group on the left edge. Otherwise the
 * group is centered. The transition stops when this leaves composition.
 *
 * @param modifier Canvas size.
 * @param alignStart True when the bars start at x = 0.
 */
@Composable
private fun EqualizerBars(modifier: Modifier, alignStart: Boolean) {
    // Remembered with this composition. Five bars share one infinite transition.
    val transition = rememberInfiniteTransition()
    val levels = List(5) { index ->
        transition.animateFloat(
            initialValue = 0.3f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 380 + index * 110, easing = LinearEasing),
                repeatMode = RepeatMode.Reverse,
                initialStartOffset = StartOffset(index * 160),
            ),
        )
    }
    Canvas(modifier) {
        val bar = 1.4.dp.toPx()
        val gap = 1.6.dp.toPx()
        val total = bar * 5f + gap * 4f
        var x = if (alignStart) 0f else (size.width - total) / 2f
        val bottom = size.height
        levels.forEach { level ->
            val height = bottom * level.value
            drawRect(TextPrimary, Offset(x, bottom - height), Size(bar, height))
            x += bar + gap
        }
    }
}

/**
 * Filled play triangle in [TextPrimary]. [alignStart] puts the left edge at 0.
 * Otherwise the left edge is 30% of the width. The right edge is 48% of the
 * width past that left edge. The vertices sit at 16%, 50%, and 84% of the height.
 *
 * @param modifier Canvas size.
 * @param alignStart True when the triangle starts at the left edge.
 */
@Composable
private fun PlayTriangle(modifier: Modifier, alignStart: Boolean) {
    Canvas(modifier) {
        val path = Path().apply {
            val left = if (alignStart) 0f else size.width * 0.30f
            val right = left + size.width * 0.48f
            moveTo(left, size.height * 0.16f)
            lineTo(right, size.height * 0.50f)
            lineTo(left, size.height * 0.84f)
            close()
        }
        drawPath(path, TextPrimary)
    }
}

/**
 * Empty-directory error line: the message, then a Retry action in [Accent].
 * Used when the station list has no rows. A non-empty error uses the nav-strip foot instead.
 *
 * @param message Error text. The caller replaces a null snapshot error.
 * @param onRetry Invoked by the Retry action.
 */
@Composable
private fun ErrorRow(message: String, onRetry: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            color = TextPrimary,
            fontSize = 14.sp,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        Box(
            modifier = Modifier
                .height(42.dp)
                .clickable(onClick = onRetry)
                .padding(horizontal = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text("Retry", color = Accent, fontSize = 15.sp)
        }
    }
}

/**
 * One online-radio tile. A disabled item keeps its place, uses the disabled
 * colors, and does not click. An enabled highlighted item draws a 3.dp [Accent]
 * bar along the bottom. The label is at most two lines.
 *
 * @param item Label, icon, enabled flag, and highlight.
 * @param onClick Invoked when an enabled tile is clicked.
 */
@Composable
private fun BrowseTile(item: MenuItem, onClick: () -> Unit) {
    val enabled = item.enabled
    val background = if (enabled) TileBackground else DisabledTile
    val border = if (enabled) TileBorder else DisabledBorder
    val content = if (enabled) TextPrimary else TextMuted
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(background, RoundedCornerShape(1.dp))
            .border(BorderStroke(1.dp, border), RoundedCornerShape(1.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Box(
            modifier = Modifier
                .align(Alignment.TopCenter)
                .padding(top = 10.dp)
                .size(28.dp),
            contentAlignment = Alignment.Center,
        ) {
            BrowseIcons.Mark(item.icon, content)
        }
        Text(
            text = item.label,
            color = content,
            fontSize = 13.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 8.dp, start = 4.dp, end = 4.dp)
                .fillMaxWidth(),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (item.highlighted && enabled) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 1.dp, end = 1.dp, bottom = 1.dp)
                    .fillMaxWidth()
                    .height(3.dp)
                    .background(Accent),
            )
        }
    }
}

/** Country name centered in the existing [CountryCellHeight] cell. Long names stay on one line. */
@Composable
private fun CountryCell(item: MenuItem, onClick: () -> Unit) {
    // Unkeyed. This cell's focus source; the border uses FocusRing while it is focused.
    val interaction = remember { MutableInteractionSource() }
    val focused = interaction.collectIsFocusedAsState().value
    val border = if (focused) FocusRing else TileBorder
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(CountryCellHeight)
            .background(TileBackground)
            .border(BorderStroke(1.dp, border))
            .clickable(interactionSource = interaction, onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = item.label,
            color = TextPrimary,
            fontSize = 15.sp,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
