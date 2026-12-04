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

private val DisplayBackground = Color(0xFF1C1C1C)
private val TileBackground = Color(0xFF2A2A2A)
private val TileBorder = Color(0xFF5C5C5C)
private val DisabledTile = Color(0xFF232323)
private val DisabledBorder = Color(0xFF3A3A3A)
private val TextPrimary = Color(0xFFF3F3F3)
private val TextMuted = Color(0xFF737373)
private val Divider = Color(0xFF4A4A4A)
private val Accent = Color(0xFFF0C400)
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

@Composable
private fun CountryDirectory(screen: AppScreen.Menu, presenter: WebRadioPresenter) {
    AppletHeader(
        title = screen.title,
        showBack = true,
        showSettings = false,
        onBack = { presenter.back() },
        kind = HeaderKind.Countries,
    )
    Row(
        modifier = Modifier
            .offset(89.dp, 99.dp)
            .size(534.dp, 184.dp),
    ) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            state = presenter.countryGridState,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            contentPadding = PaddingValues(0.dp),
            horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp),
        ) {
            gridItems(screen.items, key = { it.id }) { item ->
                CountryCell(item, onClick = { presenter.select(item.id) })
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(presenter.countryGridState),
            modifier = Modifier.fillMaxHeight().width(12.dp).padding(start = 4.dp),
        )
    }
}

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

