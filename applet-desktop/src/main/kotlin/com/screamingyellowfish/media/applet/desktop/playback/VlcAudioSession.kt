package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.DesktopTrace
import uk.co.caprica.vlcj.factory.MediaPlayerFactory
import uk.co.caprica.vlcj.factory.discovery.NativeDiscovery
import uk.co.caprica.vlcj.log.LogEventListener
import uk.co.caprica.vlcj.log.LogLevel
import uk.co.caprica.vlcj.log.NativeLog
import com.screamingyellowfish.media.applet.desktop.playbackTrackSource
import com.screamingyellowfish.media.applet.desktop.playbackTrackText
import com.screamingyellowfish.media.applet.desktop.verifiedPlayerArtwork
import uk.co.caprica.vlcj.media.Media
import uk.co.caprica.vlcj.media.MediaEventAdapter
import uk.co.caprica.vlcj.media.MediaEventListener
import uk.co.caprica.vlcj.media.MediaStatistics
import uk.co.caprica.vlcj.media.Meta
import uk.co.caprica.vlcj.player.base.MediaPlayer
import uk.co.caprica.vlcj.player.base.MediaPlayerEventAdapter
import uk.co.caprica.vlcj.player.base.MediaPlayerEventListener

/**
 * Audio-only libvlc player. The factory is created with no video output and
 * the dummy interface, so VLC's own window is not opened. The installed VLC
 * tree is found by [InstalledVlcDirectory], not shipped in this jar.
 *
 * The factory, player, and native log are fields on purpose. vlcj requires
 * those objects to stay reachable while the native player is alive.
 */
internal class VlcAudioSession : AudioSession {
    private var factory: MediaPlayerFactory? = null
    private var player: MediaPlayer? = null
    private var nativeLog: NativeLog? = null
    private var listener: AudioSessionListener? = null
    private var events: MediaPlayerEventListener? = null
    private var mediaEvents: MediaEventListener? = null

    /**
     * Set from the native log for the play generation currently opening.
     * The error callback has no reason of its own; this is the classification
     * taken from log lines that arrived for that same generation.
     */
    @Volatile private var openingFailure: String? = null
    @Volatile private var openingGeneration: Long = 0
    private var stationLabel = ""
    private var icyText = ""
    private var icyArt = ""
    private var vlcArt = ""
    private var vlcArtTitle = ""
    private var lastPlayerText = ""
    private var streamAddress = ""
    private var lastArtist: String? = null
    private var lastTitle: String? = null
    private var lastNowPlaying: String? = null
    private val metaLock = Any()
    private var muted = false
    private var level = 100
    private val icyWatch = IcyTrackWatch { generation, text, artwork ->
        val label = synchronized(metaLock) {
            if (openingGeneration != generation) {
                return@IcyTrackWatch
            }
            icyText = text
            icyArt = suppliedArtwork(artwork)
            stationLabel
        }
        publishStored(generation, label, "icy")
    }

    override fun setListener(listener: AudioSessionListener) {
        this.listener = listener
    }

    override fun ensureStarted(): String? {
        if (player != null) {
            return null
        }
        return try {
            val created = MediaPlayerFactory(
                NativeDiscovery(),
                "--no-video",
                "--intf=dummy",
                // The install's plugins.dat is older than the plugin files, and
                // this process cannot rewrite Program Files. Skipping the cache
                // avoids the repeated stale-cache errors. The scan happens once
                // per process, before the recovery window starts.
                "--no-plugins-cache",
                // One connection attempt is owned by StationPlayback. VLC must
                // not add its own reconnect loop inside that attempt.
                "--ipv4-timeout=$ATTEMPT_TIMEOUT_MS",
                // VLC's metadata fetchers look up a cover by artist and title.
                // That can attach a different release, so they stay disabled.
                // A cover is used only when this stream supplies its address.
                "--no-metadata-network-access",
            )
            factory = created
            nativeLog = created.application().newLog()?.also { log ->
                log.level = LogLevel.ERROR
                log.addLogListener(redactingLog)
            }
            player = created.mediaPlayers().newMediaPlayer()
            DesktopTrace.event("playback libvlc ready", "pluginsCache=disabled ipv4TimeoutMs=$ATTEMPT_TIMEOUT_MS")
            null
        } catch (ex: Exception) {
            release()
            ex.javaClass.simpleName
        }
    }

