package com.screamingyellowfish.media.engine.desktop

import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.Engine
import com.screamingyellowfish.media.engine.MenuItem
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json

/**
 * Line-delimited JSON shapes shared with the WPF host.
 * Tiles carries allowsBack so Web Radio can show a header Back without a separate menu kind.
 */

@Serializable
data class ProtocolRequest(
    val id: String,
    val command: String,
    val argument: String = "",
)

@Serializable
data class ProtocolMenuItem(
    val id: String,
    val label: String,
    val enabled: Boolean,
    val highlighted: Boolean = false,
    val icon: String = "",
    val placeholder: Boolean = false,
)

@Serializable
data class ProtocolScreen(
    val kind: String,
    val title: String,
    val eyebrow: String = "",
    val message: String = "",
    val allowsBack: Boolean = false,
    val showsSettings: Boolean = false,
    val columns: Int = 0,
    val items: List<ProtocolMenuItem> = emptyList(),
)

@Serializable
data class ProtocolResponse(
    val id: String,
    val success: Boolean,
    val message: String,
    val screen: ProtocolScreen? = null,
)

fun AppScreen.toProtocolScreen(): ProtocolScreen {
    return when (this) {
        is AppScreen.Tiles -> ProtocolScreen(
            kind = "tiles",
            title = title,
            eyebrow = eyebrow,
            allowsBack = allowsBack,
            showsSettings = showsSettings,
            columns = columns,
            items = items.map { it.toProtocolItem() },
        )
        is AppScreen.Menu -> ProtocolScreen(
            kind = "menu",
            title = title,
            allowsBack = allowsBack,
            columns = 2,
            items = items.map { it.toProtocolItem() },
        )
        is AppScreen.Notice -> ProtocolScreen(
            kind = "notice",
            title = title,
            message = message,
            allowsBack = allowsBack,
        )
        is AppScreen.StationList -> ProtocolScreen(
            kind = "stations",
            title = countryName,
            allowsBack = allowsBack,
        )
        is AppScreen.StationDetail -> ProtocolScreen(
            kind = "station",
            title = stationUuid,
            allowsBack = allowsBack,
        )
    }
}

private val protocolJson = Json {
    ignoreUnknownKeys = false
    encodeDefaults = false
    explicitNulls = false
}

private fun MenuItem.toProtocolItem(): ProtocolMenuItem {
    return ProtocolMenuItem(
        id = id,
        label = label,
        enabled = enabled,
        highlighted = highlighted,
        icon = icon,
        placeholder = placeholder,
    )
}

fun decodeProtocolRequest(line: String): ProtocolRequest {
    return protocolJson.decodeFromString(ProtocolRequest.serializer(), line)
}

fun encodeProtocolResponse(response: ProtocolResponse): String {
    return protocolJson.encodeToString(ProtocolResponse.serializer(), response)
}

fun invalidProtocolResponse(ex: Exception): ProtocolResponse {
    System.err.println("engine-desktop: invalid request: ${ex.message}")
    return ProtocolResponse(id = "", success = false, message = "Invalid request")
}

fun executeEngineRequest(engine: Engine, request: ProtocolRequest): ProtocolResponse {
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

fun executeProtocolLine(engine: Engine, line: String): ProtocolResponse {
    val request = try {
        decodeProtocolRequest(line)
    } catch (ex: SerializationException) {
        return invalidProtocolResponse(ex)
    } catch (ex: IllegalArgumentException) {
        return invalidProtocolResponse(ex)
    }
    return executeEngineRequest(engine, request)
}
