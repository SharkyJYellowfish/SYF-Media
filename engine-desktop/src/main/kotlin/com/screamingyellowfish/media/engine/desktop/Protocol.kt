package com.screamingyellowfish.media.engine.desktop

import com.screamingyellowfish.media.engine.AppScreen
import com.screamingyellowfish.media.engine.MenuItem
import kotlinx.serialization.Serializable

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
    }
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