    override fun play(streamUrl: String, generation: Long, stationName: String) {
        val mediaPlayer = player ?: throw IllegalStateException("Player was not started.")
        icyWatch.stop()
        synchronized(metaLock) {
            openingFailure = null
            openingGeneration = generation
            stationLabel = stationName
            streamAddress = streamUrl
            icyText = ""
            icyArt = ""
            vlcArt = ""
            vlcArtTitle = ""
            lastPlayerText = ""
            lastArtist = null
            lastTitle = null
            lastNowPlaying = null
        }
        val metaListener = object : MediaEventAdapter() {
            override fun mediaMetaChanged(media: Media, metaType: Meta) {
                if (
                    metaType != Meta.ARTIST &&
                    metaType != Meta.TITLE &&
                    metaType != Meta.NOW_PLAYING &&
                    metaType != Meta.ARTWORK_URL
                ) {
                    return
                }
                publishMeta(media.meta(), generation, stationName, metaType.name)
            }
        }
        val callback = object : MediaPlayerEventAdapter() {
            // mediaChanged is fired on this thread inside play(), before it
            // returns. vlcj 4.12.1 hands over the new media without retaining
            // it, so releasing that reference frees the media set_media is
            // still using and the next replacement crashes the player thread.
            // The listener is attached after play() returns instead.

            override fun playing(mediaPlayer: MediaPlayer) {
                reapplyOutput("playing")
                logAudio(mediaPlayer, "playing")
                listener?.onPlaying(generation)
                Thread({
                    try {
                        Thread.sleep(2_000)
                    } catch (_: InterruptedException) {
                        return@Thread
                    }
                    if (openingGeneration == generation) {
                        logAudio(mediaPlayer, "after-2s")
                    }
                }, "station-audio-stats").apply { isDaemon = true }.start()
            }

            override fun error(mediaPlayer: MediaPlayer) {
                val classified = if (openingGeneration == generation) openingFailure else null
                listener?.onFailed(generation, classified ?: "decoder-or-connection")
            }
        }
        events?.let { mediaPlayer.events().removeMediaPlayerEventListener(it) }
        events = callback
        mediaPlayer.events().addMediaPlayerEventListener(callback)
        applyOutput()
        val started = mediaPlayer.media().play(streamUrl)
        if (!started) {
            listener?.onFailed(generation, "start-rejected")
            return
        }
        mediaEvents?.let { mediaPlayer.media().events()?.removeMediaEventListener(it) }
        mediaEvents = metaListener
        mediaPlayer.media().events()?.addMediaEventListener(metaListener)
        mediaPlayer.media().meta()?.let { publishMeta(it, generation, stationName, "current") }
        icyWatch.start(streamUrl, generation)
        applyOutput()
    }

    override fun setVolume(level: Int) {
        this.level = level.coerceIn(0, 100)
        applyOutput()
    }

    override fun setMuted(muted: Boolean) {
        this.muted = muted
        applyOutput()
    }

    private fun applyOutput() {
        reapplyOutput("apply")
    }

    private fun reapplyOutput(whenLabel: String) {
        val audio = player?.audio() ?: return
        if (muted) {
            audio.setMute(true)
            DesktopTrace.event("playback audio", "when=$whenLabel level=$level mute=true heard=${audio.volume()}")
            return
        }
        val applied = audio.setVolume(level)
        audio.setMute(false)
        val heard = audio.volume()
        if (heard == 0 && level > 0) {
            audio.setVolume(level)
        }
        DesktopTrace.event(
            "playback audio",
            "when=$whenLabel level=$level heard=${audio.volume()} mute=${audio.isMute()} applied=$applied",
        )
    }

    private fun logAudio(mediaPlayer: MediaPlayer, whenLabel: String) {
        try {
            val audio = mediaPlayer.audio()
            val stats: MediaStatistics = mediaPlayer.media().info().statistics()
            val device = playbackDiagnosticDetail(audio.outputDevice()) ?: "redacted"
            DesktopTrace.event(
                "playback audio",
                "when=$whenLabel tracks=${audio.trackCount()} track=${audio.track()} device=$device " +
                    "decodedAudio=${stats.decodedAudio()} playedBuffers=${stats.audioBuffersPlayed()} " +
                    "lostBuffers=${stats.audioBuffersLost()} demuxBytes=${stats.demuxBytesRead()}",
            )
        } catch (ex: Exception) {
            DesktopTrace.event("playback audio", "when=$whenLabel error=${ex.javaClass.simpleName}")
        }
    }

