/**
 * Station-list text, playing-screen track text, and the logo helpers covered by the classes below.
 */
package com.screamingyellowfish.media.applet.desktop

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.RejectedExecutionException

/** List subtitle, decade badge, and the playing-screen track line. */
class StationDisplayTextTest {
    /**
     * The subtitle keeps country, language, and the tags that are not the badge.
     * A repeated language is dropped. A mixed-case directory name stays as sent. An empty tag list leaves the badge blank.
     */
    @Test
    fun stationListUsesCountryLanguageAndTagsAndOmitsGaps() {
        assertEquals(
            "United States · English · Pop general, 80s",
            stationListSecondary("United States", "english", "90s, Pop general, 80s"),
        )
        assertEquals("90s", stationListBadge("90s, Pop general, 80s"))
        assertEquals("2000s", stationListBadge("news, 2000s, pop"))
        assertEquals("Pop general", stationListBadge("Pop general, news"))
        assertEquals("", stationListBadge(" , "))
        assertEquals("Belgium", stationListSecondary("Belgium", "", " , "))
        assertEquals("German", stationListSecondary("", "german", "classical"))
        assertEquals("bbc world service", stationListBadge("bbc world service"))
        assertEquals(
            "United States · English",
            stationListSecondary("United States", "english, english", "bbc world service"),
        )
        assertEquals("English, German", readableLanguageList("english, English, german"))
        assertEquals("The United States Of America", readableDirectoryName("The United States Of America"))
    }

    /**
     * Separate artist and title are joined. A combined value is not split. Blank fields are skipped.
     */
    @Test
    fun prefersSeparateArtistAndTitleAndKeepsCombinedTextWhole() {
        assertEquals("Ada Vega - Glass Hour", streamNowPlaying("Ada Vega", "Glass Hour", "something else"))
        assertEquals("Ada Vega", streamNowPlaying("Ada Vega", "", "Ada Vega - Glass Hour"))
        assertEquals("Ada Vega - Glass Hour", streamNowPlaying(null, "Ada Vega - Glass Hour", null))
        assertEquals("Ada Vega - Glass Hour", streamNowPlaying(" ", null, "Ada Vega - Glass Hour"))
        assertEquals("", streamNowPlaying(" ", "", null))
    }

    /**
     * A title that is only the station name is not the track and is not split into artist and title.
     * A different title is kept. The source string names the field that was used.
     */
    @Test
    fun stationNameInTheTitleIsNotTheSongAndIsNotSplit() {
        assertEquals(
            "Wham - Last Christmas",
            streamNowPlaying(null, "Be One - Xmas", "Wham - Last Christmas", "Be One - Xmas"),
        )
        assertEquals("now-playing", streamTextSource(null, "Be One - Xmas", "Wham - Last Christmas", "Be One - Xmas"))
        assertEquals("", streamNowPlaying(null, "Be One - Xmas", "Be One - Xmas", "Be One - Xmas"))
        assertEquals("blank", streamTextSource(null, "be one - xmas", null, "Be One - Xmas"))
        assertEquals("Last Christmas", streamNowPlaying(null, "Last Christmas", null, "Be One - Xmas"))
        assertEquals("title", streamTextSource(null, "Last Christmas", null, "Be One - Xmas"))
        assertEquals(
            "Ada Vega - Glass Hour",
            streamNowPlaying("Ada Vega", "Glass Hour", "Be One - Xmas", "Be One - Xmas"),
        )
    }

    /**
     * A stream filename and a URL are not the track, so the ICY title is shown whole.
     * StreamTitle and StreamUrl are read from the metadata block. A missing field is null.
     */
    @Test
    fun streamFilenameIsNotTheSongAndIcyTitleIsKeptWhole() {
        assertEquals(
            "Adele - Rolling In The Deep",
            playbackTrackText(null, "radio.mp3", null, "Adele - Rolling In The Deep", "Antwerpen FM"),
        )
        assertEquals(
            "icy",
            playbackTrackSource(null, "radio.mp3", null, "Adele - Rolling In The Deep", "Antwerpen FM"),
        )
        assertEquals("", playbackTrackText(null, "radio.mp3", "radio.mp3", null, "Antwerpen FM"))
        assertEquals("", streamNowPlaying(null, "https://example.invalid/radio.mp3", null, "Antwerpen FM"))
        assertEquals("Adele - Rolling In The Deep", icyStreamTitle("StreamTitle='Adele - Rolling In The Deep';StreamUrl='';"))
        assertNull(icyStreamTitle("StreamUrl='';"))
        assertEquals(
            "https://covers.example/glass.png",
            icyStreamUrl("StreamTitle='Adele - Rolling In The Deep';StreamUrl='https://covers.example/glass.png';"),
        )
        assertNull(icyStreamUrl("StreamTitle='Adele - Rolling In The Deep';"))
    }
}

