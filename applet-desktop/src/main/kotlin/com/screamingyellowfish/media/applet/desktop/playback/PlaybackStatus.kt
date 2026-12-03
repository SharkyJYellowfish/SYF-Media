package com.screamingyellowfish.media.applet.desktop.playback

/**
 * What the detail screen may show. The player keeps running when this value
 * is no longer on screen.
 */
internal sealed class PlaybackStatus {
    data object Idle : PlaybackStatus()

    data object Opening : PlaybackStatus()

    /** A connection retry is waiting. The selected station has not changed. */
    data object Reconnecting : PlaybackStatus()

    data object Playing : PlaybackStatus()

    data class Failed(val reason: String, val connectionTimeout: Boolean = false) : PlaybackStatus()
}
