package com.screamingyellowfish.media.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StationCatalogTest {
    @Test
    fun mergeDropsDuplicateUuidsAndKeepsOrder() {
        val catalog = StationCatalog()
        val first = catalog.begin("US", retry = false, loadMore = false)
        assertNotNull(first)
        catalog.applySuccess(
            first!!.generation,
            "US",
            listOf(station("a", "Alpha"), station("b", "Beta")),
            rawCount = 100,
        )
        val more = catalog.begin("US", retry = false, loadMore = true)
        assertNotNull(more)
        catalog.applySuccess(
            more!!.generation,
            "US",
            listOf(station("b", "Beta copy"), station("c", "Gamma")),
            rawCount = 2,
        )
        val snap = catalog.snapshot("US")
        assertEquals(listOf("a", "b", "c"), snap.stations.map { it.uuid })
        assertEquals("Beta", snap.stations[1].name)
        assertFalse(snap.hasMore)
        assertEquals(102, snap.nextOffset)
    }

    @Test
    fun fullPageAdvertisesAnotherPage() {
        val catalog = StationCatalog()
        val work = catalog.begin("DE", retry = false, loadMore = false)!!
        val page = (1..100).map { station("u$it", "S$it") }
        catalog.applySuccess(work.generation, "DE", page, rawCount = 100)
        assertTrue(catalog.snapshot("DE").hasMore)
    }

    @Test
    fun staleGenerationDoesNotReplaceNewerCountry() {
        val catalog = StationCatalog()
        val first = catalog.begin("US", retry = false, loadMore = false)!!
        val retry = catalog.begin("US", retry = true, loadMore = false)!!
        assertFalse(
            catalog.applySuccess(first.generation, "US", listOf(station("late", "Late")), rawCount = 1),
        )
        assertTrue(
            catalog.applySuccess(retry.generation, "US", listOf(station("fresh", "Fresh")), rawCount = 1),
        )
        assertEquals(listOf("fresh"), catalog.snapshot("US").stations.map { it.uuid })
        assertTrue(catalog.wasStale(first.generation, "US"))
        val de = catalog.begin("DE", retry = false, loadMore = false)!!
        catalog.applySuccess(de.generation, "DE", listOf(station("de1", "Berlin")), rawCount = 1)
        assertEquals(listOf("fresh"), catalog.snapshot("US").stations.map { it.uuid })
        assertEquals(listOf("de1"), catalog.snapshot("DE").stations.map { it.uuid })
    }

    @Test
    fun retryClearsCachedListAndFetchesAgain() {
        val catalog = StationCatalog()
        val first = catalog.begin("FR", retry = false, loadMore = false)!!
        catalog.applySuccess(first.generation, "FR", listOf(station("old", "Old")), rawCount = 1)
        assertNull(catalog.begin("FR", retry = false, loadMore = false))
        val retry = catalog.begin("FR", retry = true, loadMore = false)!!
        assertTrue(catalog.snapshot("FR").stations.isEmpty())
        assertEquals(StationCatalog.Status.Loading, catalog.snapshot("FR").status)
        catalog.applySuccess(retry.generation, "FR", listOf(station("new", "New")), rawCount = 1)
        assertEquals(listOf("new"), catalog.snapshot("FR").stations.map { it.uuid })
    }

    private fun station(uuid: String, name: String): Station {
        return Station(uuid, name, "US", "", "", "", "", "MP3", 128)
    }
}
