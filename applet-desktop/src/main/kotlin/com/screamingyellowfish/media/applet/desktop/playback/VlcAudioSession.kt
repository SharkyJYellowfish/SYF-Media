/**
 * Audio-only libvlc session used by [StationPlayback].
 *
 * [DesktopRuntime][com.screamingyellowfish.media.applet.desktop.DesktopRuntime] constructs one
 * through `StationPlayback(sessions = { VlcAudioSession() })`. [StationPlayback]
 * calls [play], [ensureStarted], [setListener], [setVolume], [setMuted], and
 * [release] on its playback worker. An accepted attempt bound calls [stop] on
 * `station-playback-stop`, and that path calls [icyWatch]'s [IcyTrackWatch.stop].
 * Native callbacks ([playing], [error], the media-meta listener, and [redactingLog])
 * may run on a libvlc thread. [reapplyOutput] runs from the worker and again from
 * [playing], so [muted] and [level] are read without a lock. This class does not
 * hop to Swing. The playback owner posts listener effects onto its own worker.
 *
 * The factory, player, and native log stay in fields so the garbage collector
 * does not collect them while the native player is alive. [release] drops those
 * references and then releases native objects in player, log, factory order.
 * [InstalledVlcDirectory] supplies the VLC tree through ServiceLoader. This jar
 * does not ship VLC.
 */
package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.DesktopTrace
import com.screamingyellowfish.media.applet.desktop.playbackTraceLevel
import com.screamingyellowfish.media.applet.desktop.tracePlayback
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
 *
 * The constructor does not load native code. [ensureStarted] does. One instance
 * is one factory and one player. [play] replaces the current media on that player.
 */
internal class VlcAudioSession : AudioSession {
    /**
     * Native factory, or null before [ensureStarted] and after [release].
     *
     * Kept reachable for the life of the native player. [release] nulls it before
     * calling the native release.
     */
    private var factory: MediaPlayerFactory? = null

    /**
     * The single media player, or null before [ensureStarted] and after [release].
     *
     * [play], [stop], and the volume methods no-op or throw when this is null.
     * [play] throws [IllegalStateException] if it is null.
     */
    private var player: MediaPlayer? = null

    /**
     * Native log attached at ERROR level, or null when logging could not be created or after [release].
     *
     * [redactingLog] is the only listener added. The field keeps the log reachable.
     */
    private var nativeLog: NativeLog? = null

    /**
     * The [StationPlayback] listener set by [setListener].
     *
     * Null until the owner calls [setListener]. Events before that are dropped.
     * There is no unregister other than replacing this reference. Not volatile;
     * [StationPlayback] sets it on the worker before [play].
     */
    private var listener: AudioSessionListener? = null

    /**
     * Player listener currently registered, so the next [play] can remove it.
     *
     * Replaced on every [play]. Nulled by [release] without an extra remove call;
     * [release] releases the player afterward.
     */
    private var events: MediaPlayerEventListener? = null

    /**
     * Media metadata listener registered after [play] returns.
     *
     * Removed from the current media at the start of the next successful [play],
     * after `media().play` returns. Nulled only as part of replacing it, not in [release].
     */
    private var mediaEvents: MediaEventListener? = null

    /**
     * Set from the native log for the play generation currently opening.
     * The error callback has no reason of its own; this is the classification
     * taken from log lines that arrived for that same generation.
     *
     * [play] clears it under [metaLock]. [redactingLog] writes it from the native
     * log thread when [openingGeneration] is non-zero. The log listener does not
     * check that the line belongs to a particular generation beyond that.
     * [error] reads it only when [openingGeneration] still equals the callback's generation.
     */
    @Volatile private var openingFailure: String? = null

    /**
     * Generation passed to the [play] that is in progress, or 0 before the first play and after no play has set it.
     *
     * [stop] and [release] do not reset it. [play] replaces it under [metaLock].
     * Callbacks compare it with the generation closed over by that [play].
     * Volatile so the log thread and the player thread see the write.
     */
    @Volatile private var openingGeneration: Long = 0

    /**
     * Station label from the latest [play].
     *
     * Passed into track-text selection. Not used to choose the stream. Read under
     * [metaLock] by the ICY callback. [play] writes it under the same lock.
     */
    private var stationLabel = ""

