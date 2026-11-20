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
    private val recording = AtomicReference<Recording?>(null)

    fun enabled(): Boolean {
        if (System.getProperty("syf.profile.addNotify") == "true") {
            return true
        }
        val env = System.getenv("SYF_PROFILE_ADDNOTIFY") ?: return false
        return env == "1" || env.equals("true", ignoreCase = true)
    }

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

    fun shutdown() {
        val rec = recording.getAndSet(null) ?: return
        try {
            rec.close()
        } catch (_: Exception) {
        }
    }
}
