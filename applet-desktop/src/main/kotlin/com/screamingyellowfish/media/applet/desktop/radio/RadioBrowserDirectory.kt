/**
 * Radio Browser country-page client for the desktop applet.
 *
 * Purpose: turn a country code, offset, and limit into one HTTPS GET against
 * `/json/stations/bycountrycodeexact/{code}` and a parsed [com.screamingyellowfish.media.engine.StationFetchResult].
 *
 * Role: the production [com.screamingyellowfish.media.engine.StationDirectory]. [StationLoader]
 * calls [prepareFreshAttempt] before a recovered load and [fetchPage] once per catalog batch.
 * [DesktopRuntime][com.screamingyellowfish.media.applet.desktop.DesktopRuntime] constructs it
 * with a [com.screamingyellowfish.media.applet.desktop.DesktopTrace] logger. Tests construct it
 * with [discover], [open], and [sleeper] doubles.
 *
 * Collaborators: [RadioBrowserDiscovery.lookupSrvNames] and [RadioBrowserDiscovery.bootstrapHosts]
 * for host names, [NetworkRetry] for the five-attempt budget and the delay, [RadioBrowserJson]
 * for the body, and [HttpStatusException] for a non-2xx status.
 *
 * Threading: [fetchPage] blocks the caller through connect, read, and [sleeper]. Host lists are
 * read and replaced under [lock]; [discovered] and [working] are also `@Volatile`. [selectHost]
 * holds [lock] across [discover], including a live SRV lookup. [fetchPage] does not hold [lock]
 * across the HTTP call, so a cancelled fetch and a newer fetch can overlap. The constructor calls
 * [releaseNegativeDnsCache] on the constructing thread.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.applet.desktop.directoryTraceLevel
import com.screamingyellowfish.media.engine.StationDirectory
import com.screamingyellowfish.media.engine.StationFetchResult
import java.io.IOException
import java.net.HttpURLConnection
import java.security.Security
import java.net.URI
import java.net.UnknownHostException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException

/**
 * Radio Browser HTTP client. Implements [StationDirectory] for one process-local host cache.
 *
 * [discovered] stores only a non-empty list returned by [discover]. [working] stores hosts that
 * completed a parsed 2xx response, which can include [RadioBrowserDiscovery.RoundRobinHost] after
 * that host answers. The round-robin name is not written into [discovered]. [invalidateOnFailure]
 * removes a host only for [UnknownHostException] and [java.net.ConnectException]. SRV lookup, not
 * PTR, supplies the names [discover] returns. Those names and the HTTP calls share one
 * [NetworkRetry.MaxAttempts] loop (five attempts).
 *
 * @param trace Event name and detail. Invoked on the thread inside [fetchPage], [prepareFreshAttempt],
 * or [selectHost]. A throw from a trace that sits inside [fetchPage]'s attempt `try` is caught and
 * passed through [NetworkRetry.shouldRetry]. Other traces propagate to the caller.
 * @param discover Host lookup used when both caches are empty. The default is [RadioBrowserDiscovery.lookupSrvNames].
 * @param open Opens the request URI. The default is [URI.toURL] then [java.net.URL.openConnection], cast to [HttpURLConnection].
 * @param sleeper Delay between retryable attempts. The default is [Thread.sleep]. A throw leaves the attempt loop immediately.
 */
