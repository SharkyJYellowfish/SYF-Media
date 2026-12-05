/**
 * Direct tests of [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory].
 *
 * Purpose: check host-cache reuse, the shared five-attempt budget, failover across a discovered
 * list, cancellation, and the round-robin bootstrap.
 *
 * Role: builds [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory] with
 * counting [discover] lambdas, a [stub] connection, and a no-op or recording sleeper. No live DNS
 * or HTTP. [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDiscovery.lookupSrvNames]
 * is not called because every directory overrides `discover`.
 *
 * Collaborators: [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.MaxAttempts],
 * [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDiscovery.RoundRobinHost],
 * [com.screamingyellowfish.media.applet.desktop.radio.HttpStatusException], and [stub].
 *
 * Threading: each test calls [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory.fetchPage]
 * on the JUnit thread. Sleepers return immediately or record the delay. No background pool is started.
 */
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

/**
 * Cache, budget, failover, and cancellation cases for [RadioBrowserDirectory].
 *
 * The default constructor stores nothing. Each test builds its own directory.
 */
class RadioBrowserDirectoryTest {
    /**
     * A non-empty discovery list is reused on the next page, and an empty discovery is not cached.
     *
     * The first directory's `discover` returns `rb.example` and counts calls. [stub] returns 200
     * and `[]`. Two `fetchPage` calls assert one discovery. The second directory's `discover`
     * returns an empty list and counts calls. `open` throws [UnknownHostException] of the URI host.
     * Both `fetchPage` calls swallow any [Exception]. After the first call the count equals
     * [NetworkRetry.MaxAttempts]. After the second it equals twice that. The sleeper is a no-op.
     */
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
        // Empty discovery is not stored, and UnknownHostException does not add the bootstrap host.
        // Each of the five attempts therefore calls discover again.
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

    /**
     * A failed bootstrap lookup is not kept in place of a later SRV result.
     *
     * `discover` returns an empty list on its first call and `ok.example` after that.
     * `open` throws [UnknownHostException] when the host is [RadioBrowserDiscovery.RoundRobinHost]
     * and otherwise returns [stub] 200 `[]`. The first `fetchPage` must leave the counter at
     * 2 or more. The second `fetchPage` must leave it unchanged.
     */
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

    /**
     * [RadioBrowserDirectory.prepareFreshAttempt] forgets a host list that already succeeded.
     *
     * Discovery returns `rb.example` and counts calls. The first page asserts one call.
     * After `prepareFreshAttempt`, the next page asserts two calls. `open` is [stub] 200 `[]`.
     */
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

    /**
     * A retryable 503 on the first discovered host is followed by the next host in that list.
     *
     * Discovery returns `a.example` then `b.example`. `open` records the host. `a.example`
     * gets [stub] 503 `nope`. Any other host gets [stub] 200 `[]`. The recorded hosts equal
     * that two-element list. The sleeper is a no-op.
     */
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

    /**
     * Two failing discovered hosts still share one [NetworkRetry.MaxAttempts] budget.
     *
     * The method name contains `Three`. The assertions compare against [NetworkRetry.MaxAttempts]:
     * `open` runs that many times, and the sleeper is invoked one time fewer. Discovery returns
     * `a.example` and `b.example`. Every `open` returns [stub] status 503, body `nope`, and
     * Retry-After `1`. The expected exception is [HttpStatusException] with status 503.
     * Sleep durations are recorded and not asserted.
     */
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

    /**
     * A cancellation flag set during `open` prevents a second attempt.
     *
     * Discovery returns two hosts. `open` increments a counter, sets the flag, and returns
     * [stub] 503 `nope`. `fetchPage` reads that flag. The test calls [fail] if `fetchPage` returns.
     * A [java.util.concurrent.CancellationException] is caught. The counter equals 1.
     */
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
        // open runs before the directory's post-open cancelled check, so the 503 is not retried.
        try {
            directory.fetchPage("GB", 0, 8) { cancelled.get() }
            fail("expected cancellation")
        } catch (_: java.util.concurrent.CancellationException) {
        }
        assertEquals(1, opens.get())
    }

    /**
     * An empty discovery uses [RadioBrowserDiscovery.RoundRobinHost] for the GET.
     *
     * `discover` returns an empty list. `open` records `uri.host` and returns [stub] 200 `[]`.
     * After one page the recorded host equals [RadioBrowserDiscovery.RoundRobinHost].
     */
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

    /**
     * HTTP 404 is retried until [NetworkRetry.MaxAttempts] and then thrown.
     *
     * Discovery returns `rb.example`. Every `open` increments a counter and returns [stub]
     * 404 `missing`. The caught [HttpStatusException] has status 404. The counter equals
     * [NetworkRetry.MaxAttempts].
     */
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

    /**
     * [HttpURLConnection] that serves [status], [body], and an optional Retry-After without a socket.
     *
     * The superclass URL is the fixed string `https://all.api.radio-browser.info/json`. It is not
     * the URI passed to the directory's `open` lambda. Both streams return [body]. `Retry-After`
     * returns [retryAfter] when the header name matches, ignoring case.
     *
     * @param status Value returned by [HttpURLConnection.getResponseCode].
     * @param body Bytes returned from both streams, via [String.byteInputStream].
     * @param retryAfter Header value for `Retry-After`, or null when the test omits it.
     * @return The stub connection.
     */
    private fun stub(status: Int, body: String, retryAfter: String? = null): HttpURLConnection {
        return object : HttpURLConnection(URL("https://all.api.radio-browser.info/json")) {
            /**
             * Sets [HttpURLConnection.connected] to true. Does not open a socket.
             */
            override fun connect() {
                connected = true
            }

            /** Does nothing. This stub holds no socket. */
            override fun disconnect() {}

            /**
             * Reports that this stub is not using a proxy.
             *
             * @return False.
             */
            override fun usingProxy(): Boolean = false

            /**
             * Returns the status captured by [stub].
             *
             * @return [status].
             */
            override fun getResponseCode(): Int = status

            /**
             * Returns [body] encoded with the [String.byteInputStream] default charset, which is UTF-8.
             *
             * @return A stream over [body].
             */
            override fun getInputStream() = body.byteInputStream()

            /**
             * Returns [body] the same way as [getInputStream], including when [status] is 2xx.
             *
             * @return A stream over [body].
             */
            override fun getErrorStream() = body.byteInputStream()

            /**
             * Serves the stub Retry-After value, or the superclass header.
             *
             * When [name] equals `Retry-After`, ignoring case, the result is [retryAfter].
             * Every other name, including null, is passed to [HttpURLConnection.getHeaderField].
             *
             * @param name Header name supplied by the caller, or null.
             * @return [retryAfter], or the superclass result.
             */
            override fun getHeaderField(name: String?): String? {
                if (name.equals("Retry-After", ignoreCase = true)) {
                    return retryAfter
                }
                return super.getHeaderField(name)
            }
        }
    }
}
