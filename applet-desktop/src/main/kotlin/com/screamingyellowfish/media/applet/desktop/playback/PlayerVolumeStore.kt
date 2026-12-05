/**
 * Persistence for the application playback level used by [StationPlayback].
 *
 * This is not the Windows master volume and it does not own the native player.
 * [StationPlayback] reads the store on the thread that constructs it, and
 * [StationPlayback.setVolume] writes it on the caller thread before the playback
 * worker applies the same level to the session. [FilePlayerVolumeStore] is the
 * process default. Tests supply another implementation. The default store does
 * no locking and starts no thread; each read or write does its own file IO.
 */
package com.screamingyellowfish.media.applet.desktop.playback

import java.nio.file.Files
import java.nio.file.Path

/**
 * Application player volume, 0 through 100. This is not the Windows master volume.
 *
 * Implementations are called by [StationPlayback] and by tests. There is no
 * threading contract in this interface; the default store runs on the caller thread.
 */
internal interface PlayerVolumeStore {
    /**
     * The stored level.
     *
     * [StationPlayback] reads this once from its constructor and coerces the
     * result into 0..100 before the first sound. [FilePlayerVolumeStore] returns
     * 100 when the file is missing, unreadable, or not an integer.
     *
     * @return The stored level. The default store returns a value in 0..100.
     * @throws Exception A custom implementation may throw into the [StationPlayback] constructor. [FilePlayerVolumeStore.read] catches [Exception].
     */
    fun read(): Int

    /**
     * Replace the stored level.
     *
     * [StationPlayback.setVolume] updates its in-memory level before this call.
     * A failure inside [FilePlayerVolumeStore] leaves that in-memory level in place
     * for the rest of the process. The interface does not say whether [level] is
     * already inside 0..100; the default store coerces it.
     *
     * @param level Level to store.
     * @throws Exception A custom implementation may throw out of [StationPlayback.setVolume]. [FilePlayerVolumeStore.write] catches [Exception].
     */
    fun write(level: Int)
}

/**
 * Volume file under the user-local app data directory.
 *
 * The constructor takes no arguments. The path is resolved on each [read] and
 * [write], not cached. No lock is taken around the file.
 */
internal class FilePlayerVolumeStore : PlayerVolumeStore {
    /**
     * Parse the file as an integer and clamp it to 0..100.
     *
     * A missing file, an unreadable file, or a non-integer returns 100.
     * Values outside 0..100 are clamped. Leading and trailing whitespace is ignored.
     *
     * @return The clamped stored level, or 100 when the read or parse fails.
     *         IO and parse [Exception]s are caught here and do not propagate.
     */
    override fun read(): Int {
        return try {
            Files.readString(path).trim().toInt().coerceIn(0, 100)
        } catch (ex: Exception) {
            100
        }
    }

    /**
     * Create the parent directory if needed and write [level] as a decimal string.
     *
     * [level] is clamped to 0..100. The write is the digits only. An IO failure
     * is ignored here; the caller still has the in-memory level.
     *
     * @param level Level to store. Clamped before it is written.
     */
    override fun write(level: Int) {
        try {
            val file = path
            Files.createDirectories(file.parent)
            Files.writeString(file, level.coerceIn(0, 100).toString())
        } catch (ex: Exception) {
            // The in-memory level still applies for this session.
        }
    }

    /**
     * `LOCALAPPDATA/ScreamingYellowFish/SYF-Media/player-volume.txt`.
     *
     * When `LOCALAPPDATA` is unset or blank, the first segment is `.`, so the
     * file is relative to the process working directory. The path is built on
     * every access.
     *
     * @throws java.nio.file.InvalidPathException When the environment value is not a path [java.nio.file.Path.of] accepts. That exception is not caught here.
     */
    private val path: Path
        get() {
            val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "."
            return Path.of(base, "ScreamingYellowFish", "SYF-Media", "player-volume.txt")
        }
}