/** Logo load ordering and the decode helpers used by the playing screen. */
class StationArtworkTest {
    /**
     * Queued work is run newest first. The callbacks record the second logo, then null for the missing address, then null for the empty address.
     * The first request does not appear in the callbacks.
     */
    @Test
    fun laterLogoReplacesAnOlderResultAndAFailureDeliversNothing() {
        val queued = mutableListOf<Runnable>()
        val artwork = StationArtwork(
            resolve = { request, _, _ ->
                if (request.faviconUrl.endsWith("/missing") || request.faviconUrl.isEmpty()) {
                    null
                } else {
                    ResolvedLogo(request.faviconUrl.toByteArray(), "directory")
                }
            },
            decode = { bytes, _ -> String(bytes) },
            onUi = { it.run() },
            worker = Executor { command -> queued.add(command) },
        )
        val seen = mutableListOf<String?>()
        artwork.load(logoRequest("http://example.invalid/first"), { seen += it })
        artwork.load(logoRequest("http://example.invalid/second"), { seen += it })
        queued.removeAt(queued.lastIndex).let(Runnable::run)
        queued.removeAt(0).let(Runnable::run)
        artwork.load(logoRequest("http://example.invalid/missing"), { seen += it })
        queued.removeAt(0).let(Runnable::run)
        artwork.load(logoRequest(""), { seen += it })
        queued.removeAt(queued.lastIndex).let(Runnable::run)
        assertEquals(listOf("http://example.invalid/second", null, null), seen)
    }

    /**
     * An ftp address and a blank address return null.
     */
    @Test
    fun refusesANonHttpLogoAddress() {
        assertNull(fetchStationLogo("ftp://example.invalid/logo.png"))
        assertNull(fetchStationLogo(""))
    }

