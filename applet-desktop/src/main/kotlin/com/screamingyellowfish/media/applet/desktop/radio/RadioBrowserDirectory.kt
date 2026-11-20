package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.engine.StationDirectory
import com.screamingyellowfish.media.engine.StationFetchResult
import com.screamingyellowfish.media.engine.StationPageSize
import java.io.IOException
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.URI
import java.net.URLEncoder
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.CancellationException

/**
 * Radio Browser HTTP client. Servers come from DNS of all.api.radio-browser.info
 * plus reverse lookup, then HTTPS failover. JSON mapping stays in [RadioBrowserJson].
 */
internal class RadioBrowserDirectory(
    private val trace: (String, String) -> Unit,
    private val discover: (() -> List<String>)? = null,
    private val open: (URI) -> HttpURLConnection = { uri -> uri.toURL().openConnection() as HttpURLConnection },
) : StationDirectory {
    @Volatile
    private var servers: List<String> = emptyList()

    override fun fetchPage(
        countryCode: String,
        offset: Int,
        limit: Int,
        cancelled: () -> Boolean,
    ): StationFetchResult {
        val page = offset / StationPageSize + 1
        trace("directory request start", "country=$countryCode page=$page offset=$offset")
        if (cancelled()) {
            trace("directory cancelled", "country=$countryCode page=$page")
            throw CancellationException("Station directory request cancelled.")
        }
        val hosts = hosts()
        if (hosts.isEmpty()) {
            throw IOException("No Radio Browser servers were discovered.")
        }
        var lastError: Exception? = null
        for (host in hosts) {
            if (cancelled()) {
                trace("directory cancelled", "country=$countryCode page=$page")
                throw CancellationException("Station directory request cancelled.")
            }
            val started = System.nanoTime()
            try {
                trace("directory server", "host=$host country=$countryCode page=$page")
                val body = get(host, countryCode, offset, limit, cancelled)
                val parsed = RadioBrowserJson.parse(body)
                val durationMs = (System.nanoTime() - started) / 1_000_000L
                trace(
                    "directory result",
                    "country=$countryCode page=$page count=${parsed.stations.size} durationMs=$durationMs",
                )
                return StationFetchResult(server = host, stations = parsed.stations, rawCount = parsed.rawCount)
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: Exception) {
                lastError = ex
                trace("directory failed", "host=$host country=$countryCode page=$page ${safe(ex)}")
            }
        }
        throw lastError ?: IOException("Station directory request failed.")
    }

    private fun hosts(): List<String> {
        val cached = servers
        if (cached.isNotEmpty()) {
            trace("directory dns cache", "count=${cached.size} hosts=${cached.joinToString()}")
            return cached
        }
        val found = discover?.invoke() ?: lookupServers()
        if (found.isNotEmpty()) {
            servers = found
        }
        return found
    }

    private fun lookupServers(): List<String> {
        val started = System.nanoTime()
        trace("directory dns start", "host=${RadioBrowserDiscovery.RoundRobinHost}")
        val addresses = lookupAddresses()
        trace(
            "directory dns addresses",
            "count=${addresses.size} ips=${addresses.joinToString { it.hostAddress }}",
        )
        val rows = addresses.map { address ->
            val ip = address.hostAddress
            val hostName = address.hostName
            val canonical = try {
                address.canonicalHostName
            } catch (ex: Exception) {
                trace("directory dns reverse failed", "ip=$ip ${safe(ex)}")
                ip
            }
            val keep = RadioBrowserDiscovery.hostnameFor(ip, hostName, canonical)
            trace(
                "directory dns reverse",
                "ip=$ip hostName=$hostName canonical=$canonical keep=${keep ?: "none"}",
            )
            RadioBrowserDiscovery.AddressNames(ip, hostName, canonical)
        }
        val names = RadioBrowserDiscovery.hostnamesFrom(rows)
        if (names.singleOrNull() == RadioBrowserDiscovery.RoundRobinHost &&
            rows.none { !RadioBrowserDiscovery.looksLikeAddress(it.canonicalHostName) }
        ) {
            trace(
                "directory dns fallback",
                "using ${RadioBrowserDiscovery.RoundRobinHost} because reverse lookup produced no hostnames",
            )
        }
        val durationMs = (System.nanoTime() - started) / 1_000_000L
        trace("directory dns result", "count=${names.size} hosts=${names.joinToString()} durationMs=$durationMs")
        return names.shuffled()
    }

    private fun lookupAddresses(): Array<InetAddress> {
        var last: UnknownHostException? = null
        repeat(RadioBrowserDiscovery.DnsAttempts) { attempt ->
            try {
                return InetAddress.getAllByName(RadioBrowserDiscovery.RoundRobinHost)
            } catch (ex: UnknownHostException) {
                last = ex
                trace(
                    "directory dns lookup failed",
                    "attempt=${attempt + 1}/${RadioBrowserDiscovery.DnsAttempts} ${safe(ex)}",
                )
                if (attempt + 1 < RadioBrowserDiscovery.DnsAttempts) {
                    Thread.sleep(RadioBrowserDiscovery.DnsRetryWaitMs)
                }
            }
        }
        throw last ?: UnknownHostException(RadioBrowserDiscovery.RoundRobinHost)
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
                throw IOException("HTTP $status")
            }
            return body
        } catch (ex: InterruptedException) {
            Thread.currentThread().interrupt()
            throw CancellationException("Station directory request cancelled.")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        const val UserAgent = "SYF-Media-Desktop/1.0"
        private const val ConnectTimeoutMs = 8_000
        private const val ReadTimeoutMs = 15_000

        fun safe(ex: Exception): String {
            val type = ex::class.simpleName ?: "Exception"
            val message = (ex.message ?: "").replace(UrlPattern, "[url]")
            return "$type: $message"
        }

        private val UrlPattern = Regex("https?://\\S+", RegexOption.IGNORE_CASE)
    }
}
