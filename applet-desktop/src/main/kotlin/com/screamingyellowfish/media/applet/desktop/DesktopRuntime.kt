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
    val engine = Engine()

    /**
     * One audio-only player for this process. Station selection starts it.
     * Back, country browsing, and hiding the surface do not. Stdin closing
     * releases it, which is the process shutdown path.
     */
    val playback = StationPlayback(sessions = { VlcAudioSession() })

    val stationLoader by lazy {
        StationLoader(
            catalog = engine.stationCatalog,
            directory = RadioBrowserDirectory(trace = { name, extra -> DesktopTrace.event(name, extra) }),
            trace = { name, extra -> DesktopTrace.event(name, extra) },
            onUi = { runnable -> SwingUtilities.invokeLater(runnable) },
        )
    }

    fun run() {
        System.setOut(PrintStream(System.out, true, StandardCharsets.UTF_8))
        System.setErr(PrintStream(System.err, true, StandardCharsets.UTF_8))
        System.setProperty("sun.java2d.uiScale", "1")
        System.setProperty("sun.awt.noerasebackground", "true")
        System.setProperty("skiko.renderApi", "SOFTWARE")
        DesktopTrace.event("runtime properties set")
        DesktopTrace.progress("runtime-configured")

        val reader = System.`in`.bufferedReader(StandardCharsets.UTF_8)
        DesktopTrace.event("protocol listening")
        System.err.println("applet-desktop: listening")
        System.err.flush()
        StartupWarmup.start()
        StartupProfiler.startIfEnabled()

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

        DesktopTrace.event("stdin closed; shutting down")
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
                DesktopTrace.event("hide-surface requested")
                invokeUi { EmbeddedHost.hide() }
                ProtocolResponse(id = request.id, success = true, message = "")
            }
            "show-surface" -> {
                DesktopTrace.event("show-surface requested")
                invokeUi { EmbeddedHost.show() }
                ProtocolResponse(id = request.id, success = true, message = "")
            }
            else -> executeEngineRequest(engine, request)
        }
    }

    private fun embed(id: String, argument: String): ProtocolResponse {
        val parentHwnd = argument.toLongOrNull()
            ?: return ProtocolResponse(id = id, success = false, message = "embed argument is not an HWND.")
        DesktopTrace.event("embed requested", "parent=$parentHwnd")
        return try {
            val child = invokeUi { EmbeddedHost.ensureEmbedded(parentHwnd) }
            ProtocolResponse(id = id, success = true, message = "child=$child")
        } catch (ex: Exception) {
            DesktopTrace.exception("embed failed", ex)
            ProtocolResponse(id = id, success = false, message = ex.message ?: "embed failed")
        }
    }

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
