package com.screamingyellowfish.media.applet.desktop.radio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

class NetworkRetryTest {
    @Test
    fun retriesTransientFailuresAnd429And5xx() {
        assertTrue(NetworkRetry.shouldRetry(UnknownHostException("dns")))
        assertTrue(NetworkRetry.shouldRetry(SocketTimeoutException("timeout")))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(429, 500)))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(503)))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(404)))
        assertTrue(NetworkRetry.shouldRetry(HttpStatusException(400)))
    }

    @Test
    fun doesNotRetryCancellationOrAMalformedAddress() {
        assertFalse(NetworkRetry.shouldRetry(CancellationException("stop")))
        assertFalse(NetworkRetry.shouldRetry(java.net.MalformedURLException("bad")))
    }

    @Test
    fun retryAfterIsCapped() {
        val wait = NetworkRetry.waitMs(HttpStatusException(429, 10_000L), 0)
        assertEquals(NetworkRetry.MaxDelayMs, wait)
        assertEquals(150L, NetworkRetry.delayMs(0))
        assertEquals(400L, NetworkRetry.delayMs(1))
    }
}
