package com.screamingyellowfish.media.applet.desktop.radio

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
 * Radio Browser HTTP client. Application discovery cache stores SRV hostnames
 * or HTTP-proven working hosts only. The configured round-robin name is never
 * written as successful discovery. Failures invalidate that host. SRV lookup
 * (not PTR) supplies alternate TLS names for failover inside one five-attempt budget.
 */
internal class RadioBrowserDirectory(
    private val trace: (String, String) -> Unit,
    private val discover: () -> List<String> = { RadioBrowserDiscovery.lookupSrvNames() },
    private val open: (URI) -> HttpURLConnection = { uri -> uri.toURL().openConnection() as HttpURLConnection },
    private val sleeper: (Long) -> Unit = { ms -> Thread.sleep(ms) },
) : StationDirectory {
    init {
        releaseNegativeDnsCache()
    }

    private val lock = Any()
    @Volatile
    private var discovered: List<String> = emptyList()
    @Volatile
    private var working: List<String> = emptyList()

    override fun prepareFreshAttempt() {
        val cleared = releaseNegativeDnsCache()
        synchronized(lock) {
            val hadHosts = discovered.isNotEmpty() || working.isNotEmpty()
            discovered = emptyList()
            working = emptyList()
            trace(
                "directory failure state reset",
                "hostsCleared=$hadHosts negativeDnsTtl=0 cacheCleared=$cleared",
            )
        }
    }

    override fun fetchPage(
        countryCode: String,
        offset: Int,
        limit: Int,
        cancelled: () -> Boolean,
    ): StationFetchResult {
        trace(
            "directory request start",
            "country=$countryCode offset=$offset limit=$limit",
        )
        if (cancelled()) {
            trace("directory cancelled", "country=$countryCode offset=$offset")
            throw CancellationException("Station directory request cancelled.")
        }
        var lastError: Exception? = null
        var previousHost: String? = null
        for (attempt in 0 until NetworkRetry.MaxAttempts) {
            if (cancelled()) {
                throw CancellationException("Station directory request cancelled.")
            }
            val selected = selectHost(attempt)
            if (previousHost != null && previousHost != selected.host) {
                trace(
                    "directory failover",
                    "from=$previousHost to=${selected.host} source=${selected.source} attempt=${attempt + 1}",
                )
            }
            previousHost = selected.host
            val started = System.nanoTime()
            try {
                trace(
                    "directory attempt",
                    "attempt=${attempt + 1}/${NetworkRetry.MaxAttempts} host=${selected.host} source=${selected.source} country=$countryCode offset=$offset limit=$limit",
                )
                val body = get(selected.host, countryCode, offset, limit, cancelled)
                val parsed = RadioBrowserJson.parse(body)
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                rememberWorking(selected.host)
                trace(
                    "directory result",
                    "country=$countryCode host=${selected.host} attempt=${attempt + 1} raw=${parsed.rawCount} unique=${parsed.stations.size} durationMs=$durationMs",
                )
                return StationFetchResult(server = selected.host, stations = parsed.stations, rawCount = parsed.rawCount)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                lastError = ex
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                val retry = NetworkRetry.shouldRetry(ex) && attempt + 1 < NetworkRetry.MaxAttempts
                trace(
                    "directory failed",
                    "host=${selected.host} source=${selected.source} country=$countryCode attempt=${attempt + 1} durationMs=$durationMs retry=$retry ${safe(ex)}",
                )
                invalidateOnFailure(selected.host, ex)
                if (!retry) {
                    throw ex
                }
                val wait = NetworkRetry.waitMs(ex, attempt)
                trace(
                    "directory retry",
                    "reason=${ex::class.simpleName} delayMs=$wait negativeDnsTtl=0",
                )
                sleeper(wait)
            }
        }
        throw lastError ?: IOException("Station directory request failed.")
    }

    private fun selectHost(attempt: Int): SelectedHost {
        synchronized(lock) {
            val known = when {
                discovered.isNotEmpty() -> {
                    trace(
                        "directory app-cache hit",
                        "kind=discovered count=${discovered.size} hosts=${discovered.joinToString()}",
                    )
                    discovered
                }
                working.isNotEmpty() -> {
                    trace(
                        "directory app-cache hit",
                        "kind=http-success count=${working.size} hosts=${working.joinToString()}",
                    )
                    working
                }
                else -> {
                    trace("directory app-cache miss", "kind=discovered srv=${RadioBrowserDiscovery.SrvName}")
                    val started = System.nanoTime()
                    val found = try {
                        discover()
                    } catch (ex: Exception) {
                        trace(
                            "directory resolver failed",
                            "source=srv ${safe(ex)} durationMs=${(System.nanoTime() - started) / 1_000_000L}",
                        )
                        emptyList()
                    }
                    val durationMs = (System.nanoTime() - started) / 1_000_000L
                    if (found.isNotEmpty()) {
                        discovered = found
                        trace(
                            "directory resolver result",
                            "source=srv count=${found.size} hosts=${found.joinToString()} durationMs=$durationMs cached=true",
                        )
                        found
                    } else {
                        trace(
                            "directory resolver result",
                            "source=srv count=0 durationMs=$durationMs cached=false bootstrap=${RadioBrowserDiscovery.RoundRobinHost}",
                        )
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
            trace("directory server select", "host=$host source=$source attempt=${attempt + 1}")
            return SelectedHost(host, source)
        }
    }

    private fun rememberWorking(host: String) {
        synchronized(lock) {
            if (working.contains(host)) {
                return
            }
            working = (working + host).distinct()
            trace("directory working host cached", "kind=http-success host=$host")
        }
    }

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
                trace(
                    "directory app-cache invalidate",
                    "host=$host reason=${error::class.simpleName} discovered=${discovered.size} working=${working.size}",
                )
            }
        }
    }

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
     * Failed lookups must not stay cached for the rest of the process.
     * The security property is read once by the JDK, so also clear the
     * negative cache when that field is still reachable.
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

    companion object {
        const val UserAgent = "SYF-Media-Desktop/1.0"
        private const val ConnectTimeoutMs = 8_000
        private const val ReadTimeoutMs = 15_000

        fun safe(ex: Exception): String {
            val type = ex::class.simpleName ?: "Exception"
            val message = (ex.message ?: "")
                .replace(UrlPattern, "[url]")
                .replace(QueryPattern, "?[redacted]")
            return "$type: $message"
        }

        internal fun retryAfterMs(header: String?): Long? {
            if (header.isNullOrBlank()) {
                return null
            }
            val seconds = header.trim().toLongOrNull() ?: return null
            return seconds.coerceAtLeast(0L) * 1_000L
        }

        private val UrlPattern = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
        private val QueryPattern = Regex("\\?\\S+")
    }

    private data class SelectedHost(val host: String, val source: String)
}
