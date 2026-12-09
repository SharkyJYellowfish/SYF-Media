/**
 * Now-playing layout for the desktop applet. Clicks go to [WebRadioPresenter].
 * This file does not own the player or the station directory. The station logo
 * and the track cover are separate loads. The star and More marks are drawn
 * and do not receive clicks. Header Back changes the screen and leaves playback running.
 */
package com.screamingyellowfish.media.applet.desktop

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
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
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Light ink for now-playing text and transport glyphs. */
private val PlayingInk = Color(0xFFF3F3F3)
/** Hairline around the transport group and between its cells. */
private val PlayingRule = Color(0xFFE6E6E6)
/** Filled portion of the volume track. */
private val VolumeCyan = Color(0xFF3DDCFF)
/** Unfilled portion of the volume track. */
private val VolumeTrack = Color(0xFF5A5A5A)
/** Skip and speaker glyph width inside a transport cell. */
private val TransportIconWidth = 36.dp
/** Skip and speaker glyph height inside a transport cell. */
private val TransportIconHeight = 28.dp
/** Volume slider width, centered on the 655 dp surface. */
private val VolumeSliderWidth = 180.dp

/**
 * Now-playing screen for [screen] on the 655×306 surface.
 * Back, retry, List, previous, mute, next, and the volume slider call [presenter].
 * The star and More marks are drawn and do not receive clicks. Header Back
 * changes the engine screen and leaves playback running.
 *
 * @param screen Detail identity. The station row is looked up in the presenter's snapshot.
 * @param presenter Navigation and playback owner. Read during composition on the EDT.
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

/**
 * Layout for now playing. Callers that are not the live presenter, such as previews,
 * pass the callbacks they want. Empty callbacks leave the connected controls inert.
 * The star and More marks stay non-interactive in every caller.
 *
 * @param name Station title, or the country name when the catalog row is missing.
 * @param genres One line from tags. Empty hides the line.
 * @param nowPlaying Stream text. Empty hides the line.
 * @param status Playback phase used for the indicator and status sentence.
 * @param secondsRemaining Countdown seconds, or null when no countdown is showing.
 * @param logoUrl Favicon URL. Empty skips a directory favicon and still allows homepage lookup.
 * @param onBack Header Back. Does not stop playback.
 * @param stationUuid Catalog uuid. Empty when the row is missing. Keys the logo request.
 * @param homepage Station home page used as a logo fallback.
 * @param artworkUrl Player artwork URL. Blank means no direct image URL.
 * @param trackArtist Separate artist field. Empty when the player did not supply one.
 * @param trackSong Separate title field. Empty when the player did not supply one.
 * @param catalogLookup True when a missing artwork URL may ask the album catalog.
 * @param onRetry Pressed from the timeout indicator.
 * @param onList Pressed from the List control. Returns to the originating list.
 * @param onPrevious Previous station in the loaded country list.
 * @param onNext Next station in the loaded country list.
 * @param muted True draws the speaker and sound arcs. False draws the outlined speaker with a slash.
 * @param onMute Toggles mute without stopping playback.
 * @param volume Application volume, 0 through 100.
 * @param onVolume Called with the new level while the slider is dragged.
 */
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
                val initializing = status is PlaybackStatus.Initializing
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
                } else if (initializing) {
                    InitializingDots(Modifier.size(18.dp, 14.dp))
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

/**
 * Station favicon behind the track cover. One [StationArtwork] is remembered for
 * the composition. [DisposableEffect] restarts when the uuid, favicon, or homepage
 * changes, clears the bitmap first, and cancels the previous request on dispose.
 * A newer load inside that artwork drops the older result.
 *
 * @param uuid Station uuid. Remember key for the bitmap and the request.
 * @param name Station name passed to logo resolution.
 * @param faviconUrl Directory favicon. Empty is allowed.
 * @param homepage Homepage fallback. Empty is allowed.
 */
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

/**
 * Track image drawn over the station logo. The remembered bitmap key includes
 * the now-playing text and artwork URL so a new track does not keep the previous picture.
 * Catalog lookup runs only when [catalogLookup] is true or [artworkUrl] is non-blank.
 * Leaving composition cancels the in-flight artwork request.
 *
 * @param stationUuid Station uuid passed into the artwork request.
 * @param nowPlaying Combined stream text. Used when artist and song were not split.
 * @param trackArtist Separate artist, or empty.
 * @param trackSong Separate title, or empty.
 * @param artworkUrl Direct image URL, or blank.
 * @param catalogLookup True allows a catalog search when there is no direct URL.
 */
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
                if (reason != null && avatarTraceLevel > 0) {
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

/**
 * Decodes logo or artwork bytes into a Compose bitmap. ICO payloads are reduced
 * to an embedded PNG first. A decode failure is traced with a short kind and returns null.
 * `Image.makeFromEncoded` and `toComposeImageBitmap` copy pixels into an immutable
 * bitmap and do not touch Swing. Callers may run this on a worker. The bitmap is
 * published to a row only from that row's UI callback.
 *
 * @param bytes Encoded image, or an ICO container.
 * @param source Trace label such as directory, catalog, or track. Not a URL.
 * @return The bitmap, or null when Skia rejects the bytes.
 */
internal fun decodeStationLogo(bytes: ByteArray, source: String = "directory", trace: Boolean = true): ImageBitmap? {
    val timing = ProfileSession.enabled
    val started = if (timing) System.nanoTime() else 0L
    val payload = embeddedPng(bytes) ?: bytes
    val image = try {
        org.jetbrains.skia.Image.makeFromEncoded(payload)?.toComposeImageBitmap()
    } catch (ex: Exception) {
        null
    }
    if (timing) {
        ProfileSession.logos.decode(image != null, System.nanoTime() - started, null)
    }
    val artwork = source == "catalog" || source == "track"
    val emit = trace && if (artwork) avatarTraceLevel > 0 else logoTraceLevel > 0
    if (emit && image == null) {
        DesktopTrace.event(
            "playback logo",
            "result=decode source=$source kind=${logoKind(payload)} bytes=${payload.size}",
        )
    } else if (emit) {
        DesktopTrace.event("playback logo", "result=displayed source=$source bytes=${payload.size}")
    }
    return image
}

/**
 * Short type name for a failed decode trace. Looks at magic bytes only.
 *
 * @param bytes Payload that failed to decode.
 * @return png, jpeg, gif, ico, markup, or other.
 */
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

/**
 * Status sentence under the title. Playing and failures return their own text
 * with no countdown. Initializing, opening, and reconnecting append `Ns` when
 * [secondsRemaining] is positive. The suffix is omitted when the countdown is
 * null or not positive, including after initialization ends.
 *
 * @param status Current playback phase.
 * @param secondsRemaining Remaining seconds, or null when the countdown is hidden.
 * @return The single status line.
 */
internal fun playbackStatusText(status: PlaybackStatus, secondsRemaining: Int?): String {
    val label = when (status) {
        PlaybackStatus.Idle, PlaybackStatus.Opening -> "Opening…"
        PlaybackStatus.Initializing -> "Initializing audio player…"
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

/**
 * Three dots in the status-indicator slot while the player is initializing.
 *
 * The dots stay at fixed positions: 2.5 dp wide, 2 dp apart, centered vertically
 * in the 18×14 slot. Only opacity changes. A 1200 ms linear cycle moves one
 * bright pulse from the left dot to the right dot. Each dot stays at least
 * 0.28 opacity between pulses. The [rememberInfiniteTransition] is discarded
 * when this composable leaves the tree, which is when initialization ends or
 * the now-playing screen leaves composition.
 *
 * @param modifier The 18×14 indicator slot.
 */
@Composable
private fun InitializingDots(modifier: Modifier) {
    val transition = rememberInfiniteTransition()
    val travel = transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1_200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
    )
    Canvas(modifier) {
        val diameter = 2.5.dp.toPx()
        val gap = 2.dp.toPx()
        var x = 0f
        val y = (size.height - diameter) / 2f
        repeat(3) { index ->
            drawCircle(
                color = PlayingInk.copy(alpha = initializingDotOpacity(travel.value, index)),
                radius = diameter / 2f,
                center = Offset(x + diameter / 2f, y + diameter / 2f),
            )
            x += diameter + gap
        }
    }
}

/**
 * Opacity of dot [index] at [travel] through the 1200 ms cycle.
 *
 * [travel] is 0 at the left dot and approaches 1 as the pulse passes the right
 * dot. The bright lobe is a cosine that reaches 0 at a quarter cycle away from
 * that dot. The result stays between 0.28 and 1.
 *
 * @param travel Cycle position from 0 inclusive to 1 exclusive.
 * @param index Dot index, 0, 1, or 2 from left to right.
 * @return Opacity for that dot.
 */
private fun initializingDotOpacity(travel: Float, index: Int): Float {
    val center = index / 3f
    var distance = abs(travel - center)
    if (distance > 0.5f) {
        distance = 1f - distance
    }
    val lobe = cos(distance * 2.0 * PI).coerceAtLeast(0.0)
    return 0.28f + 0.72f * lobe.toFloat()
}

/** Small WEB outline beside the artwork. Not clickable. */
@Composable
private fun WebBadge() {
    Box(
        modifier = Modifier.border(1.dp, PlayingInk).padding(horizontal = 4.dp, vertical = 1.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("WEB", color = PlayingInk, fontSize = 9.sp, lineHeight = 11.sp)
    }
}

/**
 * Outline star. Drawn only; favorites are not wired, so this has no click handler.
 *
 * @param modifier Size and position of the star slot.
 */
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

/**
 * List control under the artwork. Click calls [onClick], which returns to the
 * originating station list without stopping playback.
 *
 * @param onClick Invoked on press. No ripple is drawn.
 */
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

/** More glyph. Drawn only; no click handler is attached. */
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

/**
 * Previous, mute, and next in one bordered row. Each cell calls its callback.
 *
 * @param muted True draws the speaker and sound arcs. False draws the outlined speaker with a slash.
 * @param onPrevious Previous station.
 * @param onMute Toggle mute.
 * @param onNext Next station.
 */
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

/** Vertical hairline between transport cells. */
@Composable
private fun TransportDivider() {
    Box(Modifier.width(1.dp).height(48.dp)) {
        Canvas(Modifier.fillMaxSize()) {
            drawLine(PlayingRule, Offset(0f, 0f), Offset(0f, size.height), strokeWidth = 1.dp.toPx())
        }
    }
}

/**
 * One 72×48 transport hit target. [onClick] runs on press. [icon] is centered and is not itself clickable.
 *
 * @param onClick Cell action.
 * @param icon Glyph drawn in the cell.
 */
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

/**
 * Double triangle and a bar. [forward] points the triangles right and puts the bar on the right.
 *
 * @param forward True for next, false for previous.
 * @param modifier Icon bounds.
 */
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
        /**
         * Filled triangle from a vertical base to [tipX]. The top and bottom follow the icon's 8% inset.
         *
         * @param baseX x of the vertical edge.
         * @param tipX x of the point. A larger value points right.
         */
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

/**
 * Speaker glyph. The mark is the action the button will take.
 * Muted playback draws the previous unmuted speaker and sound arcs.
 * Unmuted playback outlines that same speaker body and draws a slash across it.
 *
 * @param muted True when playback is silenced.
 * @param modifier Icon bounds. The 36×28 dp transport slot.
 */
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
        val cy = size.height / 2f
        if (muted) {
            drawPath(body, PlayingInk)
            val wave = Stroke(width = 1.35.dp.toPx(), cap = StrokeCap.Round)
            val inner = size.width * 0.15f
            val outer = size.width * 0.34f
            /**
             * One sound arc opening to the right, centered on the speaker mouth.
             * The sweep is 84 degrees starting at -42 degrees.
             *
             * @param radius arc radius in pixels.
             */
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
            return@Canvas
        }
        // Same body as the filled speaker. The band is 1.5 dp thick inside that outline.
        // The slash runs lower-left to upper-right and stops short of the band.
        val strokeWidth = 1.5.dp.toPx()
        val outer = arrayOf(
            Offset(baseLeft, baseTop),
            Offset(baseRight, baseTop),
            Offset(mouthX, mouthTop),
            Offset(mouthX, mouthBottom),
            Offset(baseRight, baseBottom),
            Offset(baseLeft, baseBottom),
        )
        val count = outer.size
        var area = 0f
        for (index in outer.indices) {
            val next = outer[(index + 1) % count]
            area += outer[index].x * next.y - next.x * outer[index].y
        }
        val clockwise = area > 0f
        val shifted = Array(count) { index ->
            val start = outer[index]
            val end = outer[(index + 1) % count]
            val dx = end.x - start.x
            val dy = end.y - start.y
            val length = kotlin.math.sqrt(dx * dx + dy * dy).coerceAtLeast(0.001f)
            val nx = if (clockwise) -dy / length else dy / length
            val ny = if (clockwise) dx / length else -dx / length
            Offset(start.x + nx * strokeWidth, start.y + ny * strokeWidth) to
                Offset(end.x + nx * strokeWidth, end.y + ny * strokeWidth)
        }
        val inner = Array(count) { index ->
            val previous = shifted[(index + count - 1) % count]
            val current = shifted[index]
            val dax = previous.second.x - previous.first.x
            val day = previous.second.y - previous.first.y
            val dbx = current.second.x - current.first.x
            val dby = current.second.y - current.first.y
            val denom = dax * dby - day * dbx
            val t = ((current.first.x - previous.first.x) * dby - (current.first.y - previous.first.y) * dbx) / denom
            Offset(previous.first.x + dax * t, previous.first.y + day * t)
        }
        val origin = Offset(size.width * (4.2f / 36f), size.height * (17.92f / 28f))
        val aim = Offset(mouthX, size.height * (7.6f / 28f))
        val slashDx = aim.x - origin.x
        val slashDy = aim.y - origin.y
        val slashLength = kotlin.math.sqrt(slashDx * slashDx + slashDy * slashDy).coerceAtLeast(0.001f)
        val unitX = slashDx / slashLength
        val unitY = slashDy / slashLength
        fun distance(point: Offset): Float {
            return (point.x - origin.x) * unitY - (point.y - origin.y) * unitX
        }
        val crossings = ArrayList<Float>(2)
        for (index in outer.indices) {
            val start = outer[index]
            val end = outer[(index + 1) % count]
            val from = distance(start)
            val to = distance(end)
            if (from == 0f || from * to < 0f) {
                val t = if (from == to) 0f else from / (from - to)
                if (t in -0.001f..1.001f) {
                    val point = Offset(start.x + (end.x - start.x) * t, start.y + (end.y - start.y) * t)
                    crossings.add((point.x - origin.x) * unitX + (point.y - origin.y) * unitY)
                }
            }
        }
        crossings.sort()
        val extension = 1.75.dp.toPx()
        val slashStart = Offset(
            origin.x + unitX * (crossings.first() - extension),
            origin.y + unitY * (crossings.first() - extension),
        )
        val slashEnd = Offset(
            origin.x + unitX * (crossings.last() + extension),
            origin.y + unitY * (crossings.last() + extension),
        )
        val limit = strokeWidth / 2f + 1.15.dp.toPx()
        for (index in outer.indices) {
            val start = outer[index]
            val end = outer[(index + 1) % count]
            val innerStart = inner[index]
            val innerEnd = inner[(index + 1) % count]
            val from = distance(start)
            val to = distance(end)
            val span = to - from
            val kept = ArrayList<Pair<Float, Float>>(2)
            if (kotlin.math.abs(span) < 0.001f) {
                if (kotlin.math.abs(from) >= limit) {
                    kept.add(0f to 1f)
                }
            } else {
                val low = kotlin.math.min((limit - from) / span, (-limit - from) / span)
                val high = kotlin.math.max((limit - from) / span, (-limit - from) / span)
                if (low > 0f) {
                    kept.add(0f to kotlin.math.min(1f, low))
                }
                if (high < 1f) {
                    kept.add(kotlin.math.max(0f, high) to 1f)
                }
            }
            val edgeDx = end.x - start.x
            val edgeDy = end.y - start.y
            val edgeLength = kotlin.math.sqrt(edgeDx * edgeDx + edgeDy * edgeDy)
            for ((fromT, toT) in kept) {
                if ((toT - fromT) * edgeLength < strokeWidth * 0.5f) {
                    continue
                }
                fun cut(fromPoint: Offset, toPoint: Offset, t: Float): Offset {
                    return Offset(fromPoint.x + (toPoint.x - fromPoint.x) * t, fromPoint.y + (toPoint.y - fromPoint.y) * t)
                }
                val band = Path().apply {
                    moveTo(cut(start, end, fromT).x, cut(start, end, fromT).y)
                    lineTo(cut(start, end, toT).x, cut(start, end, toT).y)
                    lineTo(cut(innerStart, innerEnd, toT).x, cut(innerStart, innerEnd, toT).y)
                    lineTo(cut(innerStart, innerEnd, fromT).x, cut(innerStart, innerEnd, fromT).y)
                    close()
                }
                drawPath(band, PlayingInk)
            }
        }
        drawLine(PlayingInk, slashStart, slashEnd, strokeWidth, StrokeCap.Round)
    }
}

/**
 * Volume track from 0 to 100. Presses and drags call [onLevel] with the position
 * along the track. The quiet and loud speakers are marks, not buttons.
 *
 * @param level Current level, coerced into 0..100 for drawing.
 * @param onLevel New level while the pointer is down.
 * @param modifier Slider bounds, including the end speakers.
 */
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

/**
 * Pointer handler for the volume track. The down position sets the level immediately.
 * Each drag update consumes the change and sets the level again. The key is [onLevel],
 * so a new callback restarts the gesture detector.
 *
 * @param onLevel Receives 0 through 100.
 * @return This modifier plus the gesture.
 */
private fun Modifier.volumeInput(onLevel: (Int) -> Unit): Modifier {
    return pointerInput(onLevel) {
        awaitEachGesture {
            val down = awaitFirstDown()
            /**
             * Maps a pointer x in this component to a level from 0 through 100 and calls [onLevel].
             * A 6.dp thumb inset at each end is outside the travel.
             *
             * @param x pointer x in pixels.
             */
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

/**
 * Small speaker at a volume-slider end. [loud] adds one arc. Not clickable.
 *
 * @param loud True for the right-hand speaker.
 * @param modifier Icon bounds.
 */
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
