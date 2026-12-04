package com.screamingyellowfish.media.applet.desktop.radio

import com.screamingyellowfish.media.engine.Station

/**
 * Maps Radio Browser station JSON. Unknown fields are ignored. Entries without
 * a UUID or name are dropped. Duplicate UUIDs keep the first occurrence.
 */
internal data class ParsedStationPage(
    val stations: List<Station>,
    val rawCount: Int,
)

internal object RadioBrowserJson {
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

    private fun intField(body: String, name: String): Int {
        val match = Regex("\"${Regex.escape(name)}\"\\s*:\\s*(-?\\d+)").find(body) ?: return 0
        return match.groupValues[1].toIntOrNull() ?: 0
    }

    private fun unescape(value: String): String {
        return value
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
            .replace("\\/", "/")
            .replace("\\n", "\n")
    }
}
