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

class StationLoaderTest {
    @Test
    fun nineteenRecordsContinueAutomaticallyWithLimitEight() {
        val log = fetchLog(nineteenRaw())
        waitUntil { log.catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0, 8, 16), log.offsets.toList())
        assertEquals(listOf(8, 8, 8), log.limits.toList())
        assertEquals(listOf(8, 8, 3), log.rawCounts.toList())
        assertEquals(19, log.catalog.snapshot("US").stations.size)
    }

    @Test
    fun sixteenRecordsStopAfterEmptyPage() {
        val log = fetchLog(sixteenRawThenEmpty())
        waitUntil { log.catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0, 8, 16), log.offsets.toList())
        assertEquals(listOf(8, 8, 8), log.limits.toList())
        assertEquals(listOf(8, 8, 0), log.rawCounts.toList())
        assertEquals(16, log.catalog.snapshot("US").stations.size)
    }

    @Test
    fun emptyFirstResponseStops() {
        val log = fetchLog { _, _, _ -> StationFetchResult("rb.example", emptyList(), 0) }
        waitUntil { log.catalog.snapshot("US").status == StationCatalog.Status.Complete }
        assertEquals(listOf(0), log.offsets.toList())
        assertEquals(listOf(8), log.limits.toList())
        assertTrue(log.catalog.snapshot("US").stations.isEmpty())
    }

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

    @Test
    fun countryChangeDropsStaleRows() {
        val catalog = StationCatalog()
        val enteredUs = CountDownLatch(1)
        val releaseUs = CountDownLatch(1)
        val directory = StationDirectory { country, _, limit, cancelled ->
            assertEquals(StationBatchSize, limit)
            if (country == "US") {
                enteredUs.countDown()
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

    private fun eight(prefix: String): List<Station> {
        return (1..StationBatchSize).map { station("$prefix$it") }
    }

    private fun station(uuid: String): Station {
        return Station(uuid, uuid, "US", "", "", "", "", "MP3", 128)
    }

    private data class FetchLog(
        val catalog: StationCatalog,
        val offsets: CopyOnWriteArrayList<Int>,
        val limits: CopyOnWriteArrayList<Int>,
        val rawCounts: CopyOnWriteArrayList<Int>,
    )
}

private fun StationDirectory(
    block: (countryCode: String, offset: Int, limit: Int, cancelled: () -> Boolean) -> StationFetchResult,
): StationDirectory {
    return object : StationDirectory {
        override fun fetchPage(
            countryCode: String,
            offset: Int,
            limit: Int,
            cancelled: () -> Boolean,
        ): StationFetchResult = block(countryCode, offset, limit, cancelled)
    }
}
