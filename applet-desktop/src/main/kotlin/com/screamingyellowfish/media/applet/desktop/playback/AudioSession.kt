package com.screamingyellowfish.media.applet.desktop.playback

/**
 * One native player. [StationPlayback] is the only production caller.
 * [play], [ensureStarted], [setListener], [setVolume], [setMuted], and [release]
 * run on the playback worker. [stop] for an attempt bound runs on
 * `station-playback-stop`. [StationPlayback] waits for that stop to return
 * before it plays again or releases the session. The session does not hop
 * those calls.
 */
internal interface AudioSession {
    /** Null when the player is ready. Otherwise a failure type with no stream address in it. */
    fun ensureStarted(): String?

    /**
     * Starts [streamUrl] for [generation]. A newer generation replaces this one
     * inside the session; a late callback for an older generation is ignored by
     * [StationPlayback], not by the session. [stationName] is for the player
     * display and traces, not for choosing the stream. Called only from the
     * playback worker. Does not return until the native play request has been issued.
     *
     * @param streamUrl Address to open. Not logged by [StationPlayback].
     * @param generation Attempt identity supplied by [StationPlayback].
     * @param stationName Station label for the player. May be empty.
     */
    fun play(streamUrl: String, generation: Long, stationName: String)

    /**
     * Stops the current stream and leaves the native player allocated.
     * [StationPlayback.stopCurrent] calls this on the playback worker.
     * An accepted attempt bound calls it on `station-playback-stop` while the
     * matching [play] is still on the worker. [StationPlayback] does not start
     * another [play] or call [release] until that stop returns. Nothing in this
     * interface locks the session for that call.
     */
    fun stop()

    /** Application volume, 0 through 100. While muted this is remembered and not heard. */
    fun setVolume(level: Int)

    /** Mute or unmute without stopping playback. Unmute uses the current [setVolume] level. */
    fun setMuted(muted: Boolean)

    /**
     * Stops playback and releases the native player. Further calls are not expected.
     * [StationPlayback.release] calls this from the worker during process shutdown.
     */
    fun release()

    /**
     * Replaces the callback target. The session may invoke [listener] on a native
     * or player thread; [StationPlayback] posts the effect back onto its worker.
     * One listener is kept. There is no unregister other than replacing it.
     *
     * @param listener Receiver of playing, failure, and now-playing events.
     */
    fun setListener(listener: AudioSessionListener)
}

/**
 * Player events delivered to [StationPlayback]. Implementations must not touch
 * Compose state directly; the playback owner hops to the UI thread.
 */
internal interface AudioSessionListener {
    /**
     * The stream for [generation] has reached a playing state.
     * Called once per successful start, possibly from a player thread.
     *
     * @param generation The generation passed to [AudioSession.play].
     */
    fun onPlaying(generation: Long)

    /**
     * The attempt for [generation] failed. [type] is a short category with no URL.
     *
     * @param generation The generation that failed. Older generations are stale.
     * @param type Failure category such as a timeout or open error. No stream address.
     */
    fun onFailed(generation: Long, type: String)

    /**
     * Current-attempt stream text. Empty when the stream has no artist, title, or now-playing value.
     * [artworkUrl] is verified player artwork only. An ICY StreamUrl is not artwork.
     * [artist] and [song] are set only when the player supplied them as separate fields.
     */
    fun onNowPlaying(
        generation: Long,
        text: String,
        artworkUrl: String = "",
        artist: String = "",
        song: String = "",
    )
}