    private fun publishMeta(meta: uk.co.caprica.vlcj.media.MetaApi, generation: Long, stationName: String, type: String) {
        synchronized(metaLock) {
            if (openingGeneration != generation) {
                return
            }
            lastArtist = meta.get(Meta.ARTIST)
            lastTitle = meta.get(Meta.TITLE)
            lastNowPlaying = meta.get(Meta.NOW_PLAYING)
            val playerText = playbackTrackText(lastArtist, lastTitle, lastNowPlaying, null, stationName)
            val artwork = suppliedArtwork(meta.get(Meta.ARTWORK_URL))
            when {
                artwork.isNotEmpty() -> {
                    vlcArt = artwork
                    vlcArtTitle = playerText
                }
                playerText != lastPlayerText && lastPlayerText.isNotEmpty() -> {
                    vlcArt = ""
                    vlcArtTitle = ""
                }
                vlcArt.isNotEmpty() && vlcArtTitle.isEmpty() && playerText.isNotEmpty() -> {
                    vlcArtTitle = playerText
                }
            }
            lastPlayerText = playerText
        }
        publishStored(generation, stationName, type)
    }

    /** http(s) address from the player's artwork field, never the stream address itself. */
    private fun suppliedArtwork(value: String?): String {
        val trimmed = value?.trim().orEmpty()
        val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase()
        if (scheme != "http" && scheme != "https") {
            return ""
        }
        if (trimmed.equals(streamAddress, ignoreCase = true)) {
            return ""
        }
        return trimmed
    }

    private fun publishStored(generation: Long, stationName: String, type: String) {
        val artist: String?
        val title: String?
        val nowPlaying: String?
        val icy: String
        val artwork: String
        synchronized(metaLock) {
            if (openingGeneration != generation) {
                return
            }
            artist = lastArtist
            title = lastTitle
            nowPlaying = lastNowPlaying
            icy = icyText
            val text = playbackTrackText(artist, title, nowPlaying, icy, stationName)
            artwork = verifiedPlayerArtwork(text, vlcArt, vlcArtTitle, icyArt)
        }
        val source = playbackTrackSource(artist, title, nowPlaying, icy, stationName)
        val text = playbackTrackText(artist, title, nowPlaying, icy, stationName)
        DesktopTrace.event(
            "playback metadata",
            "type=$type artist=${present(artist)} title=${present(title)} nowPlaying=${present(nowPlaying)} " +
                "titleIsStation=${sameStation(title, stationName)} nowPlayingIsStation=${sameStation(nowPlaying, stationName)} " +
                "displayed=$source artwork=${if (artwork.isEmpty()) 0 else 1} streamUrl=${if (icyArt.isEmpty()) 0 else 1}",
        )
        listener?.onNowPlaying(
            generation,
            text,
            artwork,
            artist = if (source == "artist-title") artist.orEmpty() else "",
            song = if (source == "artist-title") title.orEmpty() else "",
        )
    }

    override fun stop() {
        icyWatch.stop()
        player?.controls()?.stop()
    }

    override fun release() {
        icyWatch.stop()
        val currentPlayer = player
        val currentLog = nativeLog
        val currentFactory = factory
        player = null
        nativeLog = null
        factory = null
        events = null
        try {
            currentPlayer?.release()
        } catch (ex: Exception) {
            DesktopTrace.event("playback player release failed", "error=${ex.javaClass.simpleName}")
        }
        try {
            currentLog?.release()
        } catch (ex: Exception) {
            DesktopTrace.event("playback log release failed", "error=${ex.javaClass.simpleName}")
        }
        try {
            currentFactory?.release()
        } catch (ex: Exception) {
            DesktopTrace.event("playback factory release failed", "error=${ex.javaClass.simpleName}")
        }
    }

    private val redactingLog = LogEventListener { level, module, _, _, _, _, _, message ->
        val opening = connectionOpeningFailure(message)
        if (opening != null && openingGeneration != 0L) {
            openingFailure = opening
        }
        val detail = playbackDiagnosticDetail(message)
        val moduleName = module ?: ""
        if (detail == null && !message.isNullOrBlank()) {
            DesktopTrace.event("playback native", "level=$level module=$moduleName redacted=true")
        } else if (detail != null) {
            DesktopTrace.event("playback native", "level=$level module=$moduleName detail=$detail")
        }
    }
}

private const val ATTEMPT_TIMEOUT_MS = 8_000

private fun present(value: String?): Int = if (value.isNullOrBlank()) 0 else 1

private fun sameStation(value: String?, stationName: String): Int {
    val station = stationName.trim()
    val text = value?.trim().orEmpty()
    return if (station.isNotEmpty() && text.equals(station, ignoreCase = true)) 1 else 0
}
