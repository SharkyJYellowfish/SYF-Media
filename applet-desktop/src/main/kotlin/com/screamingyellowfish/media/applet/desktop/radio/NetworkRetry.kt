package com.screamingyellowfish.media.applet.desktop.radio

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/**
 * One bounded attempt budget for a network operation: the first request plus
 * four retries. Discovery and the station HTTP call share that budget so a
 * DNS failure cannot multiply into a second set of host attempts.
 */
internal object NetworkRetry {
    const val MaxAttempts = 5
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
            return true
        }
        if (error is java.net.MalformedURLException) {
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
