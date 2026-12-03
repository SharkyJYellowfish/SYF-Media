package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import com.screamingyellowfish.media.engine.AppScreen
import javax.swing.SwingUtilities
import kotlin.math.cos
import kotlin.math.sin

private val PlayingInk = Color(0xFFF3F3F3)
private val PlayingRule = Color(0xFFE6E6E6)
private val VolumeCyan = Color(0xFF3DDCFF)
private val VolumeTrack = Color(0xFF5A5A5A)
private val TransportIconWidth = 36.dp
private val TransportIconHeight = 28.dp
private val VolumeSliderWidth = 180.dp

/**
 * Approved station-playing arrangement on the existing 655×306 surface.
 * Pictured controls are drawn only. Header Back leaves playback running.
 */
@Composable
internal fun StationPlaying(screen: AppScreen.StationDetail, presenter: WebRadioPresenter) {
    val station = presenter.stationSnapshot.stations.firstOrNull { it.uuid == screen.stationUuid }
    StationPlayingContent(
        name = station?.name ?: screen.countryName,
        genres = stationGenreLine(station?.tags.orEmpty()),
        nowPlaying = presenter.playback.nowPlaying,
        status = presenter.playback.status,
        secondsRemaining = presenter.playback.secondsRemaining,
        logoUrl = station?.faviconUrl.orEmpty(),
        stationUuid = station?.uuid.orEmpty(),
        homepage = station?.homepage.orEmpty(),
        artworkUrl = presenter.playback.trackArtworkUrl,
        trackArtist = presenter.playback.trackArtist,
        trackSong = presenter.playback.trackSong,
        catalogLookup = true,
        onBack = { presenter.back() },
        onRetry = { presenter.retryConnection() },
        onList = { presenter.showOriginatingList() },
        onPrevious = { presenter.previousStation() },
        onNext = { presenter.nextStation() },
        muted = presenter.playback.muted,
        onMute = { presenter.toggleMute() },
        volume = presenter.playback.volume,
        onVolume = { presenter.setVolume(it) },
    )
}

@Composable
internal fun StationPlayingContent(
    name: String,
    genres: String,
    nowPlaying: String,
    status: PlaybackStatus,
    secondsRemaining: Int?,
    logoUrl: String,
    onBack: () -> Unit,
    stationUuid: String = "",
    homepage: String = "",
    artworkUrl: String = "",
    trackArtist: String = "",
    trackSong: String = "",
    catalogLookup: Boolean = false,
    onRetry: () -> Unit = {},
    onList: () -> Unit = {},
    onPrevious: () -> Unit = {},
    onNext: () -> Unit = {},
    muted: Boolean = false,
    onMute: () -> Unit = {},
    volume: Int = 100,
    onVolume: (Int) -> Unit = {},
) {
    NowPlayingHeader(onBack)
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, 84.dp)
            .size(HeaderMetrics.Width, 150.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = name,
                color = PlayingInk,
                fontSize = 22.sp,
                fontWeight = FontWeight.Medium,
                lineHeight = 26.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (genres.isNotEmpty()) {
                Text(
                    text = genres,
                    color = PlayingInk,
                    fontSize = 13.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
            if (nowPlaying.isNotEmpty()) {
                Text(
                    text = nowPlaying,
                    color = PlayingInk,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 8.dp),
                )
            }
            Row(
                modifier = Modifier
                    .padding(top = 6.dp)
                    .fillMaxWidth()
                    .then(if (status is PlaybackStatus.Failed && status.connectionTimeout) Modifier.height(IntrinsicSize.Min) else Modifier),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val connecting = status is PlaybackStatus.Opening || status is PlaybackStatus.Reconnecting
                val timedOut = status is PlaybackStatus.Failed && status.connectionTimeout
                if (timedOut) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .width(26.dp)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                onClick = onRetry,
                            ),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        PlaybackIndicator(
                            playing = false,
                            alignStart = true,
                            modifier = Modifier.padding(end = 8.dp).size(18.dp, 14.dp),
                        )
                    }
                } else {
                    PlaybackIndicator(
                        playing = status is PlaybackStatus.Playing,
                        connecting = connecting,
                        alignStart = true,
                        modifier = Modifier.size(18.dp, 14.dp),
                    )
                }
                Text(
                    text = playbackStatusText(status, secondsRemaining),
                    color = PlayingInk,
                    fontSize = 15.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(start = if (timedOut) 0.dp else 8.dp).weight(1f),
                )
            }
        }
        Row(
            modifier = Modifier.padding(top = 6.dp),
            verticalAlignment = Alignment.Top,
        ) {
            WebBadge()
            StarMark(Modifier.padding(start = 10.dp).size(16.dp))
            Box(Modifier.padding(start = 12.dp).size(144.dp)) {
                StationLogo(stationUuid, name, logoUrl, homepage)
                TrackCover(stationUuid, nowPlaying, trackArtist, trackSong, artworkUrl, catalogLookup)
            }
        }
    }
    Row(
        modifier = Modifier
            .offset(HeaderMetrics.OriginX, 232.dp)
            .size(HeaderMetrics.Width, 56.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        ListMark(onList)
        Spacer(Modifier.weight(1f))
        TransportMark(muted, onPrevious, onMute, onNext)
        Spacer(Modifier.weight(1f))
        MoreMark()
    }
    VolumeSlider(
        level = volume,
        onLevel = onVolume,
        modifier = Modifier
            .offset(HeaderMetrics.OriginX + (HeaderMetrics.Width - VolumeSliderWidth) / 2, 204.dp)
            .size(VolumeSliderWidth, 32.dp),
    )
}