    /**
     * Latest ICY StreamTitle accepted for [openingGeneration].
     *
     * Empty after [play] resets metadata and when the ICY callback has not delivered a title.
     * Written under [metaLock].
     */
    private var icyText = ""

    /**
     * Latest ICY StreamUrl accepted for [openingGeneration], after [suppliedArtwork].
     *
     * Empty when the field was absent or was not an http(s) address distinct from
     * the stream. This is not published as album art by itself. [verifiedPlayerArtwork]
     * rejects player artwork that equals this value. Written under [metaLock].
     */
    private var icyArt = ""

    /**
     * Player artwork address bound to [vlcArtTitle], or empty when none is bound.
     *
     * [publishMeta] stores an http(s) artwork URL that is not the stream address.
     * A later player-text change without new artwork clears it. Written under [metaLock].
     */
    private var vlcArt = ""

    /**
     * Player now-playing text that [vlcArt] was stored with.
     *
     * [verifiedPlayerArtwork] keeps the art only when the text currently displayed
     * equals this string. Empty when art arrived before any player text. Written under [metaLock].
     */
    private var vlcArtTitle = ""

    /**
     * Previous player-derived now-playing text, used to notice a title change.
     *
     * When this is non-empty and the new player text differs, stored artwork is cleared
     * unless the same callback also supplied artwork. Written under [metaLock].
     */
    private var lastPlayerText = ""

    /**
     * Stream address of the latest [play].
     *
     * Compared, case-insensitively, with player and ICY artwork so the stream URL
     * is not treated as a cover. Not written to the trace. Written under [metaLock] in [play].
     */
    private var streamAddress = ""

    /**
     * Last `Meta.ARTIST` from the player, or null if that read returned null.
     *
     * Not trimmed here. [playbackTrackText] decides whether it is shown. Written under [metaLock].
     */
    private var lastArtist: String? = null

    /**
     * Last `Meta.TITLE` from the player, or null if that read returned null.
     *
     * Written under [metaLock]. A title equal to the station name is dropped later by [playbackTrackText].
     */
    private var lastTitle: String? = null

    /**
     * Last `Meta.NOW_PLAYING` from the player, or null if that read returned null.
     *
     * Written under [metaLock]. Used when artist and title do not both yield display text.
     */
    private var lastNowPlaying: String? = null

    /**
     * Guards the metadata fields and the ICY snapshot taken for [publishStored].
     *
     * Not held while calling [listener]. [openingGeneration] is also written under
     * this lock from [play], and read outside it from volatile accesses.
     */
    private val metaLock = Any()

    /**
     * Whether output is muted.
     *
     * Independent of [level]. [setMuted] stores it and [reapplyOutput] calls the
     * player mute control. A station change does not clear it; [StationPlayback]
     * passes the remembered mute into the next [play]. Plain field, written from
     * the playback worker. [playing] calls [reapplyOutput] from the player callback,
     * which may be a different thread. There is no lock around this field.
     */
    private var muted = false

    /**
     * Application volume, 0 through 100, default 100 until [setVolume].
     *
     * Clamped in [setVolume]. While [muted] is true the player is muted and this
     * level is not what is heard. [reapplyOutput] writes it when not muted, and
     * writes it a second time if the player still reports 0 for a positive level.
     * Same threading as [muted]: no lock, and the playing callback can read it.
     */
    private var level = 100

    /**
     * ICY reader for the stream [play] last started.
     *
     * [play] stops it before resetting metadata and starts it again only after
     * `media().play` returns true. [stop] and [release] stop it. The callback
     * ignores a generation that is no longer [openingGeneration], then stores the
     * title and validated StreamUrl under [metaLock] and publishes with source `icy`.
     */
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

    /**
     * Replace the callback target.
     *
     * One listener is kept. [StationPlayback] calls this from the worker before
     * [ensureStarted] returns the session. Later native events call into [listener]
     * on whatever thread vlcj uses.
     *
     * @param listener Receiver of playing, failure, and now-playing events.
     */
    override fun setListener(listener: AudioSessionListener) {
        this.listener = listener
    }

