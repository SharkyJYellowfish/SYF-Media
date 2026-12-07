/**
 * Desktop process entry for the Web Radio applet.
 * With no host arguments it opens a standalone Swing frame. With a host session it runs [DesktopRuntime].
 */
package com.screamingyellowfish.media.applet.desktop

import java.awt.Dimension
import javax.swing.JFrame
import javax.swing.SwingUtilities
import javax.swing.WindowConstants

/** Content width, in pixels, of the standalone proof frame. */
private const val DisplayWidth = 655

/** Content height, in pixels, of the standalone proof frame. */
private const val DisplayHeight = 306

/**
 * Desktop entry. No arguments: standalone 655×306 proof.
 * `--session` / `--attempt`: one hosted JVM with engine-core plus Compose.
 * Kotlin owns this view, its controls, input handling, and state.
 *
 * `--session` or `--host` takes the hosted path. The session string defaults to `"0"`
 * and the attempt defaults to `0`. Those values are read either way; the standalone
 * frame does not use them.
 *
 * @param args process arguments.
 */
fun main(args: Array<String>) {
    val jvmMainNs = System.nanoTime()
    val session = parseStringArg(args, "--session") ?: "0"
    val attempt = parseLongArg(args, "--attempt")?.toInt() ?: 0
    val hosted = args.contains("--session") || args.contains("--host")
    if (hosted) {
        DesktopTrace.progress("main-entered")
        DesktopTrace.start(session, attempt)
        ProfileSession.start(session)
        DesktopTrace.event(
            "main after DesktopTrace.start",
            "jvmMainToTraceStartMs=${(System.nanoTime() - jvmMainNs) / 1_000_000L} diagnostics=stderr-host",
        )
        try {
            DesktopRuntime.run()
        } finally {
            ProfileSession.finish()
        }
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

/**
 * Reads a named argument as a long.
 *
 * @param args process arguments.
 * @param name flag to find, including its leading dashes.
 * @return the following token parsed as a long, or null when [name] is absent.
 * @throws IllegalArgumentException when [name] is present and has no following token.
 * @throws NumberFormatException when the following token is not a long.
 */
private fun parseLongArg(args: Array<String>, name: String): Long? {
    val raw = parseStringArg(args, name) ?: return null
    return raw.toLong()
}

/**
 * Reads the token after a named flag.
 *
 * @param args process arguments.
 * @param name flag to find, including its leading dashes.
 * @return the following token, or null when [name] is absent.
 * @throws IllegalArgumentException when [name] is present and has no following token.
 */
private fun parseStringArg(args: Array<String>, name: String): String? {
    val index = args.indexOf(name)
    if (index < 0) {
        return null
    }
    return args.getOrNull(index + 1)
        ?: throw IllegalArgumentException("Missing value after $name.")
}
