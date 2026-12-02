package com.screamingyellowfish.media.applet.desktop

import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * Loads one station logo off the UI thread. A newer request drops an older
 * result. A failed or missing image delivers null and does not throw.
 */
internal class StationArtwork<T>(
    private val fetch: (String) -> ByteArray?,
    private val decode: (ByteArray) -> T?,
    private val onUi: (Runnable) -> Unit,
    private val worker: Executor,
) {
    private val newest = AtomicLong()

    fun load(url: String, onResult: (T?) -> Unit) {
        val token = newest.incrementAndGet()
        val address = url.trim()
    if (address.isEmpty()) {
        DesktopTrace.event("playback logo", "result=missing")
        deliver(token, null, onResult)
        return
    }
        worker.execute {
            val decoded = try {
                fetch(address)?.let { bytes -> decode(bytes) }
            } catch (ex: Exception) {
                DesktopTrace.event("playback logo", "result=io error=${ex.javaClass.simpleName}")
                null
            }
            deliver(token, decoded, onResult)
        }
    }

    fun cancel() {
        newest.incrementAndGet()
    }

    private fun deliver(token: Long, value: T?, onResult: (T?) -> Unit) {
        onUi {
            if (token == newest.get()) {
                onResult(value)
            }
        }
    }
}

internal fun fetchStationLogo(url: String): ByteArray? {
    val address = url.trim()
    val scheme = address.substringBefore(':', missingDelimiterValue = "").lowercase()
    if (scheme != "http" && scheme != "https") {
        DesktopTrace.event("playback logo", "result=rejected-scheme")
        return null
    }
    val connection = URI(address).toURL().openConnection() as? HttpURLConnection ?: return null
    connection.setRequestProperty("User-Agent", "SYF-Media-Desktop/1.0")
    connection.connectTimeout = 4_000
    connection.readTimeout = 4_000
    connection.instanceFollowRedirects = true
    return try {
        val status = connection.responseCode
        if (status !in 200..299) {
            DesktopTrace.event("playback logo", "result=http status=$status")
            return null
        }
        val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
        if (type == "image/svg+xml" || type.startsWith("text/")) {
            DesktopTrace.event("playback logo", "result=unsupported-type type=$type")
            return null
        }
        connection.inputStream.use { input ->
            val buffer = ByteArrayOutputStream()
            val chunk = ByteArray(8_192)
            var total = 0
            while (true) {
                val read = input.read(chunk)
                if (read < 0) {
                    break
                }
                total += read
                if (total > MAX_LOGO_BYTES) {
                    DesktopTrace.event("playback logo", "result=too-large")
                    return null
                }
                buffer.write(chunk, 0, read)
            }
            if (total == 0) {
                DesktopTrace.event("playback logo", "result=empty")
                return null
            }
            buffer.toByteArray()
        }
    } catch (ex: Exception) {
        DesktopTrace.event("playback logo", "result=io error=${ex.javaClass.simpleName}")
        null
    } finally {
        connection.disconnect()
    }
}

private const val MAX_LOGO_BYTES = 1_048_576

internal val stationArtworkExecutor: Executor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "station-artwork").apply { isDaemon = true }
}
