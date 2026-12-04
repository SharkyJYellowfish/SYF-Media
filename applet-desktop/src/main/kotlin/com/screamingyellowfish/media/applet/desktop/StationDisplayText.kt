package com.screamingyellowfish.media.applet.desktop

/**
 * Directory tags as shown under the station name. Blank entries are dropped.
 * The stored text is not rewritten into new genre names.
 */
internal fun stationGenreLine(tags: String): String {
    return stationTags(tags).joinToString(", ")
}

/**
 * Station-list subtitle: readable country, readable language, then the directory
 * tags. Empty pieces and their separators are left out. Codec and bitrate are not used.
 */
internal fun stationListSecondary(country: String, language: String, tags: String): String {
    val badge = stationListBadge(tags)
    val genres = stationTags(tags)
        .filter { !it.equals(badge, ignoreCase = true) }
        .joinToString(", ")
    return listOf(readableDirectoryName(country), readableLanguageList(language), genres)
        .filter { it.isNotEmpty() }
        .joinToString(" · ")
}

/** Readable language names with case-insensitive duplicates removed. Distinct languages stay. */
internal fun readableLanguageList(value: String): String {
    val seen = linkedSetOf<String>()
    val labels = mutableListOf<String>()
    for (part in value.split(',')) {
        val label = readableDirectoryName(part)
        if (label.isNotEmpty() && seen.add(label.lowercase())) {
            labels += label
        }
    }
    return labels.joinToString(", ")
}

/**
 * Right-hand station-list label. The first decade tag wins (`80s`, `90s`, `1960s`, `2000s`).
 * With no decade, the first tag is used. Spelling stays as the directory sent it.
 * An empty tag list leaves the label blank.
 */
internal fun stationListBadge(tags: String): String {
    val parts = stationTags(tags)
    return parts.firstOrNull { DecadeTag.matches(it) } ?: parts.firstOrNull().orEmpty()
}

private fun stationTags(tags: String): List<String> {
    return tags.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}

/** Title-case a fully lowercase directory name. Mixed-case names stay as sent. */
internal fun readableDirectoryName(value: String): String {
    return value.trim()
        .split(Regex("\\s*,\\s*"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .joinToString(", ") { phrase ->
            phrase.split(' ').joinToString(" ") { word ->
                if (word.any { it.isUpperCase() }) word
                else word.replaceFirstChar { it.titlecase() }
            }
        }
}

private val DecadeTag = Regex("(?i)^(?:(?:19|20)\\d0s|\\d0s)$")

/**
 * Stream text for the playing screen. Artist and title are shown together when
 * both exist. A single combined value is kept whole. VLC stores the ICY station
 * name in the title field, so a value that is only the station name is not a
 * track and does not hide now-playing. The station name is not split.
 */
internal fun streamNowPlaying(
    artist: String?,
    title: String?,
    nowPlaying: String?,
    stationName: String = "",
): String {
    val artistText = trackText(artist, stationName)
    val titleText = trackText(title, stationName)
    if (artistText.isNotEmpty() && titleText.isNotEmpty()) {
        return "$artistText - $titleText"
    }
    if (artistText.isNotEmpty()) {
        return artistText
    }
    val current = trackText(nowPlaying, stationName)
    if (current.isNotEmpty()) {
        return current
    }
    return titleText
}

/** Which remaining field [streamNowPlaying] used. Blank when nothing was a track. */
internal fun streamTextSource(
    artist: String?,
    title: String?,
    nowPlaying: String?,
    stationName: String = "",
): String {
    val artistText = trackText(artist, stationName)
    val titleText = trackText(title, stationName)
    val current = trackText(nowPlaying, stationName)
    return when {
        artistText.isNotEmpty() && titleText.isNotEmpty() -> "artist-title"
        artistText.isNotEmpty() -> "artist"
        current.isNotEmpty() -> "now-playing"
        titleText.isNotEmpty() -> "title"
        else -> "blank"
    }
}

/**
 * Player fields first. A filename or station name left by VLC does not count,
 * so the ICY track can show. The ICY value is not split.
 */
internal fun playbackTrackText(
    artist: String?,
    title: String?,
    nowPlaying: String?,
    icyTitle: String?,
    stationName: String = "",
): String {
    val fromPlayer = streamNowPlaying(artist, title, nowPlaying, stationName)
    if (fromPlayer.isNotEmpty()) {
        return fromPlayer
    }
    return streamNowPlaying(null, null, icyTitle, stationName)
}

internal fun playbackTrackSource(
    artist: String?,
    title: String?,
    nowPlaying: String?,
    icyTitle: String?,
    stationName: String = "",
): String {
    val fromPlayer = streamNowPlaying(artist, title, nowPlaying, stationName)
    if (fromPlayer.isNotEmpty()) {
        return streamTextSource(artist, title, nowPlaying, stationName)
    }
    val fromIcy = streamNowPlaying(null, null, icyTitle, stationName)
    return if (fromIcy.isEmpty()) "blank" else "icy"
}

private fun trackText(value: String?, stationName: String): String {
    val text = value?.trim().orEmpty()
    val station = stationName.trim()
    if (text.isEmpty() || isStreamLocation(text) || (station.isNotEmpty() && text.equals(station, ignoreCase = true))) {
        return ""
    }
    return text
}

private fun isStreamLocation(text: String): Boolean {
    val lower = text.lowercase()
    if (lower.contains("://") || lower.contains("url=") || text.contains('@')) {
        return true
    }
    val leaf = text.substringAfterLast('/').substringAfterLast('\\').substringBefore('?').substringBefore('#').trim()
    val extension = leaf.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    return extension in streamFileExtensions && leaf.length <= 120 && !leaf.contains(' ')
}

private val streamFileExtensions = setOf(
    "mp3", "aac", "ogg", "opus", "flac", "m4a", "m3u", "m3u8", "pls", "wav", "wma", "mp4", "asx",
)

/** Value of an ICY StreamTitle field. Null when that field is absent. */
internal fun icyStreamTitle(meta: String): String? = icyStreamField(meta, "StreamTitle")

/** Value of an ICY StreamUrl field from the same metadata block. Null when absent. */
internal fun icyStreamUrl(meta: String): String? = icyStreamField(meta, "StreamUrl")

private fun icyStreamField(meta: String, name: String): String? {
    val key = "$name='"
    val start = meta.indexOf(key)
    if (start < 0) {
        return null
    }
    val from = start + key.length
    val end = meta.indexOf("';", from)
    if (end < 0) {
        return null
    }
    return meta.substring(from, end).trim()
}
