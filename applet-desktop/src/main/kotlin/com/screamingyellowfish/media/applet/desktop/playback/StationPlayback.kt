/**
 * Process-owned station playback and its recovery clock.
 *
 * [com.screamingyellowfish.media.applet.desktop.DesktopRuntime] holds one
 * [StationPlayback] for the process. That owner is the only production caller of
 * [AudioSession]. Session calls normally run on a single daemon worker named
 * `station-playback`. [AudioSession.stop] for an attempt that exceeds its bound runs
 * on a daemon thread named `station-playback-stop`, not on the retry scheduler, so a
 * blocked native stop cannot hold the recovery deadline. The stop is tied to the
 * [AttemptLease] that was installed for that play. The worker does not start another
 * play, or release that session, until the accepted stop returns. Retry delays, the
 * recovery deadline, the countdown tick, and the bound callback itself run on
 * [RetryTiming], which by default is another daemon thread named
 * `station-playback-retry`. Native player callbacks may arrive on a player thread.
 * Effects that touch the session are posted back with [enqueue].
 * Compose state is written on [StationPlayback.onUi], which defaults to the
 * Swing event thread. [recoveryLock] covers the window, the attempt token, the
 * pending retry tickets, and the active lease. It is not held across native
 * session calls. Cancelling a ticket does not stop a callback that has started;
 * that callback re-checks the lease and the selection under [recoveryLock].
 *
 * A newer [StationPlayback.replace] bumps [StationPlayback.newest] and leaves a
 * single pending request. The worker drops a request whose token is no longer
 * newest, including after a slow player start. Connection-opening failures of
 * the same selection retry until [PLAYBACK_ATTEMPTS] or [PLAYBACK_RECOVERY_WINDOW_MS].
 * Player initialization is timed, and the recovery window is armed only after
 * [AudioSession.ensureStarted] has returned. While that first session is missing,
 * the current selection is [PlaybackStatus.Initializing] and counts down
 * [PLAYBACK_RECOVERY_WINDOW_MS]. That initialization deadline is its own timer.
 * It is cancelled when the player becomes ready, the selection changes, or the
 * owner is released. Opening then arms a separate full recovery window.
 * A prepared session skips initialization. A failure of construction or of that start, including a
 * [LinkageError], publishes that the audio player is unavailable for the
 * selection that is still current. It does not arm the
 * window and does not enter the connection retry loop. Any other [Error] from
 * initialization is not reported as that unavailable player. Mute and volume
 * are remembered on this owner and reapplied to each open; they do not stop
 * the stream.
 *
 * [currentAttempt] drops a generation that is not [attemptToken].
 */
package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.DesktopTrace
import com.screamingyellowfish.media.applet.desktop.avatarTraceLevel
import com.screamingyellowfish.media.applet.desktop.tracePlayback
import com.screamingyellowfish.media.engine.Station
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.swing.SwingUtilities

/**
 * Cancels a retry or recovery deadline that has not run yet.
 *
 * [LiveRetryTiming] cancels the scheduled future without interrupting a task
 * that has already started. Tests use the same shape to drop a stored callback.
 * The ticket does not own a thread.
 */
internal fun interface RetryTicket {
    /**
     * Drop the scheduled task if it has not started.
     *
     * A task that is already running is left running by [LiveRetryTiming].
     * Callers still re-check [StationPlayback.newest] and the recovery window
     * inside the task.
     */
    fun cancel()
}

/**
 * Monotonic time source. Recovery uses this instead of the wall clock.
 *
 * [StationPlayback] reads it under [StationPlayback]'s recovery lock when arming
 * a window and when computing time left. The default is [System.nanoTime].
 * Tests pass a clock they can move without sleeping.
 */
internal fun interface PlaybackClock {
    /**
     * Monotonic nanoseconds, the same scale as [System.nanoTime].
     *
     * [StationPlayback] subtracts this from the window start. It is not compared
     * with wall-clock time. A test clock may jump backward or forward; the
     * recovery math uses whatever value is returned.
     *
     * @return Nanoseconds for [nanosLeft][StationPlayback]. The owner does not require the value to increase.
     */
    fun nanoTime(): Long
}

/**
 * Schedules the wait between connection attempts. The wait is not the UI
 * thread and not the player thread, so a new station can cancel it.
 *
 * Also used for the recovery deadline, the countdown tick, and the per-attempt
 * bound. [StationPlayback] does not assume the callback runs on the playback
 * worker. Callbacks that touch the session post back onto that worker, except
 * the attempt bound, which calls [AudioSession.stop] on this scheduler's thread.
 */
internal interface RetryTiming {
    /**
     * Run [task] after [delayMs] milliseconds.
     *
     * The default implementation uses a single daemon scheduler. A delay of zero
     * is still a scheduled task, not an inline call. Cancelling the returned
     * ticket is how [StationPlayback.replace] drops a wait for an older station.
     *
     * @param delayMs Delay before [task]. [StationPlayback] passes retry, window, tick, and attempt-bound delays.
     * @param task Work to run later. May run concurrently with the playback worker.
     * @return A ticket whose [RetryTicket.cancel] drops [task] if it has not started.
     */
    fun schedule(delayMs: Long, task: () -> Unit): RetryTicket

    /**
     * Stop accepting waits.
     *
     * [StationPlayback.release] calls this after the worker release attempt.
     * The default does not wait for a task that has already started and does not
     * interrupt it. The empty body is the override used by tests that are not given a timer.
     */
    fun shutdown() {}
}

/**
 * Process-owned playback. One worker serializes native calls. A newer station
 * selection replaces the pending request, so a slow open cannot finish on an
 * older stream after a later selection. A connection-open failure of the same
 * station is retried until its recovery window ends. The detail screen only
 * reads [status].
 *
 * Public methods other than the state reads return without waiting for the
 * player, except [release] and [awaitIdle]. [release] is the process shutdown
 * path and is safe to call once. [prepare] asks the worker to construct the
 * session before any station is selected. [sessions] is invoked on that worker,
 * either from [prepare] or from the first [replace] if preparation has not
 * finished, and again after [abandonSession].
 *
 * @param sessions Factory for one [AudioSession]. Called on the playback worker, not from the constructor.
 * @param onUi Where [status], the countdown, and now-playing text are written. Default posts to Swing unless already on that thread.
 * @param retries Timer for retries, the recovery deadline, countdown ticks, and the per-attempt bound.
 * @param clock Monotonic clock for the recovery window. Not the wall clock.
 * @param volumes Level loaded in this constructor and written from [setVolume] on the caller thread.
 */