@Composable
private fun StationLogo(uuid: String, name: String, faviconUrl: String, homepage: String) {
    var image by remember(uuid) { mutableStateOf<ImageBitmap?>(null) }
    val artwork = remember {
        StationArtwork(
            resolve = ::productionResolve,
            decode = ::decodeStationLogo,
            onUi = { runnable ->
                if (SwingUtilities.isEventDispatchThread()) runnable.run() else SwingUtilities.invokeLater(runnable)
            },
            worker = stationArtworkExecutor,
        )
    }
    DisposableEffect(uuid, faviconUrl, homepage) {
        image = null
        artwork.load(StationLogoRequest(uuid, name, faviconUrl, homepage)) { image = it }
        onDispose { artwork.cancel() }
    }
    val current = image ?: return
    Image(
        bitmap = current,
        contentDescription = null,
        modifier = Modifier.fillMaxSize(),
        contentScale = ContentScale.Fit,
    )
}

@Composable
private fun TrackCover(
    stationUuid: String,
    nowPlaying: String,
    trackArtist: String,
    trackSong: String,
    artworkUrl: String,
    catalogLookup: Boolean,
) {
    var image by remember(stationUuid, nowPlaying, trackArtist, trackSong, artworkUrl) {
        mutableStateOf<ImageBitmap?>(null)
    }
    val artwork = remember {
        StationArtwork(
            resolve = { request, cancelled, slot ->
                if (request.homepage == "catalog") {
                    val decision = sharedAlbumCatalog.resolve(
                        TrackIdentity(request.name, request.faviconUrl),
                        cancelled,
                        slot,
                    )
                    val matched = decision as? CatalogDecision.Matched
                    matched?.bytes?.let { ResolvedLogo(it, "catalog") }
                } else {
                    resolveTrackArtwork(request.faviconUrl, productionArtworkCache(), cancelled, slot)
                        ?.let { ResolvedLogo(it, "track") }
                }
            },
            decode = { bytes, source -> decodeStationLogo(bytes, source) },
            onUi = { runnable ->
                if (SwingUtilities.isEventDispatchThread()) runnable.run() else SwingUtilities.invokeLater(runnable)
            },
            worker = trackArtworkExecutor,
        )
    }
    DisposableEffect(stationUuid, nowPlaying, trackArtist, trackSong, artworkUrl, catalogLookup) {
        image = null
        val request = if (catalogLookup || artworkUrl.isNotBlank()) {
            playingArtworkRequest(stationUuid, trackArtist, trackSong, nowPlaying, artworkUrl)
        } else {
            null
        }
        if (request == null) {
            artwork.cancel()
            if (catalogLookup && artworkUrl.isBlank() && nowPlaying.isNotBlank()) {
                val reason = catalogSkipReason(trackArtist, trackSong, nowPlaying)
                if (reason != null) {
                    DesktopTrace.event("playback artwork", "result=absent reason=$reason source=catalog")
                }
            }
        } else {
            artwork.load(request) { image = it }
        }
        onDispose { artwork.cancel() }
    }
    val current = image ?: return
    Image(
        bitmap = current,
        contentDescription = null,
        modifier = Modifier.fillMaxSize(),
        contentScale = ContentScale.Fit,
    )
}

