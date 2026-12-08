/**
 * Playback owner tests and the fakes they drive.
 *
 * [StationPlayback] is constructed with [FakeSession] and, unless a test says
 * otherwise, an [onUi] callback that runs inline. Recovery tests pass [ManualRetries]
 * and [ManualClock] so waits do not sleep. Navigation tests build a [com.screamingyellowfish.media.applet.desktop.WebRadioPresenter]
 * over a seeded US catalog. No test starts libvlc. Assertions read [StationPlayback]
 * state after [StationPlayback.awaitIdle] or after a manual timer fire.
 */
package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.STATION_LIST_IDLE_MS
import com.screamingyellowfish.media.applet.desktop.WebRadioPresenter
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationDirectory
import com.screamingyellowfish.media.engine.StationFetchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * [playbackDiagnosticDetail] and [connectionOpeningFailure] against fixed strings.
 *
 * No player, clock, or network. Each assertion is one input and one expected category or null.
 */
class PlaybackDiagnosticsTest {
    @Test
    /**
     * Addresses and `@` are omitted; other text is kept.
     *
     * No fixture beyond the strings in the assertions. No wait.
     *
     * Asserts an `http://` line and a `user:secret@host` line return null, and `cannot decode` is unchanged.
     *
     * @throws AssertionError When a redaction result differs.
     */
    fun dropsMessagesThatCarryAnAddressOrCredential() {
        assertNull(playbackDiagnosticDetail("failed http://example.invalid/live"))
        assertNull(playbackDiagnosticDetail("user:secret@host"))
        assertEquals("cannot decode", playbackDiagnosticDetail("cannot decode"))
    }

    @Test
    /**
     * Only the known opening lines become retry categories.
     *
     * The host line is a name lookup. HTTP failure, HTTP 404, and a timeout are `connection`.
     * Cancellation, `Your input can't be opened`, and `cannot decode` stay null. No wait.
     *
     * @throws AssertionError When a category differs.
     */
    fun classifiesOnlyKnownConnectionOpeningMessages() {
        assertEquals(
            "name-resolution",
            connectionOpeningFailure("cannot resolve station-host port 443: No such host is known."),
        )
        assertEquals("connection", connectionOpeningFailure("HTTP connection failure"))
        assertEquals("connection", connectionOpeningFailure("access error: HTTP 404 error"))
        assertEquals("connection", connectionOpeningFailure("connection timed out"))
        assertNull(connectionOpeningFailure("local stream 1 error: Cancellation (0x8)"))
        assertNull(connectionOpeningFailure("Your input can't be opened"))
        assertNull(connectionOpeningFailure("cannot decode"))
    }
}

/**
 * [StationPlayback] selection, recovery, metadata, and release without a presenter.
 *
 * [playback] wires [FakeSession] and an inline UI callback. Tests that move time
 * pass [ManualRetries] and [ManualClock]. [StationPlayback.awaitIdle] waits for the
 * worker, not for a timer. Timer callbacks are fired by the test.
 */
class StationPlaybackTest {
    /**
     * Whole seconds in [PLAYBACK_RECOVERY_WINDOW_MS].
     *
     * The countdown assertions compare against this value. It is the constant divided
     * by 1000, not a separately chosen duration.
     */
    private val recoverySeconds = (PLAYBACK_RECOVERY_WINDOW_MS / 1000L).toInt()
    @Test
    /**
     * [countdownSeconds] ceilings positive nanoseconds and clamps the rest to zero.
     *
     * No [StationPlayback]. No clock runs. 20 seconds and one nanosecond past 19 seconds
     * are 20. An exact 19 seconds is 19. One nanosecond is 1. Zero and negative are 0.
     *
     * @throws AssertionError When a rounding result differs.
     */
    fun countdownSecondsRoundsUpAndNeverGoesNegative() {
        assertEquals(20, countdownSeconds(20_000_000_000L))
        assertEquals(20, countdownSeconds(19_000_000_001L))
        assertEquals(19, countdownSeconds(19_000_000_000L))
        assertEquals(1, countdownSeconds(1L))
        assertEquals(0, countdownSeconds(0L))
        assertEquals(0, countdownSeconds(-1L))
    }

