package com.screamingyellowfish.media.applet.desktop.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class RadioBrowserDirectoryTest {
    @Test
    fun successfulDiscoveryIsReusedAndFailedDiscoveryIsNot() {
        val discovers = AtomicInteger(0)
        val hits = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = {
                discovers.incrementAndGet()
                listOf("rb.example")
            },
            open = { stub(200, "[]") },
            sleeper = {},
        )
        hits.fetchPage("US", 0, 8) { false }
        hits.fetchPage("US", 8, 8) { false }
        assertEquals(1, discovers.get())

        val misses = AtomicInteger(0)
        val empty = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = {
                misses.incrementAndGet()
                emptyList()
            },
            open = { throw UnknownHostException(it.host) },
            sleeper = {},
        )
        try {
            empty.fetchPage("DE", 0, 8) { false }
        } catch (_: Exception) {
        }
        assertEquals(NetworkRetry.MaxAttempts, misses.get())
        try {
            empty.fetchPage("DE", 0, 8) { false }
        } catch (_: Exception) {
        }
        assertEquals(NetworkRetry.MaxAttempts * 2, misses.get())
    }

    @Test
    fun firstResolutionFailureThenSuccessIsNotStuckOnCachedBootstrap() {
        val discovers = AtomicInteger(0)
        val directory = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = {
                val n = discovers.incrementAndGet()
                if (n == 1) {
                    emptyList()
                } else {
                    listOf("ok.example")
                }
            },
            open = { uri ->
                if (uri.host == RadioBrowserDiscovery.RoundRobinHost) {
                    throw UnknownHostException(uri.host)
                }
                stub(200, "[]")
            },
            sleeper = {},
        )
        directory.fetchPage("CA", 0, 8) { false }
        assertTrue(discovers.get() >= 2)
        val after = discovers.get()
        directory.fetchPage("CA", 8, 8) { false }
        assertEquals(after, discovers.get())
    }

    @Test
    fun aFreshAttemptDropsRetainedHosts() {
        val discovers = AtomicInteger(0)
        val directory = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = {
                discovers.incrementAndGet()
                listOf("rb.example")
            },
            open = { stub(200, "[]") },
            sleeper = {},
        )
        directory.fetchPage("US", 0, 8) { false }
        assertEquals(1, discovers.get())
        directory.prepareFreshAttempt()
        directory.fetchPage("US", 0, 8) { false }
        assertEquals(2, discovers.get())
    }

    @Test
    fun alternateDiscoveredServerIsUsedAfterRetryableFailure() {
        val hosts = mutableListOf<String>()
        val directory = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = { listOf("a.example", "b.example") },
            open = { uri ->
                hosts += uri.host
                if (uri.host == "a.example") {
                    stub(503, "nope")
                } else {
                    stub(200, "[]")
                }
            },
            sleeper = {},
        )
        directory.fetchPage("FR", 0, 8) { false }
        assertEquals(listOf("a.example", "b.example"), hosts)
    }

    @Test
    fun attemptBudgetRemainsThreeWithFailover() {
        val opens = AtomicInteger(0)
        val sleeps = mutableListOf<Long>()
        val directory = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = { listOf("a.example", "b.example") },
            open = {
                opens.incrementAndGet()
                stub(503, "nope", retryAfter = "1")
            },
            sleeper = { sleeps += it },
        )
        try {
            directory.fetchPage("IE", 0, 8) { false }
        } catch (ex: HttpStatusException) {
            assertEquals(503, ex.status)
        }
        assertEquals(NetworkRetry.MaxAttempts, opens.get())
        assertEquals(NetworkRetry.MaxAttempts - 1, sleeps.size)
    }

    @Test
    fun cancellationStopsFurtherAttempts() {
        val opens = AtomicInteger(0)
        val cancelled = AtomicBoolean(false)
        val directory = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = { listOf("a.example", "b.example") },
            open = {
                opens.incrementAndGet()
                cancelled.set(true)
                stub(503, "nope")
            },
            sleeper = {},
        )
        try {
            directory.fetchPage("GB", 0, 8) { cancelled.get() }
            fail("expected cancellation")
        } catch (_: java.util.concurrent.CancellationException) {
        }
        assertEquals(1, opens.get())
    }

    @Test
    fun bootstrapRoundRobinIsUsedWhenDiscoveryIsEmpty() {
        var host: String? = null
        val directory = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = { emptyList() },
            open = { uri ->
                host = uri.host
                stub(200, "[]")
            },
            sleeper = {},
        )
        directory.fetchPage("NL", 0, 8) { false }
        assertEquals(RadioBrowserDiscovery.RoundRobinHost, host)
    }

    @Test
    fun retriesHttp404WithinTheSharedAttemptBudget() {
        val opens = AtomicInteger(0)
        val directory = RadioBrowserDirectory(
            trace = { _, _ -> },
            discover = { listOf("rb.example") },
            open = {
                opens.incrementAndGet()
                stub(404, "missing")
            },
            sleeper = {},
        )
        try {
            directory.fetchPage("GB", 0, 8) { false }
        } catch (ex: HttpStatusException) {
            assertEquals(404, ex.status)
        }
        assertEquals(NetworkRetry.MaxAttempts, opens.get())
    }

    private fun stub(status: Int, body: String, retryAfter: String? = null): HttpURLConnection {
        return object : HttpURLConnection(URL("https://all.api.radio-browser.info/json")) {
            override fun connect() {
                connected = true
            }

            override fun disconnect() {}

            override fun usingProxy(): Boolean = false

            override fun getResponseCode(): Int = status

            override fun getInputStream() = body.byteInputStream()

            override fun getErrorStream() = body.byteInputStream()

            override fun getHeaderField(name: String?): String? {
                if (name.equals("Retry-After", ignoreCase = true)) {
                    return retryAfter
                }
                return super.getHeaderField(name)
            }
        }
    }
}