internal fun decodeStationLogo(bytes: ByteArray, source: String = "directory"): ImageBitmap? {
    val payload = embeddedPng(bytes) ?: bytes
    val image = try {
        org.jetbrains.skia.Image.makeFromEncoded(payload)?.toComposeImageBitmap()
    } catch (ex: Exception) {
        null
    }
    if (image == null) {
        DesktopTrace.event(
            "playback logo",
            "result=decode source=$source kind=${logoKind(payload)} bytes=${payload.size}",
        )
    } else {
        DesktopTrace.event("playback logo", "result=displayed source=$source bytes=${payload.size}")
    }
    return image
}

private fun logoKind(bytes: ByteArray): String {
    return when {
        bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte() -> "png"
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() -> "jpeg"
        bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() -> "gif"
        bytes.size >= 4 && bytes[0] == 0x00.toByte() && bytes[1] == 0x00.toByte() && bytes[2] == 0x01.toByte() -> "ico"
        bytes.size >= 1 && bytes[0] == '<'.code.toByte() -> "markup"
        else -> "other"
    }
}

private fun playbackStatusText(status: PlaybackStatus, secondsRemaining: Int?): String {
    val label = when (status) {
        PlaybackStatus.Idle, PlaybackStatus.Opening -> "Opening…"
        PlaybackStatus.Reconnecting -> "Reconnecting…"
        PlaybackStatus.Playing -> return "Playing"
        is PlaybackStatus.Failed -> return status.reason
    }
    val seconds = secondsRemaining ?: return label
    if (seconds <= 0) {
        return label
    }
    return "$label ${seconds}s"
}

@Composable
private fun WebBadge() {
    Box(
        modifier = Modifier.border(1.dp, PlayingInk).padding(horizontal = 4.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("WEB", color = PlayingInk, fontSize = 9.sp, lineHeight = 11.sp)
    }
}

@Composable
private fun StarMark(modifier: Modifier) {
    Canvas(modifier) {
        val path = Path()
        val cx = size.width / 2f
        val cy = size.height / 2f
        val strokeWidth = 1.2.dp.toPx()
        // The tip sits half a stroke inside the slot so its outer edge meets the artwork top.
        val outer = size.minDimension / 2f - strokeWidth / 2f
        val inner = outer * 0.42f
        for (point in 0 until 10) {
            val radius = if (point % 2 == 0) outer else inner
            val angle = Math.toRadians(-90.0 + point * 36.0)
            val x = cx + cos(angle).toFloat() * radius
            val y = cy + sin(angle).toFloat() * radius
            if (point == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        path.close()
        drawPath(path, PlayingInk, style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round))
    }
}

@Composable
private fun ListMark(onClick: () -> Unit) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.width(56.dp).clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick,
        ),
    ) {
        Canvas(Modifier.size(18.dp, 12.dp)) {
            val stroke = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val path = Path().apply {
                moveTo(size.width * 0.15f, size.height * 0.8f)
                lineTo(size.width / 2f, size.height * 0.15f)
                lineTo(size.width * 0.85f, size.height * 0.8f)
            }
            drawPath(path, PlayingInk, style = stroke)
        }
        Text("List", color = PlayingInk, fontSize = 13.sp)
    }
}