internal class StationPlayback(
    /**
     * Factory for the native session.
     *
     * Invoked on the worker from [prepare] or [readySession] when [session] is null.
     * A session that finishes [AudioSession.ensureStarted] is kept and reused until
     * [abandonSession] or [release]. A throw from the factory, or a session that
     * fails [AudioSession.ensureStarted], is not kept. The next explicit selection
     * calls this factory again. Preparation does not retry a failed factory.
     */
    private val sessions: () -> AudioSession,
    /**
     * UI publish callback.
     *
     * Defaults to running inline on the Swing event thread and [SwingUtilities.invokeLater]
     * otherwise. Tests pass `{ it.run() }` so state is visible when the worker call returns.
     * Publishes are not synchronized with each other beyond the callbacks the caller supplies.
     */
    private val onUi: (Runnable) -> Unit = { runnable ->
        if (SwingUtilities.isEventDispatchThread()) {
            runnable.run()
        } else {
            SwingUtilities.invokeLater(runnable)
        }
    },
    /**
     * Timer for recovery waits.
     *
     * Default is [LiveRetryTiming]. [replace] cancels the pending retry through this timer.
     * The timer thread is not the playback worker.
     */
    private val retries: RetryTiming = LiveRetryTiming(),
    /**
     * Clock read when a recovery window starts and when time left is computed.
     *
     * Default is [System.nanoTime]. A manual clock in tests does not by itself fire timers.
     */
    private val clock: PlaybackClock = PlaybackClock { System.nanoTime() },
    /**
     * Persistence for [outputLevel].
     *
     * [read][PlayerVolumeStore.read] runs on the constructing thread. [write][PlayerVolumeStore.write]
     * runs on the [setVolume] caller, before the worker applies the level.
     */
    private val volumes: PlayerVolumeStore = FilePlayerVolumeStore(),
) {
    /**
     * Phase the detail screen reads.
     *
     * Starts at [PlaybackStatus.Idle]. Later values are published on [onUi].
     * Private setter; callers change it through [replace], failures, and playing events.
     * The player is not stopped just because a screen stops reading this.
     */
    var status: PlaybackStatus by mutableStateOf(PlaybackStatus.Idle)
        private set

    /**
     * Artist and title for the current attempt. Empty after a station change.
     *
     * Cleared in [replace] and on failure before the UI callback runs. A late
     * now-playing event for an older generation does not fill it again.
     */
    var nowPlaying: String by mutableStateOf("")
        private set

    /**
     * Verified player artwork address for the current title. Empty when the
     * player did not supply one. This is not an ICY StreamUrl or a looked-up cover.
     *
     * [trackArtworkAddress] drops non-http(s) values and addresses that match the
     * station favicon, homepage, stream, or original URL. A repeated title with
     * an empty artwork argument keeps the address already shown.
     */
    var trackArtworkUrl: String by mutableStateOf("")
        private set

    /**
     * Player-supplied artist. Empty when the title arrived as one combined string.
     *
     * Cleared when the display text is blank and on station change. Not parsed out of [nowPlaying].
     */
    var trackArtist: String by mutableStateOf("")
        private set

    /**
     * Player-supplied song title. Empty when the title arrived as one combined string.
     *
     * Cleared with [trackArtist]. A combined ICY string stays in [nowPlaying] only.
     */
    var trackSong: String by mutableStateOf("")
        private set

    /**
     * Whole seconds left in the selection budget. Null once playback is resolved.
     *
     * Published while a recovery window is active and the attempt has not played.
     * [PlaybackStatus.Playing] and [PlaybackStatus.Failed] clear it on the UI callback.
     * The value comes from [countdownSeconds], which rounds up.
     */
    var secondsRemaining: Int? by mutableStateOf(null)
        private set

    /**
     * Station [status] describes. Updated with [status] on the UI thread.
     *
     * Set from [activeUuid] when the UI callback applies a status whose selection
     * is still [newest]. A callback queued for a selection that was replaced or
     * released before it runs does not write this field.
     */
    var stationId: String by mutableStateOf("")
        private set

    /**
     * Player mute. Station changes keep this value and do not stop playback.
     *
     * [toggleMute] flips it on the caller thread and applies it on the worker.
     * [replace] does not change it. The next [AudioSession.play] is followed by
     * [AudioSession.setMuted] with this value. Independent of [outputLevel].
     */
    var muted: Boolean by mutableStateOf(false)
        private set

    /**
     * Application volume, 0 through 100. Loaded before the first sound and kept across stations.
     *
     * The constructor value is [PlayerVolumeStore.read] clamped to 0..100. [setVolume]
     * updates it even while [muted] is true, writes the store, then applies it on
     * the worker. Unmute plays this level, not the level from when mute began.
     */
    var outputLevel: Int by mutableStateOf(volumes.read().coerceIn(0, 100))
        private set

    /**
     * [outputLevel] under the name the detail screen reads.
     *
     * Same stored integer. There is no second volume.
     */
    val volume: Int get() = outputLevel

    /**
     * One accepted click after a connection deadline. Cleared before the new attempt starts.
     *
     * Set in [publish] only when the new status is [PlaybackStatus.Failed] with
     * [PlaybackStatus.Failed.connectionTimeout]. [retryTimedOutConnection] clears it
     * under [recoveryLock] before calling [replace]. A second call sees it false.
     */
    private var acceptTimeoutRetry = false

    /**
     * Identity of the latest [replace] or [unavailable].
     *
     * Incremented under [recoveryLock]. Pending requests and recovery callbacks
     * compare against it and do nothing when they no longer match. Starts at 0,
     * so the first selection is 1. Not the same number as [attemptToken].
     */
    private val newest = AtomicLong()

    /**
     * Identity of the play attempt callbacks must match.
     *
     * [start] increments it when it decides to open. [replace], [unavailable],
     * [release], and failure handling increment it so a callback closed over the
     * old value fails [currentAttempt]. Zero is never a current attempt.
     * [onPlaying] does not increment it; a later failure of that same generation
     * is still current and is classified with [heardPlaying] already true.
     */
    private val attemptToken = AtomicLong()

    /**
     * The one request [drain] should open, or null when the worker has taken it.
     *
     * [replace] overwrites it. [drain] uses get-and-set null, so only the latest
     * request is started. A request that arrives during [start] stays here until
     * the drain loop iterates again.
     */
    private val pending = AtomicReference<Request?>(null)

    /**
     * True after the first [release] wins the compare-and-set.
     *
     * Later public calls return immediately. The worker, retry timer, and session
     * are shut down by that first call.
     */
    private val released = AtomicBoolean(false)

    /**
     * True after the first [prepare] accepts the request.
     *
     * A second [prepare] returns without queueing another [AudioSession.ensureStarted].
     * A failed preparation leaves this true so startup does not retry by itself.
     * [replace] can still construct a session later.
     */
    private val preparationRequested = AtomicBoolean(false)

    /**
     * Single-thread worker, replaced if [enqueue] sees [RejectedExecutionException] before release.
     *
     * The thread is a daemon named `station-playback`. Session methods run here.
     */
    private val worker = AtomicReference(newWorker())

    /**
     * Native session, or null before the first successful [readySession] and after [abandonSession] or [release].
     *
     * Read and written on the playback worker. The attempt-bound stop uses the
     * session stored in the [AttemptLease], not this field.
     */
    private var session: AudioSession? = null

    /**
     * True after a session has been stored, until [abandonSession] or [release] clears it.
     *
     * [replace] reads this on the caller thread to choose [PlaybackStatus.Initializing]
     * or [PlaybackStatus.Opening]. The worker writes it. A false value means the next
     * open still has to construct the player.
     */
    @Volatile
    private var playerPrepared = false

    /**
     * Play that [armAttemptBound] is allowed to stop, or null when no open is in progress.
     *
     * Installed on the worker immediately before [AudioSession.play] and cleared in
     * [finishLease] after that play returns and any accepted stop has finished.
     * The bound callback commits to a stop only while this reference is still the
     * lease it captured. Guarded by [recoveryLock].
     */
    private var activeLease: AttemptLease? = null

    /**
     * Runs [AudioSession.stop] for an accepted attempt bound.
     *
     * One daemon thread named `station-playback-stop`. The retry scheduler only
     * decides and submits, so a stop that blocks inside libvlc does not delay the
     * recovery deadline. [release] shuts it down without interrupting a stop that
     * has started. A second stop waits behind the first on this same thread.
     */
    private val attemptStop: ExecutorService = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "station-playback-stop").apply { isDaemon = true }
    }

    /**
     * Station captured by the latest [replace], including while a retry is waiting.
     *
     * Read by [scheduleRetryLocked] and [retryTimedOutConnection]. Cleared nowhere
     * except by a later [replace]. Not cleared on failure.
     */
    private var activeStation: Station? = null

    /**
     * Display text of the artwork currently kept for a repeated title.
     *
     * Empty after [clearNowPlaying]. When a now-playing event repeats this text
     * and supplies an empty accepted artwork URL, [shownArt] is kept.
     */
    private var shownTrack = ""

    /**
     * Accepted artwork URL kept for [shownTrack].
     *
     * Cleared when the display text is blank or when a different title arrives
     * without artwork. Not the station logo.
     */
    private var shownArt = ""

    /**
     * Uuid of [activeStation], copied for traces and for [stationId].
     *
     * Written under [recoveryLock] from [replace] and [start]. Volatile so trace
     * and publish reads off that lock see a completed write. May be empty.
     */
    @Volatile private var activeUuid = ""

    /**
     * Codec trace field for [activeStation], already passed through [traceField].
     *
     * Empty when the codec is blank or was redacted as an address. Not shown in the UI.
     */
    private var activeCodec = ""

    /**
     * 1-based attempt index of the request [start] last accepted.
     *
     * Included in traces as `attempt` out of [PLAYBACK_ATTEMPTS]. A scheduled retry
     * carries `attempt + 1` and this field updates when that retry enters [start].
     */
    private var attempt = 0

    /**
     * True after [onPlaying] accepts the current generation.
     *
     * Cleared at the start of [replace]. While true, opening failures are not
     * retried and the countdown stops. Volatile because the retry thread reads it
     * outside [recoveryLock] in some checks and inside it in others. [onPlaying]
     * writes it only under the lock.
     */
    @Volatile private var heardPlaying = false

    /**
     * Retry wait that has not run, or null.
     *
     * Cancelled by [replace], [release], and [closeRecoveryLocked]. The ticket's
     * task also re-checks the selection before enqueueing the next open.
     */
    private var pendingRetry: RetryTicket? = null

    /**
     * Recovery-window deadline, or null when no window is armed.
     *
     * Fires [onDeadline] after [PLAYBACK_RECOVERY_WINDOW_MS] on the retry timer,
     * measured from when it was scheduled. The default [PlaybackClock] and
     * [LiveRetryTiming] both use [System.nanoTime]. A test clock does not move
     * when the test fires the timer. A late timer run does not extend retries;
     * those re-check [nanosLeft].
     */
    private var pendingDeadline: RetryTicket? = null

    /**
     * Next countdown UI update, or null when the window is clear.
     *
     * [armTick] reschedules itself until [countdownActive] is false or no time remains.
     */
    private var pendingTick: RetryTicket? = null

    /**
     * Per-attempt stop bound, or null.
     *
     * Replaced each time [armAttemptBound] runs. [clearWindowLocked] cancels it.
     * A callback that has started still runs. It commits [AttemptLease.stopping]
     * only while that lease is current, then [AudioSession.stop] runs on [attemptStop].
     */
    private var pendingBound: RetryTicket? = null

    /**
     * Selection token whose recovery window is armed, or -1 when none is.
     *
     * Set to [newest] when the window starts. [clearWindowLocked] sets -1 so a late
     * event cannot treat the window as open. Volatile; written under [recoveryLock].
     */
    @Volatile private var windowSelection = -1L

    /**
     * [PlaybackClock.nanoTime] when the current window was armed, or -1 when none is.
     *
     * [nanosLeft] is this value plus [PLAYBACK_RECOVERY_WINDOW_NS] minus a later clock read.
     */
    @Volatile private var windowStart = -1L

    /**
     * Selection whose initialization countdown is running, or -1 when none is.
     *
     * Set when [PlaybackStatus.Initializing] is shown. Cleared when that phase
     * ends or the selection changes. This is not [windowSelection].
     */
    @Volatile private var initSelection = -1L

    /**
     * [PlaybackClock.nanoTime] when the initialization countdown started, or -1 when none is.
     *
     * The displayed length and [pendingInitDeadline] both use [PLAYBACK_RECOVERY_WINDOW_NS].
     * This is not [windowStart].
     */
    @Volatile private var initStart = -1L

    /**
     * Selection whose initialization deadline already fired, or -1 when none has.
     *
     * [start] drops a session that belongs to this token instead of opening it.
     */
    @Volatile private var initExpired = -1L

    /**
     * Next initialization-countdown update, or null when that countdown is clear.
     *
     * Cancelled with the initialization clock. It does not fire the recovery deadline.
     */
    private var pendingInitTick: RetryTicket? = null

    /**
     * Initialization deadline, or null when initialization is not being timed.
     *
     * Fires [onInitDeadline] after [PLAYBACK_RECOVERY_WINDOW_MS]. It is not [pendingDeadline].
     * Cancelled when initialization succeeds, the selection is replaced, or the owner is released.
     */
    private var pendingInitDeadline: RetryTicket? = null

    /**
     * Serializes recovery state: the window, [attemptToken] updates that share it,
     * [heardPlaying], retry tickets, and [acceptTimeoutRetry].
     *
     * Not held while calling the native session or [onUi]. Listener methods take
     * it only around the decision, then publish outside it.
     */
    private val recoveryLock = Any()

    /**
     * Generation of the latest now-playing publish or clear.
     *
     * The UI callback applies text only when this value is unchanged, so an older
     * posted update does not overwrite a newer clear or title.
     */
    private val nowPlayingEpoch = AtomicLong()

    /**
     * Status listeners registered with [observeStatus].
     *
     * Guarded by itself, not by [recoveryLock]. [publish] copies the list and
     * invokes it on [onUi]. [com.screamingyellowfish.media.applet.desktop.WebRadioPresenter]
     * registers one observer to refresh the station-list idle return.
     */
    private val statusObservers = mutableListOf<(PlaybackStatus) -> Unit>()

    /**
     * UI-thread notice after [status] changes. Used by the station-list idle return.
     *
     * The observer is stored under [statusObservers]'s lock and later invoked on
     * [onUi] with the status just published. It is not invoked on the caller of
     * this method. There is no unregister.
     *
     * @param observer Receives each status [publish] applies. Not called when that publish is skipped because the owner is released or the selection is no longer [newest].
     */
    internal fun observeStatus(observer: (PlaybackStatus) -> Unit) {
        synchronized(statusObservers) {
            statusObservers += observer
        }
    }

    /**
     * Session listener. Native threads may call it; decisions use [recoveryLock],
     * and UI writes go through [onUi].
     *
     * Installed once per session in [readySession]. The session does not filter
     * stale generations. These methods do.
     */
    private val listener = object : AudioSessionListener {
        /**
         * Accept playing for [generation] when it is still the current attempt.
         *
         * Under [recoveryLock], a stale or released generation returns without
         * changing state. A current one sets [heardPlaying] and [clearWindowLocked]
         * cancels the deadline, tick, and attempt bound. That clear does not cancel
         * [pendingRetry]. The retry task's own check sees [heardPlaying] and does not open again.
         * Then `playback playing` is traced and [PlaybackStatus.Playing] is published
         * outside the lock. This does not increment [attemptToken].
         *
         * @param generation Value passed to [AudioSession.play].
         * @throws Exception When [onUi] throws from [publish]. Not caught here.
         */
        override fun onPlaying(generation: Long) {
            val accepted = synchronized(recoveryLock) {
                if (!currentAttempt(generation)) {
                    false
                } else {
                    heardPlaying = true
                    clearWindowLocked()
                    true
                }
            }
            if (!accepted) {
                return
            }
            tracePlayback("playback playing") { traceFields() }
            publish(PlaybackStatus.Playing)
        }

        /**
         * Classify a failure of [generation] and either retry, wait, or finish.
         *
         * A generation that fails [currentAttempt] returns without publishing.
         * Otherwise [attemptToken] is incremented before the branch, so another
         * callback for this same generation is stale and cannot schedule a second retry.
         *
         * The failure is an opening failure when [heardPlaying] is false, [isConnectionOpening]
         * matches [type], and [windowSelection] equals [newest]. Opening failures with
         * [attempt] still below [PLAYBACK_ATTEMPTS] are retryable. Time left is compared
         * strictly: more than [RETRY_DELAY_NS] schedules a retry; more than zero but not
         * more than that delay publishes [PlaybackStatus.Reconnecting] without scheduling;
         * any other opening failure closes as a connection timeout. A non-opening type,
         * including a failure after playing has already been accepted, publishes
         * [PlaybackStatus.Failed] without [PlaybackStatus.Failed.connectionTimeout].
         * Now-playing text is cleared after the publish.
         *
         * @param generation Attempt that failed. Older generations return immediately.
         * @param type Category from the session. No stream address. See [isConnectionOpening].
         * @throws Exception When [onUi] throws from [publish] or [clearNowPlaying]. Not caught here.
         */
        override fun onFailed(generation: Long, type: String) {
            val outcome = synchronized(recoveryLock) {
                if (!currentAttempt(generation)) {
                    return
                }
                // This attempt's later events must not schedule another retry.
                attemptToken.incrementAndGet()
                val opening = !heardPlaying && isConnectionOpening(type) && windowSelection == newest.get()
                val retryable = opening && attempt < PLAYBACK_ATTEMPTS
                tracePlayback("playback attempt failed") { traceFields() + " type=$type retryable=$retryable" }
                // More than one retry delay schedules another open. A shorter remainder
                // only shows Reconnecting until the deadline. Other opening failures
                // close the window. Anything else is a final failure without connectionTimeout.
                when {
                    retryable && nanosLeft(newest.get()) > RETRY_DELAY_NS -> {
                        scheduleRetryLocked(type)
                        AttemptOutcome.RETRY
                    }
                    retryable && nanosLeft(newest.get()) > 0L -> AttemptOutcome.WAIT
                    opening -> {
                        closeRecoveryLocked()
                        AttemptOutcome.DEADLINE
                    }
                    else -> {
                        clearWindowLocked()
                        AttemptOutcome.FINAL
                    }
                }
            }
            when (outcome) {
                AttemptOutcome.RETRY, AttemptOutcome.WAIT -> publish(PlaybackStatus.Reconnecting)
                AttemptOutcome.DEADLINE -> finishDeadline()
                AttemptOutcome.FINAL -> {
                    DesktopTrace.event("playback failed", traceFields() + " type=$type")
                    publish(PlaybackStatus.Failed("Playback failed."))
                }
            }
            clearNowPlaying()
        }

        /**
         * Store now-playing text for [generation] when that attempt is still current.
         *
         * Blank [text] clears the remembered title and artwork. The same title with
         * an empty accepted artwork URL keeps [shownArt]. Any other text replaces
         * both. [artworkUrl] is accepted only by [trackArtworkAddress]. [artist] and
         * [song] are trimmed and published only when [text] is not blank. A stale
         * generation returns inside the lock and does not publish.
         *
         * @param generation Attempt the text belongs to.
         * @param text Display string. Blank clears the title fields.
         * @param artworkUrl Candidate cover. Empty keeps or clears art as described above.
         * @param artist Separate artist. Blank when the session sent a combined string.
         * @param song Separate song title. Blank when the session sent a combined string.
         * @throws Exception When [onUi] throws from [publishNowPlaying]. Not caught here.
         */
        override fun onNowPlaying(
            generation: Long,
            text: String,
            artworkUrl: String,
            artist: String,
            song: String,
        ) {
            val published = synchronized(recoveryLock) {
                if (!currentAttempt(generation)) {
                    return
                }
                val accepted = trackArtworkAddress(artworkUrl, activeStation)
                val art = when {
                    text.isBlank() -> {
                        shownTrack = ""
                        shownArt = ""
                        ""
                    }
                    text == shownTrack && accepted.isEmpty() -> shownArt
                    else -> {
                        shownTrack = text
                        shownArt = accepted
                        accepted
                    }
                }
                PublishedTrack(text, art, artist.trim(), song.trim())
            }
            publishNowPlaying(generation, published)
        }
    }

    /**
     * Construct the native session on the playback worker before a station is selected.
     *
     * Returns on the caller without waiting. [DesktopRuntime.run] calls this from
     * the protocol thread after the listening line, so the handshake, the Compose
     * surface, and directory loads do not wait for libvlc. The worker is the only
     * thread that calls [sessions] and [AudioSession.ensureStarted].
     *
     * One process gets one initialization. A second call returns. A [replace] that
     * arrives while [AudioSession.ensureStarted] is still blocked waits behind it
     * on the same worker, shows [PlaybackStatus.Initializing], and opens only when
     * that selection is still current. Preparation does not choose a station, call
     * [AudioSession.play], arm the initialization countdown, or arm stream recovery.
     *
     * Failure before a selection drops the partial session, leaves [status] at
     * [PlaybackStatus.Idle], and does not try again. The next [replace] may
     * construct a player. Failure while a selection is waiting publishes the
     * existing unavailable-player failure for that selection. [release] during
     * the blocked call cannot cancel the native factory; when the call returns,
     * the worker releases the session and does not publish playback.
     */
    fun prepare() {
        if (released.get() || playerPrepared) {
            return
        }
        if (!preparationRequested.compareAndSet(false, true)) {
            return
        }
        enqueue { prepareOnWorker() }
    }

    /**
     * Start or replace the stream for [station]. Does not block the caller.
     *
     * Returns immediately when [released] is set. Otherwise, under [recoveryLock],
     * cancels a pending retry, clears the recovery window, increments [attemptToken],
     * clears [heardPlaying], stores [station], and increments [newest]. The new
     * token is the pending request, attempt 1. [PlaybackStatus.Initializing] is
     * published when [playerPrepared] is false, and [PlaybackStatus.Opening]
     * when a session is already stored. The countdown and now-playing text are
     * cleared. A selection that still needs a session then starts a fresh
     * initialization countdown for this token. [drain] is queued on the worker.
     * A slow open already on the worker sees the new token and skips itself
     * after it next checks [newest].
     *
     * Does not change [muted] or [outputLevel]. Does not validate the URL on this
     * thread; [start] does that on the worker.
     *
     * @param station Selection to open. [Station.streamUrl] is read later on the worker.
     * @throws Exception When [onUi] throws from [publish] or [clearNowPlaying]. The worker task is still queued first only if those calls return. They run before [enqueue].
     */
    fun replace(station: Station) {
        if (released.get()) {
            return
        }
        val token = synchronized(recoveryLock) {
            cancelRetryLocked("replaced")
            clearWindowLocked()
            attemptToken.incrementAndGet()
            heardPlaying = false
            activeStation = station
            activeUuid = station.uuid
            activeCodec = traceField(station.codec)
            val selected = newest.incrementAndGet()
            selected
        }
        pending.set(Request(token, station, attempt = 1))
        val preparing = !playerPrepared
        publish(if (preparing) PlaybackStatus.Initializing else PlaybackStatus.Opening)
        publishSeconds(token, null)
        if (preparing) {
            armInitializingCountdown(token)
        }
        clearNowPlaying()
        tracePlayback("playback requested") {
            "station=${station.uuid} codec=${traceField(station.codec)} attempt=1"
        }
        tracePlayback("playback directory fields") {
            "station=${station.uuid} tags=${tagCount(station.tags)} favicon=${if (station.faviconUrl.isBlank()) "missing" else "present"}"
        }
        enqueue { drain() }
    }

    /**
     * Remember [level] even while muted. Unmute plays this level rather than the level from when mute began.
     *
     * Returns when [released] is set. Otherwise clamps [level] to 0..100, stores it
     * in [outputLevel], writes [volumes] on this thread, and queues [AudioSession.setVolume]
     * if the session exists and the owner is still not released. Mute is unchanged.
     * A write failure from [FilePlayerVolumeStore] is swallowed inside the store;
     * a throwing custom store propagates from this method after [outputLevel] was set.
     *
     * @param level Requested level. Clamped to 0..100 before it is stored or applied.
     * @throws Exception When [PlayerVolumeStore.write] throws. The default store catches [Exception].
     */
    fun setVolume(level: Int) {
        if (released.get()) {
            return
        }
        val next = level.coerceIn(0, 100)
        outputLevel = next
        volumes.write(next)
        enqueue {
            if (!released.get()) {
                session?.setVolume(next)
            }
        }
    }

    /**
     * Mute or unmute the current player. A second click reverses the first; playback keeps running.
     *
     * Flips [muted] on the caller and queues [AudioSession.setMuted]. Does not call
     * [AudioSession.stop] and does not change [outputLevel]. Returns when [released] is set.
     *
     * @throws Exception When [enqueue] encounters an unexpected throwable. [RejectedExecutionException] is handled inside [enqueue].
     */
    fun toggleMute() {
        if (released.get()) {
            return
        }
        val next = !muted
        muted = next
        enqueue {
            if (!released.get()) {
                session?.setMuted(next)
            }
        }
    }

    /**
     * The selection succeeded, but the catalog no longer has that station.
     *
     * Returns when [released] is set. Cancels recovery the same way [replace] does,
     * increments [newest], and publishes [PlaybackStatus.Failed] with
     * `This station is no longer available.` That failure does not set
     * [PlaybackStatus.Failed.connectionTimeout], so [retryTimedOutConnection] will
     * not accept it. The worker stops the session only if this token is still newest.
     *
     * @param uuid Station id used only in the trace. Not checked against [activeStation].
     * @throws Exception When [onUi] throws from [publish].
     */
    fun unavailable(uuid: String) {
        if (released.get()) {
            return
        }
        val token = synchronized(recoveryLock) {
            cancelRetryLocked("replaced")
            clearWindowLocked()
            attemptToken.incrementAndGet()
            newest.incrementAndGet()
        }
        publish(PlaybackStatus.Failed("This station is no longer available."))
        DesktopTrace.event("playback failed", "station=$uuid codec= type=missing-station")
        enqueue {
            if (token != newest.get() || released.get()) {
                return@enqueue
            }
            stopCurrent()
        }
    }

    /**
     * Stop the native player and drop the factory. Safe to call once from the
     * process shutdown path. Further selections do nothing.
     *
     * The first caller sets [released]. A second caller returns without touching
     * the worker. The first caller cancels the retry and the window, increments
     * [attemptToken], clears [pending], and submits [AudioSession.release] to the
     * worker. That submit is waited on for [RELEASE_WAIT_SECONDS]. A play that is
     * still inside [finishLease] waits for an accepted attempt stop before this
     * release runs, so stop and release are not concurrent. A timeout or other
     * [Exception] is traced. The worker task nulls [session] even when release
     * throws. The worker, [retries], and [attemptStop] are then shut down.
     * [retries.shutdown] is outside the catch; a throw from it propagates.
     * [attemptStop.shutdown] does not interrupt a stop that has already started.
     *
     * @throws Exception When [RetryTiming.shutdown] throws. Wait failures are caught and traced.
     */
    fun release() {
        if (!released.compareAndSet(false, true)) {
            return
        }
        synchronized(recoveryLock) {
            cancelRetryLocked("released")
            clearWindowLocked()
            attemptToken.incrementAndGet()
        }
        pending.set(null)
        try {
            worker.get().submit {
                try {
                    session?.release()
                } catch (ex: Throwable) {
                    DesktopTrace.event("playback release failed", "error=${ex.javaClass.simpleName}")
                } finally {
                    session = null
                    playerPrepared = false
                }
            }.get(RELEASE_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (ex: TimeoutException) {
            DesktopTrace.event("playback release timed out")
        } catch (ex: Exception) {
            DesktopTrace.event("playback release failed", "error=${ex.javaClass.simpleName}")
        } finally {
            worker.get().shutdown()
            retries.shutdown()
            attemptStop.shutdown()
        }
    }

    /**
     * Block until queued playback work has run. Tests use this.
     *
     * Submits an empty task to the current worker and waits up to [RELEASE_WAIT_SECONDS].
     * Does not move the clock or fire [retries]. A worker blocked in [AudioSession.play]
     * makes this wait until that call returns or the timeout fires.
     *
     * @throws TimeoutException When the empty task does not finish within [RELEASE_WAIT_SECONDS].
     * @throws java.util.concurrent.ExecutionException When the empty task, which does nothing, is somehow reported failed.
     * @throws InterruptedException When the waiting thread is interrupted.
     */
    fun awaitIdle() {
        worker.get().submit { }.get(RELEASE_WAIT_SECONDS, TimeUnit.SECONDS)
    }

    /**
     * Queue the next attempt of [activeStation] after [RETRY_DELAY_MS].
     *
     * Caller holds [recoveryLock]. No-ops when [activeStation] is null. The scheduled
     * task checks release, [newest], [heardPlaying], and [nanosLeft] again because
     * it runs on the retry thread. When those still pass, it sets [pending] to
     * attempt + 1 and enqueues [drain]. It does not increment [attempt] itself.
     *
     * @param type Failure category, traced with the scheduled delay. Not interpreted here.
     */
    private fun scheduleRetryLocked(type: String) {
        val next = attempt + 1
        val selection = newest.get()
        val station = activeStation ?: return
        tracePlayback("playback retry scheduled") {
            traceFields() + " next=$next/${PLAYBACK_ATTEMPTS} delayMs=$RETRY_DELAY_MS type=$type"
        }
        pendingRetry = retries.schedule(RETRY_DELAY_MS) {
            val accepted = synchronized(recoveryLock) {
                !released.get() && newest.get() == selection && !heardPlaying && nanosLeft(selection) > 0L
            }
            if (!accepted) {
                return@schedule
            }
            pending.set(Request(selection, station, next))
            enqueue { drain() }
        }
    }

    /**
     * Schedule [onDeadline] for [selection] after [PLAYBACK_RECOVERY_WINDOW_MS].
     *
     * The delay is the timer's delay, measured from this call. [nanosLeft] uses
     * [clock] from [windowStart]. This method does not read [clock]. The production
     * timer is [LiveRetryTiming], whose scheduler measures delays with
     * [System.nanoTime], the same source as the default [PlaybackClock]. A
     * production deadline is therefore not early relative to [nanosLeft]. It can
     * run late if this thread was busy. Retries do not use that lateness: they
     * re-check [nanosLeft] before another open. When the deadline task does run,
     * [onDeadline] closes the window if the selection is still waiting. A test
     * timer can run the task without moving its injected clock; that is the
     * scheduler signal, and the window closes.
     *
     * @param selection Window token passed through to [onDeadline].
     */
    private fun armDeadline(selection: Long) {
        pendingDeadline = retries.schedule(PLAYBACK_RECOVERY_WINDOW_MS) {
            onDeadline(selection)
        }
    }

    /**
     * Schedule the next countdown publish for [selection].
     *
     * The delay is [tickDelayMs]. If that returns null, no tick is stored.
     * The task republishes whole seconds left and calls [armTick] again.
     * A task that finds the countdown inactive, or no time left, returns without publishing.
     *
     * @param selection Selection whose window is being counted down.
     */
    private fun armTick(selection: Long) {
        val delay = synchronized(recoveryLock) { tickDelayMs(selection) } ?: return
        pendingTick = retries.schedule(delay) {
            val show = synchronized(recoveryLock) {
                if (!countdownActive(selection)) {
                    return@schedule
                }
                val left = nanosLeft(selection)
                if (left <= 0L) {
                    return@schedule
                }
                countdownSeconds(left)
            }
            publishSeconds(selection, show)
            armTick(selection)
        }
    }

    /**
     * Close the window and publish a connection-timeout failure when [selection] is still waiting.
     *
     * Returns without publishing when the owner is released, [newest] has moved,
     * [heardPlaying] is set, or [windowSelection] is not [selection]. The failure
     * status is published before [stopCurrent] is queued. The comment at the call
     * site is why: native stop can block, and the screen reads [status] without
     * waiting for that stop.
     *
     * @param selection Token the deadline was armed with.
     * @throws Exception When [onUi] throws from [publishSeconds] or [publish].
     */
    private fun onDeadline(selection: Long) {
        val closed = synchronized(recoveryLock) {
            if (released.get() || newest.get() != selection || heardPlaying || windowSelection != selection) {
                false
            } else {
                closeRecoveryLocked()
            }
        }
        if (!closed) {
            return
        }
        // Publish before stop. libvlc startup and stop can block the player
        // thread, and the screen must not wait for that call.
        publishSeconds(selection, null)
        val reason = if (attempt >= PLAYBACK_ATTEMPTS) "attempts-exhausted" else "recovery-deadline"
        DesktopTrace.event("playback failed", traceFields() + " type=$reason")
        publish(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true))
        enqueue { stopCurrent() }
    }

    /**
     * Start one new recovery window for the station that just timed out.
     * A second click while that call is still being accepted does nothing.
     *
     * Under [recoveryLock], returns when released or [acceptTimeoutRetry] is false.
     * Otherwise clears the flag and, if [activeStation] is non-null, calls [replace]
     * outside the lock. [replace] publishes [PlaybackStatus.Opening] and starts
     * attempt 1. The flag is not set again unless a later publish is a connection-timeout failure.
     *
     * @throws Exception When [replace] throws from [onUi].
     */
    fun retryTimedOutConnection() {
        val station = synchronized(recoveryLock) {
            if (released.get() || !acceptTimeoutRetry) {
                return
            }
            acceptTimeoutRetry = false
            activeStation
        } ?: return
        replace(station)
    }

    /**
     * Caller holds [recoveryLock]. Returns whether this call closed the window.
     *
     * Returns false when [windowSelection] is already negative, so a second close
     * is not a new failure. Otherwise clears tickets, increments [attemptToken],
     * and returns true. The caller publishes the failure.
     *
     * @return True when the window was open and this call cleared it.
     */
    private fun closeRecoveryLocked(): Boolean {
        if (windowSelection < 0L) {
            return false
        }
        clearWindowLocked()
        cancelRetryLocked("deadline")
        attemptToken.incrementAndGet()
        return true
    }

    /**
     * Publish the connection-timeout failure and queue a stop.
     *
     * Used when [onFailed] chooses [AttemptOutcome.DEADLINE] and when [start] finds
     * a retry whose window has already elapsed. Clears the countdown for [newest],
     * traces `attempts-exhausted` when [attempt] is at least [PLAYBACK_ATTEMPTS],
     * otherwise `recovery-deadline`, and publishes [PlaybackStatus.Failed] with
     * [PlaybackStatus.Failed.connectionTimeout]. Does not itself check that the
     * window was open.
     *
     * @throws Exception When [onUi] throws.
     */
    private fun finishDeadline() {
        publishSeconds(newest.get(), null)
        val reason = if (attempt >= PLAYBACK_ATTEMPTS) "attempts-exhausted" else "recovery-deadline"
        DesktopTrace.event("playback failed", traceFields() + " type=$reason")
        publish(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true))
        enqueue { stopCurrent() }
    }

    /**
     * Caller holds [recoveryLock]. Drops the window so a late event cannot reopen it.
     *
     * Sets [windowSelection] and [windowStart] to -1 and cancels the deadline, tick,
     * and attempt bound. Does not cancel [pendingRetry]. Does not change [newest]
     * or [attemptToken].
     */
    private fun clearWindowLocked() {
        windowSelection = -1L
        windowStart = -1L
        cancelInitializingCountdownLocked()
        val deadline = pendingDeadline
        pendingDeadline = null
        deadline?.cancel()
        val tick = pendingTick
        pendingTick = null
        tick?.cancel()
        val bound = pendingBound
        pendingBound = null
        bound?.cancel()
    }

    /**
     * Whether the countdown for [selection] should still publish.
     *
     * True when not released, [newest] is [selection], playing has not been heard,
     * and [windowSelection] is [selection]. Caller holds [recoveryLock] from [armTick]
     * and [tickDelayMs]. This method does not take the lock itself.
     *
     * @param selection Selection the tick was armed for.
     * @return True when a tick may publish seconds for [selection].
     */
    private fun countdownActive(selection: Long): Boolean {
        return !released.get() && newest.get() == selection && !heardPlaying && windowSelection == selection
    }

    /**
     * Milliseconds until the next whole-second countdown mark, or null when the countdown is done.
     *
     * Caller holds [recoveryLock]. Returns null when [countdownActive] is false or
     * no positive time remains. When the remainder of [nanosLeft] modulo one second
     * is zero, the delay is 1000 ms. Otherwise it is that remainder in milliseconds.
     * The result is at least 1 ms.
     *
     * @param selection Selection passed to [countdownActive].
     * @return Delay for [armTick], or null when no tick should be scheduled.
     */
    private fun tickDelayMs(selection: Long): Long? {
        if (!countdownActive(selection)) {
            return null
        }
        val left = nanosLeft(selection)
        if (left <= 0L) {
            return null
        }
        // Next publish lands on a whole second of the monotonic window. An exact
        // multiple waits one second. Any shorter remainder waits that fraction.
        val remainder = left % 1_000_000_000L
        val delay = if (remainder == 0L) 1_000L else remainder / 1_000_000L
        return delay.coerceAtLeast(1L)
    }

    /**
     * Start a fresh initialization countdown for [selection].
     *
     * The length is [PLAYBACK_RECOVERY_WINDOW_NS], rounded by [countdownSeconds].
     * A tick is scheduled with the same whole-second delay as [armTick], and
     * [pendingInitDeadline] is armed for [PLAYBACK_RECOVERY_WINDOW_MS].
     * [windowSelection] is not set. No-op when the owner is released or [newest] has moved.
     * Each call replaces any initialization deadline already stored.
     *
     * @param selection Request token this countdown belongs to.
     * @throws Exception When [onUi] throws from [publishInitSeconds].
     */
    private fun armInitializingCountdown(selection: Long) {
        val armed = synchronized(recoveryLock) {
            if (released.get() || newest.get() != selection) {
                false
            } else {
                cancelInitializingCountdownLocked()
                initExpired = -1L
                initSelection = selection
                initStart = clock.nanoTime()
                true
            }
        }
        if (!armed) {
            return
        }
        publishInitSeconds(selection, countdownSeconds(PLAYBACK_RECOVERY_WINDOW_NS))
        armInitTick(selection)
        armInitDeadline(selection)
    }

    /**
     * Schedule [onInitDeadline] for [selection] after [PLAYBACK_RECOVERY_WINDOW_MS].
     *
     * The timer is [RetryTiming], so it runs while the playback worker is blocked
     * inside initialization. Cancelling the ticket does not stop a callback that
     * has already started; that callback re-checks [initSelection].
     *
     * @param selection Initialization token passed through to [onInitDeadline].
     */
    private fun armInitDeadline(selection: Long) {
        pendingInitDeadline = retries.schedule(PLAYBACK_RECOVERY_WINDOW_MS) {
            onInitDeadline(selection)
        }
    }

    /**
     * Close the initialization clock and publish the connection-timeout failure
     * when [selection] is still initializing.
     *
     * Returns without publishing when the owner is released, [newest] has moved,
     * or this selection's initialization clock is already gone. Does not call
     * the session and does not queue work on the playback worker. A blocked
     * [AudioSession.ensureStarted] therefore cannot hold this timeout. The
     * worker releases a session that finishes after [initExpired] is set.
     *
     * @param selection Token the deadline was armed with.
     * @throws Exception When [onUi] throws from [publish].
     */
    private fun onInitDeadline(selection: Long) {
        val closed = synchronized(recoveryLock) {
            if (released.get() || newest.get() != selection || initSelection != selection) {
                false
            } else {
                initExpired = selection
                cancelInitializingCountdownLocked()
                attemptToken.incrementAndGet()
                true
            }
        }
        if (!closed) {
            return
        }
        DesktopTrace.event("playback failed", traceFields() + " type=init-deadline")
        publish(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), selection)
    }

    /**
     * Drop the initialization countdown and its deadline.
     *
     * Caller holds [recoveryLock]. Does not change [status], [initExpired], or the recovery window.
     */
    private fun cancelInitializingCountdownLocked() {
        initSelection = -1L
        initStart = -1L
        val tick = pendingInitTick
        pendingInitTick = null
        tick?.cancel()
        val deadline = pendingInitDeadline
        pendingInitDeadline = null
        deadline?.cancel()
    }

    /**
     * Nanoseconds left in [selection]'s initialization countdown, or [Long.MIN_VALUE] when it is not running.
     *
     * Uses [PLAYBACK_RECOVERY_WINDOW_NS] and [clock]. Does not read the recovery window.
     *
     * @param selection Token compared with [initSelection].
     * @return Time left in nanoseconds, or [Long.MIN_VALUE] when [selection] has no initialization countdown.
     */
    private fun initNanosLeft(selection: Long): Long {
        if (selection != initSelection || initStart < 0L) {
            return Long.MIN_VALUE
        }
        return initStart + PLAYBACK_RECOVERY_WINDOW_NS - clock.nanoTime()
    }

    /**
     * Schedule the next initialization-countdown publish for [selection].
     *
     * The delay matches [tickDelayMs]: one second on an exact second, otherwise the remainder.
     * The task publishes whole seconds left from the same [initStart] as [pendingInitDeadline].
     * It does not change [status]. A selection that is no longer the initialization
     * countdown returns without publishing.
     *
     * @param selection Selection whose initialization countdown is running.
     */
    private fun armInitTick(selection: Long) {
        val delay = synchronized(recoveryLock) {
            if (released.get() || newest.get() != selection || initSelection != selection) {
                null
            } else {
                val left = initNanosLeft(selection)
                if (left <= 0L) {
                    null
                } else {
                    val remainder = left % 1_000_000_000L
                    val wait = if (remainder == 0L) 1_000L else remainder / 1_000_000L
                    wait.coerceAtLeast(1L)
                }
            }
        } ?: return
        pendingInitTick = retries.schedule(delay) {
            val show = synchronized(recoveryLock) {
                if (released.get() || newest.get() != selection || initSelection != selection) {
                    null
                } else {
                    val left = initNanosLeft(selection)
                    if (left <= 0L) 0 else countdownSeconds(left)
                }
            } ?: return@schedule
            if (show <= 0) {
                publishInitSeconds(selection, null)
                return@schedule
            }
            publishInitSeconds(selection, show)
            armInitTick(selection)
        }
    }

    /**
     * Publish the initialization countdown for [selection].
     *
     * The UI callback writes [secondsRemaining] only while that selection is still
     * newest, the initialization countdown is still [selection], and the status is
     * still [PlaybackStatus.Initializing]. A null [seconds] clears the suffix under
     * those same checks. This does not publish a recovery-window countdown.
     *
     * @param selection Selection the seconds belong to.
     * @param seconds Whole seconds to show, or null to clear the suffix.
     * @throws Exception When [onUi] throws.
     */
    private fun publishInitSeconds(selection: Long, seconds: Int?) {
        onUi {
            if (released.get() || selection != newest.get() || initSelection != selection) {
                return@onUi
            }
            if (status !is PlaybackStatus.Initializing) {
                return@onUi
            }
            if (seconds != null && seconds <= 0) {
                return@onUi
            }
            secondsRemaining = seconds
        }
    }

    /**
     * Cancel [pendingRetry] and trace [reason].
     *
     * Caller holds [recoveryLock]. No-ops when no ticket is stored. The trace
     * uses [activeUuid], which may already be the replacement station when [reason]
     * is `replaced`.
     *
     * @param reason Trace token: `replaced`, `released`, or `deadline`.
     */
    private fun cancelRetryLocked(reason: String) {
        val ticket = pendingRetry ?: return
        pendingRetry = null
        ticket.cancel()
        tracePlayback("playback retry cancelled") { "station=$activeUuid reason=$reason" }
    }

    /**
     * Nanoseconds left in [selection]'s window, or [Long.MIN_VALUE] when that window is not armed.
     *
     * [Long.MIN_VALUE] fails both `> RETRY_DELAY_NS` and `> 0`, so callers treat it
     * as no time left. A negative or zero result from the clock means the window
     * has elapsed. Uses [clock], not the retry timer.
     *
     * @param selection Token compared with [windowSelection].
     * @return Time left in nanoseconds, or [Long.MIN_VALUE] when [selection] has no window.
     */
    private fun nanosLeft(selection: Long): Long {
        if (selection != windowSelection || windowStart < 0L) {
            return Long.MIN_VALUE
        }
        return windowStart + PLAYBACK_RECOVERY_WINDOW_NS - clock.nanoTime()
    }

    /**
     * Arm the recovery window for [selection] if one is not already armed.
     *
     * Does nothing when released, when [newest] has moved, or when this selection
     * already has a non-negative [windowStart]. Otherwise stores the clock and the
     * selection under [recoveryLock], then outside the lock schedules the deadline
     * and the first tick and publishes the full window in whole seconds.
     * [start] calls this only after [readySession] returns, so player initialization
     * is not inside the window.
     *
     * @param selection [newest] value for the request about to play.
     * @throws Exception When [onUi] throws from [publishSeconds].
     */
    private fun armRecoveryIfNeeded(selection: Long) {
        val start = synchronized(recoveryLock) {
            if (released.get() || newest.get() != selection) {
                false
            } else if (windowSelection == selection && windowStart >= 0L) {
                false
            } else {
                windowStart = clock.nanoTime()
                windowSelection = selection
                true
            }
        }
        if (!start) {
            return
        }
        armDeadline(selection)
        armTick(selection)
        publishSeconds(selection, countdownSeconds(PLAYBACK_RECOVERY_WINDOW_NS))
        tracePlayback("playback recovery started") {
            traceFields() + " windowMs=$PLAYBACK_RECOVERY_WINDOW_MS boundMs=$PLAYBACK_ATTEMPT_BOUND_MS"
        }
    }

    /**
     * Stop [lease] if it is still the open attempt after [PLAYBACK_ATTEMPT_BOUND_MS].
     *
     * The timer callback runs on the retry thread. Under [recoveryLock] it commits
     * only when [activeLease] is still [lease], [currentAttempt] matches, playing
     * has not been heard, the owner is not released, and the window is still
     * [selection]. A callback that has already started is not retracted by
     * [RetryTicket.cancel]; the lock is what makes the check and the commit one
     * step. [AudioSession.stop] is then submitted to [attemptStop], which is not
     * the retry thread and not the worker. The worker is inside [AudioSession.play]
     * for this same lease, so the stop can interrupt that blocked open. [finishLease]
     * on the worker waits until that stop returns before another play or a release
     * uses the session. The failure callback is posted to the worker with this
     * lease's generation. `timeout` is an opening type in [isConnectionOpening].
     * The previous bound ticket is cancelled when the new one is stored. Cancelling
     * it does not affect a task that has already passed this commit.
     *
     * @param lease Attempt and session this bound may stop.
     * @param selection Selection whose window must still be [windowSelection].
     */
    private fun armAttemptBound(lease: AttemptLease, selection: Long) {
        val ticket = retries.schedule(PLAYBACK_ATTEMPT_BOUND_MS) {
            val accepted = synchronized(recoveryLock) {
                val owned = activeLease === lease &&
                    currentAttempt(lease.generation) &&
                    !heardPlaying &&
                    !released.get() &&
                    windowSelection == selection &&
                    !lease.stopping
                if (!owned) {
                    false
                } else {
                    lease.stopping = true
                    true
                }
            }
            if (!accepted) {
                return@schedule
            }
            tracePlayback("playback attempt bound") { traceFields() + " boundMs=$PLAYBACK_ATTEMPT_BOUND_MS" }
            try {
                attemptStop.execute {
                    try {
                        lease.session.stop()
                    } catch (ex: Exception) {
                        DesktopTrace.event("playback stop failed", "error=${ex.javaClass.simpleName}")
                    } finally {
                        synchronized(recoveryLock) {
                            lease.stopping = false
                            wakeLeaseLocked()
                        }
                    }
                }
            } catch (ex: RejectedExecutionException) {
                synchronized(recoveryLock) {
                    lease.stopping = false
                    wakeLeaseLocked()
                }
                DesktopTrace.event("playback stop failed", "error=${ex.javaClass.simpleName}")
            }
            enqueue { listener.onFailed(lease.generation, "timeout") }
        }
        synchronized(recoveryLock) {
            pendingBound?.cancel()
            pendingBound = ticket
        }
    }

    /**
     * Wait until an accepted stop of [lease] has returned, then drop it if it is still active.
     *
     * Caller is the playback worker, after [AudioSession.play] returns. [recoveryLock]
     * is released while waiting, so the stop thread can finish and wake this one.
     * An interrupt stops the wait, restores the interrupt status, and still clears
     * a lease that is no longer stopping. The worker is not interrupted in production.
     */
    private fun finishLease(lease: AttemptLease) {
        synchronized(recoveryLock) {
            while (lease.stopping) {
                if (!waitLeaseLocked()) {
                    break
                }
            }
            if (activeLease === lease) {
                activeLease = null
            }
        }
    }

    /**
     * Wait for [wakeLeaseLocked]. Caller holds [recoveryLock].
     *
     * @return False when the wait was interrupted. The interrupt status is restored.
     */
    private fun waitLeaseLocked(): Boolean {
        return try {
            @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
            (recoveryLock as Object).wait()
            true
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
    }

    /** Wake [finishLease]. Caller holds [recoveryLock]. */
    private fun wakeLeaseLocked() {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        (recoveryLock as Object).notifyAll()
    }

    /**
     * Open pending requests until none remain or the owner is released.
     *
     * Runs on the worker. Takes the current [pending] reference and clears it.
     * A request whose token is not [newest] is skipped. [start] may run for a long
     * time; a [replace] during that call stores a newer request, and the loop
     * opens it after [start] returns. Returns when [pending] is null.
     */
    private fun drain() {
        while (!released.get()) {
            val request = pending.getAndSet(null) ?: return
            if (request.token != newest.get()) {
                continue
            }
            start(request)
        }
    }

    /**
     * Validate [request] and, when it is still current, open it on [session].
     *
     * A blank URL publishes `No stream address for this station.` A scheme other
     * than http or https publishes `This station's address is not an HTTP stream.`
     * Both go through [reject], which also stops the current session.
     *
     * Under [recoveryLock], a token that is no longer newest or a released owner
     * is abandoned with no publish. A retry whose [nanosLeft] is not positive
     * closes the window and [finishDeadline] runs. Otherwise [attemptToken] is
     * incremented and that value is the generation passed to [AudioSession.play].
     *
     * [readySession] runs before the opening window is armed. Its duration is traced as
     * `initMs`. A missing session publishes [PlaybackStatus.Initializing] and is
     * bounded by the initialization deadline, which uses [PLAYBACK_RECOVERY_WINDOW_MS]
     * and is not the opening window. If [newest] changed or that deadline fired,
     * a session created for this request is released and the selection is not
     * moved to [PlaybackStatus.Opening]. When the session is ready for this
     * request, that deadline is cancelled, [PlaybackStatus.Opening] is published,
     * and [armRecoveryIfNeeded] starts a new full window. The open is skipped again when the window is not this
     * selection or no time is left. Volume is applied, then [AudioSession.play], then volume
     * and mute again. An [Exception] from that sequence is [failStart]. A throwable
     * that is not an [Exception] also [abandonSession] so the worker can open a
     * later station with a new player.
     *
     * @param request Selection, token, and 1-based attempt taken from [pending].
     */
    private fun start(request: Request) {
        val station = request.station
        val url = station.streamUrl.trim()
        val scheme = url.substringBefore(':', missingDelimiterValue = "").lowercase()
        if (url.isEmpty()) {
            reject(request, "missing-url", "No stream address for this station.")
            return
        }
        if (scheme != "http" && scheme != "https") {
            reject(request, "invalid-url", "This station's address is not an HTTP stream.")
            return
        }
        // A retry that finds the window already elapsed closes it. A request that
        // lost newest, or a close that lost the race, returns without a new status.
        val decision = synchronized(recoveryLock) {
            if (request.token != newest.get() || released.get()) {
                OpenDecision.Abandoned
            } else {
                activeStation = station
                activeUuid = station.uuid
                activeCodec = traceField(station.codec)
                attempt = request.attempt
                val expired = request.attempt > 1 && nanosLeft(request.token) <= 0L
                when {
                    expired && closeRecoveryLocked() -> OpenDecision.Expired
                    expired || request.token != newest.get() || released.get() -> OpenDecision.Abandoned
                    else -> OpenDecision.Play(attemptToken.incrementAndGet())
                }
            }
        }
        val generation = when (decision) {
            OpenDecision.Abandoned -> return
            OpenDecision.Expired -> {
                finishDeadline()
                return
            }
            is OpenDecision.Play -> decision.generation
        }
        clearNowPlaying()
        // A startup preparation that already lost this selection must not build another player.
        val expiredWithoutSession = synchronized(recoveryLock) {
            initExpired == request.token && session == null
        }
        if (expiredWithoutSession || released.get()) {
            return
        }
        val initStarted = System.nanoTime()
        val coldStart = session == null
        if (coldStart) {
            publishInitializing(request.token)
            if (initSelection != request.token) {
                armInitializingCountdown(request.token)
            }
            tracePlayback("playback libvlc init start") { traceFields() }
        }
        val audio = readySession(request) ?: return
        val initMs = (System.nanoTime() - initStarted) / 1_000_000L
        // The deadline callback takes this same lock. Cancelling it here, before
        // the lock is released, decides the attempt before that callback can fail it.
        val keep = synchronized(recoveryLock) {
            val current = !released.get() &&
                request.token == newest.get() &&
                initExpired != request.token
            if (current && (coldStart || initSelection == request.token)) {
                cancelInitializingCountdownLocked()
            }
            current
        }
        if (!keep) {
            // A player built for this wait is not reused after the selection expires
            // or after a newer selection replaced it during this same start. A session
            // that startup preparation already stored stays for a newer selection.
            if (session === audio && (coldStart || initExpired == request.token)) {
                abandonSession()
            }
            DesktopTrace.event(
                "playback opening skipped",
                "reason=replaced initMs=$initMs station=${station.uuid}",
            )
            return
        }
        if (coldStart) {
            publishSeconds(request.token, null)
        }
        publish(PlaybackStatus.Opening, request.token)
        armRecoveryIfNeeded(request.token)
        val stillOpen = synchronized(recoveryLock) {
            request.token == newest.get() &&
                !released.get() &&
                windowSelection == request.token &&
                nanosLeft(request.token) > 0L
        }
        if (!stillOpen) {
            DesktopTrace.event("playback opening skipped", "reason=expired initMs=$initMs station=${station.uuid}")
            return
        }
        tracePlayback("playback opening") { traceFields() + " initMs=$initMs" }
        val lease = AttemptLease(generation, audio)
        synchronized(recoveryLock) {
            activeLease = lease
        }
        armAttemptBound(lease, request.token)
        try {
            audio.setVolume(volume)
            audio.play(url, generation, station.name)
            audio.setVolume(volume)
            audio.setMuted(muted)
        } catch (ex: Exception) {
            failStart(generation, ex.javaClass.simpleName)
        } catch (ex: Throwable) {
            // Error escapes the single worker and every later selection stays
            // queued. Drop the player that threw it and keep the worker.
            finishLease(lease)
            abandonSession()
            failStart(generation, ex.javaClass.simpleName)
        } finally {
            finishLease(lease)
        }
    }

    /**
     * Publish a non-timeout failure for a [play][AudioSession.play] that threw.
     *
     * When [generation] is still current, increments [attemptToken], clears the
     * window, traces `start-rejected`, and publishes [PlaybackStatus.Failed]
     * without [PlaybackStatus.Failed.connectionTimeout]. A stale generation returns
     * without publishing. Does not schedule a retry.
     *
     * @param generation Attempt token [start] passed to [AudioSession.play].
     * @param error Exception simple name, traced and not shown in [status].
     */
    private fun failStart(generation: Long, error: String) {
        val current = synchronized(recoveryLock) {
            if (!currentAttempt(generation)) {
                false
            } else {
                attemptToken.incrementAndGet()
                clearWindowLocked()
                true
            }
        }
        if (!current) {
            return
        }
        DesktopTrace.event("playback failed", traceFields() + " type=start-rejected error=$error")
        publish(PlaybackStatus.Failed("Playback failed."))
    }

    /**
     * Run [task] on the playback worker. A throwable is traced and does not
     * end the worker, so the next selection still has a thread to run on.
     * If a previous throwable already ended the worker, the pool is replaced
     * once and the task is submitted again.
     *
     * [RejectedExecutionException] after [released] is ignored. Before release,
     * the current pool is shut down, a new daemon pool is stored, and [task] is
     * submitted once more. A second rejection is traced and dropped.
     * [Throwable] from [task] traces `playback worker failed` and calls [abandonSession].
     * It is not rethrown on the worker thread.
     *
     * @param task Work that may call the session. Runs on `station-playback`.
     */
    private fun enqueue(task: () -> Unit) {
        val run = Runnable {
            try {
                task()
            } catch (ex: Throwable) {
                DesktopTrace.event("playback worker failed", "error=${ex.javaClass.simpleName}")
                abandonSession()
            }
        }
        try {
            worker.get().execute(run)
        } catch (ex: RejectedExecutionException) {
            if (released.get()) {
                return
            }
            DesktopTrace.event("playback worker rejected", "error=${ex.javaClass.simpleName}")
            val fresh = newWorker()
            val previous = worker.getAndSet(fresh)
            previous.shutdown()
            try {
                fresh.execute(run)
            } catch (again: RejectedExecutionException) {
                DesktopTrace.event("playback worker rejected", "error=${again.javaClass.simpleName}")
            }
        }
    }

    /**
     * Release [session] and forget it so the next open can create another.
     *
     * No-ops when [session] is null. [AudioSession.release] exceptions are traced.
     * Called from the worker after an [Error] from [play][AudioSession.play] or from
     * [enqueue]'s catch, and from [stopCurrent] after a non-[Exception] throwable.
     */
    private fun abandonSession() {
        val current = session ?: return
        session = null
        playerPrepared = false
        try {
            current.release()
        } catch (ex: Throwable) {
            DesktopTrace.event("playback session abandoned", "error=${ex.javaClass.simpleName}")
        }
    }

    /**
     * Return the existing session, or create one and require [AudioSession.ensureStarted] to succeed.
     *
     * Creation, [setListener], and [ensureStarted] run on the worker through [startSession].
     * Failures call [failInit] and return null. [LinkageError] covers a missing native
     * library or a missing player class. Any other [Error], including [OutOfMemoryError],
     * is rethrown after the partial session is released. [enqueue] traces that fatal
     * error and does not publish player-unavailable. A non-null failure string is not
     * released here: [VlcAudioSession.ensureStarted] already released its native objects.
     * The failed object is not stored in [session], so the next request calls [sessions]
     * again. [failInit] does not require a recovery window. This method does not arm one.
     *
     * @param request Request whose token [failInit] compares with [newest].
     * @return The session to play, or null when init failed or reported a failure string.
     * @throws Error When initialization fails with an error other than [LinkageError].
     *        The partial session is released first. A throw from that release is traced.
     */
    private fun readySession(request: Request): AudioSession? {
        val existing = session
        if (existing != null) {
            playerPrepared = true
            return existing
        }
        return when (val started = startSession()) {
            is SessionAttempt.Ready -> {
                session = started.session
                playerPrepared = true
                started.session
            }
            is SessionAttempt.Failed -> {
                failInit(request, started.error)
                null
            }
            is SessionAttempt.Fatal -> throw started.error
        }
    }

    /**
     * Build and start one session on the worker when startup asked for it.
     *
     * No-ops when a session is already stored or the owner is released. Does not
     * read a station and does not arm a countdown. A selection stored in [pending]
     * while [AudioSession.ensureStarted] was blocked is opened later by [drain].
     * An initialization deadline that already failed that selection drops the
     * session instead of keeping it. A failure with no current selection is traced
     * and not published. A failure with a current selection uses [failInit] and
     * clears [pending] so [drain] does not construct a second player.
     */
    private fun prepareOnWorker() {
        if (released.get() || session != null) {
            return
        }
        tracePlayback("playback prepare") { "phase=start" }
        when (val started = startSession()) {
            is SessionAttempt.Ready -> acceptPrepared(started.session)
            is SessionAttempt.Failed -> failPrepared(started.error)
            is SessionAttempt.Fatal -> throw started.error
        }
    }

    /**
     * Keep [created] when no selection has expired, or release it when one has.
     *
     * Runs on the playback worker after [AudioSession.ensureStarted] returns.
     * [release] that won during that call releases [created] and stores nothing.
     */
    private fun acceptPrepared(created: AudioSession) {
        if (released.get()) {
            releaseAbandoned(created)
            return
        }
        val expired = synchronized(recoveryLock) {
            val waiting = pending.get()
            waiting != null && initExpired == waiting.token
        }
        if (released.get() || expired) {
            releaseAbandoned(created)
            return
        }
        session = created
        playerPrepared = true
        tracePlayback("playback prepare") { "phase=ready" }
    }

    /**
     * Report [error] for startup preparation without scheduling another attempt.
     *
     * A current pending selection is removed and failed through [failInit].
     * With no selection, the failure is traced and [status] stays idle.
     */
    private fun failPrepared(error: String) {
        val waiting = synchronized(recoveryLock) {
            val request = pending.get()
            if (!released.get() && request != null && request.token == newest.get()) {
                pending.set(null)
                request
            } else {
                null
            }
        }
        if (waiting != null) {
            failInit(waiting, error)
            return
        }
        if (!released.get()) {
            DesktopTrace.event("playback prepare failed", "error=$error")
        }
    }

    /**
     * Construct a session and require [AudioSession.ensureStarted] to succeed.
     *
     * Does not store [session] and does not publish. A failure string means the
     * session already released its native objects. A thrown [Exception] or
     * [LinkageError] releases the object once. Any other [Error] releases it and
     * is returned for the caller to rethrow.
     */
    private fun startSession(): SessionAttempt {
        val created = try {
            sessions()
        } catch (ex: Exception) {
            return SessionAttempt.Failed(ex.javaClass.simpleName)
        } catch (ex: LinkageError) {
            return SessionAttempt.Failed(ex.javaClass.simpleName)
        }
        try {
            created.setListener(listener)
            val failure = created.ensureStarted()
            if (failure != null) {
                return SessionAttempt.Failed(failure)
            }
        } catch (ex: Exception) {
            releaseAbandoned(created)
            return SessionAttempt.Failed(ex.javaClass.simpleName)
        } catch (ex: LinkageError) {
            releaseAbandoned(created)
            return SessionAttempt.Failed(ex.javaClass.simpleName)
        } catch (ex: Error) {
            releaseAbandoned(created)
            return SessionAttempt.Fatal(ex)
        }
        return SessionAttempt.Ready(created)
    }

    /**
     * Publish [PlaybackStatus.Initializing] for [selection] when that selection is still waiting.
     *
     * Returns before [onUi] when the owner is released or [newest] has moved.
     * The callback checks those again, and also skips the write when the status
     * is already [PlaybackStatus.Playing] or [PlaybackStatus.Failed], or when
     * this selection's recovery window is already armed. A queued callback
     * therefore cannot cover a newer selection, playback, a terminal failure,
     * or the stream countdown. A countdown already running for this selection
     * is left in place. [armInitializingCountdown] starts one when this publish
     * is the first initialization for the token.
     *
     * @param selection Request token this phase belongs to.
     * @throws Exception When [onUi] throws. Not caught here.
     */
    private fun publishInitializing(selection: Long) {
        if (released.get() || selection != newest.get()) {
            return
        }
        onUi {
            val uuid = synchronized(recoveryLock) {
                val covered = status is PlaybackStatus.Playing ||
                    status is PlaybackStatus.Failed ||
                    (windowSelection == selection && windowStart >= 0L)
                if (released.get() || selection != newest.get() || covered) {
                    null
                } else {
                    activeUuid
                }
            } ?: return@onUi
            if (released.get() || selection != newest.get()) {
                return@onUi
            }
            if (status is PlaybackStatus.Playing || status is PlaybackStatus.Failed) {
                return@onUi
            }
            status = PlaybackStatus.Initializing
            stationId = uuid
            val observers = synchronized(statusObservers) { statusObservers.toList() }
            observers.forEach { it(PlaybackStatus.Initializing) }
        }
    }

    /**
     * Release a session that [readySession] will not keep.
     *
     * A throw from [AudioSession.release] is traced. It does not replace the
     * failure the caller is about to publish or rethrow.
     */
    private fun releaseAbandoned(created: AudioSession) {
        try {
            created.release()
        } catch (cleanup: Throwable) {
            DesktopTrace.event("playback session abandoned", "error=${cleanup.javaClass.simpleName}")
        }
    }

    /**
     * Publish player-unavailable when [request] is still the current selection.
     *
     * Current means [request]'s token is still [newest] and the owner is not
     * released. An armed [windowSelection] is not required: [readySession] runs
     * before [armRecoveryIfNeeded], and initialization stays outside the
     * connection window. A stale or released request returns without publishing
     * and without changing the window, the attempt token, or the countdown.
     * When the request is current, any window is cleared, [attemptToken]
     * increments so the failed object is not treated as a live attempt, and
     * [publish] is given this request's token. No retry is scheduled. The status
     * is [PlaybackStatus.Failed] with `Audio player is unavailable.` That text
     * does not set [PlaybackStatus.Failed.connectionTimeout]. The UI callback
     * checks the token and [released] again when it runs.
     *
     * @param request Request that was being started.
     * @param error Failure type or exception simple name. Traced, not copied into [status].
     */
    private fun failInit(request: Request, error: String) {
        val current = synchronized(recoveryLock) {
            if (request.token != newest.get() || released.get()) {
                false
            } else {
                clearWindowLocked()
                attemptToken.incrementAndGet()
                true
            }
        }
        if (!current) {
            return
        }
        DesktopTrace.event("playback failed", traceFields() + " type=libvlc error=$error")
        publish(PlaybackStatus.Failed("Audio player is unavailable."), request.token)
    }

    /**
     * Stop the session and, if [request] is still newest, publish [reason].
     *
     * [stopCurrent] runs even when the request was superseded. The status publish
     * does not. [reason] is the sentence stored in [PlaybackStatus.Failed]. It is
     * not a connection timeout, and the window is cleared when the request is current.
     *
     * @param request Request rejected before [AudioSession.play].
     * @param type Trace category such as `missing-url` or `invalid-url`.
     * @param reason Sentence published in [status]. No stream address is added here.
     */
    private fun reject(request: Request, type: String, reason: String) {
        val current = synchronized(recoveryLock) {
            if (request.token != newest.get() || released.get()) {
                false
            } else {
                clearWindowLocked()
                attemptToken.incrementAndGet()
                true
            }
        }
        stopCurrent()
        if (!current) {
            return
        }
        DesktopTrace.event("playback failed", traceFields() + " type=$type")
        publish(PlaybackStatus.Failed(reason))
    }

    /**
     * Call [AudioSession.stop] on the worker's current session.
     *
     * A null session returns. An [Exception] is traced. A throwable that is not an
     * [Exception] is traced and passed to [abandonSession], which releases and drops
     * the session. Does not change [status].
     */
    private fun stopCurrent() {
        try {
            session?.stop()
        } catch (ex: Exception) {
            DesktopTrace.event("playback stop failed", "error=${ex.javaClass.simpleName}")
        } catch (ex: Throwable) {
            DesktopTrace.event("playback stop failed", "error=${ex.javaClass.simpleName}")
            abandonSession()
        }
    }

    /**
     * Whether [generation] is the attempt [start] last handed to the session.
     *
     * False for 0, for any other token, and after [released] is set. Does not take
     * [recoveryLock]; callers that need a stable decision hold the lock around this call.
     *
     * @param generation Callback generation.
     * @return True when it equals [attemptToken] and the owner is not released.
     */
    private fun currentAttempt(generation: Long): Boolean {
        return generation != 0L && generation == attemptToken.get() && !released.get()
    }

    /**
     * Common trace suffix: station uuid, codec, and attempt counter.
     *
     * The stream URL is not included. [activeCodec] is already redacted.
     *
     * @return `station=… codec=… attempt=N/M` using the fields last stored for the selection.
     */
    private fun traceFields(): String {
        return "station=$activeUuid codec=$activeCodec attempt=$attempt/${PLAYBACK_ATTEMPTS}"
    }

    /**
     * Publish [next] on [onUi] when [selection] is still current.
     *
     * Returns immediately when [released] is set, without changing
     * [acceptTimeoutRetry]. [selection] defaults to [newest] at the call.
     * [failInit] passes the request token instead, so a replacement that lands
     * before this method reads [newest] is not treated as the failed selection.
     * The UI callback checks [released] and [selection] again under
     * [recoveryLock]. When either check fails, the callback returns without
     * writing [status], [stationId], [secondsRemaining], or the timeout-retry
     * flag. When it still matches, the flag becomes true only for a
     * connection-timeout [PlaybackStatus.Failed], then the callback writes the
     * status fields and notifies [observeStatus] listeners.
     *
     * @param next Phase to show. [PlaybackStatus.Idle] is not passed by this class after construction.
     * @param selection [newest] value this status belongs to. Compared again inside [onUi].
     * @throws Exception When [onUi] throws. Not caught here.
     */
    private fun publish(next: PlaybackStatus, selection: Long = newest.get()) {
        if (released.get()) {
            return
        }
        onUi {
            val uuid = synchronized(recoveryLock) {
                if (released.get() || selection != newest.get()) {
                    null
                } else {
                    acceptTimeoutRetry = next is PlaybackStatus.Failed && next.connectionTimeout
                    activeUuid
                }
            } ?: return@onUi
            if (released.get() || selection != newest.get()) {
                return@onUi
            }
            status = next
            stationId = uuid
            if (next is PlaybackStatus.Playing || next is PlaybackStatus.Failed) {
                secondsRemaining = null
            }
            val observers = synchronized(statusObservers) { statusObservers.toList() }
            observers.forEach { it(next) }
        }
    }

    /**
     * Publish the countdown for [selection] if that selection is still current.
     *
     * The UI callback returns without writing when the owner is released or [newest]
     * has moved. A non-null [seconds] is also dropped when it is not positive, when
     * the window is no longer [selection], or when [heardPlaying] is set. Those
     * checks read [windowSelection] and [heardPlaying] without [recoveryLock].
     *
     * @param selection Selection the seconds belong to.
     * @param seconds Whole seconds to show, or null to clear the countdown.
     * @throws Exception When [onUi] throws.
     */
    private fun publishSeconds(selection: Long, seconds: Int?) {
        onUi {
            if (released.get() || selection != newest.get()) {
                return@onUi
            }
            if (seconds != null && (seconds <= 0 || windowSelection != selection || heardPlaying)) {
                return@onUi
            }
            secondsRemaining = seconds
        }
    }

    /**
     * Publish [published] if no newer now-playing update was posted and [generation] is still current.
     *
     * Increments [nowPlayingEpoch] before [onUi]. The callback writes [nowPlaying],
     * [trackArtworkUrl], [trackArtist], and [trackSong] only when the epoch is
     * unchanged, the owner is not released, and [generation] equals [attemptToken].
     * Blank text forces the separate artist and song fields empty even if [published]
     * still carries them. The artwork trace is `cleared`, `absent`, or `supplied`.
     *
     * @param generation Attempt the text belongs to.
     * @param published Text and artwork decided under [recoveryLock].
     * @throws Exception When [onUi] throws.
     */
    private fun publishNowPlaying(generation: Long, published: PublishedTrack) {
        val epoch = nowPlayingEpoch.incrementAndGet()
        onUi {
            if (!released.get() && epoch == nowPlayingEpoch.get() && generation == attemptToken.get()) {
                nowPlaying = published.text
                trackArtworkUrl = published.artworkUrl
                trackArtist = if (published.text.isBlank()) "" else published.artist
                trackSong = if (published.text.isBlank()) "" else published.song
                if (avatarTraceLevel > 0) {
                    DesktopTrace.event(
                        "playback artwork",
                        "result=${if (published.text.isBlank()) "cleared" else if (published.artworkUrl.isBlank()) "absent" else "supplied"}",
                    )
                }
            }
        }
    }

    /**
     * Clear the remembered title and the UI now-playing fields.
     *
     * [shownTrack] and [shownArt] are cleared under [recoveryLock]. The UI callback
     * clears [nowPlaying], [trackArtworkUrl], [trackArtist], and [trackSong] only
     * when [nowPlayingEpoch] is still the value this call published. A newer title
     * posted after this clear is not overwritten by this callback.
     *
     * @throws Exception When [onUi] throws.
     */
    private fun clearNowPlaying() {
        synchronized(recoveryLock) {
            shownTrack = ""
            shownArt = ""
        }
        val epoch = nowPlayingEpoch.incrementAndGet()
        onUi {
            if (!released.get() && epoch == nowPlayingEpoch.get()) {
                nowPlaying = ""
                trackArtworkUrl = ""
                trackArtist = ""
                trackSong = ""
            }
        }
    }

    /**
     * A cover address from this title, never the station's own image or stream.
     *
     * Trims [url]. A scheme other than http or https returns empty. When [station]
     * is non-null, a case-insensitive match of the trimmed URL against a non-blank
     * favicon, homepage, stream URL, or original URL also returns empty. Otherwise
     * the trimmed URL is returned. This does not fetch the address.
     *
     * @param url Candidate from the session. An ICY StreamUrl can arrive here; the scheme and station checks are all this method applies.
     * @param station Station being played, or null when none is stored.
     * @return The trimmed http(s) address, or empty when it is rejected.
     */
    private fun trackArtworkAddress(url: String, station: Station?): String {
        val trimmed = url.trim()
        val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase()
        if (scheme != "http" && scheme != "https") {
            return ""
        }
        if (station != null) {
            val own = listOf(station.faviconUrl, station.homepage, station.streamUrl, station.originalUrl)
            if (own.any { it.isNotBlank() && trimmed.equals(it.trim(), ignoreCase = true) }) {
                return ""
            }
        }
        return trimmed
    }

    /**
     * Title payload moved from the recovery lock to the UI callback.
     *
     * Built only for a current attempt. [artist] and [song] are already trimmed.
     *
     * @param text Display string, which may be blank.
     * @param artworkUrl Accepted cover, or empty.
     * @param artist Trimmed separate artist, or empty.
     * @param song Trimmed separate song, or empty.
     */
    private data class PublishedTrack(
        /** Display string passed to [nowPlaying]. */
        val text: String,
        /** Cover passed to [trackArtworkUrl]. Empty when none was accepted. */
        val artworkUrl: String,
        /** Trimmed artist. [publishNowPlaying] stores it only when [text] is not blank. */
        val artist: String,
        /** Trimmed song. [publishNowPlaying] stores it only when [text] is not blank. */
        val song: String,
    )

    /**
     * One open the worker should perform.
     *
     * [token] is the [newest] value at [replace] or at the retry that queued it.
     * [drain] skips the request when [newest] has since changed.
     *
     * @param token Selection identity this open belongs to.
     * @param station Station to open. Its stream URL is validated in [start].
     * @param attempt 1-based attempt. The first [replace] uses 1. A retry uses the next integer.
     * @property token [newest] value this open must still match.
     * @property station Station whose stream should be opened.
     * @property attempt 1-based attempt number stored into [StationPlayback.attempt] if the open proceeds.
     */
    private data class Request(val token: Long, val station: Station, val attempt: Int)

    /**
     * What [start] decided under [recoveryLock] before touching the session.
     *
     * [Play] carries the generation to pass to [AudioSession.play]. [Expired] means
     * a retry found the window elapsed and this call closed it. [Abandoned] means
     * the request must not publish a new status.
     */
    private sealed class OpenDecision {
        /**
         * Open the stream with [generation].
         *
         * @param generation Value just taken from [attemptToken]. Callbacks must echo it.
         * @property generation [attemptToken] after the increment in [start].
         */
        data class Play(val generation: Long) : OpenDecision()

        /**
         * The retry's window was already over and [closeRecoveryLocked] returned true.
         *
         * [start] calls [finishDeadline] and does not open.
         */
        data object Expired : OpenDecision()

        /**
         * The request lost [newest], the owner was released, or the window close lost the race.
         *
         * [start] returns without publishing.
         */
        data object Abandoned : OpenDecision()
    }

    /**
     * Branch chosen by [listener.onFailed] after the attempt token is retired.
     *
     * The enum value is used outside [recoveryLock] to publish. It is not persisted.
     */
    private enum class AttemptOutcome {
        /** A later attempt was queued after [RETRY_DELAY_MS]. Status becomes [PlaybackStatus.Reconnecting]. */
        RETRY,

        /**
         * Time remains, but not more than one retry delay, so no attempt was queued.
         * Status becomes [PlaybackStatus.Reconnecting] and the deadline is left armed.
         */
        WAIT,

        /** An opening failure closed the window. [finishDeadline] publishes a connection timeout. */
        DEADLINE,

        /** Not an opening retry. [PlaybackStatus.Failed] is published without [PlaybackStatus.Failed.connectionTimeout]. */
        FINAL,
    }

    /**
     * One open that the attempt bound may interrupt.
     *
     * [session] is the player [start] passed to [AudioSession.play]. [stopping] is
     * set under [recoveryLock] when the bound callback commits, and cleared on the
     * stop thread after [AudioSession.stop] returns. [generation] is the attempt
     * token. A newer play installs a different instance.
     */
    private class AttemptLease(
        /** Attempt token [start] handed to [AudioSession.play]. */
        val generation: Long,
        /** Player this attempt is opening. Stop uses this reference, not [session]. */
        val session: AudioSession,
    ) {
        /** True while [attemptStop] is inside [AudioSession.stop] for this lease. */
        var stopping = false
    }

    /**
     * Worker factory and the retry constants captured for this class.
     *
     * The delay constants alias the file-level playback constants so call sites
     * inside the class can use the short names.
     */
    private companion object {
        /**
         * A single daemon thread named `station-playback`.
         *
         * [enqueue] calls this again if the previous pool rejects work before release.
         * The old pool is shut down and not awaited.
         *
         * @return A new single-thread executor. The caller stores it in [worker].
         */
        fun newWorker(): ExecutorService {
            return Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "station-playback").apply { isDaemon = true }
            }
        }

        /**
         * Milliseconds between connection attempts.
         *
         * Alias of [PLAYBACK_RETRY_DELAY_MS]. The scheduled retry uses this delay, not the time left in the window.
         */
        const val RETRY_DELAY_MS = PLAYBACK_RETRY_DELAY_MS

        /**
         * [RETRY_DELAY_MS] in nanoseconds.
         *
         * [onFailed] schedules a retry only when [nanosLeft] is strictly greater than this.
         */
        const val RETRY_DELAY_NS = PLAYBACK_RETRY_DELAY_MS * 1_000_000L

        /**
         * Seconds [release] and [awaitIdle] wait for the worker.
         *
         * Five. A timeout is traced from [release] and thrown from [awaitIdle].
         */
        const val RELEASE_WAIT_SECONDS = 5L
    }
}