internal class RadioBrowserDirectory(
    /**
     * Trace sink. The first string is the event name and the second is the detail.
     * Nothing in this class reads a return value.
     */
    private val trace: (String, String) -> Unit,
    /**
     * SRV-style lookup. Called from [selectHost] while [lock] is held, and only when [discovered]
     * and [working] are both empty. Any [Exception] is logged and treated as no names.
     */
    private val discover: () -> List<String> = { RadioBrowserDiscovery.lookupSrvNames() },
    /**
     * Connection factory. Called from [get] on the [fetchPage] caller, outside [lock].
     * The directory sets timeouts, method, headers, and redirects on the returned connection.
     */
    private val open: (URI) -> HttpURLConnection = { uri -> uri.toURL().openConnection() as HttpURLConnection },
    /**
     * Wait used after a retryable failure. Receives the milliseconds from [NetworkRetry.waitMs].
     * The default blocks the caller via [Thread.sleep].
     */
    private val sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
) : StationDirectory {
    /**
     * Forwards [name] to [trace]. [detail] runs only when [directoryTraceLevel] is positive,
     * or when [name] is the terminal directory failure.
     */
    private inline fun traced(name: String, detail: () -> String) {
        if (directoryTraceLevel <= 0 && name != "directory terminal failure") {
            return
        }
        trace(name, detail())
    }

    // The JDK negative-answer cache is process-wide. Clear it before the first lookup.
    init {
        releaseNegativeDnsCache()
    }

    /** Monitor for replacing [discovered] and [working], and for the whole [selectHost] body. */
    private val lock = Any()

    /**
     * Last non-empty [discover] result for this instance, in lookup order.
     * Empty at construction, after [prepareFreshAttempt], and when [invalidateOnFailure] removes the last name.
     * Replaced as a whole; the list is not mutated in place. Visible without [lock] via `@Volatile`.
     */
    @Volatile
    private var discovered: List<String> = emptyList()

    /**
     * Hosts that completed [RadioBrowserJson.parse] on a 2xx body, first success first, duplicates omitted
     * by case-sensitive [List.distinct]. Empty at construction and after [prepareFreshAttempt].
     * Not updated on failure. `@Volatile`, and replaced only under [lock].
     */
    @Volatile
    private var working: List<String> = emptyList()

    /**
     * Drops this instance's host lists and clears the JVM negative DNS cache.
     * Does not open a socket. The next [fetchPage] resolves again.
     * Traces `directory failure state reset` with `hostsCleared` true when either list was non-empty,
     * and `cacheCleared` from [releaseNegativeDnsCache].
     */
    override fun prepareFreshAttempt() {
        // Retry and country recovery both come through here. Forget hosts and negative DNS answers first.
        val cleared = releaseNegativeDnsCache()
        synchronized(lock) {
            val hadHosts = discovered.isNotEmpty() || working.isNotEmpty()
            discovered = emptyList()
            working = emptyList()
            traced("directory failure state reset") {
                "hostsCleared=$hadHosts negativeDnsTtl=0 cacheCleared=$cleared"
            }
        }
    }

    /**
     * GETs one country page, using at most [NetworkRetry.MaxAttempts] connection attempts.
     *
     * Attempt `n` (zero-based) calls [selectHost]. When the host string changes between attempts,
     * the event `directory failover` is traced. [get] loads the body and [RadioBrowserJson.parse]
     * reads it. A parsed 2xx result is cached with [rememberWorking] and returned. [CancellationException]
     * is rethrown with no cache update and no further attempt. Any other [Exception] is traced,
     * passed to [invalidateOnFailure], and rethrown when [NetworkRetry.shouldRetry] is false or this
     * is the last attempt. Otherwise the caller sleeps [NetworkRetry.waitMs] via [sleeper] and the
     * loop continues. If the loop exits without a return or a throw, the last caught exception is
     * thrown, or [IOException] with message `Station directory request failed.` when none was stored.
     *
     * @param countryCode Copied into the path after [URLEncoder.encode] with UTF-8. Not validated.
     * @param offset Query parameter `offset`. Not validated.
     * @param limit Query parameter `limit`. Not validated.
     * @param cancelled Polled before the loop, at the start of each attempt, after [open] returns,
     * and after the body is read. A true result throws [CancellationException] with message
     * `Station directory request cancelled.`
     * @return Page whose server is the host that returned the parsed 2xx body.
     * @throws CancellationException when [cancelled] returns true, or when [get] converts [InterruptedException].
     * @throws HttpStatusException when a non-2xx status is not followed by another attempt.
     * @throws IllegalArgumentException when a 2xx body fails [RadioBrowserJson.parse]. That type is not retryable.
     * @throws IOException when a retryable I/O failure is on the last attempt, when a non-retryable
     * I/O failure is thrown, or when the loop exits with no stored exception.
     */
    override fun fetchPage(
        countryCode: String,
        offset: Int,
        limit: Int,
        cancelled: () -> Boolean,
    ): StationFetchResult {
        traced("directory request start") { "country=$countryCode offset=$offset limit=$limit" }
        if (cancelled()) {
            traced("directory cancelled") { "country=$countryCode offset=$offset" }
            throw CancellationException("Station directory request cancelled.")
        }
        var lastError: Exception? = null
        var previousHost: String? = null
        // Five attempts total (NetworkRetry.MaxAttempts): the first try plus four retries.
        // Discovery misses are not a second budget. Attempt n uses known[n % known.size].
        // UnknownHostException and ConnectException drop that host before the next pick.
        // Other retryable errors keep the host and only advance the attempt index.
        for (attempt in 0 until NetworkRetry.MaxAttempts) {
            if (cancelled()) {
                throw CancellationException("Station directory request cancelled.")
            }
            val selected = selectHost(attempt)
            if (previousHost != null && previousHost != selected.host) {
                traced("directory failover") {
                    "from=$previousHost to=${selected.host} source=${selected.source} attempt=${attempt + 1}"
                }
            }
            previousHost = selected.host
            val started = System.nanoTime()
            try {
                traced("directory attempt") {
                    "attempt=${attempt + 1}/${NetworkRetry.MaxAttempts} host=${selected.host} source=${selected.source} country=$countryCode offset=$offset limit=$limit"
                }
                val body = get(selected.host, countryCode, offset, limit, cancelled)
                val parsed = RadioBrowserJson.parse(body)
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                rememberWorking(selected.host)
                traced("directory result") {
                    "country=$countryCode host=${selected.host} attempt=${attempt + 1} raw=${parsed.rawCount} unique=${parsed.stations.size} durationMs=$durationMs"
                }
                return StationFetchResult(server = selected.host, stations = parsed.stations, rawCount = parsed.rawCount)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                lastError = ex
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                val retry = NetworkRetry.shouldRetry(ex) && attempt + 1 < NetworkRetry.MaxAttempts
                traced("directory failed") {
                    "host=${selected.host} source=${selected.source} country=$countryCode attempt=${attempt + 1} durationMs=$durationMs retry=$retry ${safe(ex)}"
                }
                invalidateOnFailure(selected.host, ex)
                if (!retry) {
                    throw ex
                }
                val wait = NetworkRetry.waitMs(ex, attempt)
                traced("directory retry") { "reason=${ex::class.simpleName} delayMs=$wait negativeDnsTtl=0" }
                sleeper(wait)
            }
        }
        throw lastError ?: IOException("Station directory request failed.")
    }

    /**
     * Chooses the host for this zero-based attempt while holding [lock].
     *
     * List preference: non-empty [discovered], else non-empty [working], else [discover].
     * A non-empty lookup is stored in [discovered]. An empty list or any thrown [Exception]
     * is not stored; [RadioBrowserDiscovery.bootstrapHosts] is used for this attempt only.
     * The host is `known[attempt % known.size]`. The source label is chosen after that update:
     * `discovered` when [discovered] is non-empty, else `http-success` when [working] is non-empty,
     * else `bootstrap`.
     *
     * @param attempt Zero-based index from the [fetchPage] loop. It is not range-checked here.
     * @return The host passed to [get] and the source label included in the trace.
     */
    private fun selectHost(attempt: Int): SelectedHost {
        synchronized(lock) {
            // Preference: cached SRV names, then hosts that already returned a parsed 2xx body,
            // then one live lookup. Empty or thrown lookup is not cached; the round-robin name is the candidate.
            val known = when {
                discovered.isNotEmpty() -> {
                    traced("directory app-cache hit") {
                        "kind=discovered count=${discovered.size} hosts=${discovered.joinToString()}"
                    }
                    discovered
                }
                working.isNotEmpty() -> {
                    traced("directory app-cache hit") {
                        "kind=http-success count=${working.size} hosts=${working.joinToString()}"
                    }
                    working
                }
                else -> {
                    traced("directory app-cache miss") { "kind=discovered srv=${RadioBrowserDiscovery.SrvName}" }
                    val started = System.nanoTime()
                    val found = try {
                        discover()
                    } catch (ex: Exception) {
                        traced("directory resolver failed") {
                            "source=srv ${safe(ex)} durationMs=${(System.nanoTime() - started) / 1_000_000L}"
                        }
                        emptyList()
                    }
                    val durationMs = (System.nanoTime() - started) / 1_000_000L
                    if (found.isNotEmpty()) {
                        discovered = found
                        traced("directory resolver result") {
                            "source=srv count=${found.size} hosts=${found.joinToString()} durationMs=$durationMs cached=true"
                        }
                        found
                    } else {
                        traced("directory resolver result") {
                            "source=srv count=0 durationMs=$durationMs cached=false bootstrap=${RadioBrowserDiscovery.RoundRobinHost}"
                        }
                        RadioBrowserDiscovery.bootstrapHosts()
                    }
                }
            }
            val host = known[attempt % known.size]
            val source = when {
                discovered.isNotEmpty() -> "discovered"
                working.isNotEmpty() -> "http-success"
                else -> "bootstrap"
            }
            traced("directory server select") { "host=$host source=$source attempt=${attempt + 1}" }
            return SelectedHost(host, source)
        }
    }

    /**
     * Records [host] in [working] if that exact string is not already present.
     * Comparison is case-sensitive. Does not change [discovered]. Traces `directory working host cached`
     * only when the host is added.
     *
     * @param host Authority that just produced a parsed 2xx body. No scheme.
     */
    private fun rememberWorking(host: String) {
        synchronized(lock) {
            if (working.contains(host)) {
                return
            }
            working = (working + host).distinct()
            traced("directory working host cached") { "kind=http-success host=$host" }
        }
    }

    /**
     * Removes [host] from [discovered] and [working] when [error] is [UnknownHostException]
     * or [java.net.ConnectException]. Comparison is case-insensitive. Any other type returns
     * without changing the lists or tracing. A removal traces `directory app-cache invalidate`.
     *
     * @param host Authority of the failed attempt.
     * @param error Exception caught for that attempt. Only its type is inspected.
     */
    private fun invalidateOnFailure(host: String, error: Exception) {
        if (error !is UnknownHostException && error !is java.net.ConnectException) {
            return
        }
        synchronized(lock) {
            val beforeDiscovered = discovered
            val beforeWorking = working
            discovered = discovered.filterNot { it.equals(host, ignoreCase = true) }
            working = working.filterNot { it.equals(host, ignoreCase = true) }
            if (beforeDiscovered != discovered || beforeWorking != working) {
                traced("directory app-cache invalidate") {
                    "host=$host reason=${error::class.simpleName} discovered=${discovered.size} working=${working.size}"
                }
            }
        }
    }

    /**
     * Performs one HTTPS GET and returns the body.
     *
     * The URI is `https://{host}/json/stations/bycountrycodeexact/{code}?hidebroken=true&order=name&offset={offset}&limit={limit}`,
     * with [countryCode] encoded by [URLEncoder] in UTF-8. The connection uses [ConnectTimeoutMs],
     * [ReadTimeoutMs], method GET, [UserAgent], `Accept: application/json`, and redirect following.
     * Status 200 through 299 returns the input-stream text, or an empty string when that stream is null.
     * After the body is read, a true [cancelled] throws [CancellationException] before the status is
     * turned into an exception. Any other status then throws [HttpStatusException] using [retryAfterMs]
     * on the `Retry-After` header. [InterruptedException] restores the interrupt flag and throws
     * [CancellationException]. [HttpURLConnection.disconnect] runs in `finally`.
     *
     * @param host Authority only. It is interpolated into the URI with no extra escaping.
     * @param countryCode Path segment, form-encoded in UTF-8.
     * @param offset Value of the `offset` query parameter.
     * @param limit Value of the `limit` query parameter.
     * @param cancelled Checked after headers are set and again after the body is read.
     * @return Decoded UTF-8 body, or empty when the selected stream is null.
     * @throws CancellationException when [cancelled] is true or the thread is interrupted during this call.
     * @throws HttpStatusException when [HttpURLConnection.responseCode] is outside 200..299.
     * @throws IOException when connect or stream access throws it.
     */
    private fun get(
        host: String,
        countryCode: String,
        offset: Int,
        limit: Int,
        cancelled: () -> Boolean,
    ): String {
        val encoded = URLEncoder.encode(countryCode, StandardCharsets.UTF_8)
        val uri = URI(
            "https://$host/json/stations/bycountrycodeexact/$encoded" +
                "?hidebroken=true&order=name&offset=$offset&limit=$limit",
        )
        val connection = open(uri)
        connection.connectTimeout = ConnectTimeoutMs
        connection.readTimeout = ReadTimeoutMs
        connection.requestMethod = "GET"
        connection.setRequestProperty("User-Agent", UserAgent)
        connection.setRequestProperty("Accept", "application/json")
        connection.instanceFollowRedirects = true
        try {
            if (cancelled()) {
                throw CancellationException("Station directory request cancelled.")
            }
            connection.connect()
            val status = connection.responseCode
            val stream = if (status in 200..299) connection.inputStream else connection.errorStream
            val body = stream?.bufferedReader(StandardCharsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (cancelled()) {
                throw CancellationException("Station directory request cancelled.")
            }
            if (status !in 200..299) {
                throw HttpStatusException(status, retryAfterMs(connection.getHeaderField("Retry-After")))
            }
            return body
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Station directory request cancelled.")
        } finally {
            connection.disconnect()
        }
    }

    /**
     * Sets the security property `networkaddress.cache.negative.ttl` to `0`, then tries to
     * clear `java.net.InetAddress.negativeCache`.
     *
     * Reflection looks for a static field named `negativeCache`, then for a field on that
     * instance whose type is a [MutableMap], and calls [MutableMap.clear]. A missing field,
     * a null cache, a non-mutable map, or any thrown exception makes this return false.
     * The security property is still set in those cases.
     *
     * @return True only when the reflected map was cleared.
     */
    private fun releaseNegativeDnsCache(): Boolean {
        Security.setProperty("networkaddress.cache.negative.ttl", "0")
        return runCatching {
            val address = Class.forName("java.net.InetAddress")
            val cacheField = address.declaredFields.firstOrNull { it.name == "negativeCache" } ?: return false
            cacheField.isAccessible = true
            val cache = cacheField.get(null) ?: return false
            val mapField = cache.javaClass.declaredFields.firstOrNull { java.util.Map::class.java.isAssignableFrom(it.type) }
                ?: return false
            mapField.isAccessible = true
            val map = mapField.get(cache) as? MutableMap<*, *> ?: return false
            map.clear()
            true
        }.getOrDefault(false)
    }

    /** User-Agent, socket timeouts, Retry-After parsing, and trace redaction for this client. */
    companion object {
        /** Value of the `User-Agent` header on every GET this class opens. */
        const val UserAgent = "SYF-Media-Desktop/1.0"

        /** [HttpURLConnection.connectTimeout] in milliseconds. */
        private const val ConnectTimeoutMs = 8_000

        /** [HttpURLConnection.readTimeout] in milliseconds. */
        private const val ReadTimeoutMs = 15_000

        /**
         * Formats [ex] for a trace detail.
         *
         * The result is the simple class name, or `Exception` when that name is null, then `: `,
         * then [Exception.message] or an empty string. Each case-insensitive `http://` or `https://`
         * run of non-whitespace is replaced with `[url]`. Each remaining `?` plus non-whitespace is
         * replaced with `?[redacted]`. URL replacement runs before the query replacement.
         *
         * @param ex Exception whose type and message are written. The stack trace is not included.
         * @return The single-line redacted form.
         */
        fun safe(ex: Exception): String {
            val type = ex::class.simpleName ?: "Exception"
            val message = (ex.message ?: "")
                .replace(UrlPattern, "[url]")
                .replace(QueryPattern, "?[redacted]")
            return "$type: $message"
        }

        /**
         * Converts a delta-seconds `Retry-After` header into milliseconds.
         *
         * @param header Raw header value, or null when the header is absent.
         * @return [header] trimmed, parsed as a base-10 long, coerced to at least 0, then multiplied
         * by 1000. Null when [header] is null, blank, or not a long. HTTP-date text therefore returns null.
         */
        internal fun retryAfterMs(header: String?): Long? {
            if (header.isNullOrBlank()) {
                return null
            }
            val seconds = header.trim().toLongOrNull() ?: return null
            return seconds.coerceAtLeast(0L) * 1_000L
        }

        /** Case-insensitive match of `http://` or `https://` through the following non-whitespace. Used by [safe]. */
        private val UrlPattern = Regex("https?://\\S+", RegexOption.IGNORE_CASE)

        /** Match of `?` through the following non-whitespace. Applied by [safe] after [UrlPattern]. */
        private val QueryPattern = Regex("\\?\\S+")
    }

    /**
     * Host chosen for one attempt and the label [fetchPage] traces as its source.
     *
     * @property host Authority passed to [get]. No scheme and no path.
     * @property source `discovered`, `http-success`, or `bootstrap`, as assigned by [selectHost].
     */
    private data class SelectedHost(val host: String, val source: String)
}
