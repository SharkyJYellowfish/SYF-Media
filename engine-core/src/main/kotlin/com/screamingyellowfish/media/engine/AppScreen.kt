package com.screamingyellowfish.media.engine

/**
 * Engine screens. Tiles is the 4×2 board for Source and Online radio.
 * Menu is the two-column country directory. StationList and StationDetail
 * are Web Radio browse screens. Notice remains for country-directory errors.
 */
data class MenuItem(
    val id: String,
    val label: String,
    val enabled: Boolean,
    val highlighted: Boolean = false,
    val icon: String = "",
    val placeholder: Boolean = false,
)

sealed class AppScreen {
    data class Tiles(
        val eyebrow: String,
        val title: String,
        val showsSettings: Boolean,
        val allowsBack: Boolean = false,
        val columns: Int,
        val items: List<MenuItem>,
    ) : AppScreen()

    data class Menu(
        val title: String,
        val allowsBack: Boolean,
        val items: List<MenuItem>,
    ) : AppScreen()

    data class Notice(
        val title: String,
        val message: String,
        val allowsBack: Boolean,
    ) : AppScreen()

    data class StationList(
        val countryCode: String,
        val countryName: String,
        val allowsBack: Boolean = true,
    ) : AppScreen()

    data class StationDetail(
        val countryCode: String,
        val countryName: String,
        val stationUuid: String,
        val allowsBack: Boolean = true,
    ) : AppScreen()
}

data class ScreenResult(
    val success: Boolean,
    val message: String,
    val screen: AppScreen,
)