    /**
     * A 1×1 PNG decodes. SVG text does not. An ICO that wraps that PNG decodes when the source is `site-icon`.
     */
    @Test
    fun decodesAPngFixtureAndRejectsNonImageBytes() {
        val png = byteArrayOf(
            0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
            0x00, 0x00, 0x00, 0x0D, 0x49, 0x48, 0x44, 0x52,
            0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01,
            0x08, 0x06, 0x00, 0x00, 0x00, 0x1F, 0x15, 0xC4.toByte(), 0x89.toByte(),
            0x00, 0x00, 0x00, 0x0A, 0x49, 0x44, 0x41, 0x54,
            0x78, 0x9C.toByte(), 0x63, 0x00, 0x01, 0x00, 0x00, 0x05, 0x00, 0x01,
            0x0D, 0x0A, 0x2D, 0xB4.toByte(),
            0x00, 0x00, 0x00, 0x00, 0x49, 0x45, 0x4E, 0x44,
            0xAE.toByte(), 0x42, 0x60, 0x82.toByte(),
        )
        assertNotNull(decodeStationLogo(png))
        assertNull(decodeStationLogo("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))
        val ico = icoWithPng(png)
        assertNotNull(decodeStationLogo(ico, "site-icon"))
    }
}

/** List-logo cache: one fetch for a repeated row, and a failed row is fetched again. */
class StationListLogoLoaderTest {
    /**
     * Two loads of one station share one queued fetch and one decode.
     * After that result is cached, loading the station again does not queue. A different uuid with the same address fetches again.
     */
    @Test
    fun scrollingBackReusesTheDecodedLogoWithoutAnotherFetch() {
        val queued = mutableListOf<Runnable>()
        var fetches = 0
        var decodes = 0
        val loader = loader(queued, { request, cancelled, _ ->
            fetches++
            if (cancelled()) {
                null
            } else {
                ResolvedLogo(request.uuid.toByteArray(), "directory")
            }
        }, { bytes, _ ->
            decodes++
            String(bytes)
        })
        val seen = mutableListOf<String?>()
        val station = logoRequest("http://example.invalid/a")
        val other = StationLogoRequest("other", "Other", station.faviconUrl, "")
        val first = loader.load(station) { seen += it }
        loader.load(station) { seen += it }
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("station", "station"), seen)
        assertEquals(1, fetches)
        assertEquals(1, decodes)
        first()
        loader.load(station) { seen += it }
        assertTrue(queued.isEmpty())
        assertEquals(1, fetches)
        assertEquals(1, decodes)
        assertEquals("station", loader.cached(station))
        loader.load(other) { seen += it }
        queued.removeAt(0).run()
        assertEquals(2, fetches)
        assertEquals("other", loader.cached(other))
    }

    /**
     * Calling the returned stop before the fetch runs still stores the result.
     * A resolver that returns null is called again on the next load.
     * With `maxEntries` of 2, storing a third logo drops the first. The test checks that the first is absent and the third remains.
     */
    @Test
    fun leavingTheRowDoesNotCancelAndAFailureIsTriedAgain() {
        val queued = mutableListOf<Runnable>()
        var fetches = 0
        val loader = loader(queued, { _, _, _ ->
            fetches++
            ResolvedLogo("ok".toByteArray(), "directory")
        }, { bytes, _ -> String(bytes) })
        val station = logoRequest("http://example.invalid/a")
        val stop = loader.load(station) { }
        stop()
        queued.removeAt(0).run()
        assertEquals("ok", loader.cached(station))
        loader.load(station) { }
        assertTrue(queued.isEmpty())
        assertEquals(1, fetches)

        val missing = StationListLogoLoader(
            resolve = { _, _, _ -> null },
            decode = { _, _ -> "unused" },
            onUi = { it.run() },
            executor = Executor { queued += it },
            maxEntries = 2,
        )
        val failed = logoRequest("http://example.invalid/missing")
        missing.load(failed) { }
        queued.removeAt(0).run()
        assertEquals(null, missing.cached(failed))
        missing.load(failed) { }
        queued.removeAt(0).run()
        assertEquals(2, missing.resolveCount(failed))
        missing.store(logoRequest("http://example.invalid/1"), "one")
        missing.store(logoRequest("http://example.invalid/2"), "two")
        missing.store(logoRequest("http://example.invalid/3"), "three")
        assertEquals(null, missing.cached(logoRequest("http://example.invalid/1")))
        assertEquals("three", missing.cached(logoRequest("http://example.invalid/3")))
    }

    /**
     * A decoder [Exception] delivers null, drops the job, and leaves the next load free to fetch.
     *
     * The executor only queues. One run throws from decode. The following load queues a second task,
     * and that run stores the image.
     *
     * @throws AssertionError When the listener is skipped, the image is cached, or the retry does not run.
     */
    @Test
    fun decoderExceptionClearsTheJobAndALaterLoadRetries() {
        val queued = mutableListOf<Runnable>()
        var fail = true
        val loader = loader(queued, { request, _, _ ->
            ResolvedLogo(request.uuid.toByteArray(), "directory")
        }, { bytes, _ ->
            if (fail) {
                throw IllegalStateException("skia")
            }
            String(bytes)
        })
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.load(station) { seen += it }
        queued.removeAt(0).run()
        assertEquals(listOf<String?>(null), seen)
        assertNull(loader.cached(station))
        fail = false
        loader.load(station) { seen += it }
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf<String?>(null, "station"), seen)
        assertEquals("station", loader.cached(station))
        assertEquals(2, loader.resolveCount(station))
    }

    /**
     * A failed worker that resumes after [StationListLogoLoader.clear] and a replacement job
     * does not remove that job or call its listener.
     *
     * The first task is queued, the loader is cleared, and the same station is loaded again.
     * The first task then throws. The second task is the one that delivers.
     *
     * @throws AssertionError When the old failure notifies the new listener or drops its fetch.
     */
    @Test
    fun staleFailureCannotRemoveOrNotifyTheReplacementJob() {
        val queued = mutableListOf<Runnable>()
        var fail = true
        val loader = loader(queued, { request, _, _ ->
            if (fail) {
                throw IllegalStateException("old")
            }
            ResolvedLogo(request.uuid.toByteArray(), "directory")
        }, { bytes, _ -> String(bytes) })
        val station = logoRequest("http://example.invalid/a")
        val fresh = mutableListOf<String?>()
        loader.load(station) { }
        loader.clear()
        loader.load(station) { fresh += it }
        assertEquals(2, queued.size)
        queued.removeAt(0).run()
        assertTrue(fresh.isEmpty())
        assertEquals(1, loader.resolveCount(station))
        fail = false
        queued.removeAt(0).run()
        assertEquals(listOf("station"), fresh)
        assertEquals("station", loader.cached(station))
    }

