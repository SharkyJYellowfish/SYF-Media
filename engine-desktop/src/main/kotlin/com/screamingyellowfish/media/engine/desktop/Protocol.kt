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

/**
 * One host request. [argument] defaults to empty and is omitted on the wire
 * because [protocolJson] sets `encodeDefaults` false. Missing members on decode
 * use these Kotlin defaults. Unknown keys are rejected.
 */
@Serializable
data class ProtocolRequest(
    /** Caller-chosen id echoed on the response. Empty is allowed and means the host sent none. */
    val id: String,
    /** `ping`, `screen`, `select`, `back`, or a name passed to [com.screamingyellowfish.media.engine.Engine.execute]. */
    val command: String,
    /** Command argument. `select` uses the menu id. Empty for commands that take none. */
    val argument: String = "",
)

/**
 * One tile or row on the wire. Defaults match [com.screamingyellowfish.media.engine.MenuItem]
 * and are omitted when they equal those defaults.
 */
@Serializable
data class ProtocolMenuItem(
    /** Same id the engine uses for [com.screamingyellowfish.media.engine.Engine.select]. */
    val id: String,
    /** Visible text. May contain a newline. */
    val label: String,
    /** False when the host must not activate the item. */
    val enabled: Boolean,
    /** True for the active-tile treatment. Omitted when false. */
    val highlighted: Boolean = false,
    /** Icon token. Omitted when empty. */
    val icon: String = "",
    /** True for a blank grid cell. Omitted when false. */
    val placeholder: Boolean = false,
)

/**
 * Screen payload. [kind] is `tiles`, `menu`, `notice`, `stations`, or `station`.
 * Defaults are omitted. The host applies a screen only when kind is tiles and title is Source.
 * Station-list rows are not included; Compose reads the catalog itself.
 */
@Serializable
data class ProtocolScreen(
    /** Screen discriminant. */
    val kind: String,
    /** Tiles and menu title, notice title, country name, or station uuid. */
    val title: String,
    /** Tiles eyebrow. Omitted when empty. */
    val eyebrow: String = "",
    /** Notice body. Omitted when empty. */
    val message: String = "",
    /** True when Back is shown. Omitted when false. */
    val allowsBack: Boolean = false,
    /** True when the tiles header shows settings. Omitted when false. */
    val showsSettings: Boolean = false,
    /** Tile columns, or 2 for a country menu. Omitted when 0, which is every non-grid screen. */
    val columns: Int = 0,
    /** Tiles or menu items. Omitted when empty, including station screens. */
    val items: List<ProtocolMenuItem> = emptyList(),
)

/**
 * One response line. [screen] is null for ping and unknown commands, and omitted on the wire.
 * [message] is empty on successful navigation.
 */
@Serializable
data class ProtocolResponse(
    /** [ProtocolRequest.id], or empty when the line could not be parsed. */
    val id: String,
    /** False for a rejected command or an invalid line. */
    val success: Boolean,
    /** Failure text, `pong`, or empty on success. */
    val message: String,
    /** Screen after the command, or null when the command does not carry one. */
    val screen: ProtocolScreen? = null,
)

/**
 * Maps an engine screen to the host payload. Called on the protocol thread that
 * handled the request. Does not include station rows.
 */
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

/**
 * Shared codec. Unknown keys fail. Default property values are omitted.
 * Explicit nulls are omitted, so a missing [ProtocolResponse.screen] stays null on the host.
 */
private val protocolJson = Json {
    ignoreUnknownKeys = false
    encodeDefaults = false
    explicitNulls = false
}

/** Copies one engine item. Defaults stay on the Kotlin object and may be omitted when encoded. */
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

/**
 * Decodes one request line.
 *
 * @throws kotlinx.serialization.SerializationException when the line is not this object.
 * @throws IllegalArgumentException when the JSON is structurally invalid.
 */
fun decodeProtocolRequest(line: String): ProtocolRequest {
    return protocolJson.decodeFromString(ProtocolRequest.serializer(), line)
}

/** Encodes one response as a single JSON line without a trailing newline. */
fun encodeProtocolResponse(response: ProtocolResponse): String {
    return protocolJson.encodeToString(ProtocolResponse.serializer(), response)
}

/**
 * Logs [ex]'s message to stderr and returns a failure with an empty id.
 * The original line is not logged.
 */
fun invalidProtocolResponse(ex: Exception): ProtocolResponse {
    System.err.println("engine-desktop: invalid request: ${ex.message}")
    return ProtocolResponse(id = "", success = false, message = "Invalid request")
}

/**
 * Runs [request] on [engine] and always returns a response. `select` and `back`
 * include the screen even when navigation was rejected. Other commands go to
 * [Engine.execute] and omit the screen.
 */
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

/**
 * Decodes [line] and runs it. A blank line is not checked here; the process loop skips those.
 * Parse failures become [invalidProtocolResponse] and do not throw.
 */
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
