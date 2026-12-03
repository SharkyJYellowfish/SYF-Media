package com.screamingyellowfish.media.engine

/**
 * Shared engine behavior. No Android, UI, or process-transport dependencies.
 * Source and Web Radio are tile boards. Countries loads the packaged directory.
 * A country opens a station list filled by [stationCatalog].
 */
class Engine(
    private val countryDirectory: CountryDirectory = ClasspathCountryDirectory(),
    val stationCatalog: StationCatalog = StationCatalog(),
) {
    private val history = ArrayDeque<AppScreen>()
    private var screen: AppScreen = sourceScreen()

    fun execute(command: String): CommandResult {
        return when (command) {
            "ping" -> CommandResult(success = true, message = "pong")
            else -> CommandResult(success = false, message = "Unknown command: $command")
        }
    }

    fun currentScreen(): AppScreen = screen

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

    private fun stay(message: String): ScreenResult {
        return ScreenResult(success = false, message = message, screen = screen)
    }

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

    private fun destinationFor(itemId: String): AppScreen? {
        return when {
            itemId == WEB_RADIO -> webRadioMenu()
            itemId == COUNTRIES -> countryDirectoryScreen()
            itemId.startsWith(COUNTRY_PREFIX) -> stationListScreen(itemId)
            itemId.startsWith(STATION_PREFIX) -> stationDetailScreen(itemId)
            else -> null
        }
    }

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

    // Four-column Web Radio board. Countries is the only live tile.
    // The second row has two tiles; the other two cells stay empty.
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

    private fun stationListScreen(itemId: String): AppScreen {
        val code = itemId.removePrefix(COUNTRY_PREFIX)
        val name = countryDirectory.load().countries.firstOrNull { it.code == code }?.name ?: code
        return AppScreen.StationList(countryCode = code, countryName = name)
    }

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

    private companion object {
        const val SEARCH = "search"
        const val LAST_STATIONS = "last-stations"
        const val FAVORITES = "favorites"
        const val AMAZON = "amazon"
        const val IHEART = "iheart"
        const val SIRIUS_XM = "siriusxm"
        const val WEB_RADIO = "web-radio"
        const val SOURCE_EMPTY = "source-empty"
        const val LAST_SELECTED = "last-selected"
        const val TOP_STATIONS = "top-stations"
        const val COUNTRIES = "countries"
        const val GENRES = "genres"
        const val LANGUAGES = "languages"
        const val PODCASTS = "podcasts"
        const val COUNTRY_PREFIX = "country-"
        const val STATION_PREFIX = "station-"
    }
}

data class CommandResult(
    val success: Boolean,
    val message: String,
)