@Composable
private fun MoreMark() {
    Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.width(56.dp)) {
        Canvas(Modifier.size(22.dp, 8.dp)) {
            val y = size.height / 2f
            val radius = 1.6.dp.toPx()
            drawCircle(PlayingInk, radius, Offset(size.width * 0.2f, y))
            drawCircle(PlayingInk, radius, Offset(size.width * 0.5f, y))
            drawCircle(PlayingInk, radius, Offset(size.width * 0.8f, y))
        }
        Text("More", color = PlayingInk, fontSize = 13.sp, modifier = Modifier.padding(top = 2.dp))
    }
}

@Composable
private fun TransportMark(
    muted: Boolean,
    onPrevious: () -> Unit,
    onMute: () -> Unit,
    onNext: () -> Unit,
) {
    Row(
        modifier = Modifier
            .height(48.dp)
            .border(1.dp, PlayingRule),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TransportCell(onPrevious) { SkipMark(forward = false, Modifier.size(TransportIconWidth, TransportIconHeight)) }
        TransportDivider()
        TransportCell(onMute) { SpeakerMark(muted, Modifier.size(TransportIconWidth, TransportIconHeight)) }
        TransportDivider()
        TransportCell(onNext) { SkipMark(forward = true, Modifier.size(TransportIconWidth, TransportIconHeight)) }
    }
}

@Composable
private fun TransportDivider() {
    Box(Modifier.width(1.dp).height(48.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            drawLine(PlayingRule, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1.dp.toPx())
        }
    }
}

@Composable
private fun TransportCell(onClick: () -> Unit, icon: @Composable () -> Unit) {
    Box(
        Modifier.size(72.dp, 48.dp).clickable(
            interactionSource = remember { MutableInteractionSource() },
            indication = null,
            onClick = onClick,
        ),
        contentAlignment = Alignment.Center,
    ) {
        icon()
    }
}

@Composable
private fun SkipMark(forward: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val top = size.height * 0.08f
        val bottom = size.height * 0.92f
        val midY = size.height / 2f
        val gap = size.width * 0.10f
        val triW = size.width * 0.28f
        val barW = 1.5.dp.toPx()
        val content = triW * 2f + gap * 2f + barW
        val origin = (size.width - content) / 2f
        fun triangle(baseX: Float, tipX: Float) {
            val path = Path().apply {
                moveTo(baseX, top)
                lineTo(tipX, midY)
                lineTo(baseX, bottom)
                close()
            }
            drawPath(path, PlayingInk)
        }
        if (forward) {
            triangle(origin, origin + triW)
            val second = origin + triW + gap
            triangle(second, second + triW)
            drawRect(PlayingInk, Offset(second + triW + gap, top), Size(barW, bottom - top))
        } else {
            drawRect(PlayingInk, Offset(origin, top), Size(barW, bottom - top))
            val firstTip = origin + barW + gap
            triangle(firstTip + triW, firstTip)
            val secondTip = firstTip + triW + gap
            triangle(secondTip + triW, secondTip)
        }
    }
}

