/**
 * Hand-rolled reader for a Radio Browser station JSON array.
 *
 * Purpose: turn the body of `/json/stations/bycountrycodeexact` into [ParsedStationPage]
 * without a JSON library.
 *
 * Role: [RadioBrowserDirectory] calls [RadioBrowserJson.parse] on each 2xx body.
 * [com.screamingyellowfish.media.applet.desktop.radio.RadioBrowserJsonTest] calls it on fixtures.
 * No other production type in this module references it.
 *
 * Collaborators: builds [com.screamingyellowfish.media.engine.Station]. Unknown JSON fields are
 * not stored because only the named fields below are read. There is no I/O.
 *
 * Threading: [RadioBrowserJson] has no fields. [parse] uses only locals, so concurrent calls
 * do not share mutable state.
 */
package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.engine.Station

/**
 * One parsed directory page.
 *
 * [stations] can be shorter than [rawCount] because objects with an empty uuid or name are
 * dropped and a repeated uuid keeps the first object only. [RadioBrowserDirectory] copies both
 * values into [com.screamingyellowfish.media.engine.StationFetchResult].
 *
 * @property stations Kept stations in encounter order.
 * @property rawCount Top-level JSON objects visited, including dropped and duplicate rows.
 */
internal data class ParsedStationPage(
    /** Stations kept after the empty-uuid, empty-name, and duplicate-uuid checks, in encounter order. */
    val stations: List<Station>,
    /** Number of top-level `{...}` objects visited, including objects that were not kept. */
    val rawCount: Int,
)

/**
 * Scanner for a station JSON array. Holds no state.
 *
 * @constructor Stateless. [parse] does not retain the input.
 */
internal object RadioBrowserJson {
    /**
     * Parses [text] as a JSON array of station objects.
     *
     * [text] is trimmed. It must start with `[` and end with `]`, or this throws
     * [IllegalArgumentException] with message `Station directory is not a JSON array.`
     * The scan walks the trimmed text. At each `{` it takes the slice through [matchingBrace],
     * increments the raw count, and keeps [readObject] when that returns non-null and the uuid
     * has not already been kept. Every other character is skipped, including commas and whitespace.
     * The scan does not treat `{` inside a string that sits outside an object as quoted; a `{`
     * at the scan index starts an object.
     *
     * @param text Response body. Leading and trailing whitespace is ignored.
     * @return Kept stations and the number of objects visited.
     * @throws IllegalArgumentException when the trimmed text is not bracketed as an array, or when an object has no closing brace.
     */
    fun parse(text: String): ParsedStationPage {
        val trimmed = text.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            throw IllegalArgumentException("Station directory is not a JSON array.")
        }
        val stations = mutableListOf<Station>()
        val seen = mutableSetOf<String>()
        var rawCount = 0
        var index = 0
        while (index < trimmed.length) {
            if (trimmed[index] == '{') {
                val end = matchingBrace(trimmed, index)
                rawCount++
                val station = readObject(trimmed.substring(index, end + 1))
                if (station != null && seen.add(station.uuid)) {
                    stations += station
                }
                index = end + 1
            } else {
                index++
            }
        }
        return ParsedStationPage(stations, rawCount)
    }

    /**
     * Finds the `}` that closes the object whose `{` is at [start].
     *
     * Brace depth starts at 0 and counts `{` and `}` outside strings. Inside a `"` string,
     * `\\` skips the next character and `"` ends the string. Nested objects are included in
     * the same span. Characters other than quotes and braces do not change the depth.
     *
     * @param text Trimmed array text.
     * @param start Index of the opening `{`.
     * @return Index of the matching `}`.
     * @throws IllegalArgumentException with message `Station object was not closed.` when depth never returns to 0.
     */
    private fun matchingBrace(text: String, start: Int): Int {
        var depth = 0
        var inString = false
        var escape = false
        for (i in start until text.length) {
            val ch = text[i]
            if (inString) {
                when {
                    escape -> escape = false
                    ch == '\\' -> escape = true
                    ch == '"' -> inString = false
                }
                continue
            }
            when (ch) {
                '"' -> inString = true
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) {
                        return i
                    }
                }
            }
        }
        throw IllegalArgumentException("Station object was not closed.")
    }

    /**
     * Reads the station fields this client stores.
     *
     * `stationuuid` and `name` must both be non-empty; otherwise the result is null.
     * `url` becomes [Station.originalUrl]. `url_resolved` is [Station.streamUrl] when non-empty,
     * and `url` is [Station.streamUrl] when `url_resolved` is empty. `countrycode`, `homepage`,
     * `favicon`, `codec`, `tags`, `country`, and `language` are stored from [stringField].
     * `bitrate` comes from [intField]. Fields this function does not name are ignored.
     *
     * @param body One object, including its outer braces.
     * @return The station, or null when uuid or name is empty.
     */
    private fun readObject(body: String): Station? {
        val uuid = stringField(body, "stationuuid")
        val name = stringField(body, "name")
        if (uuid.isEmpty() || name.isEmpty()) {
            return null
        }
        val original = stringField(body, "url")
        val resolved = stringField(body, "url_resolved")
        return Station(
            uuid = uuid,
            name = name,
            countryCode = stringField(body, "countrycode"),
            streamUrl = resolved.ifEmpty { original },
            originalUrl = original,
            homepage = stringField(body, "homepage"),
            faviconUrl = stringField(body, "favicon"),
            codec = stringField(body, "codec"),
            bitrate = intField(body, "bitrate"),
            tags = stringField(body, "tags"),
            country = stringField(body, "country"),
            language = stringField(body, "language"),
        )
    }

    /**
     * Returns the first JSON string or null bound to [name].
     *
     * The match is `"name"` then optional whitespace, `:`, optional whitespace, then either
     * a quoted string that allows backslash escapes or the literal `null`. No match, or an
     * explicit null, returns an empty string. A quoted value is passed to [unescape] without its quotes.
     *
     * @param body Object text searched from the start.
     * @param name Field name. It is escaped as a regex literal.
     * @return The unescaped string, or empty when the field is absent, null, or unmatched.
     */
    private fun stringField(body: String, name: String): String {
        val match = Regex("\"${Regex.escape(name)}\"\\s*:\\s*(\"(?:\\\\.|[^\"\\\\])*\"|null)")
            .find(body)
            ?: return ""
        val raw = match.groupValues[1]
        if (raw == "null") {
            return ""
        }
        return unescape(raw.removeSurrounding("\""))
    }

    /**
     * Returns the first unquoted integer bound to [name], or 0.
     *
     * The match is `"name"` then optional whitespace, `:`, optional whitespace, then an optional
     * minus and digits. Absence, or a token that [String.toIntOrNull] rejects, returns 0.
     * Quoted numbers and JSON null do not match.
     *
     * @param body Object text searched from the start.
     * @param name Field name. It is escaped as a regex literal.
     * @return The parsed int, or 0.
     */
    private fun intField(body: String, name: String): Int {
        val match = Regex("\"${Regex.escape(name)}\"\\s*:\\s*(-?\\d+)").find(body) ?: return 0
        return match.groupValues[1].toIntOrNull() ?: 0
    }

    /**
     * Replaces `\"` with `"`, then `\\` with `\`, then `\/` with `/`, then `\n` with a newline.
     * Other escape sequences are left unchanged. Replacement runs in that order.
     *
     * @param value Quoted field contents, without the surrounding quotes.
     * @return The string after those four replacements.
     */
    private fun unescape(value: String): String {
        return value
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\/", "/")
            .replace("\\n", "\n")
    }
}
