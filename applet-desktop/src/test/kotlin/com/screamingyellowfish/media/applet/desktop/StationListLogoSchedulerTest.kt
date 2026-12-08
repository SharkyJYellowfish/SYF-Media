/**
 * Visit-scoped station-list logo queue. The executor only receives the tasks the loader
 * has dispatched, so a test can see the concurrency cap without sleeping or using the network.
 */
package com.screamingyellowfish.media.applet.desktop

import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationCatalog
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.swing.SwingUtilities

/**
 * Background logo retrieval for every station loaded in the open country.
 *
 * Each test uses a queueing executor and a fake resolver. Nothing is fetched from the network.
 */
class StationListLogoSchedulerTest {
    /**
     * Opening a visit resolves stations that have no composed row, and a second page adds only the new ones.
     *
     * Six stations are synced with room for four fetches. The executor therefore holds four tasks.
     * After those four run, the two that were waiting run as well. A later snapshot that repeats the
     * six and appends two more queues only the appended pair.
     *
     * @throws AssertionError When an offscreen station is skipped, a page is fetched twice, or the cap is ignored.
     */
    @Test
    fun offscreenStationsAndLaterPagesAreQueuedWithoutScrolling() {
        val queued = mutableListOf<Runnable>()
        val loader = loader(queued, maxInFlight = 4)
        val first = stations("a", "b", "c", "d", "e", "f")
        loader.syncVisit("US", first)
        assertEquals(4, queued.size)
        assertEquals(0, loader.resolveCount(first[4]))
        assertEquals(0, loader.resolveCount(first[5]))
        drain(queued)
        first.forEach { assertEquals(it.uuid, loader.cached(it)) }
        val more = first + stations("g", "h")
        loader.syncVisit("US", more)
        assertEquals(2, queued.size)
        drain(queued)
        assertEquals(1, loader.resolveCount(first[0]))
        assertEquals(1, loader.resolveCount(more[6]))
        assertEquals("h", loader.cached(more[7]))
    }

    /**
     * At most four fetches are submitted, and a visible row is the next one started.
     *
     * Eight stations are synced with the production cap. Only four tasks are on the executor.
     * With one slot, three background stations leave two waiting, and subscribing the last of
     * those three makes it the task that follows the one already submitted.
     *
     * @throws AssertionError When more than four tasks are submitted or the visible station stays behind.
     */
    @Test
    fun fourRequestsRunAndAVisibleRowOvertakesPendingBackgroundWork() {
        val queued = mutableListOf<Runnable>()
        val capped = loader(queued, maxInFlight = STATION_LIST_LOGO_REQUESTS)
        val many = stations("a", "b", "c", "d", "e", "f", "g", "h")
        capped.syncVisit("US", many)
        assertEquals(STATION_LIST_LOGO_REQUESTS, queued.size)
        assertEquals(0, capped.resolveCount(many[4]))

        val ordered = mutableListOf<String>()
        val next = mutableListOf<Runnable>()
        val oneSlot = StationListLogoLoader(
            resolve = { request, _, _ ->
                ordered += request.uuid
                ResolvedLogo(request.uuid.toByteArray(), "directory")
            },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { next += it },
            onUi = { it.run() },
            maxInFlight = 1,
        )
        val waiting = stations("a", "b", "c")
        oneSlot.syncVisit("US", waiting)
        assertEquals(1, next.size)
        oneSlot.load(waiting[2]) { }
        next.removeAt(0).run()
        assertEquals(listOf("a"), ordered)
        assertEquals(1, next.size)
        assertEquals(0, oneSlot.resolveCount(waiting[1]))
        next.removeAt(0).run()
        assertEquals(listOf("a", "c"), ordered)
    }