@Composable
private fun SpeakerMark(muted: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val baseLeft = size.width * 0.05f
        val baseRight = size.width * 0.24f
        val baseTop = size.height * 0.36f
        val baseBottom = size.height * 0.64f
        val mouthX = size.width * 0.48f
        val mouthTop = size.height * 0.12f
        val mouthBottom = size.height * 0.88f
        val body = Path().apply {
            moveTo(baseLeft, baseTop)
            lineTo(baseRight, baseTop)
            lineTo(mouthX, mouthTop)
            lineTo(mouthX, mouthBottom)
            lineTo(baseRight, baseBottom)
            lineTo(baseLeft, baseBottom)
            close()
        }
        drawPath(body, PlayingInk)
        val cy = size.height / 2f
        if (muted) {
            drawLine(
                PlayingInk,
                Offset(mouthX + size.width * 0.12f, size.height * 0.18f),
                Offset(size.width * 0.94f, size.height * 0.82f),
                1.5.dp.toPx(),
                StrokeCap.Round,
            )
            return@Canvas
        }
        val wave = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round)
        val inner = size.width * 0.15f
        val outer = size.width * 0.34f
        fun arc(radius: Float) {
            drawArc(
                color = PlayingInk,
                startAngle = -42f,
                sweepAngle = 84f,
                useCenter = false,
                topLeft = Offset(mouthX - radius, cy - radius),
                size = Size(radius * 2f, radius * 2f),
                style = wave,
            )
        }
        arc(inner)
        arc(outer)
    }
}

@Composable
private fun VolumeSlider(level: Int, onLevel: (Int) -> Unit, modifier: Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        MiniSpeaker(loud = false, Modifier.size(10.dp, 8.dp))
        Box(
            Modifier
                .padding(horizontal = 6.dp)
                .weight(1f)
                .fillMaxHeight()
                .volumeInput(onLevel),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val fraction = level.coerceIn(0, 100) / 100f
                val trackHeight = 4.dp.toPx()
                val thumbRadius = 6.dp.toPx()
                val top = (size.height - trackHeight) / 2f
                val travel = (size.width - thumbRadius * 2f).coerceAtLeast(1f)
                val thumbX = thumbRadius + travel * fraction
                val radius = CornerRadius(trackHeight / 2f)
                drawRoundRect(VolumeTrack, Offset(0f, top), Size(size.width, trackHeight), radius)
                drawRoundRect(
                    VolumeCyan,
                    Offset(0f, top),
                    Size(thumbX.coerceAtLeast(trackHeight), trackHeight),
                    radius,
                )
                drawCircle(PlayingInk, thumbRadius, Offset(thumbX, size.height / 2f))
            }
        }
        MiniSpeaker(loud = true, Modifier.size(14.dp, 12.dp))
    }
}

private fun Modifier.volumeInput(onLevel: (Int) -> Unit): Modifier {
    return pointerInput(onLevel) {
        awaitEachGesture {
            val down = awaitFirstDown()
            fun apply(x: Float) {
                val thumb = 6.dp.toPx()
                val travel = (size.width - thumb * 2f).coerceAtLeast(1f)
                val fraction = ((x - thumb) / travel).coerceIn(0f, 1f)
                onLevel((fraction * 100f).toInt())
            }
            apply(down.position.x)
            drag(down.id) { change ->
                apply(change.position.x)
                change.consume()
            }
        }
    }
}

@Composable
private fun MiniSpeaker(loud: Boolean, modifier: Modifier) {
    Canvas(modifier) {
        val body = Path().apply {
            moveTo(size.width * 0.08f, size.height * 0.32f)
            lineTo(size.width * 0.34f, size.height * 0.32f)
            lineTo(size.width * 0.56f, size.height * 0.08f)
            lineTo(size.width * 0.56f, size.height * 0.92f)
            lineTo(size.width * 0.34f, size.height * 0.68f)
            lineTo(size.width * 0.08f, size.height * 0.68f)
            close()
        }
        drawPath(body, PlayingInk)
        if (!loud) {
            return@Canvas
        }
        val stroke = Stroke(width = 1.2.dp.toPx(), cap = StrokeCap.Round)
        drawArc(
            color = PlayingInk,
            startAngle = -40f,
            sweepAngle = 80f,
            useCenter = false,
            topLeft = Offset(size.width * 0.48f, size.height * 0.18f),
            size = Size(size.width * 0.34f, size.height * 0.64f),
            style = stroke,
        )
    }
}
