package com.screamingyellowfish.media.engine.desktop

import com.screamingyellowfish.media.engine.Engine
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import java.io.PrintStream
import java.nio.charset.StandardCharsets

private val json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = false
    explicitNulls = false
}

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
        println(json.encodeToString(ProtocolResponse.serializer(), executeLine(engine, line)))
    }

    System.err.println("engine-desktop: stdin closed")
}

private fun executeLine(engine: Engine, line: String): ProtocolResponse {
    val request = try {
        json.decodeFromString(ProtocolRequest.serializer(), line)
    } catch (ex: SerializationException) {
        System.err.println("engine-desktop: invalid request: ${ex.message}")
        return ProtocolResponse(id = "", success = false, message = "Invalid request")
    } catch (ex: IllegalArgumentException) {
        System.err.println("engine-desktop: invalid request: ${ex.message}")
        return ProtocolResponse(id = "", success = false, message = "Invalid request")
    }

    return when (request.command) {
        "ping" -> {
            val result = engine.execute(request.command)
            ProtocolResponse(id = request.id, success = result.success, message = result.message)
        }
        "screen" -> ProtocolResponse(
            id = request.id,
            success = true,
            message = "",
            screen = engine.currentScreen().toProtocolScreen(),
        )
        "select" -> {
            val result = engine.select(request.argument)
            ProtocolResponse(
                id = request.id,
                success = result.success,
                message = result.message,
                screen = result.screen.toProtocolScreen(),
            )
        }
        "back" -> {
            val result = engine.back()
            ProtocolResponse(
                id = request.id,
                success = result.success,
                message = result.message,
                screen = result.screen.toProtocolScreen(),
            )
        }
        else -> {
            val result = engine.execute(request.command)
            ProtocolResponse(id = request.id, success = result.success, message = result.message)
        }
    }
}
