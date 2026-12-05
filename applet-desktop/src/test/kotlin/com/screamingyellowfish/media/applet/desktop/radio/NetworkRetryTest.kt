/**
 * Direct tests of [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry].
 *
 * Purpose: check which exception types report as retryable, and that a large Retry-After is capped.
 *
 * Role: calls [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.shouldRetry],
 * [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.waitMs], and
 * [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.delayMs] with constructed exceptions.
 * No clock is slept and no socket is opened.
 *
 * Collaborators: [com.screamingyellowfish.media.applet.desktop.radio.HttpStatusException],
 * [java.net.UnknownHostException], [java.net.SocketTimeoutException],
 * [java.util.concurrent.CancellationException], and [java.net.MalformedURLException].
 *
 * Threading: assertions run on the JUnit thread. The object under test has no mutable fields.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/**
 * Retry-type and delay cases. The default constructor has no setup.
 */
class NetworkRetryTest {
    /**
     * [NetworkRetry.shouldRetry] is true for these constructed failures.
     *
     * The instances are [UnknownHostException] with message `dns`, [SocketTimeoutException] with
     * message `timeout`, [HttpStatusException] 429 with retry-after 500, [HttpStatusException] 503,
     * [HttpStatusException] 404, and [HttpStatusException] 400. The method name cites 429 and 5xx.
     * The body also asserts 404 and 400.
     */
    @Test
    fun retriesTransientFailuresAnd429And5xx() {
        assertTrue(NetworkRetry.shouldRetry(UnknownHostException("dns")))
        assertTrue(NetworkRetry.shouldRetry(SocketTimeoutException("timeout")))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(429, 500)))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(503)))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(404)))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(400)))
    }

    /**
     * [NetworkRetry.shouldRetry] is false for [CancellationException] with message `stop` and for
     * [java.net.MalformedURLException] with message `bad`.
     */
    @Test
    fun doesNotRetryCancellationOrAMalformedAddress() {
        assertFalse(NetworkRetry.shouldRetry(CancellationException("stop")))
        assertFalse(NetworkRetry.shouldRetry(java.net.MalformedURLException("bad")))
    }

    /**
     * [NetworkRetry.waitMs] caps a 10_000 millisecond Retry-After at [NetworkRetry.MaxDelayMs].
     *
     * The error is [HttpStatusException] status 429 with `retryAfterMs` 10_000 and attempt index 0.
     * Also asserts [NetworkRetry.delayMs] of 0 is 150 and of 1 is 400.
     */
    @Test
    fun retryAfterIsCapped() {
        val wait = NetworkRetry.waitMs(HttpStatusException(429, 10_000L), 0)
        assertEquals(NetworkRetry.MaxDelayMs, wait)
        assertEquals(150L, NetworkRetry.delayMs(0))
        assertEquals(400L, NetworkRetry.delayMs(1))
    }
}