    /**
     * A visible subscription joins the background job for the same favicon and homepage.
     *
     * The visit queues the station and does not start a second fetch when the row subscribes.
     * Running that one task delivers the image to the row. Unsubscribing first still leaves
     * the decoded image cached.
     *
     * @throws AssertionError When two fetches start, the row misses the image, or disposal drops the result.
     */
    @Test
    fun visibleAndBackgroundRequestsShareOneLoadAndDisposalDoesNotCancelIt() {
        val queued = mutableListOf<Runnable>()
        val loader = loader(queued, maxInFlight = 1)
        val station = logo("station", "http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.syncVisit("US", listOf(station))
        val stop = loader.load(station) { seen += it }
        assertEquals(1, queued.size)
        assertEquals(1, loader.resolveCount(station))
        stop()
        queued.removeAt(0).run()
        assertTrue(seen.isEmpty())
        assertEquals("station", loader.cached(station))
        loader.load(station) { seen += it }
        assertTrue(queued.isEmpty())
        assertEquals(listOf<String?>("station"), seen)
        assertEquals(1, loader.resolveCount(station))
    }

    /**
     * The row that subscribed before the fetch finished receives the decoded image.
     *
     * The listener is recorded while the only task is still queued. Running it is what updates the row.
     *
     * @throws AssertionError When the listener is skipped or a second fetch is queued.
     */
    @Test
    fun aCompletedLogoUpdatesTheSubscribedRow() {
        val queued = mutableListOf<Runnable>()
        val loader = loader(queued, maxInFlight = 1)
        val station = logo("station", "http://example.invalid/a")
        var shown: String? = null
        loader.syncVisit("US", listOf(station))
        loader.load(station) { shown = it }
        assertNull(shown)
        queued.removeAt(0).run()
        assertEquals("station", shown)
        assertEquals(1, loader.resolveCount(station))
    }

    /**
     * Repeating a snapshot does not fetch again, and a failure waits for the next visit.
     *
     * The first sync submits the station. A second sync while it is queued adds nothing.
     * After the resolver returns null, another sync in the same visit adds nothing.
     * Ending the visit and syncing the same station queues one more attempt.
     *
     * @throws AssertionError When a snapshot or a failure starts another fetch before the visit ends.
     */
    @Test
    fun repeatedSnapshotsDoNotRetryAndTheNextVisitCan() {
        val queued = mutableListOf<Runnable>()
        var fail = true
        val loader = StationListLogoLoader(
            resolve = { _, _, _ ->
                if (fail) null else ResolvedLogo("ok".toByteArray(), "directory")
            },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxInFlight = 4,
        )
        val station = logo("station", "http://example.invalid/missing")
        val page = listOf(station)
        loader.syncVisit("US", page)
        loader.syncVisit("US", page)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(1, loader.resolveCount(station))
        assertNull(loader.cached(station))
        loader.syncVisit("US", page)
        assertTrue(queued.isEmpty())
        assertEquals(1, loader.resolveCount(station))
        loader.endVisit()
        fail = false
        loader.syncVisit("US", page)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(2, loader.resolveCount(station))
        assertEquals("ok", loader.cached(station))
    }

    /**
     * Changing country drops stations that have not started, and the started ones can still cache.
     *
     * One slot is busy with the first US station, so the second US station is only waiting.
     * Syncing France removes that waiting station. The US task then caches its own image and
     * the next task is the French station. A listener on the French station does not observe the US image.
     *
     * @throws AssertionError When the waiting US station starts, or the French listener receives the US image.
     */
    @Test
    fun leavingTheCountryDropsPendingWorkAndKeepsTheActiveFetch() {
        val queued = mutableListOf<Runnable>()
        val started = mutableListOf<String>()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ ->
                started += request.uuid
                ResolvedLogo(request.uuid.toByteArray(), "directory")
            },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxInFlight = 1,
        )
        val us = stations("us-a", "us-b")
        val france = logo("fr-a", "http://example.invalid/fr")
        val seen = mutableListOf<String?>()
        loader.syncVisit("US", us)
        loader.syncVisit("FR", listOf(france))
        loader.load(france) { seen += it }
        assertEquals(0, loader.resolveCount(us[1]))
        queued.removeAt(0).run()
        assertEquals(listOf("us-a"), started)
        assertTrue(seen.isEmpty())
        assertEquals("us-a", loader.cached(us[0]))
        queued.removeAt(0).run()
        assertEquals(listOf("us-a", "fr-a"), started)
        assertEquals(listOf<String?>("fr-a"), seen)
    }

    /**
     * A memory-cache hit does not resolve, and evicting the bitmap does not queue that station again.
     *
     * The loader keeps one decoded image. A stored bitmap is returned without decoding.
     * Fetching a second station evicts the first fetched bitmap. Syncing those two again
     * leaves the executor empty.
     *
     * @throws AssertionError When a cached or previously successful station is fetched again.
     */
    @Test
    fun cacheHitsAndEvictionDoNotRefetch() {
        val queued = mutableListOf<Runnable>()
        var decodes = 0
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ ->
                decodes++
                String(bytes)
            },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxEntries = 1,
            maxInFlight = 1,
        )
        val cached = logo("cached", "http://example.invalid/cached")
        loader.store(cached, "ready")
        loader.syncVisit("US", listOf(cached))
        assertTrue(queued.isEmpty())
        assertEquals(0, decodes)
        val first = logo("first", "http://example.invalid/first")
        val second = logo("second", "http://example.invalid/second")
        loader.syncVisit("US", listOf(first, second))
        queued.removeAt(0).run()
        queued.removeAt(0).run()
        assertNull(loader.cached(first))
        assertEquals("second", loader.cached(second))
        assertEquals(1, loader.resolveCount(first))
        loader.syncVisit("US", listOf(first, second))
        assertTrue(queued.isEmpty())
        assertEquals(1, loader.resolveCount(first))
        assertEquals(1, loader.resolveCount(second))
        assertEquals(2, decodes)
    }

    /**
     * A changed favicon is a different logo, and the previous waiting job is not started.
     *
     * One unrelated station holds the only slot. The station is then synced with a new favicon
     * before that slot opens. The next task uses the new favicon.
     *
     * @throws AssertionError When the old favicon is fetched or the new one is not.
     */
    @Test
    fun aChangedFaviconReplacesAWaitingLogo() {
        val queued = mutableListOf<Runnable>()
        val fetched = mutableListOf<String>()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ ->
                fetched += request.faviconUrl
                ResolvedLogo(request.uuid.toByteArray(), "directory")
            },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxInFlight = 1,
        )
        val blocker = logo("blocker", "http://example.invalid/blocker")
        val original = logo("station", "http://example.invalid/old")
        val changed = logo("station", "http://example.invalid/new")
        loader.syncVisit("US", listOf(blocker, original))
        loader.syncVisit("US", listOf(blocker, changed))
        queued.removeAt(0).run()
        queued.removeAt(0).run()
        assertEquals(
            listOf("http://example.invalid/blocker", "http://example.invalid/new"),
            fetched,
        )
        assertEquals(0, loader.resolveCount(original))
        assertEquals(1, loader.resolveCount(changed))
    }

    /**
     * One network slot is given to the next station before a failed station's second attempt.
     *
     * The failed station is eligible again only after its delay. Firing the callback early
     * leaves it waiting. A visible subscription is dispatched before a background station
     * that was already queued. Four blocked attempts keep a fifth from starting.
     *
     * @throws AssertionError When the retry runs early, the visible station waits, or a fifth attempt starts.
     */
    @Test
    fun aRetryYieldsTheSlotAndAVisibleRequestRunsAheadOfBackgroundWork() {
        val queued = mutableListOf<Runnable>()
        var now = 0L
        val timers = mutableListOf<() -> Unit>()
        val attempts = mutableListOf<String>()
        val loader = StationListLogoLoader(
            resolve = { _, _, _ -> null },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxInFlight = 1,
            networkStep = { cursor, request, _, _, _ ->
                attempts += request.uuid
                if (request.uuid == "a" && cursor.attempt < 4) {
                    val index = cursor.attempt
                    cursor.attempt = index + 1
                    ListLogoStep.Retry(if (index == 0) 150L else 400L, index + 1, "directory")
                } else {
                    ListLogoStep.Done(ResolvedLogo(request.uuid.toByteArray(), "directory"))
                }
            },
            nowMs = { now },
            scheduleRetry = { _, task ->
                timers += task
                val cancel: () -> Unit = { }
                cancel
            },
        )
        val background = logo("b", "http://example.invalid/b")
        val failed = logo("a", "http://example.invalid/a")
        loader.syncVisit("US", listOf(failed, background))
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("a"), attempts)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("a", "b"), attempts)
        assertEquals("b", loader.cached(background))
        timers.last().invoke()
        assertTrue(queued.isEmpty())
        val visible = logo("c", "http://example.invalid/c")
        loader.load(visible) { }
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("a", "b", "c"), attempts)
        now = 150L
        timers.last().invoke()
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("a", "b", "c", "a"), attempts)
    }

    /**
     * A disk hit is decoded while the only network slot is inside an attempt.
     *
     * The cached station does not call the network step. A miss falls through to one
     * network attempt and delivers once.
     *
     * @throws AssertionError When the disk hit waits, or the miss is fetched or delivered twice.
     */
    @Test
    fun anEvictedImageLoadsFromDiskWhileNetworkWorkIsBlocked() {
        val network = mutableListOf<Runnable>()
        val loader = StationListLogoLoader(
            resolve = { _, _, _ -> null },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { network += it },
            onUi = { it.run() },
            maxInFlight = 1,
            diskRead = { request -> if (request.uuid == "kept") "cached-bytes".toByteArray() else null },
            diskExecutor = Executor { it.run() },
            networkStep = { _, request, _, _, _ ->
                ListLogoStep.Done(ResolvedLogo(request.uuid.toByteArray(), "directory"))
            },
        )
        loader.syncVisit("US", listOf(logo("slow", "http://example.invalid/slow")))
        assertEquals(1, network.size)
        var shown: String? = null
        loader.load(logo("kept", "http://example.invalid/kept")) { shown = it }
        assertEquals("cached-bytes", shown)
        assertEquals(0, loader.resolveCount(logo("kept", "http://example.invalid/kept")))
        val seen = mutableListOf<String?>()
        loader.load(logo("miss", "http://example.invalid/miss")) { seen += it }
        assertTrue(seen.isEmpty())
        network.removeAt(0).run()
        assertEquals(1, network.size)
        network.removeAt(0).run()
        assertEquals(listOf<String?>("miss"), seen)
        assertEquals(1, loader.resolveCount(logo("miss", "http://example.invalid/miss")))
    }

    /**
     * Scheduler lines include the queue counts and do not include an address.
     *
     * @throws AssertionError When the visit line is missing or the captured text contains an HTTP address.
     */
    @Test
    fun schedulerDiagnosticsOmitAddresses() {
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { it.run() },
            onUi = { it.run() },
            maxInFlight = 1,
        )
        val previousLevel = logoTraceLevel
        logoTraceLevel = 1
        val previous = System.err
        val captured = java.io.ByteArrayOutputStream()
        System.setErr(java.io.PrintStream(captured))
        try {
            loader.syncVisit("US", listOf(logo("station", "http://example.invalid/secret")))
            loader.endVisit()
        } finally {
            System.setErr(previous)
            logoTraceLevel = previousLevel
        }
        val text = captured.toString(Charsets.UTF_8)
        assertTrue(text.contains("visit start"))
        assertTrue(text.contains("active="))
        assertTrue(text.contains("visit end"))
        assertTrue(text.contains("reason=left-list"))
        assertTrue(!text.contains("http://") && !text.contains("https://"))
    }

    /**
     * Loader whose executor appends to [queued] and whose resolver returns the station uuid.
     *
     * @param queued tasks the executor has accepted and the test has not run.
     * @param maxInFlight how many of those tasks may be accepted at once.
     * @return the loader under test.
     */
    private fun loader(queued: MutableList<Runnable>, maxInFlight: Int): StationListLogoLoader<String> {
        return StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxInFlight = maxInFlight,
        )
    }

    /**
     * Loader whose collection walk waits on [gate] and whose fetch executor appends to [queued].
     *
     * @param queued tasks the fetch executor has accepted.
     * @param gate examination executor. The first task blocks until [ScanGate.release].
     * @param maxInFlight how many fetch tasks may be accepted at once.
     * @return the loader under test.
     */
    private fun gated(
        queued: MutableList<Runnable>,
        gate: ScanGate,
        maxInFlight: Int,
    ): StationListLogoLoader<String> {
        return StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxInFlight = maxInFlight,
            examine = gate,
        )
    }

    /**
     * One catalog snapshot whose stations use the same favicon shape as [logo].
     *
     * @param country country code stored on the snapshot.
     * @param uuids station ids, in list order.
     * @return a complete snapshot. The list is the collection the loader examines.
     */
    private fun snapshot(country: String, vararg uuids: String): StationCatalog.Snapshot {
        val stations = uuids.map { uuid ->
            Station(
                uuid = uuid,
                name = uuid,
                countryCode = country,
                streamUrl = "",
                originalUrl = "",
                homepage = "",
                faviconUrl = "http://example.invalid/$uuid",
                codec = "",
                bitrate = 0,
            )
        }
        return StationCatalog.Snapshot(
            countryCode = country,
            stations = stations,
            status = StationCatalog.Status.Complete,
            error = null,
            hasMore = false,
            nextOffset = stations.size,
            generation = 1,
            batchNumber = 1,
            lastLimit = 8,
            firstBatchPublished = stations.isNotEmpty(),
            inFlight = false,
        )
    }

    /**
     * Stations with no row subscribed finish without posting UI work.
     *
     * Five stations are synced and every queued task runs. The UI callback list stays empty,
     * and each decoded value is still cached.
     *
     * @throws AssertionError When a listener-less completion posts UI work or drops the cache.
     */
    @Test
    fun backgroundCompletionsWithNoListenersDoNotPostUi() {
        val queued = mutableListOf<Runnable>()
        val posted = mutableListOf<Runnable>()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { posted += it },
            maxInFlight = 4,
        )
        val page = stations("a", "b", "c", "d", "e")
        loader.syncVisit("US", page)
        drain(queued)
        assertTrue(posted.isEmpty())
        page.forEach { assertEquals(it.uuid, loader.cached(it)) }
    }

    /**
     * A burst of row completions posts one UI callback, and a removed listener is skipped.
     *
     * Ten subscribed stations finish while the UI callback is only recorded. One callback
     * is waiting. Removing the first two listeners takes them out of that pending set.
     * The callback then delivers the eight that remain, and does not post another turn.
     *
     * @throws AssertionError When each completion posts its own callback, or a removed listener runs.
     */
    @Test
    fun aCompletionBurstPostsOneUiPumpAndSkipsARemovedListener() {
        val queued = mutableListOf<Runnable>()
        val posted = mutableListOf<Runnable>()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { posted += it },
            maxInFlight = 10,
        )
        val page = stations("a", "b", "c", "d", "e", "f", "g", "h", "i", "j")
        loader.syncVisit("US", page)
        val seen = linkedMapOf<String, String?>()
        val stops = page.map { station ->
            loader.load(station) { seen[station.uuid] = it }
        }
        drain(queued)
        assertEquals(1, posted.size)
        stops[0]()
        stops[1]()
        posted.removeAt(0).run()
        assertNull(seen["a"])
        assertNull(seen["b"])
        listOf("c", "d", "e", "f", "g", "h", "i", "j").forEach { assertEquals(it, seen[it]) }
        assertTrue(posted.isEmpty())
    }

    /**
     * [StationListLogoLoader.clear] drops a UI callback that has not run.
     *
     * The station finishes and one callback is waiting. Clear invalidates it.
     * Running that callback does not deliver the image, and it does not leave
     * another callback queued.
     *
     * @throws AssertionError When the cleared callback updates the row or posts again.
     */
    @Test
    fun clearDropsAQueuedUiDelivery() {
        val queued = mutableListOf<Runnable>()
        val posted = mutableListOf<Runnable>()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { posted += it },
            maxInFlight = 1,
        )
        val station = logo("station", "http://example.invalid/a")
        val seen = mutableListOf<String?>()
        loader.syncVisit("US", listOf(station))
        loader.load(station) { seen += it }
        queued.removeAt(0).run()
        assertEquals(1, posted.size)
        loader.clear()
        posted.removeAt(0).run()
        assertTrue(seen.isEmpty())
        assertTrue(posted.isEmpty())
        assertNull(loader.cached(station))
    }

    /**
     * A memory-cache read does not wait for a fetch that is blocked inside the resolver.
     *
     * The fetch thread counts down once it is inside resolve, then waits until this test
     * has read the cache. The two-second wait is only the failure bound if that read
     * never returns. The successful path does not use it as a timer.
     *
     * @throws AssertionError When the cache read fails to run while the fetch is blocked.
     */
    @Test
    fun cachedDoesNotWaitBehindAnInFlightFetch() {
        val inResolve = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "logo-lock-test").apply { isDaemon = true }
        }
        try {
            val loader = StationListLogoLoader(
                resolve = { _, _, _ ->
                    inResolve.countDown()
                    if (!release.await(2, TimeUnit.SECONDS)) {
                        throw IllegalStateException("cached() did not return while a fetch was running")
                    }
                    ResolvedLogo("slow".toByteArray(), "directory")
                },
                decode = { bytes, _ -> String(bytes) },
                executor = pool,
                onUi = { it.run() },
                maxInFlight = 1,
            )
            loader.syncVisit("US", listOf(logo("slow", "http://example.invalid/slow")))
            assertTrue(inResolve.await(2, TimeUnit.SECONDS))
            assertNull(loader.cached(logo("other", "http://example.invalid/other")))
            release.countDown()
        } finally {
            release.countDown()
            pool.shutdown()
        }
    }

    /**
     * Forty live rows all receive their bitmap, including after the decoded cache has evicted earlier ones.
     *
     * The UI callback is recorded and not run until every fetch has finished. One callback is
     * waiting. The loader keeps a single decoded entry, so the first station is no longer cached.
     * Running the callbacks eight at a time still delivers every station's own result.
     *
     * @throws AssertionError When a subscription is dropped, or a cached eviction withholds its result.
     */
    @Test
    fun everyLiveSubscriptionReceivesItsResultAfterCacheEviction() {
        val queued = mutableListOf<Runnable>()
        val posted = mutableListOf<Runnable>()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ -> ResolvedLogo(request.uuid.toByteArray(), "directory") },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { posted += it },
            maxEntries = 1,
            maxInFlight = 40,
        )
        val page = stations(*Array(40) { "s$it" })
        loader.syncVisit("US", page)
        val seen = linkedMapOf<String, String?>()
        page.forEach { station -> loader.load(station) { seen[station.uuid] = it } }
        var guard = 0
        while (queued.isNotEmpty()) {
            queued.removeAt(0).run()
            if (++guard > 80) {
                throw AssertionError("logo queue did not drain")
            }
        }
        assertEquals(1, posted.size)
        assertNull(loader.cached(page[0]))
        posted.removeAt(0).run()
        assertEquals(8, seen.size)
        assertEquals(1, posted.size)
        while (posted.isNotEmpty()) {
            posted.removeAt(0).run()
            if (++guard > 120) {
                throw AssertionError("ui pump did not finish")
            }
        }
        page.forEach { assertEquals(it.uuid, seen[it.uuid]) }
    }

    /**
     * A newer result replaces only the subscription it belongs to, and removal drops only that one.
     *
     * Two listeners are offered. The first is offered again with a different image. Taking the
     * pending results returns the replacement and the untouched second listener, in the original order.
     * Removing the second listener before a later take leaves the first in place.
     *
     * @throws AssertionError When the old image survives, the other listener changes, or removal drops both.
     */
    @Test
    fun aSupersededLogoResultReplacesOnlyThatSubscription() {
        val notices = LogoUiNotices<String, String>()
        val first = { _: String? -> }
        val second = { _: String? -> }
        notices.offer(first, "job-a", "old")
        notices.offer(second, "job-b", "kept")
        notices.offer(first, "job-a2", "new")
        val taken = notices.take(8)
        assertEquals(2, taken.size)
        assertEquals("new", taken[0].image)
        assertEquals("job-a2", taken[0].token)
        assertEquals("kept", taken[1].image)
        assertEquals("job-b", taken[1].token)
        notices.offer(first, "job-a3", "again")
        notices.offer(second, "job-b2", "other")
        notices.remove(second)
        val remaining = notices.take(8)
        assertEquals(1, remaining.size)
        assertEquals("again", remaining[0].image)
        assertTrue(notices.isEmpty())
    }

    /**
     * The station-collection walk runs on the examination executor, not on the Swing thread.
     *
     * The executor blocks before the walk. After it is released, the snapshot's station is queued.
     * The thread that walked the snapshot is not the Swing event thread.
     *
     * @throws AssertionError When the walk runs on Swing or the station is not queued.
     */
    @Test
    fun collectionExaminationRunsOffTheSwingThread() {
        val queued = mutableListOf<Runnable>()
        val gate = ScanGate()
        val loader = gated(queued, gate, maxInFlight = 4)
        loader.syncVisit(snapshot("US", "a"))
        gate.awaitStarted()
        assertFalse(gate.onSwing)
        gate.release()
        gate.join()
        assertEquals(1, queued.size)
        assertEquals(0, loader.resolveCount(logo("missing", "http://example.invalid/missing")))
        assertEquals(1, loader.resolveCount(logo("a", "http://example.invalid/a")))
    }

    /**
     * Two snapshots submitted while one walk is running leave only the newest one waiting.
     *
     * The first snapshot is already running and still belongs to the same visit, so its station
     * is queued. The middle snapshot is replaced and its unique station is not queued. The newest
     * snapshot is examined after the running walk and queues its own new station.
     *
     * @throws AssertionError When the middle station is fetched or the newest station is skipped.
     */
    @Test
    fun repeatedSubmissionsKeepOnlyTheNewestCompleteSnapshot() {
        val queued = mutableListOf<Runnable>()
        val gate = ScanGate()
        val loader = gated(queued, gate, maxInFlight = 4)
        loader.syncVisit(snapshot("US", "running"))
        gate.awaitStarted()
        loader.syncVisit(snapshot("US", "running", "middle"))
        loader.syncVisit(snapshot("US", "running", "newest"))
        gate.release()
        gate.join()
        assertEquals(1, loader.resolveCount(logo("running", "http://example.invalid/running")))
        assertEquals(0, loader.resolveCount(logo("middle", "http://example.invalid/middle")))
        assertEquals(1, loader.resolveCount(logo("newest", "http://example.invalid/newest")))
        assertEquals(2, queued.size)
    }

    /**
     * A walk that has not started does not enqueue after the visit ends or the country changes.
     *
     * Ending the visit drops the running walk and the snapshot waiting behind it. A second loader
     * switches to France while the US walk is waiting, and only the French station is queued.
     *
     * @throws AssertionError When a US station is fetched after the visit ends or France is selected.
     */
    @Test
    fun endingAVisitOrSwitchingCountryRejectsStaleExamination() {
        val ended = mutableListOf<Runnable>()
        val endGate = ScanGate()
        val endLoader = gated(ended, endGate, maxInFlight = 4)
        endLoader.syncVisit("US", stations("old", "kept"))
        endGate.awaitStarted()
        endLoader.syncVisit("US", stations("old", "kept", "waiting"))
        endLoader.endVisit()
        endGate.release()
        endGate.join()
        assertTrue(ended.isEmpty())
        assertEquals(0, endLoader.resolveCount(logo("old", "http://example.invalid/old")))
        assertEquals(0, endLoader.resolveCount(logo("waiting", "http://example.invalid/waiting")))

        val switched = mutableListOf<Runnable>()
        val switchGate = ScanGate()
        val switchLoader = gated(switched, switchGate, maxInFlight = 4)
        switchLoader.syncVisit("US", stations("us"))
        switchGate.awaitStarted()
        switchLoader.syncVisit("FR", stations("fr"))
        switchGate.release()
        switchGate.join()
        assertEquals(0, switchLoader.resolveCount(logo("us", "http://example.invalid/us")))
        assertEquals(1, switchLoader.resolveCount(logo("fr", "http://example.invalid/fr")))
        assertEquals(1, switched.size)
    }

    /**
     * [StationListLogoLoader.clear] drops a walk that has not run and the snapshot waiting behind it.
     *
     * After that walk finishes, neither station has been fetched. A later snapshot still queues.
     *
     * @throws AssertionError When a cleared snapshot is fetched or the later snapshot is ignored.
     */
    @Test
    fun clearPreventsAnExaminationFromQueuingMoreWork() {
        val queued = mutableListOf<Runnable>()
        val gate = ScanGate()
        val loader = gated(queued, gate, maxInFlight = 4)
        loader.syncVisit("US", stations("stale"))
        gate.awaitStarted()
        loader.syncVisit("US", stations("stale", "pending"))
        loader.clear()
        gate.release()
        gate.join()
        assertTrue(queued.isEmpty())
        assertEquals(0, loader.resolveCount(logo("stale", "http://example.invalid/stale")))
        assertEquals(0, loader.resolveCount(logo("pending", "http://example.invalid/pending")))
        loader.syncVisit("US", stations("later"))
        gate.join()
        assertEquals(1, loader.resolveCount(logo("later", "http://example.invalid/later")))
    }

    /**
     * A row that subscribes after an off-Swing walk shares that job and moves ahead of background work.
     *
     * Three stations are examined with one slot, so only the first is submitted. Subscribing the
     * last station does not start a second fetch. When the first task finishes, the subscribed
     * station is the next one submitted.
     *
     * @throws AssertionError When the visible station waits behind the other background station or is fetched twice.
     */
    @Test
    fun visiblePriorityAndSharedJobsStillHoldAfterOffSwingExamination() {
        val queued = mutableListOf<Runnable>()
        val ordered = mutableListOf<String>()
        val gate = ScanGate()
        val loader = StationListLogoLoader(
            resolve = { request, _, _ ->
                ordered += request.uuid
                ResolvedLogo(request.uuid.toByteArray(), "directory")
            },
            decode = { bytes, _ -> String(bytes) },
            executor = Executor { queued += it },
            onUi = { it.run() },
            maxInFlight = 1,
            examine = gate,
        )
        val waiting = stations("a", "b", "c")
        loader.syncVisit("US", waiting)
        gate.awaitStarted()
        gate.release()
        gate.join()
        assertEquals(1, queued.size)
        loader.load(waiting[2]) { }
        assertEquals(1, queued.size)
        assertEquals(0, loader.resolveCount(waiting[2]))
        queued.removeAt(0).run()
        assertEquals(listOf("a"), ordered)
        assertEquals(1, queued.size)
        queued.removeAt(0).run()
        assertEquals(listOf("a", "c"), ordered)
        assertEquals(1, loader.resolveCount(waiting[2]))
    }

    /**
     * Run every task currently queued, including tasks a completion submits.
     *
     * @param queued executor queue. Emptied by this method.
     */
    private fun drain(queued: MutableList<Runnable>) {
        var guard = 0
        while (queued.isNotEmpty()) {
            queued.removeAt(0).run()
            guard++
            if (guard > 20) {
                throw AssertionError("logo queue did not drain")
            }
        }
    }

    /**
     * Album artwork and station logos follow separate source variables.
     *
     * Each of the four level pairs decodes a catalog image and a directory image,
     * rejects one catalog scheme and one logo scheme, and opens a list visit.
     * A disabled family contributes no line. An enabled family contributes its own.
     *
     * @throws AssertionError When a disabled family appears or an enabled family is missing.
     */
    @Test
    fun avatarAndLogoTraceLevelsAreIndependent() {
        fun capture(avatar: Int, logo: Int): String {
            val previousAvatar = avatarTraceLevel
            val previousLogo = logoTraceLevel
            avatarTraceLevel = avatar
            logoTraceLevel = logo
            val previous = System.err
            val captured = java.io.ByteArrayOutputStream()
            System.setErr(java.io.PrintStream(captured))
            try {
                decodeStationLogo(byteArrayOf(0), "catalog")
                decodeStationLogo(byteArrayOf(0), "directory")
                httpFetch("ftp://example.invalid/cover", { false }, null, userAgent = CATALOG_USER_AGENT)
                httpFetch("ftp://example.invalid/logo", { false }, null)
                val loader = StationListLogoLoader(
                    resolve = { _, _, _ -> null },
                    decode = { _, _ -> null },
                    executor = Executor { },
                    onUi = { },
                    maxInFlight = 1,
                )
                loader.syncVisit("US", listOf(logo("station", "http://example.invalid/secret")))
                loader.endVisit()
            } finally {
                System.setErr(previous)
                avatarTraceLevel = previousAvatar
                logoTraceLevel = previousLogo
            }
            return captured.toString(Charsets.UTF_8)
        }
        fun assertPair(text: String, artwork: Boolean, logos: Boolean) {
            assertEquals(artwork, text.contains("source=catalog"))
            assertEquals(logos, text.contains("source=directory"))
            assertEquals(logos, text.contains("list logo"))
            assertEquals(logos, text.contains("visit start"))
            val schemes = text.split("result=rejected-scheme").size - 1
            val expectedSchemes = (if (artwork) 1 else 0) + (if (logos) 1 else 0)
            assertEquals(expectedSchemes, schemes)
            if (!artwork && !logos) {
                assertFalse(text.contains("playback logo"))
            }
        }
        assertPair(capture(0, 0), artwork = false, logos = false)
        assertPair(capture(1, 0), artwork = true, logos = false)
        assertPair(capture(0, 1), artwork = false, logos = true)
        assertPair(capture(1, 1), artwork = true, logos = true)
    }

    /**
     * One request per uuid, each with its own favicon.
     *
     * @param uuids station ids, in list order.
     * @return the requests.
     */
    private fun stations(vararg uuids: String): List<StationLogoRequest> {
        return uuids.map { logo(it, "http://example.invalid/$it") }
    }

    /**
     * A logo request with an empty homepage.
     *
     * @param uuid station id.
     * @param favicon favicon address. Included in the logo identity.
     * @return the request.
     */
    private fun logo(uuid: String, favicon: String): StationLogoRequest {
        return StationLogoRequest(uuid, uuid, favicon, "")
    }
}