@Composable
private fun StationDirectory(screen: AppScreen.StationList, presenter: WebRadioPresenter) {
    val snapshot = presenter.stationSnapshot
    if (snapshot.stations.isNotEmpty()) {
        DesktopTrace.onFirstStationRows(snapshot.countryCode, snapshot.stations.size)
    }
    val listState = presenter.stationListState(screen.countryCode)
    var sort by remember { mutableStateOf(StationListSort.Az) }
    var sortOpen by remember { mutableStateOf(false) }
    var sortAnchor by remember { mutableStateOf(IntOffset.Zero) }
    var sortAnchorSize by remember { mutableStateOf(IntSize.Zero) }
    val characterCursor = remember(screen.countryCode) { StationCharacterCursor() }
    val stationNames = snapshot.stations.map { it.name }
    characterCursor.replaceStations(stationNames)
    val returnIndex = presenter.listReturnIndex(screen.countryCode, snapshot.stations)
    if (presenter.listReturnPending(screen.countryCode)) {
        characterCursor.engage()
    }
    val visibleName = visibleStationName(listState, stationNames)
    characterCursor.visibleName = visibleName
    if (characterCursor.engaged && !characterCursor.held) {
        characterCursor.followVisible(visibleName)
    }
    val shownCharacter = if (characterCursor.held || !characterCursor.engaged || characterCursor.pinned) {
        characterCursor.glyph
    } else {
        stationJumpKey(visibleName.orEmpty())?.glyph.orEmpty()
    }
    val initialAnchor = characterCursor.initialAnchor()
    LaunchedEffect(initialAnchor) {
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
            StationNavStrip(
                character = shownCharacter,
                foot = stationStripFoot(snapshot),
                onFoot = if (snapshot.stations.isNotEmpty() && snapshot.status == StationCatalog.Status.Error) {
                    { presenter.retryStations() }
                } else {
                    null
                },
                jumpTop = Modifier.listEdgeArrow(presenter, characterCursor, listState, toEnd = false, rowPx, viewportPx),
                previous = Modifier.characterArrow(presenter, characterCursor, listState, -1, rowPx, viewportPx),
                next = Modifier.characterArrow(presenter, characterCursor, listState, 1, rowPx, viewportPx),
                jumpBottom = Modifier.listEdgeArrow(presenter, characterCursor, listState, toEnd = true, rowPx, viewportPx),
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
    val keyboardHeld = remember { intArrayOf(0) }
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
    DisposableEffect(presenter) {
        onDispose {
            if (keyboardHeld[0] == 1) {
                keyboardHeld[0] = 0
                presenter.endStationListGesture()
            }
        }
    }
    return this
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

@Composable
private fun StationDetails(screen: AppScreen.StationDetail, presenter: WebRadioPresenter) {
    StationPlaying(screen, presenter)
}

/** Local preview only. Choosing a label does not reorder the directory. */
private enum class StationListSort(val label: String) {
    Az("A–Z"),
    Za("Z–A"),
    Genre("Genre"),
}

private val StationListSorts = listOf(StationListSort.Az, StationListSort.Za, StationListSort.Genre)

/** Left strip inside the 591×184 list. Five equal cells share the full height. */
private val StationNavWidth = 64.dp
private val StationNavGap = 4.dp
private val StationNavIconSize = 24.dp
private val StationNavFoot = 14.dp
private val StationSortWidth = 112.dp
private val SortMenuWidth = 140.dp
private val SortMenuRow = 40.dp
private val SortCaptionSize = 16.sp
private val SortSelected = Color(0xFF333333)
private val NavCharacterSize = 22.sp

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

private fun stationStripFoot(snapshot: StationCatalog.Snapshot): String {
    if (snapshot.stations.isEmpty()) return ""
    return when (snapshot.status) {
        StationCatalog.Status.Complete -> "${snapshot.stations.size} stations"
        StationCatalog.Status.Error -> "Retry"
        StationCatalog.Status.Loading, StationCatalog.Status.Idle -> "Loading"
    }
}

@Composable
private fun StationNavButton(mark: StationNavMark, modifier: Modifier, gestures: Modifier) {
    Box(
        modifier.fillMaxWidth().then(gestures),
        contentAlignment = Alignment.Center,
    ) {
        StationNavIcon(mark, Modifier.size(StationNavIconSize))
    }
}

@Composable
private fun Modifier.characterArrow(
    presenter: WebRadioPresenter,
    cursor: StationCharacterCursor,
    listState: LazyListState,
    direction: Int,
    rowPx: Int,
    viewportPx: Int,
): Modifier {
    val scope = rememberCoroutineScope()
    return pointerInput(cursor, listState, direction, rowPx, viewportPx) {
        awaitEachGesture {
            awaitFirstDown()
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
                        val position = clampedStationScroll(index, cursor.names.size, rowPx, viewportPx)
                        cursor.noteLandedStation(cursor.names.getOrNull(position.index))
                        cursor.programmaticScroll = true
                        scope.launch {
                            try {
                                listState.scrollToItem(position.index, position.offset)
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

@Composable
private fun Modifier.listEdgeArrow(
    presenter: WebRadioPresenter,
    cursor: StationCharacterCursor,
    listState: LazyListState,
    toEnd: Boolean,
    rowPx: Int,
    viewportPx: Int,
): Modifier {
    val scope = rememberCoroutineScope()
    return pointerInput(cursor, listState, toEnd, rowPx, viewportPx) {
        awaitEachGesture {
            awaitFirstDown()
            presenter.clearListReturn()
            val target = cursor.beginEdge(
                toEnd,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset,
                rowPx,
                viewportPx,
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
                    val position = if (toEnd) {
                        bottomEdgeScroll(cursor.names.size, rowPx, viewportPx)
                    } else {
                        target
                    }
                    listState.scrollToItem(position.index, position.offset)
                } finally {
                    cursor.finishEdgeScroll()
                    cursor.programmaticScroll = false
                }
            }
        }
    }
}

private fun visibleStationName(listState: LazyListState, names: List<String>): String? {
    if (names.isEmpty()) return null
    return names.getOrNull(listState.firstVisibleItemIndex) ?: names.last()
}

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

private enum class StationNavMark { JumpTop, Previous, Next, JumpBottom }

@Composable
private fun StationNavIcon(mark: StationNavMark, modifier: Modifier) {
    Canvas(modifier) {
        val strokeWidth = 2.dp.toPx()
        val stroke = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Miter)
        val midX = size.width / 2f
        val chevronWidth = 16.dp.toPx()
        val chevronHeight = 8.dp.toPx()
        val gap = 3.dp.toPx()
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

/** Same 40 dp cell whether the logo is cached, still loading, or missing. */
@Composable
private fun StationListLogo(station: Station) {
    val request = StationLogoRequest(station.uuid, station.name, station.faviconUrl, station.homepage)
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

private val StationRowHeight = 46.dp
private val StationListViewport = 184.dp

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
private val StationLogoSize = 40.dp
private val StationBadgeWidth = 88.dp
private val LogoFallback = Color(0xFF2A2A2A)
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

@Composable
private fun FlashingPlayTriangle(modifier: Modifier, alignStart: Boolean) {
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

@Composable
private fun EqualizerBars(modifier: Modifier, alignStart: Boolean) {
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

/** Country name centered in the existing 42 dp cell. Long names stay on one line. */
@Composable
private fun CountryCell(item: MenuItem, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val focused = interaction.collectIsFocusedAsState().value
    val border = if (focused) FocusRing else TileBorder
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(42.dp)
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
