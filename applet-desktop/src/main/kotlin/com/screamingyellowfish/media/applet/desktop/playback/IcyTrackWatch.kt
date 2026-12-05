/**
 * Side-channel reader for ICY StreamTitle metadata.
 *
 * [VlcAudioSession] owns one watch for the life of the session and is the only
 * production caller. Playback of audio stays on the libvlc player. This type
 * opens its own HTTP connection because VLC's HTTPS access negotiates HTTP/2
 * and does not deliver the interleaved ICY title blocks.
 *
 * [start] runs on the playback worker, from [VlcAudioSession.play]. [stop] runs
 * from [VlcAudioSession.stop] and [VlcAudioSession.release]. The attempt-bound
 * path calls [VlcAudioSession.stop] on `station-playback-stop`, so [stop] runs
 * there too. The read loop runs on a daemon thread named `station-icy`. [stop]
 * closes the socket on a second daemon thread named `station-icy-stop` so a
 * stuck read does not hold the caller. [onTrack] runs on the reader thread.
 * [lock] guards [generation], [connection], and [lastText] only.
 */
package com.screamingyellowfish.media.applet.desktop.playback

import com.screamingyellowfish.media.applet.desktop.DesktopTrace
import com.screamingyellowfish.media.applet.desktop.icyStreamTitle
import com.screamingyellowfish.media.applet.desktop.icyStreamUrl
import com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URI

/**
 * Reads ICY StreamTitle on its own HTTP/1.1 connection. VLC's HTTPS access
 * negotiates HTTP/2 and does not deliver those interleaved titles. Playback
 * itself stays on the player thread. This watch can be closed from another
 * thread.
 *
 * The constructor does not open a connection. [start] is the first network call.
 * A title is delivered only through [onTrack]. This class does not decide whether
 * the StreamUrl field is album art; it forwards the raw field.
 *
 * @param onTrack Called on the reader thread when a new title block is accepted. [generation] is the value passed to [start]. [text] is the StreamTitle. [artworkUrl] is the StreamUrl field, or empty when that field is absent. The callback is not told about blocks that fail [icyStreamTitle].
 */
