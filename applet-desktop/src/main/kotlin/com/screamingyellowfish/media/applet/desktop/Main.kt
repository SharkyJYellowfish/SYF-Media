package com.screamingyellowfish.media.applet.desktop

import java.awt.Dimension
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

private const val DisplayWidth = 655
private const val DisplayHeight = 306

/**
 * Desktop entry. No arguments: standalone 655×306 proof.
 * `--session` / `--attempt`: one hosted JVM with engine-core plus Compose.
 * Kotlin owns this view, its controls, input handling, and state.
 */
fun main(args: Array<String>) {
    val jvmMainNs = System.nanoTime()
    val session = parseStringArg(args, "--session") ?: "0"
    val attempt = parseLongArg(args, "--attempt")?.toInt() ?: 0
    val hosted = args.contains("--session") || args.contains("--host")
    if (hosted) {
        DesktopTrace.progress("main-entered")
        DesktopTrace.start(session, attempt)
        DesktopTrace.event(
            "main after DesktopTrace.start",
            "jvmMainToTraceStartMs=${(System.nanoTime() - jvmMainNs) / 1_000_000L} diagnostics=stderr-host",
        )
        DesktopRuntime.run()
        DesktopTrace.event("main returning after protocol loop")
        return
    }

    SwingUtilities.invokeLater {
        val frame = JFrame("SYF Kotlin applet")
        frame.defaultCloseOperation = WindowConstants.EXIT_ON_CLOSE
        frame.contentPane.add(AppletView().component)
        frame.contentPane.preferredSize = Dimension(DisplayWidth, DisplayHeight)
        frame.isResizable = false
        frame.pack()
        frame.setLocationRelativeTo(null)
        frame.isVisible = true
    }
}

private fun parseLongArg(args: Array<String>, name: String): Long? {
    val raw = parseStringArg(args, name) ?: return null
    return raw.toLong()
}

private fun parseStringArg(args: Array<String>, name: String): String? {
    val index = args.indexOf(name)
    if (index < 0) {
        return null
    }
    return args.getOrNull(index + 1)
        ?: throw IllegalArgumentException("Missing value after $name.")
}
