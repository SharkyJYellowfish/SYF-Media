package com.screamingyellowfish.media.applet.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import com.screamingyellowfish.media.applet.desktop.playback.PlaybackStatus
import com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserDirectory
import com.screamingyellowfish.media.applet.desktop.radio.StationLoader
import com.screamingyellowfish.media.engine.Engine
import org.jetbrains.skia.EncodedImageFormat
import java.nio.file.Files
import java.nio.file.Path

/**
 * Offscreen render of the production [AppletHeader] on the 655×306 surface.
 * ImageComposeScene draws through Skiko without a window, so the capture is
 * not the IDE behind a preview frame. Not used by the hosted applet.
 */
fun main() {
    System.setProperty("skiko.renderApi", "SOFTWARE")
    val out = Path.of("applet-desktop", "build", "header-compare")
    Files.createDirectories(out)
    val engine = Engine()
    val presenter = WebRadioPresenter(
        engine,
        StationLoader(
            catalog = engine.stationCatalog,
            directory = RadioBrowserDirectory(trace = { _, _ -> }),
            trace = { _, _ -> },
            onUi = { it.run() },
        ),
    )
    val frames = listOf("online-menu", "countries", "station-playing")
    frames.forEach { name ->
        if (name == "countries") {
            presenter.select("countries")
        }
        val scene = ImageComposeScene(
            width = 655,
            height = 306,
            density = Density(1f),
        ) {
            if (name == "station-playing") {
                StationPlayingCapture()
            } else {
                WebRadioApp(presenter)
            }
        }
        val image = scene.render(System.nanoTime())
        val data = image.encodeToData(EncodedImageFormat.PNG)
            ?: error("Skia did not encode $name")
        val file = out.resolve("$name.png")
        Files.write(file, data.bytes)
        println("wrote ${file.toAbsolutePath()} bytes=${data.size} image=${image.width}x${image.height}")
        image.close()
        scene.close()
    }
}

@Composable
private fun StationPlayingCapture() {
    Box(Modifier.fillMaxSize().background(Color(0xFF1C1C1C))) {
        StationPlayingContent(
            name = "Night Shift",
            genres = "jazz, late night",
            nowPlaying = "Ada Vega - Glass Hour",
            status = PlaybackStatus.Playing,
            secondsRemaining = null,
            logoUrl = "",
            onBack = {},
        )
    }
}
