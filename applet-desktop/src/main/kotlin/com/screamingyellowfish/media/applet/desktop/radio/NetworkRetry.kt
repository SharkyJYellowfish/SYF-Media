package com.screamingyellowfish.media.applet.desktop.radio

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/**
 * One bounded attempt budget for discovery and station HTTP. Failover and
 * retries share these three attempts so nested DNS×host loops cannot multiply.
 */
internal object NetworkRetry {
    const val MaxAttempts = 3
    const val MaxDelayMs = 2_000L

    fun delayMs(attemptIndex: Int): Long {
        return when (attemptIndex) {
            0 -> 150L
            else -> 400L
        }
    }

    fun shouldRetry(error: Exception): Boolean {
        if (error is CancellationException || error is InterruptedException) {
            return false
        }
        if (error is HttpStatusException) {
            return error.status == 429 || error.status in 500..599
        }
        if (error is java.io.FileNotFoundException || error is java.net.MalformedURLException) {
            return false
        }
        return error is UnknownHostException ||
            error is ConnectException ||
            error is SocketTimeoutException ||
            error is IOException
    }

    fun waitMs(error: Exception, attemptIndex: Int): Long {
        val retryAfter = (error as? HttpStatusException)?.retryAfterMs
        val fallback = delayMs(attemptIndex)
        return minOf(retryAfter ?: fallback, MaxDelayMs)
    }
}

internal class HttpStatusException(
    val status: Int,
    val retryAfterMs: Long? = null,
) : IOException("HTTP $status")