internal class IcyTrackWatch(
    /**
     * Consumer of an accepted title.
     *
     * Invoked on `station-icy` after the generation check and the duplicate check.
     * A throwable from this callback is caught by [read] and treated as a failed
     * attempt, so it can schedule another connection while attempts remain.
     */
    private val onTrack: (generation: Long, text: String, artworkUrl: String) -> Unit,
) {
    /** Guards [generation], [connection], and [lastText]. Not held across socket reads. */
    private val lock = Any()

    /**
     * The connection the current reader may be blocked in.
     *
     * Null when no attempt has stored one, or after that attempt clears it.
     * [stop] takes the reference and disconnects it outside this class's read loop.
     */
    private var connection: HttpURLConnection? = null

    /**
     * Generation token of the active [start], or 0 after [stop].
     *
     * Reader loops compare the token they were started with against this field.
     * A mismatch means a newer [start] or a [stop] has superseded them.
     */
    private var generation = 0L

    /**
     * Last delivered `title + newline + streamUrl` for the active generation.
     *
     * Cleared by [stop]. A block with the same signature is not delivered again.
     * The check is per watch, not per connection attempt.
     */
    private var lastText = ""

    /**
     * Begin reading [url] for [generation].
     *
     * Calls [stop] first, so a previous reader observes generation 0 and its
     * socket is disconnected off the caller thread. A non-http(s) scheme returns
     * after that stop and does not start a thread. Otherwise the generation is
     * published under [lock] and a daemon reader is started. The method does not
     * wait for headers or for [onTrack]. URI parsing and the connection happen on
     * the reader thread. [Thread.start] can still fail on this caller; an
     * [OutOfMemoryError] from it is an [Error].
     *
     * @param url Stream address. Trimmed before the scheme check and the read.
     * @param generation Attempt identity from [VlcAudioSession]. Stored until the next [start] or [stop].
     */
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

    /**
     * Supersede the current read and disconnect its socket off the caller thread.
     *
     * Sets [generation] to 0 and clears [lastText] under [lock], then drops the
     * stored connection. If there was no connection, it returns. Otherwise a
     * daemon thread calls [HttpURLConnection.disconnect]. That call is what
     * unblocks a reader stuck in [InputStream.read]. The disconnect thread swallows
     * [Exception]. The reader thread is not joined. Starting that thread can still
     * fail on this caller. [VlcAudioSession.stop] calls this on the playback worker
     * and on `station-playback-stop`.
     */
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

    /**
     * Open [url] and parse ICY metadata blocks until the generation changes or attempts run out.
     *
     * Runs on `station-icy`. Up to [NetworkRetry.MaxAttempts] connections are tried.
     * Each attempt requests `Icy-MetaData: 1` with user agent `SYF-Media-Desktop/1.0`,
     * an 8 second connect timeout, an 8 second read timeout, and redirects enabled.
     * The connection is stored under [lock] only if [generation] is still current;
     * otherwise it is disconnected and the method returns.
     *
     * A missing or non-positive `icy-metaint` header ends the read without a retry.
     * After that many audio bytes, one length byte is the following metadata size
     * divided by 16. A zero length is an empty block and is skipped. The metadata
     * bytes are decoded as UTF-8. [icyStreamTitle] must return a title or the block
     * is ignored. [icyStreamUrl] is forwarded as-is, or empty when absent. This
     * method does not check that the StreamUrl is http(s) or that it differs from
     * the station artwork. The title and StreamUrl are delivered once per distinct
     * pair while this generation is current.
     *
     * The open itself catches [Exception] only. The read and [onTrack] sit in a
     * [Throwable] catch, so an [Error] from the callback is retried the same way as
     * an [java.io.IOException]. That is wider than [NetworkRetry.shouldRetry]. The
     * attempt budget numbers come from [NetworkRetry]; which failures retry is local.
     *
     * @param url Trimmed stream address.
     * @param generation Generation captured by [start]. Compared with [IcyTrackWatch.generation] throughout.
     * @throws InterruptedException Caught inside [retryIcy] when the sleep is interrupted. [Exception] from opening the URL and [Throwable] from the read or [onTrack] are caught in this method. An [Error] from opening the URL is not caught here.
     */
    private fun read(url: String, generation: Long) {
        var reason = "open"
        for (attempt in 0 until NetworkRetry.MaxAttempts) {
            if (!still(generation)) {
                return
            }
            DesktopTrace.event("playback icy", "attempt=${attempt + 1}/${NetworkRetry.MaxAttempts}")
            val open = try {
                URI(url).toURL().openConnection() as? HttpURLConnection
            } catch (ex: Exception) {
                reason = ex.javaClass.simpleName
                null
            }
            if (open == null) {
                if (!retryIcy(attempt, generation, reason)) {
                    return
                }
                continue
            }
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
                    DesktopTrace.event(
                        "playback icy",
                        "result=no-metaint attempt=${attempt + 1}/${NetworkRetry.MaxAttempts}",
                    )
                    return
                }
                val input = open.inputStream
                while (still(generation)) {
                    if (!discard(input, interval, generation)) {
                        DesktopTrace.event("playback icy", "result=closed attempt=${attempt + 1}/${NetworkRetry.MaxAttempts}")
                        return
                    }
                    val length = input.read()
                    if (length < 0 || !still(generation)) {
                        DesktopTrace.event("playback icy", "result=closed attempt=${attempt + 1}/${NetworkRetry.MaxAttempts}")
                        return
                    }
                    val size = length * 16
                    if (size == 0) {
                        continue
                    }
                    val bytes = ByteArray(size)
                    if (!readFully(input, bytes, generation)) {
                        DesktopTrace.event("playback icy", "result=closed attempt=${attempt + 1}/${NetworkRetry.MaxAttempts}")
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
                return
            } catch (ex: Throwable) {
                reason = ex.javaClass.simpleName
                if (!retryIcy(attempt, generation, reason)) {
                    return
                }
            } finally {
                try {
                    open.disconnect()
                } catch (_: Exception) {
                }
                synchronized(lock) {
                    if (connection === open) {
                        connection = null
                    }
                }
            }
        }
    }

    /**
     * Sleep before another connection when [generation] is still current and attempts remain.
     *
     * The last attempt logs `result=failed` and returns false. An earlier failure
     * logs `result=retry` and sleeps [NetworkRetry.delayMs] for this [attempt] index.
     * An interrupt restores the interrupt flag and returns false without further attempts.
     * After the sleep, [still] is checked again.
     *
     * @param attempt Zero-based index of the attempt that just failed.
     * @param generation Reader generation. Stops the retry when [stop] or a newer [start] has changed it.
     * @param reason Exception simple name, or `open` when the connection could not be created.
     * @return True when the caller should open again. False when the watch should stop.
     * @throws InterruptedException Caught. The interrupt flag is set again and false is returned.
     */
    private fun retryIcy(attempt: Int, generation: Long, reason: String): Boolean {
        if (!still(generation)) {
            return false
        }
        if (attempt + 1 >= NetworkRetry.MaxAttempts) {
            DesktopTrace.event(
                "playback icy",
                "result=failed attempts=${NetworkRetry.MaxAttempts} reason=$reason",
            )
            return false
        }
        DesktopTrace.event(
            "playback icy",
            "result=retry attempt=${attempt + 1}/${NetworkRetry.MaxAttempts} reason=$reason",
        )
        try {
            Thread.sleep(NetworkRetry.delayMs(attempt))
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return still(generation)
    }

    /**
     * Whether [generation] is still the one [start] published.
     *
     * @param generation Token captured by the reader or by [retryIcy].
     * @return True when it equals [IcyTrackWatch.generation] under [lock].
     */
    private fun still(generation: Long): Boolean {
        return synchronized(lock) { this.generation == generation }
    }

    /**
     * Skip [count] audio bytes that sit between ICY metadata blocks.
     *
     * Reads in chunks of at most 8192 bytes. Returns false on EOF or when
     * [still] fails, including between chunks. Does not parse the audio.
     *
     * @param input Response body.
     * @param count `icy-metaint` byte count, or the remainder of it.
     * @param generation Reader generation checked between reads.
     * @return True when [count] bytes were skipped. False on EOF or a superseded generation.
     * @throws java.io.IOException Propagates to [read], which treats it as a failed attempt.
     */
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

    /**
     * Fill [bytes] from [input], or stop when the generation is superseded.
     *
     * @param input Response body, positioned at the start of a metadata block.
     * @param bytes Buffer whose size is the length byte times 16.
     * @param generation Reader generation checked between reads.
     * @return True when every byte was read. False on EOF or a superseded generation.
     * @throws java.io.IOException Propagates to [read], which treats it as a failed attempt.
     */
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
