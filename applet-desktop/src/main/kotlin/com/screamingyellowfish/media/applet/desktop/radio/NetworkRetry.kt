/**
 * Shared attempt budget for one Radio Browser page fetch.
 *
 * Purpose: decide whether [RadioBrowserDirectory] tries again, and how long it waits.
 *
 * Role: [RadioBrowserDirectory.fetchPage] loops `0 until` [MaxAttempts], calls [shouldRetry]
 * on a caught [Exception], and sleeps [waitMs]. [HttpStatusException] is the non-2xx type
 * thrown by [RadioBrowserDirectory.get]. Discovery does not have a separate budget; the
 * directory calls it from inside that same loop.
 *
 * Collaborators: [RadioBrowserDirectory] is the production caller. Tests call the functions directly.
 *
 * Threading: no fields are mutable. The functions use only their arguments. [HttpStatusException]
 * stores [HttpStatusException.status] and [HttpStatusException.retryAfterMs] and does not change them.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.CancellationException

/**
 * Retry predicates and delays for one directory operation.
 *
 * [MaxAttempts] is five: the first try plus four retries. [shouldRetry] is false for
 * [CancellationException], [InterruptedException], and [java.net.MalformedURLException].
 * It is true for every [HttpStatusException], and for [UnknownHostException], [ConnectException],
 * [SocketTimeoutException], and any other [IOException].
 *
 * @constructor Stateless. The constants are compile-time values.
 */
internal object NetworkRetry {
    /** Attempt count used by [RadioBrowserDirectory.fetchPage]: indexes 0 through 4. */
    const val MaxAttempts = 5

    /** Upper bound, in milliseconds, applied by [waitMs] to both Retry-After and [delayMs]. */
    const val MaxDelayMs = 2_000L

    /**
     * Fallback delay for [attemptIndex] when the error has no Retry-After milliseconds.
     *
     * @param attemptIndex Zero-based index of the attempt that just failed. `0` returns 150.
     * Every other value, including values above 1 and negative values, returns 400.
     * @return 150 or 400 milliseconds. This function does not apply [MaxDelayMs].
     */
    fun delayMs(attemptIndex: Int): Long {
        return when (attemptIndex) {
            0 -> 150L
            else -> 400L
        }
    }

    /**
     * Whether [RadioBrowserDirectory] may start another attempt after [error].
     *
     * [CancellationException] and [InterruptedException] return false. [HttpStatusException]
     * returns true for every status. [java.net.MalformedURLException] returns false.
     * [UnknownHostException], [ConnectException], [SocketTimeoutException], and any other
     * [IOException] return true. Any remaining [Exception] returns false.
     *
     * @param error Failure from the attempt. Its type is tested in the order above.
     * @return True when this type is in the retryable set.
     */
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

    /**
     * Milliseconds to sleep before the next attempt.
     *
     * When [error] is an [HttpStatusException] whose [HttpStatusException.retryAfterMs] is non-null,
     * that value is the candidate. Otherwise the candidate is [delayMs] of [attemptIndex].
     * The returned value is the candidate capped by [MaxDelayMs]. A stored 0 stays 0.
     *
     * @param error Failure from the attempt. Only [HttpStatusException.retryAfterMs] is read.
     * @param attemptIndex Passed to [delayMs] when no Retry-After milliseconds are stored.
     * @return A non-negative wait no greater than [MaxDelayMs], assuming the inputs are non-negative.
     */
    fun waitMs(error: Exception, attemptIndex: Int): Long {
        val retryAfter = (error as? HttpStatusException)?.retryAfterMs
        val fallback = delayMs(attemptIndex)
        return minOf(retryAfter ?: fallback, MaxDelayMs)
    }
}

/**
 * Non-2xx response from [RadioBrowserDirectory.get].
 *
 * The [IOException] message is `HTTP ` plus [status]. [NetworkRetry.shouldRetry] returns true
 * for every instance. [NetworkRetry.waitMs] reads [retryAfterMs].
 *
 * @param status Status code stored as given. It is also interpolated into the exception message.
 * @param retryAfterMs Milliseconds already parsed by the caller, or null when the header was absent
 * or not a delta-seconds value. This constructor does not parse header text.
 */
internal class HttpStatusException(
    /** HTTP status code passed by [RadioBrowserDirectory.get]. Also embedded in the exception message. */
    val status: Int,
    /**
     * Retry-After in milliseconds, or null when the caller had no delta-seconds value.
     * [NetworkRetry.waitMs] uses this instead of [NetworkRetry.delayMs] when it is non-null.
     */
    val retryAfterMs: Long? = null,
) : IOException("HTTP $status")
