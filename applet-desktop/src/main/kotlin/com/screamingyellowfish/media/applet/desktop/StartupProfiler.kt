/**
 * Optional Java Flight Recorder around the embed path.
 * Ordinary runs do not start a recording. Opt in with the property or environment variable named below.
 */
package com.screamingyellowfish.media.applet.desktop

import jdk.jfr.Configuration
import jdk.jfr.Recording
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.atomic.AtomicReference

/**
 * Opt-in JFR around addNotify. Session a6c29a00 showed Recording.start()
 * retransforming classes on the EDT (~529 ms setup, ~285 ms dump) inside the
 * embed path. Ordinary runs keep only elapsed-time spans.
 *
 * Enable with SYF_PROFILE_ADDNOTIFY=1 or -Dsyf.profile.addNotify=true.
 */
internal object StartupProfiler {
    /** The armed recording, or null when profiling is off or the recording has been taken. */
    private val recording = AtomicReference<Recording?>(null)

    /**
     * Whether this process asked for the addNotify profile.
     *
     * @return true when `syf.profile.addNotify` is `true`, or when `SYF_PROFILE_ADDNOTIFY` is `1` or `true` ignoring case.
     */
    fun enabled(): Boolean {
        if (System.getProperty("syf.profile.addNotify") == "true") {
            return true
        }
        val env = System.getenv("SYF_PROFILE_ADDNOTIFY") ?: return false
        return env == "1" || env.equals("true", ignoreCase = true)
    }

    /**
     * Starts a daemon that arms a recording when [enabled] is true.
     * Returns immediately when profiling is off or a recording is already stored.
     * The daemon uses the JFR `profile` configuration when that configuration loads, otherwise a short manual set.
     * A race that finds another recording already stored closes the extra one. A failure is traced and not rethrown.
     */
    fun startIfEnabled() {
        if (!enabled()) {
            return
        }
        if (recording.get() != null) {
            return
        }
        Thread({
            try {
                val config = try {
                    Configuration.getConfiguration("profile")
                } catch (_: Exception) {
                    null
                }
                val rec = if (config != null) {
                    Recording(config)
                } else {
                    Recording().apply {
                        enable("jdk.ExecutionSample").withPeriod(Duration.ofMillis(10))
                        enable("jdk.NativeMethodSample").withPeriod(Duration.ofMillis(20))
                        enable("jdk.JavaMonitorWait")
                        enable("jdk.ThreadPark")
                        enable("jdk.ClassLoad")
                        enable("jdk.NativeLibraryLoad")
                    }
                }
                rec.name = "syf-addNotify"
                rec.start()
                if (recording.compareAndSet(null, rec)) {
                    DesktopTrace.event(
                        "startup profile jfr armed",
                        "settings=${config?.name ?: "manual-sample"} thread=${Thread.currentThread().name}",
                    )
                } else {
                    rec.close()
                }
            } catch (ex: Exception) {
                DesktopTrace.event("startup profile jfr unavailable", ex.javaClass.simpleName + ": " + ex.message)
            }
        }, "startup-jfr").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Stops the armed recording on a daemon and writes `addNotify-session-<session>.jfr`.
     * The directory is `%LOCALAPPDATA%/ScreamingYellowFish/SYF-Media/logs`, or `./ScreamingYellowFish/SYF-Media/logs` when `LOCALAPPDATA` is unset.
     * No-op when nothing is armed. If [shutdown] takes the recording first, this returns without a dump.
     */
    fun finishAsync() {
        val rec = recording.getAndSet(null) ?: return
        Thread({
            try {
                rec.stop()
                val dir = Path.of(
                    System.getenv("LOCALAPPDATA") ?: ".",
                    "ScreamingYellowFish",
                    "SYF-Media",
                    "logs",
                )
                Files.createDirectories(dir)
                val dump = dir.resolve("addNotify-session-${DesktopTrace.sessionId()}.jfr")
                rec.dump(dump)
                DesktopTrace.event("startup profile jfr dump", "path=$dump")
            } catch (ex: Exception) {
                DesktopTrace.event("startup profile jfr dump failed", ex.javaClass.simpleName + ": " + ex.message)
            } finally {
                rec.close()
            }
        }, "startup-jfr-dump").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Closes the armed recording without dumping it.
     * No-op when nothing is armed. Exceptions from [Recording.close] are ignored.
     * If this takes the reference, [finishAsync] does not dump that recording.
     */
    fun shutdown() {
        val rec = recording.getAndSet(null) ?: return
        try {
            rec.close()
        } catch (_: Exception) {
        }
    }
}
