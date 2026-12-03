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
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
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
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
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
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.MenuItem
import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationCatalog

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
    AppletHeader(
        title = screen.countryName,
        showBack = true,
        showSettings = false,
        onBack = { presenter.back() },
        kind = HeaderKind.StationList,
    )
    val listState = presenter.stationListState(screen.countryCode)
    Row(
        modifier = Modifier
            .offset(32.dp, 99.dp)
            .size(591.dp, 184.dp)
            .stationListIdle(presenter, listState),
    ) {
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp),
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
            lazyItems(snapshot.stations, key = { it.uuid }) { station ->
                StationRow(
                    station,
                    playing = station.uuid == playingId,
                    onClick = { presenter.select("station-" + station.uuid) },
                )
            }
            if (snapshot.stations.isNotEmpty()) {
                item {
                    StationStatusRow(snapshot, onRetry = { presenter.retryStations() })
                }
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            modifier = Modifier.fillMaxHeight().width(12.dp).padding(start = 4.dp),
        )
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
): Modifier {
    val keyboardHeld = remember { intArrayOf(0) }
    LaunchedEffect(listState) {
        var held = false
        try {
            snapshotFlow { listState.isScrollInProgress }.collect { active ->
                if (active && !held) {
                    held = true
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
        .pointerInput(presenter) {
            awaitEachGesture {
                awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                presenter.beginStationListGesture()
                try {
                    var pressed = true
                    while (pressed) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        pressed = event.changes.any { it.pressed }
                    }
                } finally {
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

@Composable
private fun StationRow(station: Station, playing: Boolean, onClick: () -> Unit) {
    val secondary = stationSecondary(station)
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(TileBackground)
            .border(BorderStroke(1.dp, TileBorder))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.Center,
        ) {
            Text(
                text = station.name,
                color = TextPrimary,
                fontSize = 15.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (secondary.isNotEmpty()) {
                Text(
                    text = secondary,
                    color = TextMuted,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        PlaybackIndicator(playing, Modifier.padding(start = 8.dp).size(18.dp, 14.dp))
    }
}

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

private fun stationSecondary(station: Station): String {
    val parts = mutableListOf<String>()
    if (station.codec.isNotEmpty()) {
        parts += station.codec
    }
    if (station.bitrate > 0) {
        parts += "${station.bitrate} kbps"
    }
    return parts.joinToString(" · ")
}

@Composable
private fun StationStatusRow(snapshot: StationCatalog.Snapshot, onRetry: () -> Unit) {
    when (snapshot.status) {
        StationCatalog.Status.Loading, StationCatalog.Status.Idle -> {
            Text("Loading stations…", color = TextMuted, fontSize = 12.sp)
        }
        StationCatalog.Status.Complete -> {
            Text("${snapshot.stations.size} stations", color = TextMuted, fontSize = 12.sp)
        }
        StationCatalog.Status.Error -> {
            ErrorRow(snapshot.error ?: "Station directory failed.", onRetry = onRetry)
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
