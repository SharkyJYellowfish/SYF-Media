package com.screamingyellowfish.media.applet.desktop.playback

/**
 * One native player. [StationPlayback] is the only caller, and it calls these
 * methods on its own worker thread.
 */
internal interface AudioSession {
    /** Null when the player is ready. Otherwise a failure type with no stream address in it. */
    fun ensureStarted(): String?

    fun play(streamUrl: String, generation: Long, stationName: String)

    fun stop()

    /** Application volume, 0 through 100. While muted this is remembered and not heard. */
    fun setVolume(level: Int)

    /** Mute or unmute without stopping playback. Unmute uses the current [setVolume] level. */
    fun setMuted(muted: Boolean)

    fun release()

    fun setListener(listener: AudioSessionListener)
}

internal interface AudioSessionListener {
    fun onPlaying(generation: Long)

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
