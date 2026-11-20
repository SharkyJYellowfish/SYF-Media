package com.screamingyellowfish.media.engine

/**
 * Engine screens. Tiles is the 4×2 board for Source and Online radio.
 * Menu is the two-column country directory. Notice is directory errors and
 * the station-list empty state.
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
}

data class ScreenResult(
    val success: Boolean,
    val message: String,
    val screen: AppScreen,
)
