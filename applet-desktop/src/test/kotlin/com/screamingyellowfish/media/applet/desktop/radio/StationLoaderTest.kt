/**
 * Direct tests of [com.screamingyellowfish.media.applet.desktop.radio.StationLoader] against
 * [com.screamingyellowfish.media.engine.StationCatalog].
 *
 * Purpose: check automatic paging at limit 8, a short or empty page ending the country, duplicate
 * rows still advancing the raw offset, failure text, retry offset, a non-retry reload after error,
 * and a country change that does not apply the superseded page.
 *
 * Role: [fetchLog] and the later tests build a [StationLoader] whose directory is the file-level
 * [StationDirectory] double. The trace is a no-op except in the unreachable-directory test, which records it.
 *
 * Collaborators: [com.screamingyellowfish.media.engine.StationCatalog], [com.screamingyellowfish.media.engine.StationBatchSize],
 * [com.screamingyellowfish.media.engine.StationFetchResult], [com.screamingyellowfish.media.applet.desktop.radio.DirectoryUnreachable],
 * [com.screamingyellowfish.media.applet.desktop.radio.HttpStatusException], and [java.net.UnknownHostException].
 *
 * Threading: [StationLoader] still uses its two daemon workers. These tests pass `{ it.run() }` as
 * `onUi`, so that runnable runs on the worker that invoked it. `request` returns after submit and
 * does not wait for the task. Tests poll with [waitUntil]. The country-change test blocks the US
 * fetch on the worker until `cancelled` is true or the release latch opens.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.engine.Station
import com.screamingyellowfish.media.engine.StationBatchSize
import com.screamingyellowfish.media.engine.StationCatalog
import com.screamingyellowfish.media.engine.StationDirectory
import com.screamingyellowfish.media.engine.StationFetchResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.UnknownHostException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Paging, failure, retry, and cancellation cases for [com.screamingyellowfish.media.applet.desktop.radio.StationLoader].
 *
 * The default constructor has no fields. Helpers at the bottom build fixtures and the directory double.
 */
