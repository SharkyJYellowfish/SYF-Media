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

class PlaybackDiagnosticsTest {
    @Test
    fun dropsMessagesThatCarryAnAddressOrCredential() {
        assertNull(playbackDiagnosticDetail("failed http://example.invalid/live"))
        assertNull(playbackDiagnosticDetail("user:secret@host"))
        assertEquals("cannot decode", playbackDiagnosticDetail("cannot decode"))
    }

    @Test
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

class StationPlaybackTest {
    private val recoverySeconds = (PLAYBACK_RECOVERY_WINDOW_MS / 1000L).toInt()
    @Test
    fun countdownSecondsRoundsUpAndNeverGoesNegative() {
        assertEquals(20, countdownSeconds(20_000_000_000L))
        assertEquals(20, countdownSeconds(19_000_000_001L))
        assertEquals(19, countdownSeconds(19_000_000_000L))
        assertEquals(1, countdownSeconds(1L))
        assertEquals(0, countdownSeconds(0L))
        assertEquals(0, countdownSeconds(-1L))
    }

    @Test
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

    private fun playback(fake: FakeSession): StationPlayback {
        return StationPlayback(sessions = { fake }, onUi = { it.run() })
    }

    private fun playback(fake: FakeSession, timing: RetryTiming, clock: PlaybackClock = PlaybackClock { 0L }): StationPlayback {
        return StationPlayback(sessions = { fake }, onUi = { it.run() }, retries = timing, clock = clock)
    }
}

class PlaybackNavigationTest {
    @Test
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
    fun volumePersistsAcrossMuteAndStationChanges() {
        val stored = intArrayOf(35)
        val memory = object : PlayerVolumeStore {
            override fun read(): Int = stored[0]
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
    fun delayedInitializationDoesNotOpenAReplacedStation() {
        val fake = FakeSession()
        val releaseStart = CountDownLatch(1)
        val entered = CountDownLatch(1)
        fake.holdStart = releaseStart
        fake.onEnterStart = { entered.countDown() }
        val playback = StationPlayback(sessions = { fake }, onUi = { it.run() })
        playback.replace(station("a", "http://example.invalid/a"))
        assertTrue(entered.await(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals(PlaybackStatus.Opening, playback.status)
        assertEquals(null, playback.secondsRemaining)
        playback.replace(station("b", "http://example.invalid/b"))
        releaseStart.countDown()
        playback.awaitIdle()
        assertEquals(listOf("http://example.invalid/b"), fake.played)
        assertEquals(PlaybackStatus.Playing, playback.status)
        playback.release()
    }

    @Test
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

    private fun presenter(
        engine: Engine,
        playback: StationPlayback,
        idle: RetryTiming = ManualRetries(),
    ): WebRadioPresenter {
        val loader = StationLoader(
            catalog = engine.stationCatalog,
            directory = object : StationDirectory {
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

private class FakeSession : AudioSession {
    val played = mutableListOf<String>()
    val generations = mutableListOf<Long>()
    val stopped = AtomicInteger()
    var released = false
    var callback: AudioSessionListener? = null
    var failureType: String? = null
    var stall = false
    var clock: ManualClock? = null
    var consumeNanos = 0L
    var holdFirst: CountDownLatch? = null
    var onEnterFirst: () -> Unit = {}
    var beforePlay: (String) -> Unit = {}
    var throwNext: Throwable? = null

    var holdStart: CountDownLatch? = null
    var onEnterStart: () -> Unit = {}
    private var startHeld = false

    override fun ensureStarted(): String? {
        if (!startHeld) {
            startHeld = true
            onEnterStart()
            holdStart?.await()
        }
        return null
    }

    override fun play(streamUrl: String, generation: Long, stationName: String) {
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
    }

    var muteApplied = false
    var volumeLevel = 100
    var volumeAtStart = -1

    override fun setVolume(level: Int) {
        volumeLevel = level
    }

    override fun setMuted(muted: Boolean) {
        muteApplied = muted
    }

    override fun stop() {
        stopped.incrementAndGet()
    }

    override fun release() {
        released = true
    }

    override fun setListener(listener: AudioSessionListener) {
        callback = listener
    }
}

private class ManualClock(var nanos: Long = 0L) : PlaybackClock {
    override fun nanoTime(): Long = nanos
}

private class UncancellableIdle : RetryTiming {
    var task: (() -> Unit)? = null

    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        this.task = task
        return RetryTicket { }
    }
}

private class ManualRetries : RetryTiming {
    private class Scheduled(val delayMs: Long, var task: (() -> Unit)?)

    private val tasks = mutableListOf<Scheduled>()
    var delayMs: Long = -1

    override fun schedule(delayMs: Long, task: () -> Unit): RetryTicket {
        this.delayMs = delayMs
        val scheduled = Scheduled(delayMs, task)
        tasks += scheduled
        return RetryTicket { scheduled.task = null }
    }

    fun pendingDelays(): List<Long> = tasks.filter { it.task != null }.map { it.delayMs }

    fun fire() {
        val pending = tasks.filter { it.task != null }
        val soonest = pending.minOfOrNull { it.delayMs } ?: return
        val next = pending.last { it.delayMs == soonest }
        val task = next.task
        next.task = null
        task?.invoke()
    }

    fun fireFirst(delayMs: Long) {
        val next = tasks.firstOrNull { it.delayMs == delayMs && it.task != null } ?: return
        val task = next.task
        next.task = null
        task?.invoke()
    }

    fun fireDelay(delayMs: Long) {
        val next = tasks.lastOrNull { it.delayMs == delayMs && it.task != null } ?: return
        val task = next.task
        next.task = null
        task?.invoke()
    }
}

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