/**
 * Whole seconds to show for [remainingNs], rounded up.
 *
 * Zero and negative inputs return 0. A positive value uses ceiling division by
 * one second, so 1 nanosecond is 1 second and an exact multiple stays on that
 * multiple. [StationPlayback.publishSeconds] drops a non-positive result.
 *
 * @param remainingNs Time left from [StationPlayback]'s monotonic window. May be negative.
 * @return 0 when [remainingNs] is not positive. Otherwise the ceiling in whole seconds, as [Int].
 */
internal fun countdownSeconds(remainingNs: Long): Int {
    if (remainingNs <= 0L) {
        return 0
    }
    return ((remainingNs + 1_000_000_000L - 1) / 1_000_000_000L).toInt()
}

/**
 * How many times one selection may call [AudioSession.play] inside one recovery window.
 *
 * Five. The attempt counter is 1-based. [StationPlayback] treats an opening failure
 * as retryable only while [StationPlayback.attempt] is still below this value, so
 * the fifth failure is not given another delay.
 */
internal const val PLAYBACK_ATTEMPTS = 5

/**
 * How long one open may sit before [StationPlayback] stops it and reports `timeout`.
 *
 * Eight seconds, measured by [RetryTiming] from [StationPlayback.armAttemptBound].
 * [VlcAudioSession] passes the same number to libvlc as a separate constant.
 * This file does not read that constant.
 */
