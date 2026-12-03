package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.DesktopTrace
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

/** Cancels a retry or recovery deadline that has not run yet. */
internal fun interface RetryTicket {
    fun cancel()
}

/** Monotonic time source. Recovery uses this instead of the wall clock. */
internal fun interface PlaybackClock {
    fun nanoTime(): Long
}

/**
 * Schedules the wait between connection attempts. The wait is not the UI
 * thread and not the player thread, so a new station can cancel it.
 */
internal interface RetryTiming {
    fun schedule(delayMs: Long, task: () -> Unit): RetryTicket

    fun shutdown() {}
}

/**
 * Process-owned playback. One worker serializes native calls. A newer station
 * selection replaces the pending request, so a slow open cannot finish on an
 * older stream after a later selection. A connection-open failure of the same
 * station is retried until its recovery window ends. The detail screen only
 * reads [status].
 */
internal class StationPlayback(
    private val sessions: () -> AudioSession,
    private val onUi: (Runnable) -> Unit = { runnable ->
        if (SwingUtilities.isEventDispatchThread()) {
            runnable.run()
        } else {
            SwingUtilities.invokeLater(runnable)
        }
    },
    private val retries: RetryTiming = LiveRetryTiming(),
    private val clock: PlaybackClock = PlaybackClock { System.nanoTime() },
    private val volumes: PlayerVolumeStore = FilePlayerVolumeStore(),
) {
    var status: PlaybackStatus by mutableStateOf(PlaybackStatus.Idle)
        private set

    /** Artist and title for the current attempt. Empty after a station change. */
    var nowPlaying: String by mutableStateOf("")
        private set

    /**
     * Verified player artwork address for the current title. Empty when the
     * player did not supply one. This is not an ICY StreamUrl or a looked-up cover.
     */
    var trackArtworkUrl: String by mutableStateOf("")
        private set

    /** Player-supplied artist. Empty when the title arrived as one combined string. */
    var trackArtist: String by mutableStateOf("")
        private set

    /** Player-supplied song title. Empty when the title arrived as one combined string. */
    var trackSong: String by mutableStateOf("")
        private set

    /** Whole seconds left in the selection budget. Null once playback is resolved. */
    var secondsRemaining: Int? by mutableStateOf(null)
        private set

    /** Station [status] describes. Updated with [status] on the UI thread. */
    var stationId: String by mutableStateOf("")
        private set

    /** Player mute. Station changes keep this value and do not stop playback. */
    var muted: Boolean by mutableStateOf(false)
        private set

    /** Application volume, 0 through 100. Loaded before the first sound and kept across stations. */
    var outputLevel: Int by mutableStateOf(volumes.read().coerceIn(0, 100))
        private set
    val volume: Int get() = outputLevel

    /** One accepted click after a connection deadline. Cleared before the new attempt starts. */
    private var acceptTimeoutRetry = false

    private val newest = AtomicLong()
    private val attemptToken = AtomicLong()
    private val pending = AtomicReference<Request?>(null)
    private val released = AtomicBoolean(false)
    private val worker = AtomicReference(newWorker())
    private var session: AudioSession? = null
    private var activeStation: Station? = null
    private var shownTrack = ""
    private var shownArt = ""
    @Volatile private var activeUuid = ""
    private var activeCodec = ""
    private var attempt = 0
    @Volatile private var heardPlaying = false
    private var pendingRetry: RetryTicket? = null
    private var pendingDeadline: RetryTicket? = null
    private var pendingTick: RetryTicket? = null
    private var pendingBound: RetryTicket? = null
    @Volatile private var windowSelection = -1L
    @Volatile private var windowStart = -1L
    private val recoveryLock = Any()
    private val nowPlayingEpoch = AtomicLong()
    private val statusObservers = mutableListOf<(PlaybackStatus) -> Unit>()

    /** UI-thread notice after [status] changes. Used by the station-list idle return. */
    internal fun observeStatus(observer: (PlaybackStatus) -> Unit) {
        synchronized(statusObservers) {
            statusObservers += observer
        }
    }

    private val listener = object : AudioSessionListener {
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
            DesktopTrace.event("playback playing", traceFields())
            publish(PlaybackStatus.Playing)
        }

        override fun onFailed(generation: Long, type: String) {
            val outcome = synchronized(recoveryLock) {
                if (!currentAttempt(generation)) {
                    return
                }
                // This attempt's later events must not schedule another retry.
                attemptToken.incrementAndGet()
                val opening = !heardPlaying && isConnectionOpening(type) && windowSelection == newest.get()
                val retryable = opening && attempt < PLAYBACK_ATTEMPTS
                DesktopTrace.event(
                    "playback attempt failed",
                    traceFields() + " type=$type retryable=$retryable",
                )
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

    /** Start or replace the stream for [station]. Does not block the caller. */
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
        publish(PlaybackStatus.Opening)
        publishSeconds(token, null)
        clearNowPlaying()
        DesktopTrace.event(
            "playback requested",
            "station=${station.uuid} codec=${traceField(station.codec)} attempt=1",
        )
        DesktopTrace.event(
            "playback directory fields",
            "station=${station.uuid} tags=${tagCount(station.tags)} favicon=${if (station.faviconUrl.isBlank()) "missing" else "present"}",
        )
        enqueue { drain() }
    }

    /** Remember [level] even while muted. Unmute plays this level rather than the level from when mute began. */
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

    /** Mute or unmute the current player. A second click reverses the first; playback keeps running. */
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

    /** The selection succeeded, but the catalog no longer has that station. */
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
                }
            }.get(RELEASE_WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (ex: TimeoutException) {
            DesktopTrace.event("playback release timed out")
        } catch (ex: Exception) {
            DesktopTrace.event("playback release failed", "error=${ex.javaClass.simpleName}")
        } finally {
            worker.get().shutdown()
            retries.shutdown()
        }
    }

    /** Block until queued playback work has run. Tests use this. */
    fun awaitIdle() {
        worker.get().submit { }.get(RELEASE_WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun scheduleRetryLocked(type: String) {
        val next = attempt + 1
        val selection = newest.get()
        val station = activeStation ?: return
        DesktopTrace.event(
            "playback retry scheduled",
            traceFields() + " next=$next/${PLAYBACK_ATTEMPTS} delayMs=$RETRY_DELAY_MS type=$type",
        )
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

    private fun armDeadline(selection: Long) {
        pendingDeadline = retries.schedule(PLAYBACK_RECOVERY_WINDOW_MS) {
            onDeadline(selection)
        }
    }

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

    /** Caller holds [recoveryLock]. Returns whether this call closed the window. */
    private fun closeRecoveryLocked(): Boolean {
        if (windowSelection < 0L) {
            return false
        }
        clearWindowLocked()
        cancelRetryLocked("deadline")
        attemptToken.incrementAndGet()
        return true
    }

    private fun finishDeadline() {
        publishSeconds(newest.get(), null)
        val reason = if (attempt >= PLAYBACK_ATTEMPTS) "attempts-exhausted" else "recovery-deadline"
        DesktopTrace.event("playback failed", traceFields() + " type=$reason")
        publish(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true))
        enqueue { stopCurrent() }
    }

    /** Caller holds [recoveryLock]. Drops the window so a late event cannot reopen it. */
    private fun clearWindowLocked() {
        windowSelection = -1L
        windowStart = -1L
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

    private fun countdownActive(selection: Long): Boolean {
        return !released.get() && newest.get() == selection && !heardPlaying && windowSelection == selection
    }

    private fun tickDelayMs(selection: Long): Long? {
        if (!countdownActive(selection)) {
            return null
        }
        val left = nanosLeft(selection)
        if (left <= 0L) {
            return null
        }
        val remainder = left % 1_000_000_000L
        val delay = if (remainder == 0L) 1_000L else remainder / 1_000_000L
        return delay.coerceAtLeast(1L)
    }

    private fun cancelRetryLocked(reason: String) {
        val ticket = pendingRetry ?: return
        pendingRetry = null
        ticket.cancel()
        DesktopTrace.event("playback retry cancelled", "station=$activeUuid reason=$reason")
    }

    private fun nanosLeft(selection: Long): Long {
        if (selection != windowSelection || windowStart < 0L) {
            return Long.MIN_VALUE
        }
        return windowStart + PLAYBACK_RECOVERY_WINDOW_NS - clock.nanoTime()
    }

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
        DesktopTrace.event(
            "playback recovery started",
            traceFields() + " windowMs=$PLAYBACK_RECOVERY_WINDOW_MS boundMs=$PLAYBACK_ATTEMPT_BOUND_MS",
        )
    }

    private fun armAttemptBound(generation: Long, selection: Long) {
        val ticket = retries.schedule(PLAYBACK_ATTEMPT_BOUND_MS) {
            val current = synchronized(recoveryLock) {
                currentAttempt(generation) && !heardPlaying && windowSelection == selection
            }
            if (!current) {
                return@schedule
            }
            DesktopTrace.event("playback attempt bound", traceFields() + " boundMs=$PLAYBACK_ATTEMPT_BOUND_MS")
            try {
                session?.stop()
            } catch (ex: Exception) {
                DesktopTrace.event("playback stop failed", "error=${ex.javaClass.simpleName}")
            }
            enqueue { listener.onFailed(generation, "timeout") }
        }
        synchronized(recoveryLock) {
            pendingBound?.cancel()
            pendingBound = ticket
        }
    }

    private fun drain() {
        while (!released.get()) {
            val request = pending.getAndSet(null) ?: return
            if (request.token != newest.get()) {
                continue
            }
            start(request)
        }
    }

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
        val initStarted = System.nanoTime()
        val coldStart = session == null
        if (coldStart) {
            DesktopTrace.event("playback libvlc init start", traceFields())
        }
        val audio = readySession(request) ?: return
        val initMs = (System.nanoTime() - initStarted) / 1_000_000L
        val superseded = synchronized(recoveryLock) {
            request.token != newest.get() || released.get()
        }
        if (superseded) {
            DesktopTrace.event(
                "playback opening skipped",
                "reason=replaced initMs=$initMs station=${station.uuid}",
            )
            return
        }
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
        DesktopTrace.event("playback opening", traceFields() + " initMs=$initMs")
        armAttemptBound(generation, request.token)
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
            abandonSession()
            failStart(generation, ex.javaClass.simpleName)
        }
    }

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

    private fun abandonSession() {
        val current = session ?: return
        session = null
        try {
            current.release()
        } catch (ex: Throwable) {
            DesktopTrace.event("playback session abandoned", "error=${ex.javaClass.simpleName}")
        }
    }

    private fun readySession(request: Request): AudioSession? {
        val existing = session
        if (existing != null) {
            return existing
        }
        val created = try {
            sessions()
        } catch (ex: Exception) {
            failInit(request, ex.javaClass.simpleName)
            return null
        }
        created.setListener(listener)
        val failure = try {
            created.ensureStarted()
        } catch (ex: Exception) {
            failInit(request, ex.javaClass.simpleName)
            return null
        }
        if (failure != null) {
            failInit(request, failure)
            return null
        }
        session = created
        return created
    }

    private fun failInit(request: Request, error: String) {
        val current = synchronized(recoveryLock) {
            if (request.token != newest.get() || released.get() || windowSelection != request.token) {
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
        publish(PlaybackStatus.Failed("Audio player is unavailable."))
    }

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

    private fun currentAttempt(generation: Long): Boolean {
        return generation != 0L && generation == attemptToken.get() && !released.get()
    }

    private fun traceFields(): String {
        return "station=$activeUuid codec=$activeCodec attempt=$attempt/${PLAYBACK_ATTEMPTS}"
    }

    private fun publish(next: PlaybackStatus) {
        if (released.get()) {
            return
        }
        val uuid = activeUuid
        synchronized(recoveryLock) {
            acceptTimeoutRetry = next is PlaybackStatus.Failed && next.connectionTimeout
        }
        onUi {
            status = next
            stationId = uuid
            if (next is PlaybackStatus.Playing || next is PlaybackStatus.Failed) {
                secondsRemaining = null
            }
            val observers = synchronized(statusObservers) { statusObservers.toList() }
            observers.forEach { it(next) }
        }
    }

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

    private fun publishNowPlaying(generation: Long, published: PublishedTrack) {
        val epoch = nowPlayingEpoch.incrementAndGet()
        onUi {
            if (!released.get() && epoch == nowPlayingEpoch.get() && generation == attemptToken.get()) {
                nowPlaying = published.text
                trackArtworkUrl = published.artworkUrl
                trackArtist = if (published.text.isBlank()) "" else published.artist
                trackSong = if (published.text.isBlank()) "" else published.song
                DesktopTrace.event(
                    "playback artwork",
                    "result=${if (published.text.isBlank()) "cleared" else if (published.artworkUrl.isBlank()) "absent" else "supplied"}",
                )
            }
        }
    }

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

    /** A cover address from this title, never the station's own image or stream. */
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

    private data class PublishedTrack(
        val text: String,
        val artworkUrl: String,
        val artist: String,
        val song: String,
    )

    private data class Request(val token: Long, val station: Station, val attempt: Int)

    private sealed class OpenDecision {
        data class Play(val generation: Long) : OpenDecision()
        data object Expired : OpenDecision()
        data object Abandoned : OpenDecision()
    }

    private enum class AttemptOutcome {
        RETRY,
        WAIT,
        DEADLINE,
        FINAL,
    }

    private companion object {
        fun newWorker(): ExecutorService {
            return Executors.newSingleThreadExecutor { runnable ->
                Thread(runnable, "station-playback").apply { isDaemon = true }
            }
        }

        const val RETRY_DELAY_MS = PLAYBACK_RETRY_DELAY_MS
        const val RETRY_DELAY_NS = PLAYBACK_RETRY_DELAY_MS * 1_000_000L
        const val RELEASE_WAIT_SECONDS = 5L
    }
}

internal fun countdownSeconds(remainingNs: Long): Int {
    if (remainingNs <= 0L) {
        return 0
    }
    return ((remainingNs + 1_000_000_000L - 1) / 1_000_000_000L).toInt()
}

internal const val PLAYBACK_ATTEMPTS = 5
internal const val PLAYBACK_ATTEMPT_BOUND_MS = 8_000L
internal const val PLAYBACK_RETRY_DELAY_MS = 1_000L

/**
 * Five bounded connection attempts plus the four waits between them.
 * Player initialization is not part of this window.
 */
internal const val PLAYBACK_RECOVERY_WINDOW_MS =
    PLAYBACK_ATTEMPTS * PLAYBACK_ATTEMPT_BOUND_MS + (PLAYBACK_ATTEMPTS - 1) * PLAYBACK_RETRY_DELAY_MS
internal const val PLAYBACK_RECOVERY_WINDOW_NS = PLAYBACK_RECOVERY_WINDOW_MS * 1_000_000L

private fun isConnectionOpening(type: String): Boolean {
    return type == "name-resolution" || type == "connection" || type == "timeout" || type == "http"
}

private fun traceField(value: String): String {
    return playbackDiagnosticDetail(value) ?: ""
}

private fun tagCount(tags: String): Int {
    return tags.split(',').count { it.isNotBlank() }
}

private class LiveRetryTiming : RetryTiming {
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "station-playback-retry").apply { isDaemon = true }
    }

    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        val future = scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS)
        return RetryTicket { future.cancel(false) }
    }

    override fun shutdown() {
        scheduler.shutdown()
    }
}
