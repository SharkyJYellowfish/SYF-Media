/**
 * Loopback checks for [IcyTrackWatch].
 *
 * The tests own a [java.net.ServerSocket] on an ephemeral port and a daemon
 * acceptor thread. [IcyTrackWatch] runs on its own `station-icy` thread. The
 * test thread calls [IcyTrackWatch.start] and [IcyTrackWatch.stop] and waits on
 * latches. Nothing here starts libvlc. Time bounds are wall-clock waits in
 * [java.util.concurrent.CountDownLatch.await], plus one 200 ms sleep so the
 * reader can block before [IcyTrackWatch.stop].
 */
package com.screamingyellowfish.media.applet.desktop.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * ICY reader behavior against a local socket, not a radio server.
 *
 * Each test builds the metadata body with [icyBody] or holds the socket open
 * after the headers with [holdAfterHeaders].
 */
class IcyTrackWatchTest {
    /**
     * [IcyTrackWatch.stop] returns while the reader is blocked in the response body.
     *
     * The fixture accepts one connection, writes `icy-metaint: 16`, and then blocks
     * in a read so the watch stays inside the audio-byte skip. After the accept
     * latch and a 200 ms pause, [IcyTrackWatch.stop] is timed. The callback list
     * stays empty because no metadata block is sent.
     *
     * Asserts the accept happens within 3 seconds, stop finishes in under 500 ms,
     * and no generation was delivered.
     *
     * @throws AssertionError When the accept latch times out, stop takes 500 ms or more, or a title was delivered.
     * @throws InterruptedException When the test thread is interrupted during [Thread.sleep] or [Thread.join].
     */
    @Test
    fun cancellationReturnsWhileTheReaderIsBlocked() {
        val titles = mutableListOf<Long>()
        val watch = IcyTrackWatch { generation, _, _ ->
            synchronized(titles) { titles += generation }
        }
        val server = ServerSocket(0)
        val accepted = CountDownLatch(1)
        val thread = Thread {
            val socket = server.accept()
            accepted.countDown()
            socket.use { holdAfterHeaders(it) }
        }
        thread.isDaemon = true
        thread.start()
        try {
            watch.start("http://127.0.0.1:${server.localPort}/held", 1L)
            assertTrue(accepted.await(3, TimeUnit.SECONDS))
            Thread.sleep(200)
            val started = System.nanoTime()
            watch.stop()
            val elapsedMs = (System.nanoTime() - started) / 1_000_000L
            assertTrue("stop waited ${elapsedMs}ms", elapsedMs < 500)
            synchronized(titles) { assertTrue(titles.isEmpty()) }
        } finally {
            server.close()
            thread.join(2_000)
        }
    }

    /**
     * A throwable from the title callback does not prevent a later [IcyTrackWatch.start].
     *
     * The first server sends a StreamTitle of `First` for generation 1. The callback
     * counts down and throws [Error]. The test waits up to 3 seconds for that, then
     * stops the watch. A second server sends `A - B` for generation 2. The test waits
     * up to 3 seconds for that callback.
     *
     * Asserts the stored pair is generation 2 and `A - B`. Generation 1 is not stored.
     *
     * @throws AssertionError When either latch times out or the stored title is not generation 2.
     * @throws InterruptedException When a latch wait is interrupted.
     */
    @Test
    fun readerFailureThenCancellationStillDeliversTheNextTitle() {
        val received = AtomicReference<Pair<Long, String>?>(null)
        val failed = CountDownLatch(1)
        val arrived = CountDownLatch(1)
        val watch = IcyTrackWatch { generation, text, _ ->
            if (generation == 1L) {
                failed.countDown()
                throw Error("metadata failed")
            }
            received.set(generation to text)
            arrived.countDown()
        }
        serve(icyBody("First")) { port ->
            watch.start("http://127.0.0.1:$port/first", 1L)
            assertTrue(failed.await(3, TimeUnit.SECONDS))
            watch.stop()
        }
        serve(icyBody("A - B")) { port ->
            watch.start("http://127.0.0.1:$port/next", 2L)
            assertTrue(arrived.await(3, TimeUnit.SECONDS))
        }
        assertEquals(2L to "A - B", received.get())
        watch.stop()
    }