internal const val PLAYBACK_ATTEMPT_BOUND_MS = 8_000L

/**
 * Delay between a retryable failure and the next [AudioSession.play].
 *
 * One second. A remaining window that is not strictly longer than this does not
 * schedule another attempt. The deadline can still fire.
 */
internal const val PLAYBACK_RETRY_DELAY_MS = 1_000L

/**
 * Five bounded connection attempts plus the four waits between them.
 * Player initialization is not part of this window.
 *
 * [PLAYBACK_ATTEMPTS] times [PLAYBACK_ATTEMPT_BOUND_MS], plus the waits between
 * those attempts. With the constants above that is 44000 milliseconds. The
 * deadline timer is armed for this many milliseconds when the window starts.
 * [nanosLeft][StationPlayback] uses [PLAYBACK_RECOVERY_WINDOW_NS] and [PlaybackClock],
 * which is a different clock from the timer.
 */
internal const val PLAYBACK_RECOVERY_WINDOW_MS =
    PLAYBACK_ATTEMPTS * PLAYBACK_ATTEMPT_BOUND_MS + (PLAYBACK_ATTEMPTS - 1) * PLAYBACK_RETRY_DELAY_MS

/**
 * [PLAYBACK_RECOVERY_WINDOW_MS] in nanoseconds.
 *
 * Added to [windowStart][StationPlayback] inside [nanosLeft][StationPlayback].
 */
