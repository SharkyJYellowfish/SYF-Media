package com.screamingyellowfish.media.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StationCatalogTest {
    @Test
    fun everyRequestUsesLimitEight() {
        val catalog = StationCatalog()
        val first = catalog.start("US")!!
        assertEquals(StationBatchSize, first.limit)
        catalog.applySuccess(first.generation, "US", eight("a"), rawCount = 8, requestedLimit = first.limit)
        val second = catalog.nextBatch("US", first.generation)!!
        assertEquals(StationBatchSize, second.limit)
        catalog.applyFailure(second.generation, "US", "HTTP 503")
        val retry = catalog.retry("US")!!
        assertEquals(8, retry.offset)
        assertEquals(StationBatchSize, retry.limit)
    }

    @Test
    fun nineteenRawRecordsUseOffsetsZeroEightSixteen() {
        val catalog = StationCatalog()
        val pages = drain(
            catalog,
            "US",
            listOf(
                Page(eight("a"), raw = 8),
                Page(eight("b"), raw = 8),
                Page(listOf(station("c1"), station("c2"), station("c3")), raw = 3),
            ),
        )
        assertEquals(listOf(0, 8, 16), pages.map { it.offset })
        assertTrue(pages.all { it.limit == StationBatchSize })
        assertEquals(listOf(8, 8, 3), pages.map { it.raw })
        assertEquals(19, catalog.snapshot("US").stations.size)
        assertEquals(StationCatalog.Status.Complete, catalog.snapshot("US").status)
        assertNull(catalog.nextBatch("US", pages.last().generation))
    }

    @Test
    fun sixteenRawRecordsStopAfterEmptyPage() {
        val catalog = StationCatalog()
        val pages = drain(
            catalog,
            "CA",
            listOf(
                Page(eight("a"), raw = 8),
                Page(eight("b"), raw = 8),
                Page(emptyList(), raw = 0),
            ),
        )
        assertEquals(listOf(0, 8, 16), pages.map { it.offset })
        assertEquals(listOf(8, 8, 0), pages.map { it.raw })
        assertEquals(16, catalog.snapshot("CA").stations.size)
        assertEquals(StationCatalog.Status.Complete, catalog.snapshot("CA").status)
    }

    @Test
    fun emptyFirstResponseStopsLoading() {
        val catalog = StationCatalog()
        val first = catalog.start("DE")!!
        val applied = catalog.applySuccess(
            first.generation,
            "DE",
            emptyList(),
            rawCount = 0,
            requestedLimit = first.limit,
        )
        assertTrue(applied.complete)
        assertNull(catalog.nextBatch("DE", first.generation))
        assertEquals(StationCatalog.Status.Complete, catalog.snapshot("DE").status)
    }

    @Test
    fun offsetAdvancesByRawRowsBeforeDedup() {
        val catalog = StationCatalog()
        val first = catalog.start("US")!!
        catalog.applySuccess(
            first.generation,
            "US",
            listOf(station("a"), station("b")),
            rawCount = 8,
            requestedLimit = first.limit,
        )
        assertEquals(8, catalog.snapshot("US").nextOffset)
        val more = catalog.nextBatch("US", first.generation)!!
        assertEquals(8, more.offset)
        catalog.applySuccess(
            more.generation,
            "US",
            listOf(station("b"), station("c")),
            rawCount = 3,
            requestedLimit = more.limit,
        )
        val snap = catalog.snapshot("US")
        assertEquals(listOf("a", "b", "c"), snap.stations.map { it.uuid })
        assertEquals(11, snap.nextOffset)
        assertFalse(snap.hasMore)
    }

    @Test
    fun fullDuplicatePageAdvancesAndContinues() {
        val catalog = StationCatalog()
        val first = catalog.start("GB")!!
        catalog.applySuccess(first.generation, "GB", eight("keep"), rawCount = 8, requestedLimit = first.limit)
        val dup = catalog.nextBatch("GB", first.generation)!!
        val applied = catalog.applySuccess(
            dup.generation,
            "GB",
            eight("keep"),
            rawCount = 8,
            requestedLimit = dup.limit,
        )
        assertEquals(0, applied.addedUnique)
        assertFalse(applied.complete)
        assertEquals(16, catalog.snapshot("GB").nextOffset)
        assertEquals(8, catalog.snapshot("GB").stations.size)
        val third = catalog.nextBatch("GB", first.generation)
        assertNotNull(third)
        assertEquals(16, third!!.offset)
        assertEquals(StationBatchSize, third.limit)
    }

    @Test
    fun failedPageKeepsOffsetAndRows() {
        val catalog = StationCatalog()
        val first = catalog.start("FR")!!
        catalog.applySuccess(first.generation, "FR", eight("keep"), rawCount = 8, requestedLimit = first.limit)
        val more = catalog.nextBatch("FR", first.generation)!!
        assertEquals(8, more.offset)
        assertTrue(catalog.applyFailure(more.generation, "FR", "HTTP 503"))
        val snap = catalog.snapshot("FR")
        assertEquals(8, snap.stations.size)
        assertEquals(8, snap.nextOffset)
        val retry = catalog.retry("FR")!!
        assertEquals(8, retry.offset)
        assertEquals(StationBatchSize, retry.limit)
        assertEquals(8, catalog.snapshot("FR").stations.size)
        catalog.applySuccess(
            retry.generation,
            "FR",
            listOf(station("next")),
            rawCount = 1,
            requestedLimit = retry.limit,
        )
        assertEquals(9, catalog.snapshot("FR").stations.size)
        assertEquals(StationCatalog.Status.Complete, catalog.snapshot("FR").status)
    }

    @Test
    fun reopeningAFailedCountryStartsAgainAndKeepsRows() {
        val catalog = StationCatalog()
        val first = catalog.start("US")!!
        catalog.applySuccess(first.generation, "US", eight("keep"), rawCount = 8, requestedLimit = first.limit)
        val more = catalog.nextBatch("US", first.generation)!!
        assertTrue(catalog.applyFailure(more.generation, "US", "The station directory could not be reached."))
        val again = catalog.start("US")
        assertNotNull(again)
        assertEquals(8, again!!.offset)
        assertEquals(8, catalog.snapshot("US").stations.size)
        assertEquals(StationCatalog.Status.Loading, catalog.snapshot("US").status)
        assertNull(catalog.snapshot("US").error)
    }

    @Test
    fun countryChangeRejectsStaleGeneration() {
        val catalog = StationCatalog()
        val us = catalog.start("US")!!
        catalog.abandon("US")
        val de = catalog.start("DE")!!
        assertTrue(catalog.wasStale(us.generation, "US"))
        assertFalse(
            catalog.applySuccess(
                us.generation,
                "US",
                listOf(station("late")),
                rawCount = 1,
                requestedLimit = us.limit,
            ).applied,
        )
        assertTrue(
            catalog.applySuccess(
                de.generation,
                "DE",
                listOf(station("berlin")),
                rawCount = 1,
                requestedLimit = de.limit,
            ).applied,
        )
        assertTrue(catalog.snapshot("US").stations.isEmpty())
        assertEquals(listOf("berlin"), catalog.snapshot("DE").stations.map { it.uuid })
    }

    @Test
    fun completedListIsCachedForReopen() {
        val catalog = StationCatalog()
        val work = catalog.start("IE")!!
        catalog.applySuccess(
            work.generation,
            "IE",
            listOf(station("one")),
            rawCount = 1,
            requestedLimit = work.limit,
        )
        assertNull(catalog.start("IE"))
        assertEquals(1, catalog.snapshot("IE").stations.size)
    }

    private fun drain(catalog: StationCatalog, country: String, pages: List<Page>): List<Request> {
        val requests = mutableListOf<Request>()
        var current = catalog.start(country)
        var index = 0
        while (current != null) {
            assertEquals(StationBatchSize, current.limit)
            val page = pages[index]
            requests += Request(current.offset, current.limit, page.raw, current.generation)
            catalog.applySuccess(
                current.generation,
                country,
                page.stations,
                rawCount = page.raw,
                requestedLimit = current.limit,
            )
            index++
            current = catalog.nextBatch(country, current.generation)
        }
        return requests
    }

    private data class Page(val stations: List<Station>, val raw: Int)

    private data class Request(val offset: Int, val limit: Int, val raw: Int, val generation: Long)

    private fun eight(prefix: String): List<Station> {
        return (1..StationBatchSize).map { station("$prefix$it") }
    }

    private fun station(uuid: String, name: String = uuid): Station {
        return Station(uuid, name, "US", "", "", "", "", "MP3", 128)
    }
}
