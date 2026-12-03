package com.screamingyellowfish.media.applet.desktop.playback

/**
 * Text that is safe to put in [com.screamingyellowfish.media.applet.desktop.DesktopTrace].
 * Stream addresses and credentials stay out of the session log. A blank result
 * means the caller should record that the detail was omitted.
 */
internal fun playbackDiagnosticDetail(message: String?): String? {
    if (message.isNullOrBlank()) {
        return null
    }
    val lower = message.lowercase()
    if (lower.contains("://") || lower.contains("url=") || message.contains('@')) {
        return null
    }
    return message.replace(Regex("\\s+"), " ").take(160)
}

/**
 * Connection-open failures observed from libvlc before it gives up on the input.
 * "Your input can't be opened" is not included: it also follows other failures.
 * A cancellation while replacing a station is not a failure of the new open.
 * Returns null when the message is not one of those known cases.
 */
internal fun connectionOpeningFailure(message: String?): String? {
    if (message.isNullOrBlank()) {
        return null
    }
    val lower = message.lowercase()
    if (lower.contains("cancellation")) {
        return null
    }
    if (lower.contains("no such host is known") || lower.contains("cannot resolve ")) {
        return "name-resolution"
    }
    if (lower.contains("http connection failure") || lower.contains("connection timed out") || lower.contains("timed out")) {
        return "connection"
    }
    if (Regex("http\\s+\\d{3}").containsMatchIn(lower) || lower.contains("http error")) {
        return "connection"
    }
    return null
}