/**
 * Examination executor whose first task blocks until [release].
 * Later tasks run immediately. Every task records whether it is on the Swing thread.
 */
private class ScanGate : Executor {
    private val started = CountDownLatch(1)
    private val release = CountDownLatch(1)
    private val threads = mutableListOf<Thread>()
    private var entered = 0

    /** True when the latest examination task was running on the Swing event thread. */
    @Volatile var onSwing: Boolean = true

    override fun execute(command: Runnable) {
        val thread = Thread({
            val first = synchronized(this) { ++entered == 1 }
            onSwing = SwingUtilities.isEventDispatchThread()
            if (first) {
                started.countDown()
                if (!release.await(2, TimeUnit.SECONDS)) {
                    error("scan was not released")
                }
            }
            command.run()
        }, "logo-scan-test")
        thread.isDaemon = true
        synchronized(this) { threads += thread }
        thread.start()
    }

    /** Waits until the first examination task has started and is blocked. */
    fun awaitStarted() {
        assertTrue(started.await(2, TimeUnit.SECONDS))
    }

    /** Lets the blocked examination task continue. */
    fun release() {
        release.countDown()
    }

    /** Waits until every task started so far has finished. */
    fun join() {
        val copy = synchronized(this) { threads.toList() }
        copy.forEach { thread ->
            thread.join(2000)
            assertFalse(thread.isAlive)
        }
    }
}
