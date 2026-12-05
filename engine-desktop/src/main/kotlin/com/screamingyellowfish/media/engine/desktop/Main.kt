package com.screamingyellowfish.media.engine.desktop

import com.screamingyellowfish.media.engine.Engine
import java.io.PrintStream
import java.nio.charset.StandardCharsets

/**
 * Standalone stdin/stdout adapter for engine-core. The WPF host no longer
 * launches this process; applet-desktop hosts the same protocol beside Compose.
 */
/**
 * Reads UTF-8 lines from stdin and writes one JSON response per non-blank line.
 * EOF ends the process. This entry point is not what the WPF host launches;
 * applet-desktop speaks the same protocol beside Compose.
 * Blocks the calling thread until stdin closes.
 */
fun main() {
    System.setOut(PrintStream(System.out, true, StandardCharsets.UTF_8))
    System.setErr(PrintStream(System.err, true, StandardCharsets.UTF_8))

    val engine = Engine()
    val reader = System.`in`.bufferedReader(StandardCharsets.UTF_8)

    System.err.println("engine-desktop: listening")

    while (true) {
        val line = reader.readLine() ?: break
        if (line.isBlank()) {
            continue
        }
        println(encodeProtocolResponse(executeProtocolLine(engine, line)))
    }

    System.err.println("engine-desktop: stdin closed")
}
