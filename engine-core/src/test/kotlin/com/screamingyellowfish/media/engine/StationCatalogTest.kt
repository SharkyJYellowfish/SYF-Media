/**
 * StationCatalog paging without a directory or a clock.
 * Each test drives start, nextBatch, applySuccess, applyFailure, and retry directly.
 * [StationBatchSize] is the only page limit these tests accept.
 */
package com.screamingyellowfish.media.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Direct calls on one catalog. Pages are the [Page] fixtures below, not network responses. */
class StationCatalogTest {
    /**
     * The first page, the following page, and the retry after that page fails all ask for [StationBatchSize].
     * The failed page does not move the next offset, so the retry still starts at 8.
     */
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

    /**
     * Three pages whose raw counts are 8, 8, and 3 produce offsets 0, 8, and 16.
     * All 19 stations are kept, the snapshot is complete, and another batch is not offered.
     */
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

    /**
     * A full second page followed by a raw-zero page completes the list.
     * The empty page is still requested at offset 16, and the 16 stations from the first two pages remain.
     */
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

    /**
     * A first page with raw count 0 is complete. No second batch is requested.
     */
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

    /**
     * The next offset follows the raw row count, including rows dropped as duplicate uuids.
     * Two unique stations from a raw count of 8 leave the offset at 8.
     * The next page adds one new uuid from a raw count of 3, so the offset becomes 11 and loading is finished.
     */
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

    /**
     * A page whose uuids are all already stored adds nothing and does not complete.
     * The offset still advances by the raw count, and the following request uses that offset.
     */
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

    /**
     * A failed page leaves the stored stations and the next offset unchanged.
     * Retry asks for the same offset. A later one-row page is appended and completes the list.
     */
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

    /**
     * After a failed page, [StationCatalog.start] for the same country returns more work
     * at the failed offset. Stations already stored stay, status returns to loading, and the error is cleared.
     */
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

    /**
     * Abandoning a country and starting another makes the first generation stale.
     * A late success for the abandoned country is not applied. The new country's page is applied.
     */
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

    /**
     * A completed country is not fetched again. [StationCatalog.start] returns null and the stored station remains.
     */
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

    /**
     * Applies [pages] in order until [StationCatalog.nextBatch] returns null.
     * The page list must be long enough for every request the catalog makes.
     *
     * @param catalog catalog under test.
     * @param country country code passed to start and apply.
     * @param pages successes, in request order. [Page.raw] is the raw count, which may differ from the station list size.
     * @return one record per request, including the offset and generation before that page was applied.
     */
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

    /**
     * One successful directory page.
     *
     * @property stations rows kept after the catalog's uuid merge. May be shorter than [raw].
     * @property raw server row count. The catalog advances its offset by this, not by [stations].
     */
    private data class Page(val stations: List<Station>, val raw: Int)

    /**
     * One request [drain] observed.
     *
     * @property offset catalog offset before the page was applied.
     * @property limit requested page size.
     * @property raw raw count of the page that answered this request.
     * @property generation generation on the work item.
     */
    private data class Request(val offset: Int, val limit: Int, val raw: Int, val generation: Long)

    /**
     * [StationBatchSize] stations whose uuids are [prefix] plus 1 through the batch size.
     *
     * @param prefix characters placed before each index.
     * @return the stations, in index order.
     */
    private fun eight(prefix: String): List<Station> {
        return (1..StationBatchSize).map { station("$prefix$it") }
    }

    /**
     * A station with empty directory fields, country `US`, codec `MP3`, and bitrate 128.
     * Those fields are not what these tests assert.
     *
     * @param uuid station id. Also the name when [name] is omitted.
     * @param name display name.
     * @return the station.
     */
    private fun station(uuid: String, name: String = uuid): Station {
        return Station(uuid, name, "US", "", "", "", "", "MP3", 128)
    }
}
