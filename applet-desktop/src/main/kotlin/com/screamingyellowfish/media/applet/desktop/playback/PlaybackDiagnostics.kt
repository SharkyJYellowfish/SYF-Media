/**
 * Redaction and classification of libvlc log lines for [com.screamingyellowfish.media.applet.desktop.DesktopTrace].
 *
 * Neither function owns a player or starts a thread. [VlcAudioSession] calls
 * both from its native log listener, which libvlc may invoke off the playback
 * worker. [StationPlayback] calls [playbackDiagnosticDetail] when it copies a
 * station field into a trace. The functions do not retain the text they see.
 */
package com.screamingyellowfish.media.applet.desktop.playback

/**
 * Text that is safe to put in [com.screamingyellowfish.media.applet.desktop.DesktopTrace].
 * Stream addresses and credentials stay out of the session log. A blank result
 * means the caller should record that the detail was omitted.
 *
 * A null, empty, or whitespace-only [message] returns null. A message whose
 * lowercase form contains `://` or `url=`, or whose original form contains `@`,
 * returns null. That drops addresses and also any other text that happens to
 * contain those characters; it does not parse credentials. Otherwise each
 * whitespace run becomes one space and at most 160 characters are returned.
 * The function does not remove a sensitive substring from an otherwise kept line.
 *
 * @param message Native or station text. May be null.
 * @return A single-line trace fragment, or null when the text is blank or looks like an address.
 * @throws java.util.regex.PatternSyntaxException Not expected. The whitespace pattern is a fixed literal.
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
 *
 * Matching is on the lowercase message, in this order. A hit returns immediately.
 * Cancellation is first, so a line that both cancels and times out is not a failure.
 * Name lookup is next (`no such host is known`, or `cannot resolve ` with the
 * trailing space). Then `http connection failure`, `connection timed out`, or any
 * other `timed out`. Then an `http` status (`http` plus whitespace plus three
 * digits) or the words `http error`. Anything else, including a decoder error,
 * returns null.
 *
 * The returned category is `name-resolution` or `connection`. This function does
 * not return `timeout` or `http`. [StationPlayback] uses those other type strings
 * on separate paths. A timed-out open classified here is `connection`.
 *
 * @param message One native log line. May be null.
 * @return `name-resolution`, `connection`, or null when the line is not a known opening failure.
 * @throws java.util.regex.PatternSyntaxException Not expected. The HTTP status pattern is a fixed literal.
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
