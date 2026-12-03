package com.screamingyellowfish.media.applet.desktop.playback

import java.nio.file.Files
import java.nio.file.Path

/** Application player volume, 0 through 100. This is not the Windows master volume. */
internal interface PlayerVolumeStore {
    fun read(): Int

    fun write(level: Int)
}

internal class FilePlayerVolumeStore : PlayerVolumeStore {
    override fun read(): Int {
        return try {
            Files.readString(path).trim().toInt().coerceIn(0, 100)
        } catch (ex: Exception) {
            100
        }
    }

    override fun write(level: Int) {
        try {
            val file = path
            Files.createDirectories(file.parent)
            Files.writeString(file, level.coerceIn(0, 100).toString())
        } catch (ex: Exception) {
            // The in-memory level still applies for this session.
        }
    }

    private val path: Path
        get() {
            val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "."
            return Path.of(base, "ScreamingYellowFish", "SYF-Media", "player-volume.txt")
        }
}
