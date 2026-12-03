package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationDirectory
import com.screamingyellowfish.media.engine.StationFetchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        assertNull(connectionOpeningFailure("local stream 1 error: Cancellation (0x8)"))
        assertNull(connectionOpeningFailure("Your input can't be opened"))
        assertNull(connectionOpeningFailure("cannot decode"))
    }
}

class StationPlaybackTest {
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
        assertEquals(20, playback.secondsRemaining)
        clock.nanos = 1_000_000_000L
        timing.fireFirst(1_000L)
        assertEquals(19, playback.secondsRemaining)
        timing.fireFirst(1_000L)
        playback.awaitIdle()
        assertEquals(19, playback.secondsRemaining)
        assertEquals(PlaybackStatus.Reconnecting, playback.status)
        clock.nanos = 20_000_000_000L
        timing.fireDelay(20_000L)
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals(listOf("http://example.invalid/a", "http://example.invalid/a"), fake.played)
        val exhausted = fake.generations.last()
        fake.callback?.onFailed(exhausted, "name-resolution")
        fake.callback?.onPlaying(exhausted)
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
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
        assertEquals(20, playback.secondsRemaining)
        assertTrue(timing.pendingDelays().contains(20_000L))
        assertEquals(0, fake.stopped.get())
        clock.nanos = 20_000_000_000L
        timing.fireDelay(20_000L)
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        assertEquals(1, fake.stopped.get())
        assertEquals(1, fake.played.size)
        val stalled = fake.generations.single()
        fake.callback?.onPlaying(stalled)
        fake.callback?.onFailed(stalled, "connection")
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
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
        timing.fireDelay(20_000L)
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
        assertEquals(null, playback.secondsRemaining)
        held.countDown()
        playback.awaitIdle()
        fake.callback?.onPlaying(fake.generations.single())
        assertEquals(PlaybackStatus.Failed("Playback failed."), playback.status)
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
        assertEquals(20, playback.secondsRemaining)
        assertEquals(1, fake.played.size)
        fake.failureType = null
        timing.fire()
        playback.awaitIdle()
        assertEquals(PlaybackStatus.Playing, playback.status)
        assertEquals(null, playback.secondsRemaining)
        assertEquals(2, fake.played.size)
        playback.release()
    }

    private fun presenter(engine: Engine, playback: StationPlayback): com.screamingyellowfish.media.applet.desktop.WebRadioPresenter {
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
        return com.screamingyellowfish.media.applet.desktop.WebRadioPresenter(
            engine,
            loader,
            playback,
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

    override fun ensureStarted(): String? = null

    override fun play(streamUrl: String, generation: Long, stationName: String) {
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
