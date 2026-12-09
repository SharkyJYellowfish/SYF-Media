/**
 * JVM process the WPF host launches. This object reads stdin, writes protocol
 * lines, and owns [Engine], [StationPlayback], and the embedded frame.
 * The host creates the parent HWND. This process creates the child frame and
 * attaches it. Closing stdin releases playback, disposes the frame, and exits.
 */
package com.screamingyellowfish.media.applet.desktop

import com.screamingyellowfish.media.applet.desktop.playback.StationPlayback
import com.screamingyellowfish.media.applet.desktop.playback.VlcAudioSession
import com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.desktop.ProtocolResponse
import com.screamingyellowfish.media.engine.desktop.decodeProtocolRequest
import com.screamingyellowfish.media.engine.desktop.encodeProtocolResponse
import com.screamingyellowfish.media.engine.desktop.executeEngineRequest
import com.screamingyellowfish.media.engine.desktop.invalidProtocolResponse
import kotlinx.serialization.SerializationException
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import javax.swing.SwingUtilities
import kotlin.system.exitProcess

/**
 * One JVM for engine-core and the Compose applet. Stdin stays on this thread
 * so the process cannot exit with code 0 while a daemon watcher is the only work.
 * Stdout is JSON protocol plus the HWND handshake line.
 */
internal object DesktopRuntime {
    /** Process-wide engine. Navigation commands from stdin run on the protocol thread. */
    val engine = Engine()

    /**
     * One audio-only player for this process. [run] schedules native preparation
     * on its worker before a station is selected. Selection reuses that session.
     * Back, country browsing, and hiding the surface do not start a stream.
     * Stdin closing releases it, which is the process shutdown path.
     */
    val playback = StationPlayback(sessions = { VlcAudioSession() })

    /**
     * Directory loader created on first use. Its worker threads fetch pages;
     * [StationLoader]'s UI callback is posted to Swing. Not created until a country load starts.
     */
    val stationLoader by lazy {
        StationLoader(
            catalog = engine.stationCatalog,
            directory = RadioBrowserDirectory(trace = { name, extra -> DesktopTrace.event(name, extra) }),
            trace = { name, extra -> DesktopTrace.event(name, extra) },
            onUi = { runnable -> SwingUtilities.invokeLater(runnable) },
        )
    }

    /**
     * Blocks the main thread on stdin until the host closes it, then releases
     * playback and the embedded frame and exits with code 0. Blank lines are ignored.
     * Each non-blank line is one JSON request. The response is written after
     * [handle] returns, under `synchronized(System.out)`. An embed's ready line
     * is printed on the EDT inside [EmbeddedHost.ensureEmbedded] before
     * [invokeUi] returns, so it is already flushed before this response is written.
     * [requestHide] uses the same lock and can still be written between that
     * ready line and this response. Software rendering is forced before AWT starts because Direct3D does not paint
     * a foreign child window. UI scale is pinned to 1 so the host's pixel size matches.
     */
    fun run() {
        System.setOut(PrintStream(System.out, true, StandardCharsets.UTF_8))
        System.setErr(PrintStream(System.err, true, StandardCharsets.UTF_8))
        System.setProperty("sun.java2d.uiScale", "1")
        System.setProperty("sun.awt.noerasebackground", "true")
        System.setProperty("skiko.renderApi", "SOFTWARE")
        traceStartup("runtime properties set")
        DesktopTrace.progress("runtime-configured")

        val reader = System.`in`.bufferedReader(StandardCharsets.UTF_8)
        traceStartup("protocol listening")
        System.err.println("applet-desktop: listening")
        System.err.flush()
        StartupWarmup.start()
        StartupProfiler.startIfEnabled()
        // Returns on this thread immediately. The playback worker constructs the
        // one libvlc session. Listening, embed, and directory loads do not wait.
        playback.prepare()

        // The protocol thread is this one. UI work inside a command is handed to the EDT.
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isBlank()) {
                continue
            }
            val response = handle(line)
            synchronized(System.out) {
                println(encodeProtocolResponse(response))
                System.out.flush()
            }
        }

        traceStartup("stdin closed; shutting down")
        playback.release()
        EmbeddedHost.shutdown()
        exitProcess(0)
    }

    /** Asks the WPF host to run the existing hide-surface path. */
    fun requestHide() {
        synchronized(System.out) {
            println("applet-desktop: request-hide")
            System.out.flush()
        }
    }

    /**
     * Decodes [line] and runs it. Embed, hide, and show are local. Every other
     * command goes to the shared engine. A malformed line returns an invalid-request
     * response and does not throw to the read loop.
     *
     * @param line One JSON object, without the trailing newline.
     * @return The response to write. Never null.
     */
    private fun handle(line: String): ProtocolResponse {
        val request = try {
            decodeProtocolRequest(line)
        } catch (ex: SerializationException) {
            DesktopTrace.exception("invalid request", ex)
            return invalidProtocolResponse(ex)
        } catch (ex: IllegalArgumentException) {
            DesktopTrace.exception("invalid request", ex)
            return invalidProtocolResponse(ex)
        }

        return when (request.command) {
            "embed" -> embed(request.id, request.argument)
            "hide-surface" -> {
                traceStartup("hide-surface requested")
                invokeUi { EmbeddedHost.hide() }
                ProtocolResponse(id = request.id, success = true, message = "")
            }
            "show-surface" -> {
                traceStartup("show-surface requested")
                invokeUi { EmbeddedHost.show() }
                ProtocolResponse(id = request.id, success = true, message = "")
            }
            else -> executeEngineRequest(engine, request)
        }
    }

    /**
     * Parents the Compose frame under the HWND in [argument]. The argument is a
     * decimal pointer. A non-numeric argument fails without touching AWT.
     * [invokeUi] runs [EmbeddedHost.ensureEmbedded] on the EDT and this thread
     * waits until that call returns, including its ready line. The JSON response
     * is not written here. [run] writes it after this method returns.
     * [Exception] from the EDT work is caught and returned as a failed response.
     * [Error] is not caught.
     *
     * @param id Request id to echo.
     * @param argument Parent HWND in decimal, as sent by the WPF host.
     * @return Success with the child HWND, or a failure message with no throw.
     */
    private fun embed(id: String, argument: String): ProtocolResponse {
        val parentHwnd = argument.toLongOrNull()
            ?: return ProtocolResponse(id = id, success = false, message = "embed argument is not an HWND.")
        traceStartup("embed requested") { "parent=$parentHwnd" }
        return try {
            val child = invokeUi { EmbeddedHost.ensureEmbedded(parentHwnd) }
            ProtocolResponse(id = id, success = true, message = "child=$child")
        } catch (ex: Exception) {
            DesktopTrace.exception("embed failed", ex)
            ProtocolResponse(id = id, success = false, message = ex.message ?: "embed failed")
        }
    }

    /**
     * Runs [block] on the Swing EDT and returns its result. If this thread is
     * already the EDT, [block] runs inline. Otherwise the caller waits.
     * A throwable from [block] is rethrown on the caller after the EDT returns.
     * A null result is returned as null; the unchecked cast is only for the generic.
     *
     * @param block UI-thread work. Must not wait for the protocol thread.
     * @return Whatever [block] returned, including null for a nullable [T].
     */
    private fun <T> invokeUi(block: () -> T): T {
        if (SwingUtilities.isEventDispatchThread()) {
            return block()
        }
        var result: T? = null
        var error: Throwable? = null
        SwingUtilities.invokeAndWait {
            try {
                result = block()
            } catch (ex: Throwable) {
                error = ex
            }
        }
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }
}