class StationLoaderTest {
    /**
     * Nineteen raw rows are loaded as three pages of limit 8 without another [com.screamingyellowfish.media.applet.desktop.radio.StationLoader.request].
     *
     * [nineteenRaw] returns 8, 8, and 3 rows at offsets 0, 8, and 16. [waitUntil] requires
     * [StationCatalog.Status.Complete]. Asserts offsets `0, 8, 16`, limits `8, 8, 8`, raw counts
     * `8, 8, 3`, and 19 stored stations.
     */
    @Test
    fun nineteenRecordsContinueAutomaticallyWithLimitEight() {
        val log = fetchLog(nineteenRaw())
        waitUntil { log.catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0, 8, 16), log.offsets.toList())
        assertEquals(listOf(8, 8, 8), log.limits.toList())
        assertEquals(listOf(8, 8, 3), log.rawCounts.toList())
        assertEquals(19, log.catalog.snapshot("US").stations.size)
    }

    /**
     * Sixteen raw rows plus an empty following page end the country.
     *
     * [sixteenRawThenEmpty] returns 8 and 8 rows, then an empty page with raw count 0 at offset 16.
     * Asserts offsets `0, 8, 16`, limits `8, 8, 8`, raw counts `8, 8, 0`, status complete, and 16 stations.
     */
    @Test
    fun sixteenRecordsStopAfterEmptyPage() {
        val log = fetchLog(sixteenRawThenEmpty())
        waitUntil { log.catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0, 8, 16), log.offsets.toList())
        assertEquals(listOf(8, 8, 8), log.limits.toList())
        assertEquals(listOf(8, 8, 0), log.rawCounts.toList())
        assertEquals(16, log.catalog.snapshot("US").stations.size)
    }

    /**
     * A first page with raw count 0 completes the country in one request.
     *
     * The fetch ignores its arguments and returns server `rb.example`, no stations, and raw count 0.
     * Asserts offset list `0`, limit list `8`, an empty station list, and [StationCatalog.Status.Complete].
     */
    @Test
    fun emptyFirstResponseStops() {
        val log = fetchLog { _, _, _ -> StationFetchResult("rb.example", emptyList(), 0) }
        waitUntil { log.catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0), log.offsets.toList())
        assertEquals(listOf(8), log.limits.toList())
        assertTrue(log.catalog.snapshot("US").stations.isEmpty())
    }

    /**
     * A second full page of the same stations still advances, and a later empty page completes.
     *
     * Offset 0 and offset 8 both return the same [eight] `keep` list with raw count 8. Any other
     * offset returns no stations and raw count 0. Asserts offsets `0, 8, 16` and 8 stored stations.
     * The full duplicate page does not stop the loader; the following raw count of 0 does.
     */
    @Test
    fun duplicateFullPageAdvancesAndContinues() {
        val first = eight("keep")
        val log = fetchLog { _, offset, _ ->
            when (offset) {
                0 -> StationFetchResult("rb.example", first, 8)
                8 -> StationFetchResult("rb.example", first, 8)
                else -> StationFetchResult("rb.example", emptyList(), 0)
            }
        }
        waitUntil { log.catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0, 8, 16), log.offsets.toList())
        assertEquals(8, log.catalog.snapshot("US").stations.size)
    }

    /**
     * A 503 after the first page keeps those rows, and `retry = true` fetches offset 8 again.
     *
     * The directory records offset and limit. Call 1, at offset 0, returns [eight] `keep` with raw
     * count 8. Call 2 throws [HttpStatusException] 503. Later calls return one [station] `tail`
     * with raw count 1. After the first [com.screamingyellowfish.media.applet.desktop.radio.StationLoader.request]
     * the status is [StationCatalog.Status.Error], 8 stations remain, offsets are `0, 8`, and every
     * limit equals [StationBatchSize]. After `request("FR", retry = true)` the status is complete,
     * offsets are `0, 8, 8`, limits are still [StationBatchSize], and 9 stations are stored.
     */
    @Test
    fun exhaustedFailureKeepsRowsAndManualRetryResumesSameOffset() {
        val catalog = StationCatalog()
        val offsets = CopyOnWriteArrayList<Int>()
        val limits = CopyOnWriteArrayList<Int>()
        val calls = AtomicInteger(0)
        val directory = StationDirectory { _, offset, limit, _ ->
            offsets += offset
            limits += limit
            val n = calls.incrementAndGet()
            // The second call is the first page-2 attempt. Later calls, including the retry, succeed.
            if (offset == 0) {
                StationFetchResult("rb.example", eight("keep"), 8)
            } else if (n == 2) {
                throw HttpStatusException(503)
            } else {
                StationFetchResult("rb.example", listOf(station("tail")), 1)
            }
        }
        val loader = StationLoader(catalog, directory, { _, _ -> }, { it.run() })
        loader.request("FR")
        waitUntil { catalog.snapshot("FR").status == StationCatalog.Status.Error }
        assertEquals(8, catalog.snapshot("FR").stations.size)
        assertEquals(listOf(0, 8), offsets.toList())
        assertTrue(limits.all { it == StationBatchSize })
        loader.request("FR", retry = true)
        waitUntil { catalog.snapshot("FR").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0, 8, 8), offsets.toList())
        assertTrue(limits.all { it == StationBatchSize })
        assertEquals(9, catalog.snapshot("FR").stations.size)
    }

    /**
     * An [UnknownHostException] is stored as [DirectoryUnreachable], and the exception name is traced.
     *
     * Call 1 throws [UnknownHostException] `de1.api.radio-browser.info`. Later calls assert offset 0
     * and return one [station] `kept` with raw count 1. After the first request the snapshot error
     * equals [DirectoryUnreachable] and that string does not contain `UnknownHostException`.
     * [waitUntil] then requires a trace line containing `UnknownHostException`. `request("US", retry = true)`
     * reaches [StationCatalog.Status.Complete] with uuid `kept` and a call count of 2.
     */
    @Test
    fun unreachableDirectoryExplainsTheFailureAndRetryRepeatsIt() {
        val catalog = StationCatalog()
        val calls = AtomicInteger(0)
        val directory = StationDirectory { _, offset, _, _ ->
            val n = calls.incrementAndGet()
            if (n == 1) {
                throw UnknownHostException("de1.api.radio-browser.info")
            }
            assertEquals(0, offset)
            StationFetchResult("rb.example", listOf(station("kept")), 1)
        }
        val traces = CopyOnWriteArrayList<String>()
        val loader = StationLoader(catalog, directory, { name, detail -> traces += "$name $detail" }, { it.run() })
        loader.request("US")
        waitUntil { catalog.snapshot("US").status == StationCatalog.Status.Error }
        assertEquals(DirectoryUnreachable, catalog.snapshot("US").error)
        assertFalse(catalog.snapshot("US").error!!.contains("UnknownHostException"))
        waitUntil { traces.any { it.contains("UnknownHostException") } }
        loader.request("US", retry = true)
        waitUntil { catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf("kept"), catalog.snapshot("US").stations.map { it.uuid })
        assertEquals(2, calls.get())
    }

    /**
     * A second [com.screamingyellowfish.media.applet.desktop.radio.StationLoader.request] without
     * `retry = true` loads a country that is already [StationCatalog.Status.Error].
     *
     * Call 1 throws [UnknownHostException] `de1.api.radio-browser.info`. Call 2 returns one
     * [station] `kept`. The test requests `DE`, waits for error, requests `DE` again with the
     * default retry flag, and waits for complete. Stored uuids are `kept`. The call count is 2.
     */
    @Test
    fun reopeningAFailedCountryLoadsWithoutTheRetryButton() {
        val catalog = StationCatalog()
        val calls = AtomicInteger(0)
        val directory = StationDirectory { _, _, _, _ ->
            val n = calls.incrementAndGet()
            if (n == 1) {
                throw UnknownHostException("de1.api.radio-browser.info")
            }
            StationFetchResult("rb.example", listOf(station("kept")), 1)
        }
        val loader = StationLoader(catalog, directory, { _, _ -> }, { it.run() })
        loader.request("DE")
        waitUntil { catalog.snapshot("DE").status == StationCatalog.Status.Error }
        loader.request("DE")
        waitUntil { catalog.snapshot("DE").status == StationCatalog.Status.Complete }
        assertEquals(listOf("kept"), catalog.snapshot("DE").stations.map { it.uuid })
        assertEquals(2, calls.get())
    }

    /**
     * A US fetch held open across a DE request does not add the US station.
     *
     * The directory asserts [StationBatchSize]. For `US` it counts down [enteredUs], then waits
     * until [cancelled] is true or [releaseUs] opens. A true [cancelled] throws
     * [java.util.concurrent.CancellationException] with message `cancelled`. Other countries return
     * one [station] whose uuid is the country code and raw count 1. The test requests `US`, waits
     * up to 2 seconds for the latch, requests `DE`, then opens [releaseUs]. It waits until DE is
     * [StationCatalog.Status.Complete]. US stations are empty because this fixture throws before it
     * returns a US page. DE uuids equal `DE`.
     */
    @Test
    fun countryChangeDropsStaleRows() {
        val catalog = StationCatalog()
        val enteredUs = CountDownLatch(1)
        val releaseUs = CountDownLatch(1)
        val directory = StationDirectory { country, _, limit, cancelled ->
            assertEquals(StationBatchSize, limit)
            if (country == "US") {
                enteredUs.countDown()
                // Hold the US page until the loader has switched to DE or this generation is cancelled.
                while (!cancelled() && !releaseUs.await(20, TimeUnit.MILLISECONDS)) {
                }
                if (cancelled()) {
                    throw java.util.concurrent.CancellationException("cancelled")
                }
            }
            StationFetchResult("rb.example", listOf(station(country)), 1)
        }
        val loader = StationLoader(catalog, directory, { _, _ -> }, { it.run() })
        loader.request("US")
        assertTrue(enteredUs.await(2, TimeUnit.SECONDS))
        loader.request("DE")
        releaseUs.countDown()
        waitUntil { catalog.snapshot("DE").status == StationCatalog.Status.Complete }
        assertTrue(catalog.snapshot("US").stations.isEmpty())
        assertEquals(listOf("DE"), catalog.snapshot("DE").stations.map { it.uuid })
    }

    /**
     * Starts a US load and records every offset, limit, and raw count.
     *
     * The directory appends those values, calls [fetch], then appends [StationFetchResult.rawCount].
     * The loader's trace is a no-op and [onUi] runs inline. [com.screamingyellowfish.media.applet.desktop.radio.StationLoader.request]
     * is invoked for `US` before the log is returned, so paging may still be running.
     *
     * @param fetch Page factory. The directory ignores its cancelled callback.
     * @return The catalog and the recorded request lists.
     */
    private fun fetchLog(
        fetch: (country: String, offset: Int, limit: Int) -> StationFetchResult,
    ): FetchLog {
        val catalog = StationCatalog()
        val offsets = CopyOnWriteArrayList<Int>()
        val limits = CopyOnWriteArrayList<Int>()
        val rawCounts = CopyOnWriteArrayList<Int>()
        val directory = StationDirectory { country, offset, limit, _ ->
            offsets += offset
            limits += limit
            val result = fetch(country, offset, limit)
            rawCounts += result.rawCount
            result
        }
        StationLoader(catalog, directory, { _, _ -> }, { it.run() }).request("US")
        return FetchLog(catalog, offsets, limits, rawCounts)
    }

    /**
     * Pages for 19 raw rows: 8 at offset 0, 8 at offset 8, and 3 at offset 16.
     *
     * Any other offset throws [IllegalStateException] from [error] with the offset in the message.
     * Station uuid prefixes are `a`, `b`, and `c`. The server name is `rb.example`.
     *
     * @return The fetch function [fetchLog] passes to the directory.
     */
    private fun nineteenRaw(): (String, Int, Int) -> StationFetchResult {
        return { _, offset, _ ->
            when (offset) {
                0 -> StationFetchResult("rb.example", eight("a"), 8)
                8 -> StationFetchResult("rb.example", eight("b"), 8)
                16 -> StationFetchResult("rb.example", listOf(station("c1"), station("c2"), station("c3")), 3)
                else -> error("unexpected offset $offset")
            }
        }
    }

    /**
     * Pages for 16 raw rows followed by an empty page: raw counts 8, 8, and 0 at offsets 0, 8, and 16.
     *
     * Any other offset throws [IllegalStateException] from [error]. Prefixes on the non-empty pages are `a` and `b`.
     *
     * @return The fetch function [fetchLog] passes to the directory.
     */
    private fun sixteenRawThenEmpty(): (String, Int, Int) -> StationFetchResult {
        return { _, offset, _ ->
            when (offset) {
                0 -> StationFetchResult("rb.example", eight("a"), 8)
                8 -> StationFetchResult("rb.example", eight("b"), 8)
                16 -> StationFetchResult("rb.example", emptyList(), 0)
                else -> error("unexpected offset $offset")
            }
        }
    }

    /**
     * Polls [predicate] every 15 milliseconds until it is true or 4 seconds have elapsed.
     *
     * @param predicate Condition read on this thread. It is not synchronized by this helper.
     * @throws AssertionError with message `condition not reached` when the deadline passes first.
     */
    private fun waitUntil(predicate: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4)
        while (System.nanoTime() < deadline) {
            if (predicate()) {
                return
            }
            Thread.sleep(15)
        }
        throw AssertionError("condition not reached")
    }

    /**
     * Builds [StationBatchSize] stations whose uuids and names are [prefix] plus the 1-based index.
     *
     * @param prefix Text placed before each index.
     * @return That list, in index order from 1 through [StationBatchSize].
     */
    private fun eight(prefix: String): List<Station> {
        return (1..StationBatchSize).map { station("$prefix$it") }
    }

    /**
     * One fixture station. Uuid and name are both [uuid]. Country code is `US`. Stream URL,
     * original URL, homepage, and favicon are empty. Codec is `MP3` and bitrate is 128.
     * Tags, country, and language stay the [Station] defaults.
     *
     * @param uuid Value stored in both uuid and name.
     * @return The station.
     */
    private fun station(uuid: String): Station {
        return Station(uuid, uuid, "US", "", "", "", "", "MP3", 128)
    }

    /**
     * Recorded US load started by [fetchLog].
     *
     * @property catalog Catalog the loader updates.
     * @property offsets Offsets passed to the directory, in call order.
     * @property limits Limits passed to the directory, in call order.
     * @property rawCounts [StationFetchResult.rawCount] of each returned page, in call order.
     */
    private data class FetchLog(
        /** Catalog passed to the loader for this log. */
        val catalog: StationCatalog,
        /** Offsets observed by the directory double, including a page that later fails if the caller recorded it first. */
        val offsets: CopyOnWriteArrayList<Int>,
        /** Limits observed by the directory double. */
        val limits: CopyOnWriteArrayList<Int>,
        /** Raw counts copied from each [StationFetchResult] the fetch function returned. */
        val rawCounts: CopyOnWriteArrayList<Int>,
    )
}

/**
 * [StationDirectory] whose [StationDirectory.fetchPage] is [block].
 *
 * [StationDirectory.prepareFreshAttempt] stays the interface default, which does nothing.
 * Used by [StationLoaderTest] so a test can throw or return a page without HTTP.
 *
 * @param block Fetch implementation. Arguments are the country, offset, limit, and cancelled callback.
 * @return A directory that delegates [StationDirectory.fetchPage] to [block].
 */
private fun StationDirectory(
    block: (countryCode: String, offset: Int, limit: Int, cancelled: () -> Boolean) -> StationFetchResult,
): StationDirectory {
    return object : StationDirectory {
        /**
         * Returns [block] applied to this call. Does not interpret [cancelled] itself.
         *
         * @param countryCode Forwarded to [block].
         * @param offset Forwarded to [block].
         * @param limit Forwarded to [block].
         * @param cancelled Forwarded to [block].
         * @return The [StationFetchResult] from [block].
         * @throws Exception when [block] throws. This override does not catch it.
         */
        override fun fetchPage(
            countryCode: String,
            offset: Int,
            limit: Int,
            cancelled: () -> Boolean,
        ): StationFetchResult = block(countryCode, offset, limit, cancelled)
    }
}