internal const val PLAYBACK_RECOVERY_WINDOW_NS = PLAYBACK_RECOVERY_WINDOW_MS * 1_000_000L

/**
 * Whether [type] is a connection-open failure [StationPlayback] may retry.
 *
 * True for `name-resolution`, `connection`, `timeout`, and `http`.
 * [connectionOpeningFailure] returns the first two. The attempt bound reports
 * `timeout`. No caller in this module assigns `http`; the match is still here.
 * `decoder-or-connection`, `start-rejected`, and other strings are false and are
 * not retried.
 *
 * @param type Failure category from [AudioSessionListener.onFailed]. No URL.
 * @return True when [StationPlayback] may schedule another open for this type.
 */
/**
 * One [StationPlayback.startSession] result. The session is not stored yet.
 */
private sealed class SessionAttempt {
    /** [AudioSession.ensureStarted] returned null. */
    class Ready(val session: AudioSession) : SessionAttempt()

    /** Factory or startup failure. [error] is a simple name or the session's failure string. */
    class Failed(val error: String) : SessionAttempt()

    /** Fatal error after the partial session was released. The caller rethrows [error]. */
    class Fatal(val error: Error) : SessionAttempt()
}

private fun isConnectionOpening(type: String): Boolean {
    return type == "name-resolution" || type == "connection" || type == "timeout" || type == "http"
}

