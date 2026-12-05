package com.screamingyellowfish.media.engine

/**
 * One selectable row or tile. The engine owns these values; the host and Compose
 * applet render them and do not invent ids.
 *
 * [icon] is a token such as "globe", not a file path. Empty means no icon.
 * [placeholder] is an empty cell that keeps the grid shape and cannot be selected.
 */
data class MenuItem(
    /** Stable selection id. Country rows use the `country-` prefix; station rows use `station-`. */
    val id: String,
    /** Visible text. May contain a newline, as the Web Radio previous-selection tile does. */
    val label: String,
    /** False disables selection. The item still occupies its cell. */
    val enabled: Boolean,
    /** True draws the active-tile treatment. Defaults to false for ordinary rows. */
    val highlighted: Boolean = false,
    /** Icon token. Empty when the row has no icon. */
    val icon: String = "",
    /** True for a blank grid cell. Selection reports that no menu item is available. */
    val placeholder: Boolean = false,
)

/**
 * Engine screens. Tiles is the 4-column board for Source and Online radio.
 * Menu is the country directory. StationList and StationDetail are Web Radio
 * browse screens. Notice remains for country-directory errors.
 * The engine replaces the whole screen; it does not patch fields in place except
 * [AppScreen.StationDetail] station replacement.
 */
sealed class AppScreen {
    /**
     * A tile board. [columns] is 4 for Source and Web Radio. The host only applies
     * a screen when [title] is Source; Compose reads [columns] itself.
     */
    data class Tiles(
        /** Small line above the title. Empty on Web Radio. */
        val eyebrow: String,
        /** Board title, "Source" or "Web Radio". */
        val title: String,
        /** True when the header shows the settings control. */
        val showsSettings: Boolean,
        /** True when Back is available. Source leaves this false. */
        val allowsBack: Boolean = false,
        /** Grid column count. */
        val columns: Int,
        /** Cells in reading order, including disabled tiles and placeholders. */
        val items: List<MenuItem>,
    ) : AppScreen()

    /**
     * The country directory. Protocol encoding sets two columns; the engine does not store that count.
     */
    data class Menu(
        /** Header title, "Countries" for the packaged directory. */
        val title: String,
        /** True when Back returns to the previous engine screen. */
        val allowsBack: Boolean,
        /** One item per country, id `country-` plus the country code. */
        val items: List<MenuItem>,
    ) : AppScreen()

    /**
     * A full-screen message. Used when the packaged country directory is missing or invalid.
     */
    data class Notice(
        /** Header title. */
        val title: String,
        /** Host-visible explanation. Not empty for the packaged directory failures. */
        val message: String,
        /** True when Back can leave the notice. */
        val allowsBack: Boolean,
    ) : AppScreen()

    /**
     * A country's station list. Rows come from [StationCatalog], not from this screen.
     */
    data class StationList(
        /** Country code taken from the selected menu id. */
        val countryCode: String,
        /** Display name from the packaged directory, or the code when the name is missing. */
        val countryName: String,
        /** Back is available. The default matches the only construction site. */
        val allowsBack: Boolean = true,
    ) : AppScreen()

    /**
     * Now Playing for one station. [stationUuid] is the station id, not the display name.
     * The protocol screen title is this uuid.
     */
    data class StationDetail(
        /** Country that owns the station on this screen. May differ after a catalog lookup. */
        val countryCode: String,
        /** Country label shown with the station. */
        val countryName: String,
        /** Station uuid. Empty is rejected before this screen is created. */
        val stationUuid: String,
        /** Back returns to the list that opened the detail when that list is still under it. */
        val allowsBack: Boolean = true,
    ) : AppScreen()
}

/**
 * Outcome of a navigation call. [screen] is always the screen now showing, including
 * when [success] is false and the engine stayed put. [message] is empty on success.
 */
data class ScreenResult(
    /** False when the requested navigation was rejected. */
    val success: Boolean,
    /** Rejection text. Empty when [success] is true. */
    val message: String,
    /** Screen after the call. */
    val screen: AppScreen,
)
