/**
 * Source-level diagnostic gates for the desktop applet.
 *
 * Each control is an integer in this source file. `0` emits nothing for that
 * category. Set the initializer to `1` and rebuild the applet to emit the
 * existing lines. These are not environment variables, and the WPF host has
 * its own copies in `HostTrace` because the two processes do not share fields.
 *
 * Protocol writes do not read these values: `DesktopTrace.progress`,
 * `applet-desktop: listening`, `applet-desktop: ready`, `applet-desktop: request-hide`,
 * and stdout JSON stay on their existing paths.
 *
 * [avatarTraceLevel] in `AlbumArtwork.kt` gates album-artwork lines.
 * [logoTraceLevel] in `StationLogo.kt` gates station-logo and scheduler lines.
 * Both default to 0 and stay independent of the controls below.
 */
package com.screamingyellowfish.media.applet.desktop

/**
 * Startup, warmup, embedding, sizing, and handshake diagnostics.
 * 0 emits nothing. Set to 1 and rebuild to emit those lines.
 * Profile file-location announcements use this same gate. Profile files still write when `SYF_PROFILE` is set.
 */
internal var startupTraceLevel: Int = 0

/**
 * Navigation diagnostics. 0 emits nothing. Set to 1 and rebuild to emit them.
 * A navigation result with `success=false` is still emitted.
 */
internal var navigationTraceLevel: Int = 0

/**
 * Directory discovery, cache, server selection, requests, attempts, batches, and successful completion.
 * 0 emits nothing for that routine traffic. Set to 1 and rebuild to emit it.
 * `directory terminal failure` is still emitted. Intermediate retries stay off with this control.
 */
internal var directoryTraceLevel: Int = 0

/**
 * Ordinary playback and metadata diagnostics.
 * 0 emits nothing. Set to 1 and rebuild to emit playing, opening, metadata, and retry scheduling.
 * Terminal playback failures do not read this value.
 */
internal var playbackTraceLevel: Int = 0

/**
 * Emits [name] only when [startupTraceLevel] is positive.
 * [extra] is not called when the control is off.
 */
internal inline fun traceStartup(name: String, extra: () -> String = { "" }) {
    if (startupTraceLevel <= 0) {
        return
    }
    val detail = extra()
    if (detail.isEmpty()) {
        DesktopTrace.event(name)
    } else {
        DesktopTrace.event(name, detail)
    }
}

/**
 * Emits [name] when [failed] is true or [navigationTraceLevel] is positive.
 * [extra] is not called when the line is suppressed.
 */
internal inline fun traceNavigation(name: String, failed: Boolean = false, extra: () -> String = { "" }) {
    if (!failed && navigationTraceLevel <= 0) {
        return
    }
    val detail = extra()
    if (detail.isEmpty()) {
        DesktopTrace.event(name)
    } else {
        DesktopTrace.event(name, detail)
    }
}

/**
 * Emits [name] only when [playbackTraceLevel] is positive.
 * [extra] is not called when the control is off.
 */
internal inline fun tracePlayback(name: String, extra: () -> String = { "" }) {
    if (playbackTraceLevel <= 0) {
        return
    }
    val detail = extra()
    if (detail.isEmpty()) {
        DesktopTrace.event(name)
    } else {
        DesktopTrace.event(name, detail)
    }
}
