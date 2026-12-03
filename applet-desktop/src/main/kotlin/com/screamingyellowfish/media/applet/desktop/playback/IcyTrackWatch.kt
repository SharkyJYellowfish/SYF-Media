package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.DesktopTrace
import com.screamingyellowfish.media.applet.desktop.icyStreamTitle
import com.screamingyellowfish.media.applet.desktop.icyStreamUrl
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

/**
 * Reads ICY StreamTitle on its own HTTP/1.1 connection. VLC's HTTPS access
 * negotiates HTTP/2 and does not deliver those interleaved titles. Playback
 * itself stays on the player thread. This watch can be closed from another
 * thread.
 */
internal class IcyTrackWatch(
    private val onTrack: (generation: Long, text: String, artworkUrl: String) -> Unit,
) {
    private val lock = Any()
    private var connection: HttpURLConnection? = null
    private var generation = 0L
    private var lastText = ""

    fun start(url: String, generation: Long) {
        stop()
        val scheme = url.trim().substringBefore(':', missingDelimiterValue = "").lowercase()
        if (scheme != "http" && scheme != "https") {
            return
        }
        synchronized(lock) { this.generation = generation }
        Thread({ read(url.trim(), generation) }, "station-icy").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        val open = synchronized(lock) {
            generation = 0L
            lastText = ""
            val current = connection
            connection = null
            current
        }
        if (open == null) {
            return
        }
        // disconnect() unblocks a read, but it must not run on the playback
        // worker. A stuck socket would hold the next selection behind it.
        Thread({
            try {
                open.disconnect()
            } catch (_: Exception) {
            }
        }, "station-icy-stop").apply {
            isDaemon = true
            start()
        }
    }

    private fun read(url: String, generation: Long) {
        val open = URI(url).toURL().openConnection() as? HttpURLConnection ?: return
        open.setRequestProperty("User-Agent", "SYF-Media-Desktop/1.0")
        open.setRequestProperty("Icy-MetaData", "1")
        open.connectTimeout = 8_000
        open.readTimeout = 8_000
        open.instanceFollowRedirects = true
        val accepted = synchronized(lock) {
            if (this.generation != generation) {
                false
            } else {
                connection = open
                true
            }
        }
        if (!accepted) {
            open.disconnect()
            return
        }
        try {
            val interval = open.getHeaderField("icy-metaint")?.toIntOrNull()
            if (interval == null || interval <= 0) {
                DesktopTrace.event("playback icy", "result=no-metaint")
                return
            }
            val input = open.inputStream
            while (still(generation)) {
                if (!discard(input, interval, generation)) {
                    return
                }
                val length = input.read()
                if (length < 0 || !still(generation)) {
                    return
                }
                val size = length * 16
                if (size == 0) {
                    continue
                }
                val bytes = ByteArray(size)
                if (!readFully(input, bytes, generation)) {
                    return
                }
                val block = bytes.toString(Charsets.UTF_8)
                val title = icyStreamTitle(block) ?: continue
                val artwork = icyStreamUrl(block).orEmpty()
                val signature = title + "\n" + artwork
                val changed = synchronized(lock) {
                    if (this.generation != generation || signature == lastText) {
                        false
                    } else {
                        lastText = signature
                        true
                    }
                }
                if (changed) {
                    DesktopTrace.event(
                        "playback icy",
                        "result=updated artwork=${if (artwork.isBlank()) 0 else 1}",
                    )
                    onTrack(generation, title, artwork)
                }
            }
        } catch (ex: Throwable) {
            if (still(generation)) {
                DesktopTrace.event("playback icy", "result=io error=${ex.javaClass.simpleName}")
            }
        } finally {
            try {
                open.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    private fun still(generation: Long): Boolean {
        return synchronized(lock) { this.generation == generation }
    }

    private fun discard(input: InputStream, count: Int, generation: Long): Boolean {
        var left = count
        val chunk = ByteArray(8_192)
        while (left > 0) {
            if (!still(generation)) {
                return false
            }
            val read = input.read(chunk, 0, minOf(chunk.size, left))
            if (read < 0) {
                return false
            }
            left -= read
        }
        return true
    }

    private fun readFully(input: InputStream, bytes: ByteArray, generation: Long): Boolean {
        var offset = 0
        while (offset < bytes.size) {
            if (!still(generation)) {
                return false
            }
            val read = input.read(bytes, offset, bytes.size - offset)
            if (read < 0) {
                return false
            }
            offset += read
        }
        return true
    }
}
