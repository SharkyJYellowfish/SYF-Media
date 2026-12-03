package com.screamingyellowfish.media.applet.desktop.playback

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class IcyTrackWatchTest {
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