    /**
     * StreamUrl from the same metadata block is forwarded with that block's StreamTitle.
     *
     * [icyBody] writes both fields into one length-prefixed block. Generation 4 is
     * started against the loopback server. The test waits up to 3 seconds for one callback.
     *
     * Asserts generation, title `Ada Vega - Glass Hour`, and artwork
     * `https://covers.example/glass.png` arrive together. This test does not check
     * whether that URL is later accepted as album art.
     *
     * @throws AssertionError When the callback does not arrive or the triple differs.
     * @throws InterruptedException When the latch wait is interrupted.
     */
    @Test
    fun streamUrlArrivesWithTheTitleThatSuppliedIt() {
        val received = AtomicReference<Triple<Long, String, String>?>(null)
        val arrived = CountDownLatch(1)
        val watch = IcyTrackWatch { generation, text, artwork ->
            received.set(Triple(generation, text, artwork))
            arrived.countDown()
        }
        serve(icyBody("Ada Vega - Glass Hour", "https://covers.example/glass.png")) { port ->
            watch.start("http://127.0.0.1:$port/cover", 4L)
            assertTrue(arrived.await(3, TimeUnit.SECONDS))
        }
        assertEquals(Triple(4L, "Ada Vega - Glass Hour", "https://covers.example/glass.png"), received.get())
        watch.stop()
    }
}

/**
 * Accept one connection, write [body], and run [block] with the ephemeral port.
 *
 * The acceptor is a daemon. [block] runs on the test thread. The socket and
 * thread are closed in `finally`. [thread.join] waits up to 2 seconds and does
 * not fail the test when the acceptor is still blocked.
 *
 * @param body HTTP body, including the ICY length byte and metadata. The response sets `icy-metaint: 16` and `Content-Length`.
 * @param block Test body. Receives the local port. May call [IcyTrackWatch.start].
 * @throws Exception Exceptions from [block] propagate. The socket is still closed.
 */
private fun serve(body: ByteArray, block: (Int) -> Unit) {
    val server = ServerSocket(0)
    val thread = Thread {
        val socket = server.accept()
        socket.use { writeBody(it, body) }
    }
    thread.isDaemon = true
    thread.start()
    try {
        block(server.localPort)
    } finally {
        server.close()
        thread.join(2_000)
    }
}

/**
 * Write ICY headers and then block so the reader stays inside the stream.
 *
 * Sets a 2 second socket timeout while reading the HTTP request, writes
 * `HTTP/1.1 200` with `icy-metaint: 16`, clears the timeout, and reads one
 * byte. That last read is what [IcyTrackWatch.stop] is expected to unblock.
 * Exceptions from either read are ignored.
 *
 * @param socket Accepted client socket. Closed by the caller.
 * @throws java.io.IOException When the header write fails. Read failures are caught.
 */
private fun holdAfterHeaders(socket: Socket) {
    socket.soTimeout = 2_000
    val request = ByteArray(2048)
    try {
        socket.getInputStream().read(request)
    } catch (_: Exception) {
    }
    val output = socket.getOutputStream()
    output.write("HTTP/1.1 200 OK\r\nicy-metaint: 16\r\nConnection: close\r\n\r\n".toByteArray())
    output.flush()
    socket.soTimeout = 0
    try {
        socket.getInputStream().read()
    } catch (_: Exception) {
    }
}

/**
 * Read the request, then write a 200 response whose body is [body].
 *
 * The header uses `icy-metaint: 16` and `Content-Length` equal to [body]'s size.
 * The request read uses a 2 second timeout and ignores exceptions, so a client
 * that sends nothing still gets the body.
 *
 * @param socket Accepted client socket.
 * @param body Bytes written after the header. Built by [icyBody] in these tests.
 * @throws java.io.IOException When the response write fails. The request read is caught.
 */
private fun writeBody(socket: Socket, body: ByteArray) {
    socket.soTimeout = 2_000
    val request = ByteArray(2048)
    try {
        socket.getInputStream().read(request)
    } catch (_: Exception) {
    }
    val output = socket.getOutputStream()
    val header = "HTTP/1.1 200 OK\r\nicy-metaint: 16\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
    output.write(header.toByteArray())
    output.write(body)
    output.flush()
}

/**
 * One ICY interval of 16 audio bytes, a length byte, and a padded metadata block.
 *
 * The metadata text is `StreamTitle='[title]';` plus `StreamUrl='[streamUrl]';`
 * when [streamUrl] is non-empty. It is padded with NUL to a multiple of 16 bytes
 * and encoded as UTF-8. The length byte is that padded size divided by 16.
 * The 16 leading zero bytes are the audio interval the watch discards.
 *
 * @param title Value placed in StreamTitle. Not escaped. A quote inside [title] would end the field early in [icyStreamTitle][com.screamingyellowfish.media.applet.desktop.icyStreamTitle].
 * @param streamUrl Value placed in StreamUrl. Empty omits the field. Defaults to empty.
 * @return The bytes [writeBody] sends as the HTTP body.
 */
private fun icyBody(title: String, streamUrl: String = ""): ByteArray {
    val field = buildString {
        append("StreamTitle='$title';")
        if (streamUrl.isNotEmpty()) {
            append("StreamUrl='$streamUrl';")
        }
    }
    val padded = field.padEnd(((field.length + 15) / 16) * 16, '\u0000')
    val meta = padded.toByteArray(Charsets.UTF_8)
    return ByteArray(16) + byteArrayOf((meta.size / 16).toByte()) + meta
}
