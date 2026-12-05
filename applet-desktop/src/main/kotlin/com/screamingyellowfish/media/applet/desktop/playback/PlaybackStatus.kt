/**
 * Phases the station detail screen can show for the current selection.
 *
 * [StationPlayback] owns the current value and is the only writer in this module.
 * The presenter and detail screen read it. The native player is not owned here;
 * [StationPlayback] keeps the session when the screen that displayed a phase is gone.
 * Values are immutable and have no lock. [StationPlayback] assigns them on its UI
 * callback, which defaults to the Swing event thread.
 */
package com.screamingyellowfish.media.applet.desktop.playback

/**
 * What the detail screen may show. The player keeps running when this value
 * is no longer on screen.
 *
 * [StationPlayback.status] holds one instance. [Idle] is the value at construction.
 * Later publishes replace it with [Initializing], [Opening], [Reconnecting], [Playing], or [Failed].
 */
internal sealed class PlaybackStatus {
    /**
     * No selection has been published yet.
     *
     * This is the initial [StationPlayback.status]. No method in [StationPlayback]
     * assigns it again after construction.
     */
    data object Idle : PlaybackStatus()

    /**
     * The audio player is being constructed for this selection.
     *
     * [StationPlayback] publishes this when no session exists yet, before
     * [com.screamingyellowfish.media.applet.desktop.playback.AudioSession.ensureStarted]
     * returns. The recovery window is not armed. The detail screen shows
     * `Initializing audio player…` and the three-dot indicator. The same `Ns`
     * countdown shows the time left on the initialization deadline. That deadline
     * is [com.screamingyellowfish.media.applet.desktop.playback.PLAYBACK_RECOVERY_WINDOW_MS]
     * and is not the opening recovery window.
     * A selection that already has a session does not enter this phase.
     */
    data object Initializing : PlaybackStatus()

    /**
     * The stream is opening and the recovery countdown is active.
     *
     * Published after a session is ready for the current selection, and again
     * by [StationPlayback.replace] when a session already exists. A stalled open
     * stays here until a failure callback or the recovery deadline publishes
     * another phase. Player construction uses [Initializing] and does not arm
     * this phase.
     */
    data object Opening : PlaybackStatus()

    /**
     * A connection retry is waiting. The selected station has not changed.
     *
     * Published when an opening failure of the current selection is still inside
     * the recovery window. The next open is either queued on the retry timer or
     * left for the recovery deadline when less than one retry delay remains.
     */
    data object Reconnecting : PlaybackStatus()

    /**
     * The current attempt reported playing.
     *
     * [StationPlayback] clears the recovery countdown before publishing this.
     * Browsing away from the detail screen does not change it.
     */
    data object Playing : PlaybackStatus()

    /**
     * The selection is not playing.
     *
     * [reason] is the sentence the detail screen shows. [connectionTimeout] is set
     * by [StationPlayback] only when a connection-opening failure closes the
     * recovery window. That flag is what allows one [StationPlayback.retryTimedOutConnection].
     *
     * @param reason Sentence stored for the screen.
     * @param connectionTimeout True for a recovery-window failure. Defaults to false.
     * @property reason Sentence for the screen. [StationPlayback] does not put a stream address in this string.
     * @property connectionTimeout True when the recovery window closed on a connection-opening failure. While the published status is this failure, one retry click is accepted.
     */
    data class Failed(val reason: String, val connectionTimeout: Boolean = false) : PlaybackStatus()
}