    @Test
    /**
     * A slow first open does not play streams that were replaced before it returned.
     *
     * [FakeSession.holdFirst] blocks the first [AudioSession.play]. The test waits up to
     * 2 seconds for [FakeSession.onEnterFirst], then replaces with stations b and c.
     * Releasing the latch lets the worker finish. [StationPlayback.awaitIdle] follows.
     *
     * Asserts b was never played, the last URL is c, status is [PlaybackStatus.Playing],
     * and a playing callback for the first generation does not change the last URL.
     *
     * @throws AssertionError When a replaced URL is played or the status is not playing.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    fun rapidReplacementKeepsOnlyTheLatestStream() {
        val fake = FakeSession()
        val playback = playback(fake)
        fake.holdFirst = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.onEnterFirst = { entered.countDown() }
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        playback.replace(station("b", "http://example.invalid/b"))
        playback.replace(station("c", "http://example.invalid/c", codec = "AAC"))
        fake.holdFirst?.countDown()
        playback.awaitIdle()
        assertFalse(fake.played.contains("http://example.invalid/b"))
        assertEquals("http://example.invalid/c", fake.played.last())
        assertEquals(PlaybackStatus.Playing, playback.status)
        fake.callback?.onPlaying(fake.generations.first())
        assertEquals("http://example.invalid/c", fake.played.last())
        playback.release()
    }

    @Test
    /**
     * A failure for the generation that was replaced does not change the new station.
     *
     * Station a is opened and the worker goes idle. Station b replaces it and goes idle.
     * The test then delivers a failure for a's generation on the test thread.
     *
     * Asserts status stays [PlaybackStatus.Playing] and the last URL is b. No timer.
     *
     * @throws AssertionError When the stale failure changes status or the played URL.
     */
    fun lateFailureFromTheReplacedStreamIsIgnored() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        val oldGeneration = fake.generations.single()
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        fake.callback?.onFailed(oldGeneration, "decoder-or-connection")
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("http://example.invalid/b", fake.played.last())
        playback.release()
    }

    @Test
    /**
     * An empty URL and a non-HTTP URL stop the previous session and do not open.
     *
     * Station a is played first. Station b has an empty URL. Station c uses `ftp`.
     * Each replacement is followed by [StationPlayback.awaitIdle]. No recovery clock.
     *
     * Asserts only a's URL was played, stop was called once then twice, the failure
     * sentences match the empty and non-HTTP cases, and [StationPlayback.secondsRemaining] is null.
     *
     * @throws AssertionError When a bad URL is opened or the failure sentence differs.
     */
    fun invalidAddressStopsThePreviousStreamAndDoesNotOpenIt() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        playback.replace(station("b", ""))
        playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        assertEquals(1, fake.stopped.get())
        assertEquals(PlaybackStatus.Failed("No stream address for this station."), playback.status)
        assertEquals(null, playback.secondsRemaining)
        playback.replace(station("c", "ftp://example.invalid/c"))
        playback.awaitIdle()
        assertEquals(2, fake.stopped.get())
        assertEquals(PlaybackStatus.Failed("This station's address is not an HTTP stream."), playback.status)
        assertEquals(null, playback.secondsRemaining)
        playback.release()
    }

    @Test
    /**
     * The countdown follows [PLAYBACK_RECOVERY_WINDOW_MS] and a fired deadline stays failed.
     *
     * The test name is not a second duration. [recoverySeconds] is the window constant
     * in whole seconds. [FakeSession.failureType] is `name-resolution`, so the first open
     * fails inside [AudioSession.play] and status becomes [PlaybackStatus.Reconnecting].
     * [ManualClock] starts at 0. Moving it to 1 second and firing the first 1000 ms task
     * shows one second less. Firing another 1000 ms task does not start a second window
     * or change the displayed seconds. Setting the clock to [PLAYBACK_RECOVERY_WINDOW_NS]
     * and firing the window delay fails the selection.
     *
     * Asserts two plays of the same URL, a connection-timeout failure, a null countdown,
     * and that a later failure or playing callback for the exhausted generation does not
     * open again or clear the failure.
     *
     * @throws AssertionError When the countdown, status, or play count differs.
     */
    fun recoveryBudgetIsTwentySecondsAndDoesNotRestart() {
        val clock = ManualClock()
        val fake = FakeSession()
        fake.failureType = "name-resolution"
        fake.clock = clock
        val timing = ManualRetries()
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        clock.nanos = 1_000_000_000L
        timing.fireFirst(1_000L)
        assertEquals(recoverySeconds - 1, playback.secondsRemaining)
        timing.fireFirst(1_000L)
        playback.awaitIdle()
        assertEquals(recoverySeconds - 1, playback.secondsRemaining)
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        clock.nanos = PLAYBACK_RECOVERY_WINDOW_NS
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/a"), fake.played)
        val exhausted = fake.generations.last()
        fake.callback?.onFailed(exhausted, "name-resolution")
        fake.callback?.onPlaying(exhausted)
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(2, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * A successful retry clears the window so a later timer fire does not open again.
     *
     * The first open fails with `connection` and leaves a 1000 ms retry. The clock moves
     * to 1 second, the failure type is cleared, and [ManualRetries.fire] runs that retry.
     * [StationPlayback.awaitIdle] waits for the second open.
     *
     * Asserts [PlaybackStatus.Playing], a null countdown, two plays, and an empty timer
     * list. A further [ManualRetries.fire] does not add a play.
     *
     * @throws AssertionError When recovery continues after playing.
     */
    fun playingBeforeTheDeadlineClearsRecovery() {
        val clock = ManualClock()
        val fake = FakeSession()
        fake.failureType = "connection"
        val timing = ManualRetries()
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        assertEquals(1_000L, timing.delayMs)
        clock.nanos = 1_000_000_000L
        fake.failureType = null
        timing.fire()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals(2, fake.played.size)
        assertEquals(emptyList<Long>(), timing.pendingDelays())
        timing.fire()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(2, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * An open that never callbacks fails when the recovery deadline is fired.
     *
     * [FakeSession.stall] returns from [AudioSession.play] without playing or failing.
     * After [StationPlayback.awaitIdle] the status is still [PlaybackStatus.Opening],
     * the countdown is [recoverySeconds], and the pending delays include the window.
     * Stop has not been called. The clock jumps to the end of the window and the window
     * delay is fired, then the worker is awaited.
     *
     * Asserts a connection-timeout failure, one stop, one play, a null countdown, and
     * that playing or failure callbacks for the stalled generation do not open again.
     *
     * @throws AssertionError When the stall does not end as a connection timeout.
     */
    fun stalledOpeningFailsWhenTheDeadlineArrives() {
        val clock = ManualClock()
        val fake = FakeSession()
        fake.stall = true
        val timing = ManualRetries()
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Opening, playback.status)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertTrue(timing.pendingDelays().contains(PLAYBACK_RECOVERY_WINDOW_MS))
        assertEquals(0, fake.stopped.get())
        clock.nanos = PLAYBACK_RECOVERY_WINDOW_NS
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(1, fake.stopped.get())
        assertEquals(1, fake.played.size)
        val stalled = fake.generations.single()
        fake.callback?.onPlaying(stalled)
        fake.callback?.onFailed(stalled, "connection")
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(1, fake.played.size)
        assertEquals(null, playback.secondsRemaining)
        playback.release()
    }

    @Test
    /**
     * The deadline publishes failure before a blocked [AudioSession.play] returns.
     *
     * [FakeSession.holdFirst] blocks the first play. The test waits up to 2 seconds to
     * enter that play, then fires the window delay without advancing [ManualClock] and
     * without releasing the latch.
     *
     * Asserts [PlaybackStatus.Failed] with [PlaybackStatus.Failed.connectionTimeout] and
     * a null countdown while the play is still blocked. After the latch releases and the
     * worker is idle, a playing callback does not clear the failure or add a play.
     *
     * @throws AssertionError When the failure waits for the blocked play.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    fun deadlineFailsWhileThePlayerThreadIsBlocked() {
        val clock = ManualClock()
        val fake = FakeSession()
        val held = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdFirst = held
        fake.onEnterFirst = { entered.countDown() }
        val timing = ManualRetries()
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(null, playback.secondsRemaining)
        held.countDown()
        playback.awaitIdle()
        fake.callback?.onPlaying(fake.generations.single())
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(1, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * An [Error] from a later open drops that session and the next station still plays.
     *
     * Station a plays. [FakeSession.throwNext] is set. Station b's open throws. Station c
     * is then replaced. Each step awaits the worker. No manual clock.
     *
     * Asserts b ends in [PlaybackStatus.Failed] without a countdown, the fake was released,
     * c is the last URL, and c is [PlaybackStatus.Playing].
     *
     * @throws AssertionError When the throw prevents the following station from playing.
     */
    fun thrownFailureLeavesTheNextStationPlayable() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        fake.throwNext = Error("Invalid memory access")
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertTrue(fake.released)
        playback.replace(station("c", "http://example.invalid/c"))
        playback.awaitIdle()
        assertEquals("http://example.invalid/c", fake.played.last())
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    @Test
    /**
     * The same station can be selected again after the first open throws.
     *
     * [FakeSession.throwNext] is set before the first [StationPlayback.replace], so that
     * open fails. The same station is replaced again with the throw cleared by the fake.
     *
     * Asserts a non-timeout failure, then two plays of the same URL and [PlaybackStatus.Playing].
     *
     * @throws AssertionError When the second selection does not play.
     */
    fun retryAfterThrownFailurePlaysAgain() {
        val fake = FakeSession()
        val playback = playback(fake)
        fake.throwNext = Error("Invalid memory access")
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/a"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    @Test
    /**
     * A throw from an open that was already replaced does not become the newest result.
     *
     * Station a plays. Station b blocks inside [FakeSession.beforePlay] after the test
     * has entered it. The test waits up to 2 seconds for that enter, replaces with c,
     * then lets b throw.
     *
     * Asserts the last URL is c, c was not also recorded before the last entry, and
     * status is [PlaybackStatus.Playing].
     *
     * @throws AssertionError When b's throw replaces c.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    fun blockedThrowingOpenDoesNotOverwriteTheNewestSelection() {
        val fake = FakeSession()
        val releaseBlocked = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.beforePlay = { url ->
            if (url.endsWith("/b")) {
                entered.countDown()
                releaseBlocked.await()
                fake.throwNext = Error("Invalid memory access")
            }
        }
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.replace(station("b", "http://example.invalid/b"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        playback.replace(station("c", "http://example.invalid/c"))
        releaseBlocked.countDown()
        playback.awaitIdle()
        assertEquals("http://example.invalid/c", fake.played.last())
        assertFalse(fake.played.dropLast(1).contains("http://example.invalid/c"))
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    @Test
    /**
     * One retry click after a connection timeout opens again. A second click does not.
     *
     * The first open stalls. The clock and the window delay produce a connection-timeout
     * failure. [FakeSession.stall] is then cleared. [StationPlayback.retryTimedOutConnection]
     * is called twice before [StationPlayback.awaitIdle].
     *
     * Asserts the status passes through [PlaybackStatus.Opening] to [PlaybackStatus.Playing]
     * and the URL was played twice, not three times.
     *
     * @throws AssertionError When the double click starts two recovers or none.
     */
    fun connectionTimeoutRetryStartsOneRecovery() {
        val clock = ManualClock()
        val fake = FakeSession()
        fake.stall = true
        val timing = ManualRetries()
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        clock.nanos = PLAYBACK_RECOVERY_WINDOW_NS
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        fake.stall = false
        playback.retryTimedOutConnection()
        playback.retryTimedOutConnection()
        assertEquals(PlaybackStatus.Opening, playback.status)
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/a"), fake.played)
        playback.release()
    }

    @Test
    /**
     * `decoder-or-connection` does not arm a retry or a timeout click.
     *
     * The fake fails with that type. [ManualRetries] records no delay. Firing the timer
     * and calling [StationPlayback.retryTimedOutConnection] are both attempted.
     *
     * Asserts one play, [PlaybackStatus.Failed] without a connection timeout, and an empty
     * pending-delay list before and after the extra fire and click.
     *
     * @throws AssertionError When an unclassified failure is retried.
     */
    fun unclassifiedFailureIsNotRetried() {
        val fake = FakeSession()
        fake.failureType = "decoder-or-connection"
        val timing = ManualRetries()
        val playback = playback(fake, timing)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        assertEquals(1, fake.played.size)
        assertEquals(emptyList<Long>(), timing.pendingDelays())
        timing.fire()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        assertEquals(1, fake.played.size)
        playback.retryTimedOutConnection()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        assertEquals(1, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * Replacing during the retry wait plays the new station and drops the old retry.
     *
     * Station a fails with `connection` and sits in [PlaybackStatus.Reconnecting].
     * The failure type is cleared and station b replaces a before [ManualRetries.fire].
     * The fire runs after b has gone idle.
     *
     * Asserts the played URLs are a then b, status is [PlaybackStatus.Playing], and a
     * second fire does not add a play. Pending delays are empty after the replacement's open.
     *
     * @throws AssertionError When a's retry still opens.
     */
    fun replacementDuringRetryDelayCancelsThePreviousStation() {
        val fake = FakeSession()
        fake.failureType = "connection"
        val timing = ManualRetries()
        val playback = playback(fake, timing)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        fake.failureType = null
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        timing.fire()
        playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/b"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(emptyList<Long>(), timing.pendingDelays())
        timing.fire()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(2, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * A second failure and a playing callback for the attempt that already failed are ignored.
     *
     * The open fails with `name-resolution`, which schedules one 1000 ms retry. The test
     * delivers that same generation's failure and playing events before firing the timer.
     * The failure type is cleared so the scheduled retry can succeed.
     *
     * Asserts status stays [PlaybackStatus.Reconnecting] with one play and a 1000 ms delay,
     * then [PlaybackStatus.Playing] with two plays after the fire.
     *
     * @throws AssertionError When the extra callbacks schedule or cancel the retry.
     */
    fun staleAttemptEventsDoNotStartAnotherRecovery() {
        val fake = FakeSession()
        fake.failureType = "name-resolution"
        val timing = ManualRetries()
        val playback = playback(fake, timing)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        val first = fake.generations.single()
        fake.callback?.onFailed(first, "name-resolution")
        fake.callback?.onPlaying(first)
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        assertEquals(1, fake.played.size)
        assertEquals(1000L, timing.delayMs)
        fake.failureType = null
        timing.fire()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(2, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * [StationPlayback.release] drops a retry that has not been fired.
     *
     * The open fails with `connection`. Release runs, then the timer is fired twice.
     *
     * Asserts the fake was released, one URL was played, and no delay remains.
     *
     * @throws AssertionError When the retry runs after release.
     */
    fun releaseCancelsAPendingRetry() {
        val fake = FakeSession()
        fake.failureType = "connection"
        val timing = ManualRetries()
        val playback = playback(fake, timing)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        playback.release()
        timing.fire()
        timing.fire()
        assertTrue(fake.released)
        assertEquals(1, fake.played.size)
        assertEquals(emptyList<Long>(), timing.pendingDelays())
    }

    @Test
    /**
     * Station change clears now-playing text, and the old generation cannot put it back.
     *
     * After a plays, its generation reports `Ada Vega - Glass Hour`. Replacing with b
     * is asserted immediately, before [StationPlayback.awaitIdle], because the clear is
     * posted on the inline UI callback. The old generation reports the same title again.
     * After idle, b's generation reports `Night Bus`.
     *
     * Asserts the title clears, the stale title stays absent, `Night Bus` is shown, and
     * artwork is empty.
     *
     * @throws AssertionError When metadata survives the replacement or the new title is dropped.
     */
    fun replacementClearsMetadataAndIgnoresThePreviousAttempt() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        val first = fake.generations.single()
        fake.callback?.onNowPlaying(first, "Ada Vega - Glass Hour")
        assertEquals("Ada Vega - Glass Hour", playback.nowPlaying)
        playback.replace(station("b", "http://example.invalid/b"))
        assertEquals("", playback.nowPlaying)
        fake.callback?.onNowPlaying(first, "Ada Vega - Glass Hour")
        playback.awaitIdle()
        assertEquals("", playback.nowPlaying)
        val second = fake.generations.last()
        fake.callback?.onNowPlaying(second, "Night Bus")
        assertEquals("Night Bus", playback.nowPlaying)
        assertEquals("", playback.trackArtworkUrl)
        playback.release()
    }

    @Test
    /**
     * Artwork stays with a repeated title and clears when the title changes or goes blank.
     *
     * One generation reports a title with an https cover, the same title with an empty
     * cover, a different title with an empty cover, then a blank title with the old cover.
     * No timer.
     *
     * Asserts the cover is kept on the repeat, cleared for `Night Bus`, and cleared together
     * with the blank title.
     *
     * @throws AssertionError When artwork sticks to the wrong title.
     */
    fun trackArtworkFollowsTheTitleAndARepeatedTitleKeepsItsCover() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        val generation = fake.generations.single()
        fake.callback?.onNowPlaying(generation, "Ada Vega - Glass Hour", "https://covers.example/glass.png")
        assertEquals("Ada Vega - Glass Hour", playback.nowPlaying)
        assertEquals("https://covers.example/glass.png", playback.trackArtworkUrl)
        fake.callback?.onNowPlaying(generation, "Ada Vega - Glass Hour", "")
        assertEquals("https://covers.example/glass.png", playback.trackArtworkUrl)
        fake.callback?.onNowPlaying(generation, "Night Bus", "")
        assertEquals("Night Bus", playback.nowPlaying)
        assertEquals("", playback.trackArtworkUrl)
        fake.callback?.onNowPlaying(generation, "", "https://covers.example/glass.png")
        assertEquals("", playback.nowPlaying)
        assertEquals("", playback.trackArtworkUrl)
        playback.release()
    }

    @Test
    /**
     * Artwork is cleared on replace, and the previous generation cannot restore it.
     *
     * Station a receives a title and cover. Station b replaces it. The assertion of the
     * clear happens before await. The old generation reports the same title and cover.
     * After idle, b's generation reports a different cover.
     *
     * Asserts both title and artwork are empty after the replace and after the stale
     * callback, then b's cover is stored.
     *
     * @throws AssertionError When the old cover reappears after the station change.
     */
    fun stationChangeDropsArtworkAndALateResultCannotRestoreIt() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        val first = fake.generations.single()
        fake.callback?.onNowPlaying(first, "Ada Vega - Glass Hour", "https://covers.example/glass.png")
        playback.replace(station("b", "http://example.invalid/b"))
        assertEquals("", playback.nowPlaying)
        assertEquals("", playback.trackArtworkUrl)
        fake.callback?.onNowPlaying(first, "Ada Vega - Glass Hour", "https://covers.example/glass.png")
        playback.awaitIdle()
        assertEquals("", playback.trackArtworkUrl)
        val second = fake.generations.last()
        fake.callback?.onNowPlaying(second, "Night Bus", "https://covers.example/night.png")
        assertEquals("https://covers.example/night.png", playback.trackArtworkUrl)
        playback.release()
    }

    @Test
    /**
     * Favicon, homepage, and stream URL are not stored as the track cover.
     *
     * The station carries a favicon and a homepage. The same generation reports those
     * addresses, the stream URL, and then a distinct https cover. No timer.
     *
     * Asserts the three station addresses leave [StationPlayback.trackArtworkUrl] empty
     * and the distinct cover is stored.
     *
     * @throws AssertionError When a station address is kept as artwork.
     */
    fun stationImageAndStreamAddressAreNotUsedAsTrackArtwork() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(
            station(
                "a",
                "http://example.invalid/a",
                faviconUrl = "https://cdn.example/logo.png",
                homepage = "https://station.example/",
            ),
        )
        playback.awaitIdle()
        val generation = fake.generations.single()
        fake.callback?.onNowPlaying(generation, "Ada Vega - Glass Hour", "https://cdn.example/logo.png")
        assertEquals("", playback.trackArtworkUrl)
        fake.callback?.onNowPlaying(generation, "Ada Vega - Glass Hour", "https://station.example/")
        assertEquals("", playback.trackArtworkUrl)
        fake.callback?.onNowPlaying(generation, "Ada Vega - Glass Hour", "http://example.invalid/a")
        assertEquals("", playback.trackArtworkUrl)
        fake.callback?.onNowPlaying(generation, "Ada Vega - Glass Hour", "https://covers.example/glass.png")
        assertEquals("https://covers.example/glass.png", playback.trackArtworkUrl)
        playback.release()
    }

    @Test
    /**
     * Separate artist and song fields clear when the station is replaced.
     *
     * The generation reports artist `Eagles` and song `Take It Easy` with an empty cover.
     * The next station is asserted before await, on the inline UI callback.
     *
     * Asserts both fields and the empty artwork, then empty artist and song after replace.
     *
     * @throws AssertionError When artist or song survives the station change.
     */
    fun separateArtistAndSongClearWithTheStation() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        val generation = fake.generations.single()
        fake.callback?.onNowPlaying(generation, "Eagles - Take It Easy", "", "Eagles", "Take It Easy")
        assertEquals("Eagles", playback.trackArtist)
        assertEquals("Take It Easy", playback.trackSong)
        assertEquals("", playback.trackArtworkUrl)
        playback.replace(station("b", "http://example.invalid/b"))
        assertEquals("", playback.trackArtist)
        assertEquals("", playback.trackSong)
        playback.release()
    }

    @Test
    /**
     * After [StationPlayback.release], another replace does not open.
     *
     * Station a plays. Release is called twice. Station b is then replaced. No await after
     * the second replace, and no timer.
     *
     * Asserts the fake is released and only a's URL was played.
     *
     * @throws AssertionError When b is opened after release.
     */
    fun releaseStopsFurtherPlayback() {
        val fake = FakeSession()
        val playback = playback(fake)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        playback.release()
        playback.release()
        playback.replace(station("b", "http://example.invalid/b"))
        assertTrue(fake.released)
        assertEquals(listOf("http://example.invalid/a"), fake.played)
    }

    /**
     * Owner with [fake], inline UI updates, and the real retry timer and clock.
     *
     * Tests that use this overload either finish without waiting on that timer or call
     * [StationPlayback.release] without firing it. Time-sensitive tests use the other overload.
     *
     * @param fake Session every open uses. The factory returns the same instance.
     * @return A playback owner whose [StationPlayback.status] writes are synchronous.
     */
    private fun playback(fake: FakeSession): StationPlayback {
        return StationPlayback(sessions = { fake }, onUi = { it.run() })
    }

    /**
     * Owner with an injected timer and clock.
     *
     * [clock] defaults to a clock that stays at 0. The UI callback is inline. The test
     * moves [ManualClock.nanos] and calls [ManualRetries.fire] or [ManualRetries.fireDelay].
     * Nothing in this helper sleeps.
     *
     * @param fake Session every open uses.
     * @param timing Timer the test fires. Not [LiveRetryTiming].
     * @param clock Monotonic clock. Defaults to 0.
     * @return A playback owner whose status writes are synchronous.
     */
    private fun playback(fake: FakeSession, timing: RetryTiming, clock: PlaybackClock = PlaybackClock { 0L }): StationPlayback {
        return StationPlayback(sessions = { fake }, onUi = { it.run() }, retries = timing, clock = clock)
    }
    @Test
    /**
     * A factory throw leaves Opening and does not start the connection retry.
     *
     * The first [sessions][StationPlayback] call throws. No session exists to release.
     * The same owner then selects another station whose factory returns [FakeSession].
     *
     * Asserts the unavailable failure has no connection-timeout flag, no countdown,
     * and no pending retry, then that the later station plays.
     *
     * @throws AssertionError When the failure stays on Opening, retries, or blocks the next selection.
     */
    fun constructionFailureIsTerminalAndTheNextSelectionCanStart() {
        val timing = ManualRetries()
        val fake = FakeSession()
        var builds = 0
        val phases = mutableListOf<PlaybackStatus>()
        lateinit var playback: StationPlayback
        playback = StationPlayback(
            sessions = {
                builds += 1
                if (builds == 1) {
                    throw IllegalStateException("no player")
                }
                fake
            },
            onUi = { action ->
                action.run()
                phases += playback.status
            },
            retries = timing,
            clock = ManualClock(),
        )
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertTrue(phases.contains(PlaybackStatus.Initializing))
        assertInitializationFailure(playback, timing)
        assertTrue(fake.played.isEmpty())
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("b", playback.stationId)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        assertEquals(null, playback.secondsRemaining)
        playback.release()
    }

    @Test
    /**
     * A failure string from [AudioSession.ensureStarted] is terminal and does not release again.
     *
     * [FakeSession.ensureFailure] is returned once. This fake does not release itself
     * for that string, matching the owner's contract that the session already cleaned
     * up before returning the name.
     *
     * Asserts the unavailable failure, no countdown, no pending retry, and no [AudioSession.release].
     *
     * @throws AssertionError When the failure retries or releases the session.
     */
    fun ensureStartedFailureStringIsTerminalWithoutAnotherRelease() {
        val timing = ManualRetries()
        val fake = FakeSession()
        fake.ensureFailure = "LibVlc"
        val playback = playback(fake, timing, ManualClock())
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertInitializationFailure(playback, timing)
        assertTrue(fake.played.isEmpty())
        assertEquals(0, fake.releaseCalls)
        playback.release()
        assertEquals(0, fake.releaseCalls)
    }

    @Test
    /**
     * A throw from [AudioSession.ensureStarted] releases the partial session and still publishes.
     *
     * [FakeSession.ensureFailureThrow] is thrown once, and [FakeSession.release] throws
     * on that cleanup. The failure status is published after the cleanup throw.
     *
     * Asserts one release, the unavailable failure, and no connection retry.
     *
     * @throws AssertionError When the partial session is kept or the failure is suppressed.
     */
    fun ensureStartedThrowReleasesAndStillPublishesWhenCleanupThrows() {
        val timing = ManualRetries()
        val fake = FakeSession()
        fake.ensureFailureThrow = IllegalStateException("init")
        fake.releaseFailure = IllegalStateException("cleanup")
        val playback = playback(fake, timing, ManualClock())
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertInitializationFailure(playback, timing)
        assertEquals(1, fake.releaseCalls)
        assertTrue(fake.played.isEmpty())
        playback.release()
        assertEquals(1, fake.releaseCalls)
    }

    @Test
    /**
     * An init failure that finishes after a newer selection does not publish over it.
     *
     * Station a blocks in [AudioSession.ensureStarted]. Station b is selected, then a
     * throws. b's session is a second fake that starts cleanly.
     *
     * Asserts a was released, b is the station playing, and the unavailable failure
     * was never applied.
     *
     * @throws AssertionError When a's failure replaces b.
     * @throws InterruptedException When a does not enter [AudioSession.ensureStarted].
     */
    fun supersededInitializationFailureDoesNotReplaceTheNewerSelection() {
        val first = FakeSession()
        val second = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        first.holdStart = releaseStart
        first.onEnterStart = { entered.countDown() }
        var builds = 0
        val phases = mutableListOf<PlaybackStatus>()
        lateinit var playback: StationPlayback
        playback = StationPlayback(
            sessions = {
                builds += 1
                if (builds == 1) first else second
            },
            onUi = { action ->
                action.run()
                phases += playback.status
            },
        )
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        playback.replace(station("b", "http://example.invalid/b"))
        first.ensureFailureThrow = IllegalStateException("late")
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(1, first.releaseCalls)
        assertTrue(first.played.isEmpty())
        assertEquals(listOf("http://example.invalid/b"), second.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("b", playback.stationId)
        assertFalse(phases.any { it is PlaybackStatus.Failed && it.reason == "Audio player is unavailable." })
        playback.release()
    }

    @Test
    /**
     * A failure already queued for UI delivery does not overwrite the newer selection.
     *
     * Station a fails init while UI callbacks are held. Station b is then opened with
     * callbacks running inline. b's play stalls before the playing callback, so the
     * recovery countdown is still showing. The held callbacks, including a's failure,
     * run after that. A playing status would already have cleared the countdown.
     *
     * Asserts b stays opening, and its station id, countdown, pending recovery delays,
     * and now-playing text are unchanged.
     *
     * @throws AssertionError When the queued failure changes b.
     */
    fun queuedInitializationFailureDoesNotOverwriteTheNewerSelection() {
        val timing = ManualRetries()
        val clock = ManualClock()
        val fake = FakeSession()
        fake.ensureFailure = "LibVlc"
        fake.stall = true
        val deferred = mutableListOf<Runnable>()
        var defer = true
        val playback = StationPlayback(
            sessions = { fake },
            onUi = { action -> if (defer) deferred.add(action) else action.run() },
            retries = timing,
            clock = clock,
        )
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        defer = false
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        fake.callback?.onNowPlaying(fake.generations.single(), "Eagles - Take It Easy", "", "Eagles", "Take It Easy")
        assertEquals(PlaybackStatus.Opening, playback.status)
        assertEquals("b", playback.stationId)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertEquals("Eagles - Take It Easy", playback.nowPlaying)
        val countdown = playback.secondsRemaining
        val delays = timing.pendingDelays()
        deferred.forEach { it.run() }
        assertEquals(PlaybackStatus.Opening, playback.status)
        assertEquals("b", playback.stationId)
        assertEquals(countdown, playback.secondsRemaining)
        assertEquals(delays, timing.pendingDelays())
        assertEquals("Eagles - Take It Easy", playback.nowPlaying)
        assertEquals("Eagles", playback.trackArtist)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        playback.release()
    }

    @Test
    /**
     * Release drops an initialization failure that was already queued for the UI.
     *
     * The factory failure and the initializing status are applied on the worker
     * while UI callbacks are held. [StationPlayback.release] runs before those callbacks.
     *
     * Asserts status stays idle, the countdown stays clear, and nothing was opened.
     *
     * @throws AssertionError When the queued failure publishes after release.
     */
    fun releaseDropsAQueuedInitializationFailure() {
        val fake = FakeSession()
        fake.ensureFailure = "LibVlc"
        val deferred = mutableListOf<Runnable>()
        val playback = StationPlayback(
            sessions = { fake },
            onUi = { deferred.add(it) },
        )
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertTrue(deferred.isNotEmpty())
        playback.release()
        deferred.forEach { it.run() }
        assertEquals(PlaybackStatus.Idle, playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals("", playback.nowPlaying)
        assertTrue(fake.played.isEmpty())
    }

    @Test
    /**
     * A blocked open is stopped on the bound, and that stop does not hold the deadline.
     *
     * The first play waits. Firing [PLAYBACK_ATTEMPT_BOUND_MS] enters [AudioSession.stop]
     * before the play latch opens. [FakeSession.holdStop] then keeps that stop parked.
     * Firing the recovery delay while it is parked still publishes the connection timeout.
     *
     * Asserts the stop began during the blocked play, the failure is visible before either
     * latch opens, and releasing both latches leaves one in-play stop.
     *
     * @throws AssertionError When the deadline waits for stop or the stop misses the blocked play.
     * @throws InterruptedException When a latch wait is interrupted.
     */
    fun blockedOpenIsStoppedWithoutHoldingTheRecoveryDeadline() {
        val clock = ManualClock()
        val timing = ManualRetries()
        val fake = FakeSession()
        val playHold = CountDownLatch(1)
        val playEntered = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val stopHold = CountDownLatch(1)
        fake.holdFirst = playHold
        fake.onEnterFirst = { playEntered.countDown() }
        fake.holdStop = stopHold
        fake.onEnterStop = { stopEntered.countDown() }
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(playEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        timing.fireDelay(PLAYBACK_ATTEMPT_BOUND_MS)
        assertTrue(stopEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, playHold.count)
        assertEquals(1, fake.stopDuringPlay.get())
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        playHold.countDown()
        stopHold.countDown()
        playback.awaitIdle()
        assertEquals(1, fake.stopDuringPlay.get())
        playback.release()
    }

    @Test
    /**
     * An attempt stop that is already inside [AudioSession.stop] does not stop the replacement.
     *
     * Station a is blocked in play, the bound enters stop, and that stop is held. The play
     * latch is then opened so the worker waits for the stop. Station b is selected before
     * the stop is released.
     *
     * Asserts b plays, b is [PlaybackStatus.Playing], and no stop runs during b's play.
     *
     * @throws AssertionError When b is stopped or does not play.
     * @throws InterruptedException When the stop latch wait is interrupted.
     */
    fun attemptStopDoesNotStopTheReplacementPlay() {
        val timing = ManualRetries()
        val fake = FakeSession()
        val playHold = CountDownLatch(1)
        val playEntered = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val stopHold = CountDownLatch(1)
        fake.holdFirst = playHold
        fake.onEnterFirst = { playEntered.countDown() }
        fake.holdStop = stopHold
        fake.onEnterStop = { stopEntered.countDown() }
        val playback = playback(fake, timing)
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(playEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        timing.fireDelay(PLAYBACK_ATTEMPT_BOUND_MS)
        assertTrue(stopEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        playHold.countDown()
        playback.replace(station("b", "http://example.invalid/b"))
        stopHold.countDown()
        playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/b"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("b", playback.stationId)
        assertEquals(1, fake.stopDuringPlay.get())
        playback.release()
    }

    @Test
    /**
     * [StationPlayback.release] during an accepted stop still releases the session once.
     *
     * The bound stop is held and the blocked play is released so the worker is waiting
     * for that stop. [StationPlayback.release] runs on another thread and is blocked
     * until the stop latch opens.
     *
     * Asserts one in-play stop, one release, and no further play.
     *
     * @throws AssertionError When release overlaps a second play or does not finish.
     * @throws InterruptedException When a latch wait is interrupted.
     */
    fun releaseDuringAttemptStopReleasesTheSameSession() {
        val timing = ManualRetries()
        val fake = FakeSession()
        val playHold = CountDownLatch(1)
        val playEntered = CountDownLatch(1)
        val stopEntered = CountDownLatch(1)
        val stopHold = CountDownLatch(1)
        val releaseDone = CountDownLatch(1)
        fake.holdFirst = playHold
        fake.onEnterFirst = { playEntered.countDown() }
        fake.holdStop = stopHold
        fake.onEnterStop = { stopEntered.countDown() }
        val playback = playback(fake, timing)
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(playEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        timing.fireDelay(PLAYBACK_ATTEMPT_BOUND_MS)
        assertTrue(stopEntered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        playHold.countDown()
        Thread {
            playback.release()
            releaseDone.countDown()
        }.start()
        assertEquals(1, releaseDone.count)
        stopHold.countDown()
        assertTrue(releaseDone.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(1, fake.stopDuringPlay.get())
        assertEquals(1, fake.releaseCalls)
        assertEquals(listOf("http://example.invalid/a"), fake.played)
    }

    @Test
    /**
     * A deadline result queued for the UI does not replace a newer selection.
     *
     * Station a stalls after opening. UI callbacks are held. The clock is moved to the
     * end of the window and the deadline is fired. Station b is then opened with
     * callbacks running inline. The held callbacks run after b is playing.
     *
     * Asserts b stays [PlaybackStatus.Playing].
     *
     * @throws AssertionError When the queued deadline failure becomes the visible status.
     */
    fun queuedDeadlineDoesNotOverwriteTheNewerSelection() {
        val timing = ManualRetries()
        val clock = ManualClock()
        val fake = FakeSession()
        fake.stall = true
        val deferred = mutableListOf<Runnable>()
        var defer = true
        val playback = StationPlayback(
            sessions = { fake },
            onUi = { action -> if (defer) deferred.add(action) else action.run() },
            retries = timing,
            clock = clock,
        )
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        clock.nanos = PLAYBACK_RECOVERY_WINDOW_NS
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        playback.awaitIdle()
        defer = false
        fake.stall = false
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        deferred.forEach { it.run() }
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("b", playback.stationId)
        playback.release()
    }

    @Test
    /**
     * A retry callback that runs after the recovery clock has expired does not open again.
     *
     * The first open fails with `connection` and leaves a 1000 ms retry. The clock jumps
     * to [PLAYBACK_RECOVERY_WINDOW_NS] before that retry is fired. The deadline is fired
     * after that.
     *
     * Asserts one play, then one connection-timeout failure.
     *
     * @throws AssertionError When the late retry opens a second time or the deadline does not fail.
     */
    fun expiredClockRejectsALateRetryAndTheDeadlineFailsOnce() {
        val clock = ManualClock()
        val timing = ManualRetries()
        val fake = FakeSession()
        fake.failureType = "connection"
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        clock.nanos = PLAYBACK_RECOVERY_WINDOW_NS
        while (timing.pendingDelays().contains(PLAYBACK_RETRY_DELAY_MS)) {
            timing.fireDelay(PLAYBACK_RETRY_DELAY_MS)
            playback.awaitIdle()
        }
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(1, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * [UnsatisfiedLinkError] from the session factory is an unavailable player, and the next selection plays.
     *
     * The first factory call throws. No session exists to release. The second call returns [FakeSession].
     *
     * Asserts the unavailable failure, no pending retry, and then [PlaybackStatus.Playing] for station b.
     *
     * @throws AssertionError When the linkage error stays on Opening or blocks the next selection.
     */
    fun linkageFailureDuringConstructionIsTerminalAndTheNextSelectionPlays() {
        val timing = ManualRetries()
        val fake = FakeSession()
        var built = 0
        val playback = StationPlayback(
            sessions = {
                built += 1
                if (built == 1) {
                    throw UnsatisfiedLinkError("vlc")
                }
                fake
            },
            onUi = { it.run() },
            retries = timing,
            clock = ManualClock(),
        )
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertInitializationFailure(playback, timing)
        assertTrue(fake.played.isEmpty())
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        playback.release()
    }

    @Test
    /**
     * [NoClassDefFoundError] from [AudioSession.ensureStarted] releases that session and does not retry.
     *
     * The throw is cleared after the first call. The next selection uses the same fake,
     * which is then ready, and plays.
     *
     * Asserts one release before the retry, the unavailable failure, and no pending recovery task.
     *
     * @throws AssertionError When the partial session is kept or the next selection does not play.
     */
    fun linkageFailureDuringEnsureStartedReleasesAndTheNextSelectionPlays() {
        val timing = ManualRetries()
        val fake = FakeSession()
        fake.ensureFailureThrow = NoClassDefFoundError("player")
        val playback = playback(fake, timing, ManualClock())
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertInitializationFailure(playback, timing)
        assertEquals(1, fake.releaseCalls)
        assertTrue(fake.played.isEmpty())
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        assertEquals(1, fake.releaseCalls)
        playback.release()
    }

    @Test
    /**
     * [OutOfMemoryError] during [AudioSession.ensureStarted] is not reported as an unavailable player.
     *
     * The session is released once. Status stays [PlaybackStatus.Initializing]. The initialization
     * countdown remains, and the recovery deadline is not scheduled. The next selection plays
     * on the same fake.
     *
     * @throws AssertionError When the fatal error is published as the missing-player failure or blocks the next play.
     */
    fun fatalInitializationErrorStaysOutOfTheUnavailableResult() {
        val timing = ManualRetries()
        val fake = FakeSession()
        fake.ensureFailureThrow = OutOfMemoryError("fatal-player")
        val playback = playback(fake, timing, ManualClock())
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Initializing, playback.status)
        assertEquals(1, fake.releaseCalls)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertEquals(1, timing.pendingDelays().count { it == 1_000L })
        assertEquals(1, timing.pendingDelays().count { it == PLAYBACK_RECOVERY_WINDOW_MS })
        assertTrue(fake.played.isEmpty())
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        playback.release()
    }

    /**
     * A blocked [AudioSession.ensureStarted] shows [PlaybackStatus.Initializing] and counts down
     * its own [PLAYBACK_RECOVERY_WINDOW_MS] deadline. Moving the clock one second and firing
     * the tick shows one second less. The initialization deadline stays armed. After the player
     * is ready, that deadline is cancelled and [PlaybackStatus.Opening] starts a new full
     * recovery window. The play itself does not report playing.
     *
     * Asserts one initialization tick and one initialization deadline while initialization is
     * blocked, then one opening window and one open after it returns.
     *
     * @throws AssertionError When initialization skips its deadline or Opening keeps the initialization clock.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    @Test
    fun blockedInitializationShowsInitializingAndThenTheOpeningCountdown() {
        val timing = ManualRetries()
        val clock = ManualClock()
        val fake = FakeSession()
        fake.stall = true
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(PlaybackStatus.Initializing, playback.status)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertEquals(1, timing.pendingDelays().count { it == 1_000L })
        assertEquals(1, timing.pendingDelays().count { it == PLAYBACK_RECOVERY_WINDOW_MS })
        assertTrue(fake.played.isEmpty())
        clock.nanos = 1_000_000_000L
        timing.fireFirst(1_000L)
        assertEquals(PlaybackStatus.Initializing, playback.status)
        assertEquals(recoverySeconds - 1, playback.secondsRemaining)
        assertEquals(1, timing.pendingDelays().count { it == PLAYBACK_RECOVERY_WINDOW_MS })
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Opening, playback.status)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        assertEquals(1, timing.pendingDelays().count { it == PLAYBACK_RECOVERY_WINDOW_MS })
        playback.release()
    }

    /**
     * The initialization deadline fires while [AudioSession.ensureStarted] is still blocked.
     * The late player is released on the worker and is not opened. Replacing the station
     * cancels that deadline before it can fail the new selection.
     *
     * The clock is moved to [PLAYBACK_RECOVERY_WINDOW_NS] and the window delay is fired
     * before the latch opens. Status is the connection-timeout failure and the play list
     * is empty. Opening the latch then keeps that failure and releases the session once.
     * A second playback is held in initialization, replaced, and the first deadline is gone.
     *
     * Asserts the timeout does not wait for initialization, the late session is released,
     * and the replacement keeps a full initialization countdown with one deadline.
     *
     * @throws AssertionError When the blocked player delays the timeout, opens, or the replacement keeps the old deadline.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    @Test
    fun initializationDeadlineFailsABlockedPlayerAndDropsTheLateSession() {
        val timing = ManualRetries()
        val clock = ManualClock()
        val fake = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        clock.nanos = PLAYBACK_RECOVERY_WINDOW_NS
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals(0, fake.releaseCalls)
        assertTrue(fake.played.isEmpty())
        assertTrue(timing.pendingDelays().isEmpty())
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(1, fake.releaseCalls)
        assertTrue(fake.played.isEmpty())
        playback.release()

        val again = ManualRetries()
        val secondClock = ManualClock()
        val second = FakeSession()
        val hold = CountDownLatch(1)
        val started = CountDownLatch(1)
        second.holdStart = hold
        second.onEnterStart = { started.countDown() }
        val replaced = playback(second, again, secondClock)
        replaced.replace(station("a", "http://example.invalid/a"))
        assertTrue(started.await(2, java.util.concurrent.TimeUnit.SECONDS))
        replaced.replace(station("b", "http://example.invalid/b"))
        assertEquals(PlaybackStatus.Initializing, replaced.status)
        assertEquals("b", replaced.stationId)
        assertEquals(recoverySeconds, replaced.secondsRemaining)
        assertEquals(1, again.pendingDelays().count { it == PLAYBACK_RECOVERY_WINDOW_MS })
        hold.countDown()
        replaced.awaitIdle()
        assertEquals(listOf("http://example.invalid/b"), second.played)
        assertEquals(1, second.releaseCalls)
        assertEquals(PlaybackStatus.Playing, replaced.status)
        replaced.release()
    }

    /**
     * A second selection during [AudioSession.ensureStarted] stays on [PlaybackStatus.Initializing].
     * The first station is not opened. Its initialization deadline is cancelled, and the
     * opening recovery window stays unarmed until the current selection's player is ready.
     *
     * Asserts station b resets the initialization countdown to the full window and does not arm
     * the recovery deadline while a is still inside initialization, then that only b is played.
     *
     * @throws AssertionError When a is opened or b leaves the preparation status early.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    @Test
    fun selectionDuringInitializationStaysInitializingAndOpensOnlyTheCurrentStation() {
        val timing = ManualRetries()
        val clock = ManualClock()
        val fake = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        val playback = playback(fake, timing, clock)
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        clock.nanos = 1_000_000_000L
        timing.fireFirst(1_000L)
        assertEquals(recoverySeconds - 1, playback.secondsRemaining)
        playback.replace(station("b", "http://example.invalid/b"))
        assertEquals(PlaybackStatus.Initializing, playback.status)
        assertEquals("b", playback.stationId)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertEquals(1, timing.pendingDelays().count { it == 1_000L })
        assertEquals(1, timing.pendingDelays().count { it == PLAYBACK_RECOVERY_WINDOW_MS })
        assertEquals(0, fake.releaseCalls)
        assertTrue(fake.played.isEmpty())
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(1, fake.releaseCalls)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("b", playback.stationId)
        playback.release()
    }

    /**
     * A second station uses the session that is already prepared and does not show
     * [PlaybackStatus.Initializing].
     *
     * Station a plays. Station b then stalls inside [AudioSession.play].
     *
     * Asserts b is [PlaybackStatus.Opening] with the countdown, and that none of b's
     * published phases were [PlaybackStatus.Initializing].
     *
     * @throws AssertionError When the prepared session shows initialization or skips the countdown.
     */
    @Test
    fun anExistingSessionSkipsInitializing() {
        val timing = ManualRetries()
        val fake = FakeSession()
        val phases = mutableListOf<PlaybackStatus>()
        lateinit var playback: StationPlayback
        playback = StationPlayback(
            sessions = { fake },
            onUi = { action ->
                action.run()
                phases += playback.status
            },
            retries = timing,
            clock = ManualClock(),
        )
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        phases.clear()
        fake.stall = true
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Opening, playback.status)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/b"), fake.played)
        assertTrue(phases.none { it == PlaybackStatus.Initializing })
        playback.release()
    }

    /**
     * An initializing publish that was queued on the worker does not replace [PlaybackStatus.Playing].
     *
     * The worker's UI callback is held through [AudioSession.ensureStarted]. The rest of the
     * open then runs and reports playing. The held callback runs after that.
     *
     * Asserts the status and station stay on playing.
     *
     * @throws AssertionError When the late callback changes the playing status.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    @Test
    fun aQueuedInitializingUpdateDoesNotReplacePlaying() {
        val deferred = mutableListOf<Runnable>()
        var deferWorker = true
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        val fake = FakeSession()
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        val playback = StationPlayback(
            sessions = { fake },
            onUi = { action ->
                if (deferWorker && Thread.currentThread().name == "station-playback") {
                    deferred.add(action)
                } else {
                    action.run()
                }
            },
        )
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val stale = deferred.toList()
        deferred.clear()
        deferWorker = false
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertTrue(stale.isNotEmpty())
        stale.forEach { it.run() }
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("a", playback.stationId)
        playback.release()
    }

    /**
     * Init failure is the player-unavailable sentence, with no countdown and no retry.
     *
     * @param playback Owner that just failed initialization.
     * @param timing Timer that must not hold a connection retry or recovery task.
     * @throws AssertionError When the status, countdown, or pending delays differ.
     */
    private fun assertInitializationFailure(playback: StationPlayback, timing: ManualRetries) {
        assertEquals(PlaybackStatus.Failed("Audio player is unavailable."), playback.status)
        val failed = playback.status as PlaybackStatus.Failed
        assertFalse(failed.connectionTimeout)
        assertEquals(null, playback.secondsRemaining)
        assertTrue(timing.pendingDelays().isEmpty())
    }

    /**
     * Startup preparation builds one session, plays nothing, and arms no recovery timer.
     * A second call does not build another. A later selection reuses that session.
     *
     * @throws AssertionError When preparation plays, arms a timer, or constructs twice.
     */
    @Test
    fun startupPreparationStartsOneSessionAndSelectionReusesIt() {
        val timing = ManualRetries()
        val fake = FakeSession()
        var created = 0
        val playback = StationPlayback(
            sessions = {
                created += 1
                fake
            },
            onUi = { it.run() },
            retries = timing,
            clock = ManualClock(),
        )
        playback.prepare()
        playback.prepare()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Idle, playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals(1, created)
        assertEquals(1, fake.ensureStarts.get())
        assertTrue(fake.played.isEmpty())
        assertTrue(timing.pendingDelays().isEmpty())
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(1, created)
        assertEquals(1, fake.ensureStarts.get())
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertTrue(playback.status !is PlaybackStatus.Initializing)
        playback.release()
    }

    /**
     * A selection during blocked preparation joins that initialization.
     * Replacing it before the player returns opens only the latest station.
     *
     * @throws AssertionError When a second session is built or the first station plays.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    @Test
    fun selectionDuringPreparationReusesTheSameSession() {
        val timing = ManualRetries()
        val clock = ManualClock()
        val fake = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        var created = 0
        val playback = StationPlayback(
            sessions = {
                created += 1
                fake
            },
            onUi = { it.run() },
            retries = timing,
            clock = clock,
        )
        playback.prepare()
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(PlaybackStatus.Idle, playback.status)
        assertTrue(timing.pendingDelays().isEmpty())
        assertTrue(fake.played.isEmpty())
        playback.prepare()
        playback.replace(station("a", "http://example.invalid/a"))
        assertEquals(PlaybackStatus.Initializing, playback.status)
        assertEquals(recoverySeconds, playback.secondsRemaining)
        assertEquals(1, timing.pendingDelays().count { it == PLAYBACK_RECOVERY_WINDOW_MS })
        playback.replace(station("b", "http://example.invalid/b"))
        assertEquals(PlaybackStatus.Initializing, playback.status)
        assertEquals("b", playback.stationId)
        assertEquals(1, created)
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(1, created)
        assertEquals(1, fake.ensureStarts.get())
        assertEquals(0, fake.releaseCalls)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    /**
     * The initialization deadline still fails a selection that is waiting on startup preparation.
     * The late session is released, and a later selection may initialize again.
     *
     * @throws AssertionError When the timed-out selection plays or the next selection cannot start.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    @Test
    fun preparationKeepsTheInitializationDeadline() {
        val timing = ManualRetries()
        val clock = ManualClock()
        val fake = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        var created = 0
        val playback = StationPlayback(
            sessions = {
                created += 1
                fake
            },
            onUi = { it.run() },
            retries = timing,
            clock = clock,
        )
        playback.prepare()
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        playback.replace(station("a", "http://example.invalid/a"))
        clock.nanos = PLAYBACK_RECOVERY_WINDOW_NS
        timing.fireDelay(PLAYBACK_RECOVERY_WINDOW_MS)
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertTrue(fake.played.isEmpty())
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        assertEquals(1, fake.releaseCalls)
        assertEquals(1, created)
        assertTrue(fake.played.isEmpty())
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(2, created)
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    /**
     * A preparation failure before any selection stays idle and allows an explicit retry.
     * The same failure while a selection is waiting publishes the unavailable player.
     *
     * @throws AssertionError When the idle failure plays, or the waiting failure is not published.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    @Test
    fun preparationFailureIsQuietUntilASelectionIsWaiting() {
        val timing = ManualRetries()
        val fake = FakeSession()
        fake.ensureFailureThrow = IllegalStateException("init")
        var created = 0
        val playback = StationPlayback(
            sessions = {
                created += 1
                fake
            },
            onUi = { it.run() },
            retries = timing,
            clock = ManualClock(),
        )
        playback.prepare()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Idle, playback.status)
        assertEquals(1, fake.releaseCalls)
        assertEquals(1, created)
        assertTrue(fake.played.isEmpty())
        assertTrue(timing.pendingDelays().isEmpty())
        playback.prepare()
        playback.awaitIdle()
        assertEquals(1, created)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(2, created)
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()

        val waiting = ManualRetries()
        val blocked = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        blocked.holdStart = releaseStart
        blocked.onEnterStart = { entered.countDown() }
        val during = StationPlayback(
            sessions = { blocked },
            onUi = { it.run() },
            retries = waiting,
            clock = ManualClock(),
        )
        during.prepare()
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        during.replace(station("a", "http://example.invalid/a"))
        assertEquals(PlaybackStatus.Initializing, during.status)
        blocked.ensureFailureThrow = IllegalStateException("init")
        releaseStart.countDown()
        during.awaitIdle()
        assertInitializationFailure(during, waiting)
        assertEquals(1, blocked.releaseCalls)
        assertTrue(blocked.played.isEmpty())
        during.release()
    }

    /**
     * Release during blocked preparation drops the session when initialization returns.
     * A later selection does not play.
     *
     * @throws AssertionError When playback is published or the session is kept.
     * @throws InterruptedException When a latch wait is interrupted.
     */
    @Test
    fun releaseDuringPreparationDropsTheSession() {
        val fake = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        playback.prepare()
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        val released = CountDownLatch(1)
        Thread {
            playback.release()
            released.countDown()
        }.apply { isDaemon = true }.start()
        releaseStart.countDown()
        assertTrue(released.await(2, java.util.concurrent.TimeUnit.SECONDS))
        playback.replace(station("a", "http://example.invalid/a"))
        assertEquals(PlaybackStatus.Idle, playback.status)
        assertTrue(fake.played.isEmpty())
        assertTrue(fake.releaseCalls >= 1)
    }

}

/**
 * Presenter navigation around a live [StationPlayback].
 *
 * [presenter] seeds nothing by itself. [seed] loads a US page into the engine catalog.
 * The playback UI callback is inline. List-idle tests pass [ManualRetries] or
 * [UncancellableIdle] as the presenter's idle timer, which is separate from playback's timer.
 */
class PlaybackNavigationTest {
    @Test
    /**
     * Back and returning to the country list do not stop or release the stream.
     *
     * Stations a and b are seeded. The presenter opens countries, US, and station a,
     * then awaits playback. Back is called twice and the country is selected again.
     * Station b is selected after another country select.
     *
     * Asserts only a plays across the backs, stop stays 0, the fake is not released,
     * and b then becomes the last URL while the fake is still not released. No playback timer is fired.
     *
     * @throws AssertionError When browsing stops the stream.
     */
    fun backAndCountryBrowsingLeaveTheStreamRunning() {
        val fake = FakeSession()
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"), station("b", "http://example.invalid/b"))
        val presenter = presenter(
            engine,
            StationPlayback(sessions = { fake }, onUi = { it.run() }),
        )
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        presenter.playback.awaitIdle()
        presenter.back()
        presenter.back()
        presenter.select("country-US")
        presenter.playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        assertEquals(0, fake.stopped.get())
        assertFalse(fake.released)
        presenter.select("country-US")
        presenter.select("station-b")
        presenter.playback.awaitIdle()
        assertEquals("http://example.invalid/b", fake.played.last())
        assertFalse(fake.released)
        presenter.playback.release()
    }

    @Test
    /**
     * Leaving the detail screen during reconnect does not cancel recovery.
     *
     * The fake fails with `connection`. After station a is idle, status is
     * [PlaybackStatus.Reconnecting]. Back runs twice. The failure type is cleared and
     * the playback timer is fired.
     *
     * Asserts reconnect and the window countdown survive back, then playing, a null
     * countdown, and two plays after the fire.
     *
     * @throws AssertionError When back cancels the retry.
     */
    fun backLeavesRecoveryActive() {
        val fake = FakeSession()
        fake.failureType = "connection"
        val timing = ManualRetries()
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"), station("b", "http://example.invalid/b"))
        val playback = StationPlayback(
            sessions = { fake },
            onUi = { it.run() },
            retries = timing,
            clock = ManualClock(),
        )
        val presenter = presenter(engine, playback)
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        presenter.back()
        presenter.back()
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        assertEquals((PLAYBACK_RECOVERY_WINDOW_MS / 1000).toInt(), playback.secondsRemaining)
        assertEquals(1, fake.played.size)
        fake.failureType = null
        timing.fire()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals(2, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * Next and previous wrap the list that the detail screen was opened from.
     *
     * Three US stations are seeded. Next before any station plays nothing. After b is
     * selected, next goes to c and then wraps to a. Previous returns to c. Showing the
     * originating list keeps the same list state and leaves playback on c.
     *
     * Asserts the detail uuid, the played URL, [StationPlayback.stationId], playing status,
     * and a stop count of 0. Each selection awaits the worker.
     *
     * @throws AssertionError When next or previous leaves the seeded order or stops playback.
     */
    fun listPreviousAndNextUseTheOriginatingOrder() {
        val fake = FakeSession()
        val engine = Engine()
        seed(
            engine,
            station("a", "http://example.invalid/a"),
            station("b", "http://example.invalid/b"),
            station("c", "http://example.invalid/c"),
        )
        val presenter = presenter(engine, StationPlayback(sessions = { fake }, onUi = { it.run() }))
        presenter.select("countries")
        presenter.select("country-US")
        val list = presenter.stationListState("US")
        presenter.nextStation()
        assertEquals(0, fake.played.size)
        presenter.select("station-b")
        presenter.playback.awaitIdle()
        presenter.nextStation()
        presenter.playback.awaitIdle()
        assertEquals("c", (presenter.screen as AppScreen.StationDetail).stationUuid)
        assertEquals("http://example.invalid/c", fake.played.last())
        assertEquals("c", presenter.playback.stationId)
        presenter.nextStation()
        presenter.playback.awaitIdle()
        assertEquals("a", (presenter.screen as AppScreen.StationDetail).stationUuid)
        assertEquals("http://example.invalid/a", fake.played.last())
        presenter.previousStation()
        presenter.playback.awaitIdle()
        assertEquals("c", (presenter.screen as AppScreen.StationDetail).stationUuid)
        presenter.showOriginatingList()
        assertTrue(presenter.screen is AppScreen.StationList)
        assertSame(list, presenter.stationListState("US"))
        assertEquals(PlaybackStatus.Playing, presenter.playback.status)
        assertEquals("c", presenter.playback.stationId)
        assertEquals(0, fake.stopped.get())
        presenter.playback.release()
    }

    @Test
    /**
     * Next and previous on a one-station list replace that same station.
     *
     * One station is selected. Next and previous each await the worker.
     *
     * Asserts two plays after next, the same detail uuid, and three plays after previous.
     *
     * @throws AssertionError When wrap does not open the only station again.
     */
    fun singleStationWrapRestartsThatStation() {
        val fake = FakeSession()
        val engine = Engine()
        seed(engine, station("only", "http://example.invalid/only"))
        val presenter = presenter(engine, StationPlayback(sessions = { fake }, onUi = { it.run() }))
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-only")
        presenter.playback.awaitIdle()
        presenter.nextStation()
        presenter.playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/only", "http://example.invalid/only"), fake.played)
        assertEquals("only", (presenter.screen as AppScreen.StationDetail).stationUuid)
        presenter.previousStation()
        presenter.playback.awaitIdle()
        assertEquals(3, fake.played.size)
        presenter.playback.release()
    }

    @Test
    /**
     * Mute toggles without a stop, and the next station stays muted until toggled off.
     *
     * Station a is playing. [WebRadioPresenter.toggleMute][com.screamingyellowfish.media.applet.desktop.WebRadioPresenter.toggleMute]
     * runs, then next selects b, then mute is toggled off. The worker is awaited after each step.
     *
     * Asserts the play count is unchanged by mute, stop stays 0, status stays playing,
     * [FakeSession.muteApplied] follows the flag, and b keeps mute until the second toggle.
     *
     * @throws AssertionError When mute stops playback or is cleared by the station change.
     */
    fun muteSurvivesStationChangesWithoutStopping() {
        val fake = FakeSession()
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"), station("b", "http://example.invalid/b"))
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        val presenter = presenter(engine, playback)
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        playback.awaitIdle()
        val plays = fake.played.size
        presenter.toggleMute()
        playback.awaitIdle()
        assertTrue(playback.muted)
        assertTrue(fake.muteApplied)
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(plays, fake.played.size)
        assertEquals(0, fake.stopped.get())
        presenter.nextStation()
        playback.awaitIdle()
        assertEquals("b", playback.stationId)
        assertTrue(fake.muteApplied)
        assertEquals(PlaybackStatus.Playing, playback.status)
        presenter.toggleMute()
        playback.awaitIdle()
        assertFalse(playback.muted)
        assertFalse(fake.muteApplied)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    @Test
    /**
     * Volume is loaded from the store, kept while muted, and applied to the next station and the next owner.
     *
     * The store starts at 35. Station a is opened. The level is set to 70, mute is turned
     * on, the level is set to 20, mute is turned off, and station b is opened. A second
     * [StationPlayback] is constructed with the same store and opens station c.
     *
     * Asserts the initial level, the level at each [AudioSession.play], the stored value,
     * mute flags, and that c starts at 20. No timer.
     *
     * @throws AssertionError When mute resets the level or the next owner ignores the store.
     */
    fun volumePersistsAcrossMuteAndStationChanges() {
        val stored = intArrayOf(35)
        val memory = object : PlayerVolumeStore {
            /**
             * The one stored integer.
             *
             * @return [stored]'s current value, with no clamping in this fake.
             */
            override fun read(): Int = stored[0]

            /**
             * Replace the stored integer.
             *
             * @param level Value written by [StationPlayback.setVolume]. Not clamped here.
             */
            override fun write(level: Int) {
                stored[0] = level
            }
        }
        val fake = FakeSession()
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() }, volumes = memory)
        assertEquals(35, playback.volume)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertEquals(35, fake.volumeAtStart)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.setVolume(70)
        playback.awaitIdle()
        assertEquals(70, stored[0])
        assertEquals(70, fake.volumeLevel)
        playback.toggleMute()
        playback.awaitIdle()
        playback.setVolume(20)
        playback.awaitIdle()
        assertTrue(playback.muted)
        assertTrue(fake.muteApplied)
        assertEquals(20, playback.volume)
        assertEquals(20, stored[0])
        playback.toggleMute()
        playback.awaitIdle()
        assertFalse(playback.muted)
        assertFalse(fake.muteApplied)
        assertEquals(20, fake.volumeLevel)
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertEquals(20, fake.volumeAtStart)
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals("b", playback.stationId)
        playback.release()
        val restarted = FakeSession()
        val again = StationPlayback(sessions = { restarted }, onUi = { it.run() }, volumes = memory)
        again.replace(station("c", "http://example.invalid/c"))
        again.awaitIdle()
        assertEquals(20, restarted.volumeAtStart)
        again.release()
    }

    @Test
    /**
     * A connection failure uses [PLAYBACK_ATTEMPTS] opens and then does not open on an extra fire.
     *
     * The fake fails with `connection`. The test fires the retry delay [PLAYBACK_ATTEMPTS] minus
     * one times, awaiting the worker after each fire. One more [ManualRetries.fire] follows.
     * The test name says the failure stays clickable; this method does not call
     * [StationPlayback.retryTimedOutConnection]. It asserts the attempt cap.
     *
     * Asserts [PLAYBACK_ATTEMPTS] plays, a connection-timeout failure, and no further play after the extra fire.
     *
     * @throws AssertionError When the attempt count is not [PLAYBACK_ATTEMPTS].
     */
    fun http404UsesAllFiveAttemptsThenStaysClickable() {
        val fake = FakeSession()
        fake.failureType = "connection"
        val timing = ManualRetries()
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() }, retries = timing)
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        repeat(PLAYBACK_ATTEMPTS - 1) {
            timing.fireDelay(PLAYBACK_RETRY_DELAY_MS)
            playback.awaitIdle()
        }
        assertEquals(PLAYBACK_ATTEMPTS, fake.played.size)
        assertEquals(PlaybackStatus.Failed("Playback failed.", connectionTimeout = true), playback.status)
        timing.fire()
        playback.awaitIdle()
        assertEquals(PLAYBACK_ATTEMPTS, fake.played.size)
        playback.release()
    }

    @Test
    /**
     * A station replaced during [AudioSession.ensureStarted] is the one that plays.
     *
     * [FakeSession.holdStart] blocks the first ensure-started. The test waits up to
     * 2 seconds for that enter. Status is [PlaybackStatus.Initializing] and the initialization
     * countdown is the full recovery-window length. Station b replaces a and that countdown
     * starts again. The recovery deadline is not armed yet.
     * The latch is released and the worker is awaited.
     *
     * Asserts only b was played and status is [PlaybackStatus.Playing].
     *
     * @throws AssertionError When a is opened after it was replaced during init.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    fun delayedInitializationDoesNotOpenAReplacedStation() {
        val fake = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(PlaybackStatus.Initializing, playback.status)
        assertEquals((PLAYBACK_RECOVERY_WINDOW_MS / 1000L).toInt(), playback.secondsRemaining)
        playback.replace(station("b", "http://example.invalid/b"))
        assertEquals((PLAYBACK_RECOVERY_WINDOW_MS / 1000L).toInt(), playback.secondsRemaining)
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    @Test
    /**
     * Selecting the station that is already playing returns to detail without a new open.
     *
     * Station a plays and reports separate artist and song. The originating list is shown
     * and a is selected again. Station b is then selected.
     *
     * Asserts one play and no stop for the reselect, the artist and song remain, status
     * stays playing, b then plays, and the list state object is unchanged.
     *
     * @throws AssertionError When reselecting the playing station opens it again.
     */
    fun selectingThePlayingStationReturnsWithoutStartingAgain() {
        val fake = FakeSession()
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"), station("b", "http://example.invalid/b"))
        val presenter = presenter(engine, StationPlayback(sessions = { fake }, onUi = { it.run() }))
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        presenter.playback.awaitIdle()
        fake.callback?.onNowPlaying(fake.generations.single(), "Eagles - Take It Easy", "", "Eagles", "Take It Easy")
        presenter.showOriginatingList()
        val list = presenter.stationListState("US")
        presenter.select("station-a")
        assertEquals("a", (presenter.screen as AppScreen.StationDetail).stationUuid)
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        assertEquals(0, fake.stopped.get())
        assertEquals("Eagles", presenter.playback.trackArtist)
        assertEquals("Take It Easy", presenter.playback.trackSong)
        assertEquals(PlaybackStatus.Playing, presenter.playback.status)
        presenter.showOriginatingList()
        presenter.select("station-b")
        presenter.playback.awaitIdle()
        assertEquals("b", (presenter.screen as AppScreen.StationDetail).stationUuid)
        assertEquals("http://example.invalid/b", fake.played.last())
        assertSame(list, presenter.stationListState("US"))
        presenter.playback.release()
    }

    @Test
    /**
     * The list idle timer returns to the station that is playing when it fires.
     *
     * Station a is selected and the originating list is shown, which schedules
     * [STATION_LIST_IDLE_MS][com.screamingyellowfish.media.applet.desktop.STATION_LIST_IDLE_MS].
     * A gesture clears that delay. Firing with no task leaves the list up. Ending the
     * gesture schedules the idle delay again. Playback is replaced with b while the list
     * stays up. Firing the idle delay opens b's detail without an extra stop.
     *
     * Asserts the pending delays, the screen type, b's uuid, both played URLs, and that
     * back returns to the same list state.
     *
     * @throws AssertionError When idle returns to a station other than the one playing at the fire.
     */
    fun listIdleReturnsToTheStationPlayingAtExpiry() {
        val fake = FakeSession()
        val idle = ManualRetries()
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"), station("b", "http://example.invalid/b"))
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        val presenter = presenter(engine, playback, idle)
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        playback.awaitIdle()
        val list = presenter.stationListState("US")
        presenter.showOriginatingList()
        assertEquals(listOf(STATION_LIST_IDLE_MS), idle.pendingDelays())
        presenter.beginStationListGesture()
        assertTrue(idle.pendingDelays().isEmpty())
        idle.fire()
        assertTrue(presenter.screen is AppScreen.StationList)
        presenter.endStationListGesture()
        assertEquals(listOf(STATION_LIST_IDLE_MS), idle.pendingDelays())
        playback.replace(station("b", "http://example.invalid/b"))
        playback.awaitIdle()
        assertTrue(presenter.screen is AppScreen.StationList)
        assertEquals("b", playback.stationId)
        assertEquals(listOf(STATION_LIST_IDLE_MS), idle.pendingDelays())
        val stopped = fake.stopped.get()
        idle.fireDelay(STATION_LIST_IDLE_MS)
        assertEquals("b", (presenter.screen as AppScreen.StationDetail).stationUuid)
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/b"), fake.played)
        assertEquals(stopped, fake.stopped.get())
        presenter.back()
        assertTrue(presenter.screen is AppScreen.StationList)
        assertSame(list, presenter.stationListState("US"))
        playback.release()
    }

    @Test
    /**
     * Idle is not scheduled while the open is still [PlaybackStatus.Opening]. It is scheduled once playing.
     *
     * The first play is held. The list is shown during that hold. The idle delay list is
     * empty. The hold is released and the worker becomes playing.
     *
     * Asserts the idle delay appears only after playing, and firing it opens station a
     * without a second play.
     *
     * @throws AssertionError When idle is armed before playing or fires to the wrong station.
     * @throws InterruptedException When the enter latch wait is interrupted.
     */
    fun playingWhileTheListIsOpenStartsTheIdleReturn() {
        val fake = FakeSession()
        val idle = ManualRetries()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fake.holdFirst = release
        fake.onEnterFirst = { entered.countDown() }
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"))
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        val presenter = presenter(engine, playback, idle)
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        presenter.showOriginatingList()
        assertTrue(presenter.screen is AppScreen.StationList)
        assertEquals(PlaybackStatus.Opening, playback.status)
        assertTrue(idle.pendingDelays().isEmpty())
        release.countDown()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(listOf(STATION_LIST_IDLE_MS), idle.pendingDelays())
        idle.fireDelay(STATION_LIST_IDLE_MS)
        assertEquals("a", (presenter.screen as AppScreen.StationDetail).stationUuid)
        assertEquals(listOf("http://example.invalid/a"), fake.played)
        playback.release()
    }

    @Test
    /**
     * Back, and a failure while the list is showing, both drop the idle return.
     *
     * The list is shown after a is playing, so an idle delay is pending. Back goes to
     * the menu and the delay list is empty. Firing does not leave the menu. Opening the
     * country schedules idle again. Replacing a with failure type `cannot decode` fails
     * playback while the list is up and clears the delay. A fire stays on the list.
     *
     * Asserts the screen type and the empty delay list at each of those points.
     *
     * @throws AssertionError When a dropped idle callback still navigates.
     */
    fun leavingTheListOrEndingPlaybackDropsTheIdleReturn() {
        val fake = FakeSession()
        val idle = ManualRetries()
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"))
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        val presenter = presenter(engine, playback, idle)
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        playback.awaitIdle()
        presenter.showOriginatingList()
        assertEquals(listOf(STATION_LIST_IDLE_MS), idle.pendingDelays())
        presenter.back()
        assertTrue(presenter.screen is AppScreen.Menu)
        assertTrue(idle.pendingDelays().isEmpty())
        idle.fire()
        assertTrue(presenter.screen is AppScreen.Menu)

        presenter.select("country-US")
        assertEquals(listOf(STATION_LIST_IDLE_MS), idle.pendingDelays())
        fake.failureType = "cannot decode"
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        assertTrue(playback.status is PlaybackStatus.Failed)
        assertTrue(presenter.screen is AppScreen.StationList)
        assertTrue(idle.pendingDelays().isEmpty())
        idle.fire()
        assertTrue(presenter.screen is AppScreen.StationList)
        playback.release()
    }

    @Test
    /**
     * An idle callback that cannot be cancelled still checks the screen and the player.
     *
     * [UncancellableIdle] keeps the task. The test leaves the list, then runs the stored
     * task. It opens the list again, fails playback, and runs the second stored task.
     *
     * Asserts the late task does not leave the menu, and the second task does not open
     * detail once status is [PlaybackStatus.Failed].
     *
     * @throws AssertionError When a stale idle callback navigates anyway.
     * @throws IllegalStateException When the idle task was not stored. The test calls [error] in that case.
     */
    fun aLateIdleCallbackRechecksTheListAndPlayback() {
        val fake = FakeSession()
        val idle = UncancellableIdle()
        val engine = Engine()
        seed(engine, station("a", "http://example.invalid/a"))
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        val presenter = presenter(engine, playback, idle)
        presenter.select("countries")
        presenter.select("country-US")
        presenter.select("station-a")
        playback.awaitIdle()
        presenter.showOriginatingList()
        val expired = idle.task ?: error("idle return was not scheduled")
        presenter.back()
        expired()
        assertTrue(presenter.screen is AppScreen.Menu)
        presenter.select("country-US")
        val again = idle.task ?: error("idle return was not scheduled again")
        fake.failureType = "cannot decode"
        playback.replace(station("a", "http://example.invalid/a"))
        playback.awaitIdle()
        again()
        assertTrue(presenter.screen is AppScreen.StationList)
        assertTrue(playback.status is PlaybackStatus.Failed)
        playback.release()
    }

    /**
     * Presenter over [engine] and [playback], with a directory that returns no pages.
     *
     * [seed] fills the catalog before navigation. The loader's UI callback is inline.
     * [idle] is the station-list return timer, defaulting to a fresh [ManualRetries].
     * Trace lines are discarded.
     *
     * @param engine Engine whose catalog [seed] writes.
     * @param playback Playback the presenter selects into.
     * @param idle List-return timer. Not the playback retry timer.
     * @return A presenter whose screen updates are synchronous.
     */
    private fun presenter(
        engine: Engine,
        playback: StationPlayback,
        idle: RetryTiming = ManualRetries(),
    ): WebRadioPresenter {
        val loader = StationLoader(
            catalog = engine.stationCatalog,
            directory = object : StationDirectory {
                /**
                 * Directory stub. Navigation tests use [seed], not this fetch.
                 *
                 * @param countryCode Ignored.
                 * @param offset Ignored.
                 * @param limit Ignored.
                 * @param cancelled Ignored.
                 * @return An empty page whose server label is `unused`.
                 */
                override fun fetchPage(
                    countryCode: String,
                    offset: Int,
                    limit: Int,
                    cancelled: () -> Boolean,
                ): StationFetchResult {
                    return StationFetchResult(server = "unused", stations = emptyList(), rawCount = 0)
                }
            },
            trace = { _, _ -> },
            onUi = { it.run() },
        )
        return WebRadioPresenter(
            engine,
            loader,
            playback,
            idle,
        )
    }

    /**
     * Put [stations] on the US catalog page.
     *
     * Starts the US catalog work and applies [stations] as one successful page with
     * raw count 1 and requested limit 8. Fails the test through [error] when the catalog does not start.
     *
     * @param engine Engine that owns the catalog.
     * @param stations Stations returned for the US page. The vararg may be empty; these tests do not pass empty.
     * @throws IllegalStateException When `stationCatalog.start` returns null.
     */
    private fun seed(engine: Engine, vararg stations: Station) {
        val work = engine.stationCatalog.start("US") ?: error("US catalog did not start")
        engine.stationCatalog.applySuccess(
            generation = work.generation,
            countryCode = "US",
            page = stations.toList(),
            rawCount = 1,
            requestedLimit = 8,
        )
    }
}

/**
 * [AudioSession] that records calls and optionally blocks, throws, or callbacks inline.
 *
 * [AudioSession.play] runs on the playback worker. Callbacks from this fake therefore
 * re-enter [StationPlayback] on that worker. The test UI callback is inline, so
 * [StationPlayback.status] is updated before [AudioSession.play] returns, except when
 * [stall] or [holdFirst] skips or delays the callback. [holdStart] blocks [ensureStarted].
 */
private class FakeSession : AudioSession {
    /**
     * Stream URLs passed to [play], in order.
     *
     * Includes opens that later throw, after the URL is appended and before the throw.
     */
    val played = mutableListOf<String>()
    /**
     * Generation passed to each [play], parallel to [played].
     */
    val generations = mutableListOf<Long>()
    /**
     * How many times [stop] was called.
     */
    val stopped = AtomicInteger()
    /**
     * Set true by [release]. Not cleared.
     */
    var released = false
    /**
     * How many times [release] was called, including a call that then throws.
     */
    var releaseCalls = 0
    /**
     * Thrown once from [release] after [releaseCalls] is incremented, then cleared.
     *
     * Null does not throw. Used to show a cleanup failure still leaves the init status published.
     */
    var releaseFailure: Exception? = null
    /**
     * Listener from [setListener]. Playing and failure are delivered to it when not stalling.
     */
    var callback: AudioSessionListener? = null
    /**
     * When non-null and [stall] is false, [play] calls [AudioSessionListener.onFailed] with this type.
     *
     * Null with [stall] false calls [AudioSessionListener.onPlaying] instead.
     */
    var failureType: String? = null
    /**
     * When true, [play] returns after recording the URL and does not callback.
     */
    var stall = false
    /**
     * When non-null, [play] adds [consumeNanos] to [ManualClock.nanos] before appending the URL.
     *
     * Tests in this file leave [consumeNanos] at 0, so the clock does not move inside [play].
     */
    var clock: ManualClock? = null
    /**
     * Nanoseconds added to [clock] at the start of [play]. Default 0. No test in this file assigns another value.
     */
    var consumeNanos = 0L
    /**
     * When non-null, the first [play] waits on this latch after [onEnterFirst].
     *
     * Later plays do not wait. The wait is on the playback worker.
     */
    var holdFirst: CountDownLatch? = null
    /**
     * Called at the start of the first [play], before [holdFirst] is awaited.
     *
     * Default does nothing.
     */
    var onEnterFirst: () -> Unit = {}
    /**
     * Called at the start of every [play] with the URL, before the first-play hold.
     *
     * Default does nothing. One test uses it to block and then arm [throwNext].
     */
    var beforePlay: (String) -> Unit = {}
    /**
     * Thrown once from [play] after the URL is recorded, then cleared.
     *
     * Null does not throw. An [Error] is what the recovery tests use.
     */
    var throwNext: Throwable? = null

    /**
     * When non-null, the first [ensureStarted] waits on this latch after [onEnterStart].
     */
    var holdStart: CountDownLatch? = null
    /**
     * Called on the first [ensureStarted], before [holdStart] is awaited.
     *
     * Default does nothing.
     */
    var onEnterStart: () -> Unit = {}
    /**
     * True after the first [ensureStarted] has entered, so later calls do not wait again.
     */
    private var startHeld = false
    /**
     * Returned once from [ensureStarted] after the hold, then cleared.
     *
     * Null continues as a ready player. [StationPlayback] treats a non-null string as
     * an init failure and does not release this fake for that string.
     */
    var ensureFailure: String? = null
    /**
     * Thrown once from [ensureStarted] after the hold, then cleared.
     *
     * Takes precedence over [ensureFailure]. An [Error] is used for linkage and
     * fatal initialization tests. Null does not throw.
     */
    var ensureFailureThrow: Throwable? = null

    /**
     * Block once when [holdStart] is set, then throw, return a failure, or report ready.
     *
     * The first call runs [onEnterStart] and awaits [holdStart] when it is non-null.
     * Later calls do not wait. [ensureFailureThrow] is thrown once if set. Otherwise
     * [ensureFailure] is returned once if set. Both are cleared before the throw or return.
     *
     * @return The one-shot [ensureFailure], or null when this fake is ready.
     * @throws Throwable When [ensureFailureThrow] is set.
     * @throws InterruptedException When [CountDownLatch.await] is interrupted.
     */
    /**
     * How many times [ensureStarted] was entered, including a call that then blocks or throws.
     */
    val ensureStarts = AtomicInteger()

    override fun ensureStarted(): String? {
        ensureStarts.incrementAndGet()
        if (!startHeld) {
            startHeld = true
            onEnterStart()
            holdStart?.await()
        }
        val thrown = ensureFailureThrow
        ensureFailureThrow = null
        if (thrown != null) {
            throw thrown
        }
        val failure = ensureFailure
        ensureFailure = null
        return failure
    }

    /**
     * Record the open and then hold, throw, stall, fail, or report playing.
     *
     * Stores [volumeLevel] in [volumeAtStart], runs [beforePlay], and on the first URL
     * runs [onEnterFirst] and awaits [holdFirst]. Adds [consumeNanos] to [clock] when
     * [clock] is set. Appends [streamUrl] and [generation]. Throws [throwNext] once if set.
     * When [stall] is true, returns. Otherwise callbacks [failureType] or playing on this
     * thread, which is the playback worker.
     *
     * @param streamUrl Recorded in [played].
     * @param generation Recorded in [generations] and passed to the callback.
     * @param stationName Ignored by this fake.
     * @throws Throwable When [throwNext] is set. The reference is cleared before the throw.
     * @throws InterruptedException When [holdFirst] is interrupted.
     */
    override fun play(streamUrl: String, generation: Long, stationName: String) {
        insidePlay = true
        try {
            volumeAtStart = volumeLevel
            beforePlay(streamUrl)
            if (played.isEmpty()) {
                onEnterFirst()
                holdFirst?.await()
            }
            clock?.let { it.nanos += consumeNanos }
            played += streamUrl
            generations += generation
            val thrown = throwNext
            if (thrown != null) {
                throwNext = null
                throw thrown
            }
            if (stall) {
                return
            }
            val failure = failureType
            if (failure != null) {
                callback?.onFailed(generation, failure)
            } else {
                callback?.onPlaying(generation)
            }
        } finally {
            insidePlay = false
        }
    }

    /**
     * Last value passed to [setMuted].
     */
    var muteApplied = false
    /**
     * Last value passed to [setVolume]. Initial 100, which is this fake's level before any call.
     */
    var volumeLevel = 100
    /**
     * [volumeLevel] captured at the beginning of the latest [play]. Initial -1 means [play] has not run.
     */
    var volumeAtStart = -1

    /**
     * Store [level] in [volumeLevel]. No clamping in the fake.
     *
     * @param level Value the owner applied. Tests assert it directly.
     */
    override fun setVolume(level: Int) {
        volumeLevel = level
    }

    /**
     * Store [muted] in [muteApplied].
     *
     * @param muted Mute flag from the owner.
     */
    override fun setMuted(muted: Boolean) {
        muteApplied = muted
    }

    /**
     * Called at the start of [stop], before [holdStop] is awaited.
     *
     * Default does nothing. Attempt-bound tests count down a latch here.
     */
    var onEnterStop: () -> Unit = {}
    /**
     * When non-null, [stop] waits on this latch after [onEnterStop].
     *
     * The wait is on whichever thread called [stop]. Null does not wait.
     */
    var holdStop: CountDownLatch? = null
    /**
     * How many [stop] calls happened while [play] was inside its body.
     *
     * Counts the attempt-bound interrupt of a blocked open. A stop after [play]
     * has returned does not increment this.
     */
    val stopDuringPlay = AtomicInteger()
    /**
     * True while [play] is on the stack.
     */
    @Volatile
    private var insidePlay = false

    /**
     * Increment [stopped]. Does not clear [played].
     *
     * Runs [onEnterStop], counts an in-play stop, then waits on [holdStop] when
     * it is set. [stopped] increments after that wait so a test can hold the
     * stop without observing a finished stop.
     *
     * @throws InterruptedException When [holdStop] is interrupted.
     */
    override fun stop() {
        if (insidePlay) {
            stopDuringPlay.incrementAndGet()
        }
        onEnterStop()
        holdStop?.await()
        stopped.incrementAndGet()
    }

    /**
     * Set [released], count the call, and throw [releaseFailure] once if set.
     *
     * Does not record a stop. The failure is cleared before it is thrown so a later
     * [release] from [StationPlayback.release] can finish.
     *
     * @throws Exception When [releaseFailure] is set.
     */
    override fun release() {
        releaseCalls += 1
        released = true
        val failure = releaseFailure
        if (failure != null) {
            releaseFailure = null
            throw failure
        }
    }

    /**
     * Keep [listener] as [callback].
     *
     * @param listener [StationPlayback]'s listener. Callbacks from [play] use it.
     */
    override fun setListener(listener: AudioSessionListener) {
        callback = listener
    }
}

/**
 * [PlaybackClock] whose [nanos] the test assigns.
 *
 * Starts at 0. [StationPlayback] reads it when arming a window and when computing
 * time left. Moving [nanos] does not fire [ManualRetries]. The deadline still has
 * to be fired by the test. [nanoTime] returns [nanos] and does not advance it.
 *
 * @property nanos Value returned by [nanoTime]. Tests assign this directly.
 */
private class ManualClock(var nanos: Long = 0L) : PlaybackClock {
    /**
     * The last value stored in [nanos].
     *
     * @return [nanos], including a value the test set by assignment.
     */
    override fun nanoTime(): Long = nanos
}

/**
 * [RetryTiming] that stores one task and whose cancel does nothing.
 *
 * Used so a test can run the idle callback after the presenter has dropped it.
 * A later [schedule] replaces [task]. There is no delay list and no sleep.
 */
private class UncancellableIdle : RetryTiming {
    /**
     * The last task passed to [schedule], or null before the first schedule.
     *
     * Cancel does not clear it. The test invokes it.
     */
    var task: (() -> Unit)? = null

    /**
     * Store [task] and return a ticket that does not clear it.
     *
     * [delayMs] is ignored. Only the latest task is kept.
     *
     * @param delayMs Ignored.
     * @param task Stored in [UncancellableIdle.task].
     * @return A [RetryTicket] whose cancel is a no-op.
     */
    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        this.task = task
        return RetryTicket { }
    }
}

/**
 * [RetryTiming] that stores tasks until the test fires one.
 *
 * No thread and no sleep. [delayMs] remembers the last scheduled delay. [fire]
 * runs the last task among those with the smallest delay. [fireFirst] runs the
 * earliest stored task with a given delay. [fireDelay] runs the latest stored task
 * with a given delay. Cancel nulls that task so a later fire skips it.
 */
private class ManualRetries : RetryTiming {
    /**
     * One stored timer callback.
     *
     * @property delayMs Delay the test passed to [schedule]. Used to choose which task to fire.
     * @property task Callback, or null after cancel or after it has been fired.
     */
    private class Scheduled(val delayMs: Long, var task: (() -> Unit)?)

    /**
     * Every [schedule] call, including tasks that were later cancelled or fired.
     *
     * [pendingDelays] keeps the ones whose [Scheduled.task] is still non-null.
     */
    private val tasks = mutableListOf<Scheduled>()
    /**
     * Delay of the most recent [schedule], or -1 before any schedule.
     *
     * Not cleared when that task is fired. Tests read it for the single pending retry delay.
     */
    var delayMs: Long = -1

    /**
     * Remember [delayMs] and append a cancellable task.
     *
     * Does not run [task]. The returned ticket sets that task to null. [pendingDelays]
     * then omits it. No sleep.
     *
     * @param delayMs Stored on the [Scheduled] entry and copied to [ManualRetries.delayMs].
     * @param task Invoked later by [fire], [fireFirst], or [fireDelay].
     * @return A ticket that drops [task] without running it.
     */
    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        this.delayMs = delayMs
        val scheduled = Scheduled(delayMs, task)
        tasks += scheduled
        return RetryTicket { scheduled.task = null }
    }

    /**
     * Delays whose tasks have not been fired or cancelled, in schedule order.
     *
     * @return The pending delay values. Empty when nothing is waiting.
     */
    fun pendingDelays(): List<Long> = tasks.filter { it.task != null }.map { it.delayMs }

    /**
     * Run the last pending task that shares the smallest pending delay.
     *
     * No-ops when nothing is pending. The task is cleared before it runs, so a re-entrant
     * schedule is a new entry. Does not sleep.
     *
     */
    fun fire() {
        val pending = tasks.filter { it.task != null }
        val soonest = pending.minOfOrNull { it.delayMs } ?: return
        val next = pending.last { it.delayMs == soonest }
        val task = next.task
        next.task = null
        task?.invoke()
    }

    /**
     * Run the earliest pending task whose delay equals [delayMs].
     *
     * No-ops when none match. Used when a tick and another 1000 ms task are both stored
     * and the test wants the older one.
     *
     * @param delayMs Delay to match.
     */
    fun fireFirst(delayMs: Long) {
        val next = tasks.firstOrNull { it.delayMs == delayMs && it.task != null } ?: return
        val task = next.task
        next.task = null
        task?.invoke()
    }

    /**
     * Run the latest pending task whose delay equals [delayMs].
     *
     * No-ops when none match. Recovery tests use this for the window delay, which is
     * scheduled after the attempt bound and can share the list with other delays.
     *
     * @param delayMs Delay to match.
     */
    fun fireDelay(delayMs: Long) {
        val next = tasks.lastOrNull { it.delayMs == delayMs && it.task != null } ?: return
        val task = next.task
        next.task = null
        task?.invoke()
    }
}

/**
 * A US station with [uuid] as its name and a fixed 128 kbps MP3 unless overridden.
 *
 * [originalUrl] equals [streamUrl]. Homepage and favicon default to empty. Country is `US`.
 *
 * @param uuid Station id and display name.
 * @param streamUrl Stream address and original URL.
 * @param codec Codec stored on the station. Defaults to `MP3`.
 * @param faviconUrl Favicon. Defaults to empty. Artwork tests set it.
 * @param homepage Homepage. Defaults to empty. Artwork tests set it.
 * @return The station passed to [StationPlayback.replace] or [seed].
 */
private fun station(
    uuid: String,
    streamUrl: String,
    codec: String = "MP3",
    faviconUrl: String = "",
    homepage: String = "",
): Station {
    return Station(
        uuid = uuid,
        name = uuid,
        countryCode = "US",
        streamUrl = streamUrl,
        originalUrl = streamUrl,
        homepage = homepage,
        faviconUrl = faviconUrl,
        codec = codec,
        bitrate = 128,
    )
}