    /**
     * A successful worker that finishes after [StationListLogoLoader.clear] does not refill the cache.
     *
     * The task is queued before the clear and run after it. No replacement load is started.
     *
     * @throws AssertionError When the cleared key has an image again.
     */
    @Test
    fun staleSuccessCannotRepopulateTheCacheAfterClear() {
        val queued = mutableListOf<Runnable>()
        val loader = loader(queued, { request, _, _ ->
            ResolvedLogo(request.uuid.toByteArray(), "directory")
        }, { bytes, _ -> String(bytes) })
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.load(station) { seen += it }
        loader.clear()
        queued.removeAt(0).run()
        assertTrue(seen.isEmpty())
        assertNull(loader.cached(station))
        assertEquals(0, loader.resolveCount(station))
    }

    /**
     * After a stale success is discarded, the replacement job caches its own image and notifies its listener.
     *
     * Clear happens before either task runs. The older task runs first and must leave the cache empty.
     *
     * @throws AssertionError When the stale image is stored or the replacement listener is skipped.
     */
    @Test
    fun replacementJobCachesAfterAStaleSuccessIsDiscarded() {
        val queued = mutableListOf<Runnable>()
        var generation = 0
        val loader = loader(queued, { _, _, _ ->
            generation += 1
            ResolvedLogo("gen$generation".toByteArray(), "directory")
        }, { bytes, _ -> String(bytes) })
        val station = logoRequest("http://example.invalid/a")
        val fresh = mutableListOf<String?>()
        loader.load(station) { }
        loader.clear()
        loader.load(station) { fresh += it }
        queued.removeAt(0).run()
        assertNull(loader.cached(station))
        assertTrue(fresh.isEmpty())
        queued.removeAt(0).run()
        assertEquals(listOf("gen2"), fresh)
        assertEquals("gen2", loader.cached(station))
    }

