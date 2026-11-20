package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
    BrowseHeader(
        title = "Online radio",
        showBack = false,
        showSettings = screen.showsSettings,
        onBack = {},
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
    BrowseHeader(
        title = screen.title,
        showBack = true,
        showSettings = false,
        onBack = { presenter.back() },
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
    BrowseHeader(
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
    BrowseHeader(
        title = screen.countryName,
        showBack = true,
        showSettings = false,
        onBack = { presenter.back() },
    )
    Row(
        modifier = Modifier
            .offset(32.dp, 99.dp)
            .size(591.dp, 184.dp),
    ) {
        val listState = presenter.stationListState(screen.countryCode)
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxHeight(),
            verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(4.dp),
        ) {
            when (snapshot.status) {
                StationCatalog.Status.Loading -> if (snapshot.stations.isEmpty()) {
                    item {
                        Text("Loading stations…", color = TextPrimary, fontSize = 15.sp)
                    }
                }
                StationCatalog.Status.Error -> if (snapshot.stations.isEmpty()) {
                    item {
                        ErrorRow(snapshot.error ?: "Station directory failed.", onRetry = { presenter.retryStations() })
                    }
                }
                StationCatalog.Status.Ready -> if (snapshot.stations.isEmpty()) {
                    item {
                        Text("No stations found.", color = TextPrimary, fontSize = 15.sp)
                    }
                }
                StationCatalog.Status.Idle -> {}
            }
            lazyItems(snapshot.stations, key = { it.uuid }) { station ->
                StationRow(station, onClick = { presenter.select("station-" + station.uuid) })
            }
            if (snapshot.status == StationCatalog.Status.Loading && snapshot.stations.isNotEmpty()) {
                item {
                    Text("Loading more…", color = TextMuted, fontSize = 13.sp)
                }
            }
            if (snapshot.status == StationCatalog.Status.Error && snapshot.stations.isNotEmpty()) {
                item {
                    ErrorRow(snapshot.error ?: "Station directory failed.", onRetry = { presenter.retryStations() })
                }
            }
            if (snapshot.status == StationCatalog.Status.Ready && snapshot.hasMore) {
                item {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(42.dp)
                            .background(TileBackground)
                            .border(BorderStroke(1.dp, TileBorder))
                            .clickable { presenter.loadMoreStations() }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text("Load more", color = TextPrimary, fontSize = 15.sp)
                    }
                }
            }
        }
        VerticalScrollbar(
            adapter = rememberScrollbarAdapter(listState),
            modifier = Modifier.fillMaxHeight().width(12.dp).padding(start = 4.dp),
        )
    }
}

@Composable
private fun StationDetails(screen: AppScreen.StationDetail, presenter: WebRadioPresenter) {
    val station = presenter.stationSnapshot.stations.firstOrNull { it.uuid == screen.stationUuid }
    BrowseHeader(
        title = station?.name ?: screen.countryName,
        showBack = true,
        showSettings = false,
        onBack = { presenter.back() },
    )
    Column(
        modifier = Modifier
            .offset(32.dp, 99.dp)
            .width(591.dp),
    ) {
        if (station != null) {
            MetadataLine("Country", station.countryCode.ifEmpty { screen.countryCode })
            if (station.codec.isNotEmpty()) {
                MetadataLine("Codec", station.codec)
            }
            if (station.bitrate > 0) {
                MetadataLine("Bitrate", "${station.bitrate} kbps")
            }
            if (station.homepage.isNotEmpty()) {
                MetadataLine("Homepage", station.homepage)
            }
            Spacer(Modifier.height(12.dp))
        }
        Text(
            text = "Playback is not connected yet.",
            color = TextPrimary,
            fontSize = 16.sp,
        )
    }
}

@Composable
private fun MetadataLine(label: String, value: String) {
    Text(
        text = "$label: $value",
        color = TextPrimary,
        fontSize = 14.sp,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(bottom = 4.dp),
    )
}

@Composable
private fun StationRow(station: Station, onClick: () -> Unit) {
    val secondary = stationSecondary(station)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .background(TileBackground)
            .border(BorderStroke(1.dp, TileBorder))
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 4.dp),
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
private fun BrowseHeader(
    title: String,
    showBack: Boolean,
    showSettings: Boolean,
    onBack: () -> Unit,
) {
    Row(
        modifier = Modifier
            .offset(32.dp, 22.dp)
            .size(591.dp, 52.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (showBack) {
            Box(
                modifier = Modifier
                    .size(28.dp, 22.dp)
                    .clickable(onClick = onBack),
                contentAlignment = Alignment.Center,
            ) {
                BrowseIcons.Mark("back", TextPrimary, Modifier.size(22.dp, 18.dp), size = 22.dp)
            }
            Spacer(Modifier.width(12.dp))
        }
        Text(
            text = title,
            color = TextPrimary,
            fontSize = 18.sp,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (showSettings) {
            Box(
                modifier = Modifier
                    .size(18.dp)
                    .clickable { },
                contentAlignment = Alignment.Center,
            ) {
                BrowseIcons.Mark("gear", TextPrimary, Modifier.size(18.dp), size = 18.dp)
            }
        }
    }
    Box(
        Modifier
            .offset(32.dp, 74.dp)
            .size(591.dp, 1.dp)
            .background(Divider),
    )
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
        contentAlignment = Alignment.CenterStart,
    ) {
        Text(
            text = item.label,
            color = TextPrimary,
            fontSize = 15.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
