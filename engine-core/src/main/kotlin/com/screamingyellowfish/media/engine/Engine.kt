package com.screamingyellowfish.media.engine

/**
 * Shared engine behavior. No Android, UI, or process-transport dependencies.
 * Source and Web Radio are tile boards. Countries loads the packaged directory.
 * A country opens a station list filled by [stationCatalog].
 */
class Engine(
    /** Packaged countries. Tests can substitute a directory. Read on the caller thread. */
    private val countryDirectory: CountryDirectory = ClasspathCountryDirectory(),
    /** Station pages for the current JVM. Callers fill it; this class only reads it. */
    val stationCatalog: StationCatalog = StationCatalog(),
) {
    /** Screens under the current one. The current screen itself is not stored here. */
    private val history = ArrayDeque<AppScreen>()
    /** Screen returned by [currentScreen]. Starts at Source. */
    private var screen: AppScreen = sourceScreen()

    /**
     * Runs a non-navigation command. Only `ping` is recognized.
     *
     * @param command Command name, compared exactly.
     * @return `pong` on ping, otherwise a failure that names the command.
     */
    fun execute(command: String): CommandResult {
        return when (command) {
            "ping" -> CommandResult(success = true, message = "pong")
            else -> CommandResult(success = false, message = "Unknown command: $command")
        }
    }

    /** Screen now showing. Does not copy it. */
    fun currentScreen(): AppScreen = screen

    /**
     * Selects a tile, country, or station on the current screen.
     * Disabled and placeholder items stay put. An id with no destination,
     * such as Search, succeeds and leaves the screen unchanged.
     * A real destination is pushed onto [history].
     *
     * @param itemId Menu id from the current screen.
     * @return The screen after the attempt. Failure keeps the previous screen.
     */
    fun select(itemId: String): ScreenResult {
        val items = itemsOn(screen)
            ?: return stay("No menu selection is available.")
        val item = items.firstOrNull { it.id == itemId }
            ?: return stay("Unknown menu item: $itemId")
        if (item.placeholder) {
            return stay("No menu selection is available.")
        }
        if (!item.enabled) {
            return stay("Menu item is disabled: ${item.label}")
        }

        val destination = destinationFor(item.id)
            ?: return ScreenResult(success = true, message = "", screen = screen)
        history.addLast(screen)
        screen = destination
        return ScreenResult(success = true, message = "", screen = screen)
    }

    /**
     * Restores the previous screen. When history is empty, succeeds and stays.
     * Does not change playback.
     */
    fun back(): ScreenResult {
        val previous = history.removeLastOrNull()
            ?: return ScreenResult(success = true, message = "", screen = screen)
        screen = previous
        return ScreenResult(success = true, message = "", screen = screen)
    }

    /** Leave station detail for the list that opened it. Playback is not involved. */
    fun showStationList(): ScreenResult {
        val current = screen as? AppScreen.StationDetail
            ?: return stay("No station is open.")
        val previous = history.lastOrNull()
        if (previous is AppScreen.StationList && previous.countryCode == current.countryCode) {
            return back()
        }
        screen = AppScreen.StationList(countryCode = current.countryCode, countryName = current.countryName)
        return ScreenResult(success = true, message = "", screen = screen)
    }

    /**
     * Open Now Playing for [uuid] while a station list is showing.
     * The list stays underneath, so Back returns to that same list.
     */
    fun showStationFromList(uuid: String): ScreenResult {
        val current = screen as? AppScreen.StationList
            ?: return stay("No station list is open.")
        if (uuid.isEmpty()) {
            return stay("No station is open.")
        }
        val station = stationCatalog.station(uuid)
        val code = station?.countryCode?.takeIf { it.isNotEmpty() } ?: current.countryCode
        val name = if (code == current.countryCode) {
            current.countryName
        } else {
            countryDirectory.load().countries.firstOrNull { it.code == code }?.name ?: code
        }
        history.addLast(current)
        screen = AppScreen.StationDetail(
            countryCode = code,
            countryName = name,
            stationUuid = uuid,
        )
        return ScreenResult(success = true, message = "", screen = screen)
    }

    /** Point the open detail screen at another station without covering the originating list. */
    fun replaceStation(uuid: String): ScreenResult {
        val current = screen as? AppScreen.StationDetail
            ?: return stay("No station is open.")
        if (uuid.isEmpty()) {
            return stay("No station is open.")
        }
        screen = current.copy(stationUuid = uuid)
        return ScreenResult(success = true, message = "", screen = screen)
    }

    /** Failed navigation that names [message] and keeps [screen]. */
    private fun stay(message: String): ScreenResult {
        return ScreenResult(success = false, message = message, screen = screen)
    }

    /**
     * Items that can be selected on [screen]. Station lists are synthesized from the catalog.
     * Notice and station detail have none.
     */
    private fun itemsOn(screen: AppScreen): List<MenuItem>? {
        return when (screen) {
            is AppScreen.Tiles -> screen.items
            is AppScreen.Menu -> screen.items
            is AppScreen.StationList -> stationCatalog.snapshot(screen.countryCode).stations.map { station ->
                MenuItem(id = STATION_PREFIX + station.uuid, label = station.name, enabled = true)
            }
            is AppScreen.Notice, is AppScreen.StationDetail -> null
        }
    }

    /**
     * Screen for a known id, or null when selection should succeed without moving.
     * Station detail is null unless a station list is already showing.
     */
    private fun destinationFor(itemId: String): AppScreen? {
        return when {
            itemId == WEB_RADIO -> webRadioMenu()
            itemId == COUNTRIES -> countryDirectoryScreen()
            itemId.startsWith(COUNTRY_PREFIX) -> stationListScreen(itemId)
            itemId.startsWith(STATION_PREFIX) -> stationDetailScreen(itemId)
            else -> null
        }
    }

    /** Initial Source board. Search, history, favorites, and Web Radio are enabled. */
    private fun sourceScreen(): AppScreen.Tiles {
        return AppScreen.Tiles(
            eyebrow = "Radio",
            title = "Source",
            showsSettings = true,
            columns = 4,
            items = listOf(
                tile(SEARCH, "Search", "search", enabled = true, highlighted = true),
                tile(LAST_STATIONS, "Last stations", "history", enabled = true, highlighted = true),
                tile(FAVORITES, "Favorites", "star", enabled = true, highlighted = true),
                tile(AMAZON, "Amazon", "music", enabled = false, highlighted = false),
                tile(IHEART, "iHeart", "heart-radio", enabled = false, highlighted = false),
                tile(SIRIUS_XM, "SiriusXM", "satellite", enabled = false, highlighted = false),
                tile(WEB_RADIO, "Web Radio", "globe-radio", enabled = true, highlighted = true),
                MenuItem(id = SOURCE_EMPTY, label = "", enabled = false, placeholder = true),
            ),
        )
    }

    /**
     * Four-column Web Radio board. Countries is the only enabled tile.
     * The second row has Languages and Podcasts; the other two cells of that row are absent.
     *
     * @return the Web Radio tile screen. Back is allowed and settings are shown.
     */
    private fun webRadioMenu(): AppScreen.Tiles {
        return AppScreen.Tiles(
            eyebrow = "",
            title = "Web Radio",
            showsSettings = true,
            allowsBack = true,
            columns = 4,
            items = listOf(
                tile(LAST_SELECTED, "Previous\nselection", "history-music", enabled = false, highlighted = false),
                tile(TOP_STATIONS, "Top stations", "antenna", enabled = false, highlighted = false),
                tile(COUNTRIES, "Countries", "globe", enabled = true, highlighted = true),
                tile(GENRES, "Genres", "guitar", enabled = false, highlighted = false),
                tile(LANGUAGES, "Languages", "flag", enabled = false, highlighted = false),
                tile(PODCASTS, "Podcasts", "podcast", enabled = false, highlighted = false),
            ),
        )
    }

    /**
     * Countries menu, or a notice when [CountryDirectorySnapshot.error] is non-null.
     * Loads the directory on this call.
     */
    private fun countryDirectoryScreen(): AppScreen {
        val snapshot = countryDirectory.load()
        val error = snapshot.error
        if (error != null) {
            return AppScreen.Notice(
                title = "Countries",
                message = error,
                allowsBack = true,
            )
        }
        return AppScreen.Menu(
            title = "Countries",
            allowsBack = true,
            items = snapshot.countries.map { country ->
                MenuItem(
                    id = COUNTRY_PREFIX + country.code,
                    label = country.name,
                    enabled = true,
                )
            },
        )
    }

    /** Station list for a `country-` id. The name falls back to the raw code. */
    private fun stationListScreen(itemId: String): AppScreen {
        val code = itemId.removePrefix(COUNTRY_PREFIX)
        val name = countryDirectory.load().countries.firstOrNull { it.code == code }?.name ?: code
        return AppScreen.StationList(countryCode = code, countryName = name)
    }

    /**
     * Detail screen for a `station-` id. Null when no list is open or the uuid is empty.
     * Does not look the station up; the caller starts playback separately.
     */
    private fun stationDetailScreen(itemId: String): AppScreen? {
        val current = screen as? AppScreen.StationList ?: return null
        val uuid = itemId.removePrefix(STATION_PREFIX)
        if (uuid.isEmpty()) {
            return null
        }
        return AppScreen.StationDetail(
            countryCode = current.countryCode,
            countryName = current.countryName,
            stationUuid = uuid,
        )
    }

    /** Builds one non-placeholder tile. */
    private fun tile(
        id: String,
        label: String,
        icon: String,
        enabled: Boolean,
        highlighted: Boolean,
    ): MenuItem {
        return MenuItem(
            id = id,
            label = label,
            enabled = enabled,
            highlighted = highlighted,
            icon = icon,
        )
    }

    /** Tile ids for [sourceScreen] and [webRadioMenu]. What selecting each id does is on the constant. */
    private companion object {
        /** Source tile. Selection succeeds and does not change the screen. */
        const val SEARCH = "search"
        /** Source tile. Selection succeeds and does not change the screen. */
        const val LAST_STATIONS = "last-stations"
        /** Source tile. Selection succeeds and does not change the screen. */
        const val FAVORITES = "favorites"
        /** Disabled Source tile. Id is `amazon`, not a longer vendor string. */
        const val AMAZON = "amazon"
        /** Disabled Source tile. */
        const val IHEART = "iheart"
        /** Disabled Source tile. The id is `siriusxm`, while some fixtures say `sirius-xm`. */
        const val SIRIUS_XM = "siriusxm"
        /** Source tile that opens the Web Radio board. */
        const val WEB_RADIO = "web-radio"
        /** Blank eighth Source cell. Placeholder, not a destination. */
        const val SOURCE_EMPTY = "source-empty"
        /** Disabled Web Radio tile. The label contains a newline. */
        const val LAST_SELECTED = "last-selected"
        /** Disabled Web Radio tile. */
        const val TOP_STATIONS = "top-stations"
        /** Web Radio tile that opens the country directory. */
        const val COUNTRIES = "countries"
        /** Disabled Web Radio tile. */
        const val GENRES = "genres"
        /** Disabled Web Radio tile. */
        const val LANGUAGES = "languages"
        /** Disabled Web Radio tile. */
        const val PODCASTS = "podcasts"
        /** Prefix of a country menu id. The remainder is the country code. */
        const val COUNTRY_PREFIX = "country-"
        /** Prefix of a station row id. The remainder is the station uuid. */
        const val STATION_PREFIX = "station-"
    }
}

/**
 * Result of [Engine.execute]. Navigation uses [ScreenResult] instead.
 * [message] is `pong` or an unknown-command explanation.
 */
data class CommandResult(
    /** True only for `ping`. */
    val success: Boolean,
    /** Response text. Never null. */
    val message: String,
)