    /**
     * A rejected submission removes the job and still lets the next load decode.
     *
     * The executor throws once, then runs tasks inline. The first listener receives null
     * before [StationListLogoLoader.load] returns.
     *
     * @throws AssertionError When the rejection leaves no result or the next load does not cache.
     */
    @Test
    fun rejectedSubmissionDropsTheJobAndTheNextLoadSucceeds() {
        var reject = true
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { command ->
                if (reject) {
                    throw RejectedExecutionException("full")
                }
                command.run()
            },
            onUi = { it.run() },
        )
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.load(station) { seen += it }
        assertEquals(listOf<String?>(null), seen)
        assertNull(loader.cached(station))
        reject = false
        loader.load(station) { seen += it }
        assertEquals(listOf<String?>(null, "station"), seen)
        assertEquals("station", loader.cached(station))
        assertEquals(2, loader.resolveCount(station))
    }

    /**
     * An inline task that throws is completed once and is not also treated as a rejected submission.
     *
     * The executor runs the task on the caller. The resolver throws [IllegalStateException].
     * A second completion would append another null before the retry.
     *
     * @throws AssertionError When the listener is invoked twice for the failed task.
     */
    @Test
    fun inlineTaskFailureCompletesOnce() {
        var fail = true
        val loader = StationListLogoLoader(
            resolve = { request, _, _ ->
                if (fail) {
                    throw IllegalStateException("inline")
                }
                ResolvedLogo(request.uuid.toByteArray(), "directory")
            },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { it.run() },
            onUi = { it.run() },
        )
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.load(station) { seen += it }
        assertEquals(listOf<String?>(null), seen)
        fail = false
        loader.load(station) { seen += it }
        assertEquals(listOf<String?>(null, "station"), seen)
        assertEquals("station", loader.cached(station))
    }

    /**
     * An inline interrupt is delivered once, and the caller thread's interrupt status is restored.
     *
     * The flag is cleared before the method returns so later tests on this thread are not interrupted.
     * The next load uses the same inline executor and caches an image.
     *
     * @throws AssertionError When the interrupt is swallowed, completed twice, or blocks the retry.
     */
    @Test
    fun inlineInterruptCompletesOnceAndRestoresTheFlag() {
        var interrupt = true
        val loader = StationListLogoLoader(
            resolve = { request, _, _ ->
                if (interrupt) {
                    throw InterruptedException("stop")
                }
                ResolvedLogo(request.uuid.toByteArray(), "directory")
            },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { it.run() },
            onUi = { it.run() },
        )
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String?>()
        try {
            loader.load(station) { seen += it }
            assertEquals(listOf<String?>(null), seen)
            assertTrue(Thread.currentThread().isInterrupted)
        } finally {
            Thread.interrupted()
        }
        interrupt = false
        loader.load(station) { seen += it }
        assertEquals(listOf<String?>(null, "station"), seen)
        assertEquals("station", loader.cached(station))
    }

    /**
     * Unsubscribing every listener still lets the current job cache a successful image.
     *
     * Two loads share one queued task. Both returned stops are called before that task runs.
     *
     * @throws AssertionError When the shared fetch is dropped or a second fetch starts.
     */
    @Test
    fun unsubscribingEveryListenerStillCachesTheSharedImage() {
        val queued = mutableListOf<Runnable>()
        val loader = loader(queued, { request, _, _ ->
            ResolvedLogo(request.uuid.toByteArray(), "directory")
        }, { bytes, _ -> String(bytes) })
        val station = logoRequest("http://example.invalid/a")
        val first = loader.load(station) { }
        val second = loader.load(station) { }
        assertEquals(1, queued.size)
        first()
        second()
        queued.removeAt(0).run()
        assertEquals("station", loader.cached(station))
        assertEquals(1, loader.resolveCount(station))
        loader.load(station) { }
        assertTrue(queued.isEmpty())
    }

    /**
     * A memory-cache hit invokes the listener without holding the loader lock.
     *
     * Another thread calls [StationListLogoLoader.cached] from inside the listener and must finish.
     * The join bound only fails the test when that call is stuck on the lock. A same-thread call
     * would succeed even if the lock were held, because the JVM lock is reentrant.
     *
     * @throws AssertionError When the other thread is still blocked after the listener returns.
     * @throws InterruptedException When this thread is interrupted while joining.
     */
    @Test
    fun cacheHitCallbackRunsWithoutTheLoaderLock() {
        val loader = StationListLogoLoader(
            resolve = { _, _, _ -> null },
            decode = { _, _ -> "unused" },
            executor = Executor { },
            onUi = { it.run() },
        )
        val station = logoRequest("http://example.invalid/a")
        loader.store(station, "cached")
        val entered = CountDownLatch(1)
        val reader = Thread {
            entered.await()
            assertEquals("cached", loader.cached(station))
        }
        reader.start()
        var delivered = false
        loader.load(station) {
            delivered = true
            entered.countDown()
            reader.join(5_000)
            assertFalse(reader.isAlive)
        }
        assertTrue(delivered)
        reader.join(5_000)
    }

    /**
     * One listener's [Exception] does not hide the result from the others or skip the cache.
     *
     * Three listeners share one task. The middle one throws. A later load is a cache hit.
     *
     * @throws AssertionError When a later listener is skipped or the image is not cached.
     */
    @Test
    fun oneThrowingListenerDoesNotStopTheOthers() {
        val queued = mutableListOf<Runnable>()
        val loader = loader(queued, { request, _, _ ->
            ResolvedLogo(request.uuid.toByteArray(), "directory")
        }, { bytes, _ -> String(bytes) })
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String>()
        loader.load(station) { seen += "first" }
        loader.load(station) { throw IllegalStateException("listener") }
        loader.load(station) { seen += "third" }
        queued.removeAt(0).run()
        assertEquals(listOf("first", "third"), seen)
        assertEquals("station", loader.cached(station))
        loader.load(station) { seen += "hit" }
        assertTrue(queued.isEmpty())
        assertEquals(listOf("first", "third", "hit"), seen)
        assertEquals(1, loader.resolveCount(station))
    }

    /**
     * [StationListLogoLoader.clear] after the UI runnable is queued and before it runs drops the result.
     *
     * The worker runs to completion while [onUi] only stores the runnable. Clear then runs, and only
     * then the runnable.
     *
     * @throws AssertionError When the listener is called or the image survives the clear.
     */
    @Test
    fun clearBeforeUiDeliveryDropsTheQueuedResult() {
        val queued = mutableListOf<Runnable>()
        val ui = mutableListOf<Runnable>()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { ui += it },
        )
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.load(station) { seen += it }
        queued.removeAt(0).run()
        assertEquals(1, ui.size)
        assertTrue(seen.isEmpty())
        loader.clear()
        ui.removeAt(0).run()
        assertTrue(seen.isEmpty())
        assertNull(loader.cached(station))
        assertEquals(0, loader.resolveCount(station))
    }

    /**
     * An [Error] from the worker removes the job, notifies nobody, and propagates.
     *
     * The executor queues the task. The test runs it and catches the [Error]. The next load
     * uses a resolver that returns bytes and is allowed to cache them.
     *
     * @throws AssertionError When the error is swallowed, a listener runs, or the next load stays stuck.
     */
    @Test
    fun workerErrorClearsTheJobAndPropagates() {
        val queued = mutableListOf<Runnable>()
        var crash = true
        val loader = loader(queued, { request, _, _ ->
            if (crash) {
                throw Error("logo-error")
            }
            ResolvedLogo(request.uuid.toByteArray(), "directory")
        }, { bytes, _ -> String(bytes) })
        val station = logoRequest("http://example.invalid/a")
        var deliveries = 0
        loader.load(station) { deliveries += 1 }
        try {
            queued.removeAt(0).run()
            throw AssertionError("worker Error was swallowed")
        } catch (ex: Error) {
            assertEquals("logo-error", ex.message)
        }
        assertEquals(0, deliveries)
        assertNull(loader.cached(station))
        crash = false
        var second: String? = null
        loader.load(station) { second = it }
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals("station", second)
        assertEquals("station", loader.cached(station))
        assertEquals(2, loader.resolveCount(station))
    }

    /**
     * A dispatcher rejection finishes the job and leaves the next load able to run.
     *
     * [onUi] throws for the first completion only. The listener is not called on the worker.
     * The following load queues a new task and, with dispatch working, receives null.
     *
     * @throws AssertionError When the first listener runs or the second load does not start.
     */
    @Test
    fun rejectedUiDispatchKeepsTheNextLoadUsable() {
        val queued = mutableListOf<Runnable>()
        var dispatches = 0
        val loader = StationListLogoLoader(
            resolve = { _, _, _ -> null },
            decode = { _, _ -> "unused" },
            executor = Executor { queued += it },
            onUi = { runnable ->
                dispatches += 1
                if (dispatches == 1) {
                    throw RejectedExecutionException("edt")
                }
                runnable.run()
            },
        )
        val station = logoRequest("http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.load(station) { seen += it }
        queued.removeAt(0).run()
        assertTrue(seen.isEmpty())
        assertNull(loader.cached(station))
        loader.load(station) { seen += it }
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf<String?>(null), seen)
        assertEquals(2, loader.resolveCount(station))
        assertEquals(2, dispatches)
    }

    /**
     * Loader that queues work on [queued] and runs callbacks immediately.
     *
     * @param queued queue the executor appends to.
     * @param resolve fetch stand-in.
     * @param decode decode stand-in.
     * @return the loader.
     */
    private fun loader(
        queued: MutableList<Runnable>,
        resolve: (StationLogoRequest, () -> Boolean, java.util.concurrent.atomic.AtomicReference<java.net.HttpURLConnection?>) -> ResolvedLogo?,
        decode: (ByteArray, String) -> String?,
    ): StationListLogoLoader<String> {
        return StationListLogoLoader(
            resolve = resolve,
            decode = decode,
            onUi = { it.run() },
            executor = Executor { queued += it },
        )
    }
}

/**
 * A logo request whose uuid is `station`.
 *
 * @param favicon favicon address.
 * @return the request.
 */
private fun logoRequest(favicon: String): StationLogoRequest {
    return StationLogoRequest(uuid = "station", name = "Station", faviconUrl = favicon, homepage = "")
}

/**
 * A one-image ICO whose payload is [png].
 * The header is a 6-byte icon directory and a 16-byte entry. The image offset is 22, and the size bytes are the PNG length.
 *
 * @param png PNG payload.
 * @return the ICO bytes.
 */
private fun icoWithPng(png: ByteArray): ByteArray {
    val header = byteArrayOf(
        0, 0, 1, 0, 1, 0,
        1, 1, 0, 0, 1, 0, 32, 0,
    )
    val size = png.size
    val offset = 22
    return header +
        byteArrayOf(
            (size and 0xFF).toByte(),
            ((size shr 8) and 0xFF).toByte(),
            ((size shr 16) and 0xFF).toByte(),
            ((size shr 24) and 0xFF).toByte(),
            (offset and 0xFF).toByte(),
            ((offset shr 8) and 0xFF).toByte(),
            ((offset shr 16) and 0xFF).toByte(),
            ((offset shr 24) and 0xFF).toByte(),
        ) +
        png
}