    /**
     * Create the factory, native log, and player once.
     *
     * Returns null when [player] already exists or when creation finishes.
     * On [Exception], [release] runs and the exception's simple class name is
     * returned. That string is a failure type with no stream address.
     * Options are no video, the dummy interface, no plugin cache, an IPv4
     * timeout of [ATTEMPT_TIMEOUT_MS], and no metadata network access. The cache
     * flag avoids rewriting a stale `plugins.dat` under Program Files. The timeout
     * is this process's VLC connect timeout; [StationPlayback] still bounds the
     * attempt itself. Metadata network access stays off so VLC does not look up
     * a cover by artist and title. The native log level is [LogLevel.ERROR].
     *
     * Called from the playback worker. The first call is the cold start
     * [StationPlayback] times before it arms the recovery window.
     * [Exception] from creation is caught here and returned as the simple class
     * name, after [release]. [Error], including [UnsatisfiedLinkError] and
     * [NoClassDefFoundError], is not caught here. [StationPlayback.readySession]
     * reports a [LinkageError] as an unavailable player and releases this session
     * once. Any other [Error] is released once and rethrown.
     *
     * @return Null when the player is ready. Otherwise an exception simple name. No URL is included.
     */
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
            tracePlayback("playback libvlc ready") { "pluginsCache=disabled ipv4TimeoutMs=$ATTEMPT_TIMEOUT_MS" }
            null
        } catch (ex: Exception) {
            release()
            ex.javaClass.simpleName
        }
    }

    /**
     * Open [streamUrl] for [generation] on the existing player.
     *
     * Throws [IllegalStateException] when [ensureStarted] has not left a player.
     * Stops the ICY watch, then under [metaLock] clears the opening failure and
     * the stored title, artwork, and player metadata, and records [generation],
     * [stationName], and [streamUrl].
     *
     * The previous player listener is removed and the new one is added before
     * `media().play`. The media metadata listener is attached only after `play`
     * returns true. vlcj 4.12.1 fires media-changed on this thread inside `play`
     * and hands over the new media without retaining it, so releasing that media
     * from a listener inside `play` frees it while `set_media` is still using it.
     * That is why the metadata listener is not registered before `play` returns.
     *
     * Volume and mute are applied before `play` and again after a successful start.
     * A false return from `play` reports `start-rejected` and does not start ICY.
     * A true return publishes whatever metadata is already on the media, then
     * starts [icyWatch]. Does not return until `play` has returned.
     *
     * @param streamUrl Address passed to libvlc. Not logged by this method.
     * @param generation Attempt identity from [StationPlayback]. Closed over by the listeners added here.
     * @param stationName Label for now-playing text. May be empty. Not used to choose the stream.
     * @throws IllegalStateException When [player] is null.
     */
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
            /**
             * Publish artist, title, now-playing, or artwork when one of those keys changes.
             *
             * Other meta types return without publishing. Runs on the thread vlcj
             * uses for media events. [publishMeta] ignores the call when [generation]
             * is no longer [openingGeneration].
             *
             * @param media Media whose metadata changed.
             * @param metaType Key that changed.
             */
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

            /**
             * The player entered the playing state for this [play].
             *
             * Reapplies mute and volume, traces audio counters, and notifies
             * [listener]. Then starts a daemon thread named `station-audio-stats`
             * that sleeps two seconds and traces again if [openingGeneration] is
             * still [generation]. That sleep is not cancelled by [stop] or [release].
             * An interrupt during the sleep returns without the second trace.
             * [StationPlayback] treats a late [AudioSessionListener.onPlaying] as stale
             * when the generation no longer matches.
             *
             * @param mediaPlayer Player that started. The same instance [play] captured.
             */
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

            /**
             * The player reported an error for this [play].
             *
             * If [openingGeneration] is still [generation], the type is [openingFailure]
             * when the log listener stored one, otherwise `decoder-or-connection`.
             * A log line classified by [connectionOpeningFailure] therefore becomes
             * `name-resolution` or `connection`. This callback does not retry.
             * [StationPlayback] decides retry from the type string.
             *
             * @param mediaPlayer Player that failed.
             */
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

    /**
     * Remember [level] and apply it unless muted.
     *
     * Clamped to 0..100 before [applyOutput]. While [muted] is true, [reapplyOutput]
     * mutes and does not treat this call as an unmute. [StationPlayback] also
     * remembers the level across stations and across mute.
     *
     * @param level Requested application volume. Values outside 0..100 are clamped.
     */
    override fun setVolume(level: Int) {
        this.level = level.coerceIn(0, 100)
        applyOutput()
    }

    /**
     * Mute or unmute without stopping playback.
     *
     * Stores [muted] and calls [applyOutput]. Unmute uses the current [level],
     * including a level changed while muted. Does not release the player.
     *
     * @param muted True to silence output. False to apply [level].
     */
    override fun setMuted(muted: Boolean) {
        this.muted = muted
        applyOutput()
    }

    /**
     * Apply the stored mute and level to the player.
     *
     * Delegates to [reapplyOutput] with the label `apply`. No-ops when [player] has no audio.
     */
    private fun applyOutput() {
        reapplyOutput("apply")
    }

    /**
     * Write mute, or volume then unmute, and trace the values the player reports.
     *
     * When [muted] is true, sets mute and returns without writing [level].
     * Otherwise sets [level], clears mute, and if the player then reports volume 0
     * while [level] is positive, sets [level] once more. The trace records the
     * requested level, the volume read back, the mute flag, and whether `setVolume`
     * returned true. [whenLabel] distinguishes the call site. No-ops when audio is null.
     *
     * Called from the playback worker via [applyOutput] and from [playing], which
     * may be a player thread. [muted] and [level] are read with no lock.
     *
     * @param whenLabel Trace token such as `apply` or `playing`.
     */
    private fun reapplyOutput(whenLabel: String) {
        val audio = player?.audio() ?: return
        if (muted) {
            audio.setMute(true)
            tracePlayback("playback audio") { "when=$whenLabel level=$level mute=true heard=${audio.volume()}" }
            return
        }
        val applied = audio.setVolume(level)
        audio.setMute(false)
        val heard = audio.volume()
        if (heard == 0 && level > 0) {
            audio.setVolume(level)
        }
        tracePlayback("playback audio") {
            "when=$whenLabel level=$level heard=${audio.volume()} mute=${audio.isMute()} applied=$applied"
        }
    }

    /**
     * Trace track counts and demux counters for [whenLabel].
     *
     * The output device is passed through [playbackDiagnosticDetail], so an address-like
     * device string is omitted and the trace says `redacted`. An exception while
     * reading stats is traced as its simple class name and not rethrown.
     *
     * @param mediaPlayer Player to query.
     * @param whenLabel `playing` or `after-2s`.
     */
    private fun logAudio(mediaPlayer: MediaPlayer, whenLabel: String) {
        if (playbackTraceLevel <= 0) {
            return
        }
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

    /**
     * Store player metadata for [generation] and publish the combined now-playing text.
     *
     * Returns immediately when [openingGeneration] has moved on. Reads artist, title,
     * now-playing, and artwork URL. Artwork is kept only after [suppliedArtwork].
     * When that address is non-empty it is bound to the current player text.
     * When the player text changes and this callback has no artwork, the previous
     * artwork binding is cleared. When artwork is stored with an empty title and
     * a later callback has player text but no new artwork URL, the title is attached
     * to the existing artwork. Those field updates stay inside [metaLock].
     * [publishStored] is called after that lock is released.
     *
     * @param meta Player metadata API for the current media.
     * @param generation Generation this callback was registered for.
     * @param stationName Station label closed over by [play].
     * @param type Trace token: a [uk.co.caprica.vlcj.media.Meta] name, or `current` for the snapshot taken after `play` returns.
     */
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

    /**
     * http(s) address from the player's artwork field, never the stream address itself.
     *
     * Blank, non-http(s), and a value equal to [streamAddress] ignoring case return empty.
     * The comparison uses the stream address stored for the current [play], not the station logo.
     * [StationPlayback] applies a further check against the station's own URLs.
     *
     * @param value Raw artwork or ICY StreamUrl. May be null.
     * @return The trimmed http(s) address, or empty when it is missing, not http(s), or equal to [streamAddress].
     */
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

    /**
     * Notify [listener] with the stored player fields and ICY title.
     *
     * Returns without notifying when [openingGeneration] is no longer [generation].
     * Display text comes from [playbackTrackText]: player artist, title, and
     * now-playing first, then the ICY title. Artwork comes from [verifiedPlayerArtwork],
     * which keeps [vlcArt] only when it is bound to that same display text and is
     * not equal to the ICY StreamUrl. Separate artist and song are passed only when
     * [playbackTrackSource] is `artist-title`. Otherwise those arguments are empty
     * and the combined text still goes out.
     *
     * The trace uses 0/1 flags. `streamUrl` in that line is 1 when [icyArt] is
     * non-empty. The address itself is not written.
     *
     * @param generation Generation that produced the stored fields.
     * @param stationName Station label passed to [playbackTrackText].
     * @param type Trace token for which callback published.
     */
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
        tracePlayback("playback metadata") {
            "type=$type artist=${present(artist)} title=${present(title)} nowPlaying=${present(nowPlaying)} " +
                "titleIsStation=${sameStation(title, stationName)} nowPlayingIsStation=${sameStation(nowPlaying, stationName)} " +
                "displayed=$source artwork=${if (artwork.isEmpty()) 0 else 1} streamUrl=${if (icyArt.isEmpty()) 0 else 1}"
        }
        listener?.onNowPlaying(
            generation,
            text,
            artwork,
            artist = if (source == "artist-title") artist.orEmpty() else "",
            song = if (source == "artist-title") title.orEmpty() else "",
        )
    }

    /**
     * Stop ICY reads and stop the current media.
     *
     * Leaves the factory and player allocated. A null player skips the player stop.
     * Does not clear [openingGeneration] or the metadata fields.
     * [StationPlayback] calls this on the playback worker from [StationPlayback.stopCurrent],
     * and on `station-playback-stop` when an attempt bound commits. The bound stop
     * targets the session that is inside [play]. This method does not take a lock.
     * libvlc is not given a second [play] on this player until [stop] returns.
     */
    override fun stop() {
        icyWatch.stop()
        player?.controls()?.stop()
    }

    /**
     * Stop ICY reads and release the player, the native log, and the factory.
     *
     * Fields are nulled before the native release calls so a re-entrant [release]
     * does not release the same objects twice. [icyWatch.stop] runs first and is
     * not inside those tries. Each native release is in its own try. [Exception]
     * from a native release is traced and the next object is still released.
     * [Error] from a native release is not caught. [events] is cleared. The media
     * listener is not removed separately. Further [play] calls are not expected;
     * [ensureStarted] would construct a new factory if [player] is null.
     */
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

    /**
     * Native ERROR log listener.
     *
     * When [connectionOpeningFailure] recognizes the line and [openingGeneration]
     * is non-zero, the category is stored in [openingFailure] for the error callback.
     * The line is not matched to a generation. A line that arrives after a newer
     * [play] has set [openingGeneration] can therefore overwrite that play's category.
     * [playbackDiagnosticDetail] either yields a short detail or the trace records
     * `redacted=true`. A null or blank message produces no trace event.
     */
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

/**
 * IPv4 connect timeout passed to libvlc as `--ipv4-timeout`.
 *
 * Eight seconds. [StationPlayback]'s per-attempt bound uses the same number in
 * a different constant. This file does not read that constant. Nothing here
 * keeps the two values equal.
 */
private const val ATTEMPT_TIMEOUT_MS = 8_000

/**
 * Trace flag for a metadata field.
 *
 * @param value Player field. Null and blank are absent.
 * @return 0 when [value] is null or blank, otherwise 1.
 */
private fun present(value: String?): Int = if (value.isNullOrBlank()) 0 else 1

/**
 * Trace flag for a metadata field that repeats the station name.
 *
 * Both sides are trimmed. Comparison ignores case. An empty station name is never a match.
 *
 * @param value Player field. May be null.
 * @param stationName Station label supplied to [VlcAudioSession.play].
 * @return 1 when both are non-empty and equal ignoring case. Otherwise 0.
 */
private fun sameStation(value: String?, stationName: String): Int {
    val station = stationName.trim()
    val text = value?.trim().orEmpty()
    return if (station.isNotEmpty() && text.equals(station, ignoreCase = true)) 1 else 0
}