/**
 * Redacted station field for a trace, or empty when [playbackDiagnosticDetail] drops it.
 *
 * @param value Codec or similar station text.
 * @return The detail string, or empty when the detail function returns null.
 */
private fun traceField(value: String): String {
    return playbackDiagnosticDetail(value) ?: ""
}

/**
 * How many comma-separated tags in [tags] are non-blank.
 *
 * Traced from [StationPlayback.replace]. The tags themselves are not traced.
 * An empty string yields 0 because [String.split] of an empty receiver still
 * produces one empty piece and that piece is blank.
 *
 * @param tags Station tag list. Commas separate entries.
 * @return Count of pieces that are not blank.
 */
private fun tagCount(tags: String): Int {
    return tags.split(',').count { it.isNotBlank() }
}

/**
 * Process retry timer used when [StationPlayback] is constructed without one.
 *
 * One daemon thread named `station-playback-retry`. [StationPlayback] also schedules
 * the recovery deadline, countdown, and attempt bound here. The thread is not the
 * playback worker and not the Swing thread. [shutdown] does not wait for or
 * interrupt a task that has started.
 */
private class LiveRetryTiming : RetryTiming {
    /**
     * Single-thread scheduler created with the instance.
     *
     * Daemon so it does not keep the process up after [StationPlayback.release].
     */
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "station-playback-retry").apply { isDaemon = true }
    }

    /**
     * Schedule [task] after [delayMs] on [scheduler].
     *
     * The returned ticket calls [java.util.concurrent.Future.cancel] with false,
     * so a task that has started keeps running. [StationPlayback] re-checks the
     * selection inside those tasks.
     *
     * @param delayMs Delay in milliseconds. Zero is still scheduled rather than run inline.
     * @param task Callback. May call back into [StationPlayback] on this scheduler thread.
     * @return Ticket that cancels [task] if it has not started.
     * @throws RejectedExecutionException When [shutdown] has already rejected the schedule. [StationPlayback] does not catch that from this method.
     */
    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        val future = scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return RetryTicket { future.cancel(false) }
    }

    /**
     * Stop the scheduler.
     *
     * [ScheduledExecutorService.shutdown] rejects new tasks and still runs tasks
     * already submitted. It does not interrupt the task that is running.
     * [StationPlayback.release] does not call [ScheduledExecutorService.awaitTermination],
     * so a task already queued can run after [release] returns.
     */
    override fun shutdown() {
        scheduler.shutdown()
    }
}
