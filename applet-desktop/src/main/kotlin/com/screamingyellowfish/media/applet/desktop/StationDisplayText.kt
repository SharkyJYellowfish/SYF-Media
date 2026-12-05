/**
 * Text shown for a station: list subtitle, decade badge, and the playing-screen track line.
 * Directory spelling is kept. Player fields that are only the station name, a URL, or a stream filename are left out.
 */
package com.screamingyellowfish.media.applet.desktop

/**
 * Directory tags as shown under the station name. Blank entries are dropped.
 * The stored text is not rewritten into new genre names.
 *
 * @param tags comma-separated directory tags.
 * @return the remaining tags joined with `", "`. Empty when none remain.
 */
internal fun stationGenreLine(tags: String): String {
    return stationTags(tags).joinToString(", ")
}

/**
 * Station-list subtitle: readable country, readable language, then the directory
 * tags. Empty pieces and their separators are left out. Codec and bitrate are not used.
 *
 * The badge tag is removed from the genre piece, case-insensitively, so it is not repeated.
 *
 * @param country directory country text.
 * @param language directory language text. May list more than one language.
 * @param tags comma-separated directory tags.
 * @return the pieces that are not empty, joined with ` · `.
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

/**
 * Readable language names with case-insensitive duplicates removed. Distinct languages stay.
 *
 * @param value comma-separated directory language text.
 * @return the labels joined with `", "`.
 */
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
 *
 * @param tags comma-separated directory tags.
 * @return the badge, or empty when [stationTags] is empty.
 */
internal fun stationListBadge(tags: String): String {
    val parts = stationTags(tags)
    return parts.firstOrNull { DecadeTag.matches(it) } ?: parts.firstOrNull().orEmpty()
}

/**
 * Splits directory tags on commas, trims each piece, and drops empty pieces.
 *
 * @param tags raw tag field.
 * @return the kept pieces, in order.
 */
private fun stationTags(tags: String): List<String> {
    return tags.split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
}

/**
 * Title-case a fully lowercase directory name. Mixed-case names stay as sent.
 *
 * Comma-separated pieces are trimmed. A word that already contains an uppercase letter is kept.
 * Any other word has its first character title-cased.
 *
 * @param value directory country, language, or similar name.
 * @return the pieces joined with `", "`.
 */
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

/**
 * A decade label such as `80s`, `90s`, `1960s`, or `2000s`.
 * The match is case-insensitive and covers the whole tag: a `19`/`20` century decade, or a short form such as `80s`.
 */
private val DecadeTag = Regex("(?i)^(?:(?:19|20)\\d0s|\\d0s)$")

/**
 * Stream text for the playing screen. Artist and title are shown together when
 * both exist. A single combined value is kept whole. VLC stores the ICY station
 * name in the title field, so a value that is only the station name is not a
 * track and does not hide now-playing. The station name is not split.
 *
 * @param artist player artist field.
 * @param title player title field.
 * @param nowPlaying player now-playing field.
 * @param stationName station name. Compared with the fields after trim, ignoring case. Defaults to empty, which does not match a field.
 * @return artist and title as `"artist - title"` when both remain, otherwise the first remaining field in the order artist, now-playing, title. Empty when none remain.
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

/**
 * Which remaining field [streamNowPlaying] used. Blank when nothing was a track.
 *
 * @param artist player artist field.
 * @param title player title field.
 * @param nowPlaying player now-playing field.
 * @param stationName station name passed through to [trackText].
 * @return `artist-title`, `artist`, `now-playing`, `title`, or `blank`.
 */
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
 *
 * @param artist player artist field.
 * @param title player title field.
 * @param nowPlaying player now-playing field.
 * @param icyTitle ICY title, used only when the player fields yield nothing.
 * @param stationName station name passed through to [streamNowPlaying].
 * @return the player line, or the ICY line when the player line is empty.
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

/**
 * Source label for [playbackTrackText].
 * Player fields win. When those yield nothing, a remaining ICY title is reported as `icy`.
 *
 * @param artist player artist field.
 * @param title player title field.
 * @param nowPlaying player now-playing field.
 * @param icyTitle ICY title used when the player line is empty.
 * @param stationName station name passed through to [streamNowPlaying].
 * @return [streamTextSource] of the player fields when that line is not empty, otherwise `icy` or `blank`.
 */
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

/**
 * Trims a player or ICY field and drops values that are not track text.
 *
 * @param value raw field. Null is treated as empty.
 * @param stationName station name. A non-empty name that equals [value] after trim, ignoring case, is dropped.
 * @return the trimmed text, or empty when it is blank, a stream location, or the station name.
 */
private fun trackText(value: String?, stationName: String): String {
    val text = value?.trim().orEmpty()
    val station = stationName.trim()
    if (text.isEmpty() || isStreamLocation(text) || (station.isNotEmpty() && text.equals(station, ignoreCase = true))) {
        return ""
    }
    return text
}

/**
 * Whether [text] is a stream address or a stream filename rather than a track title.
 * True when the lowercase text contains `://` or `url=`, or the text contains `@`.
 * Otherwise true when the last path segment has an extension in [streamFileExtensions], is at most 120 characters, and contains no space.
 *
 * @param text trimmed field.
 * @return true when the field is treated as a location or filename.
 */
private fun isStreamLocation(text: String): Boolean {
    val lower = text.lowercase()
    if (lower.contains("://") || lower.contains("url=") || text.contains('@')) {
        return true
    }
    val leaf = text.substringAfterLast('/').substringAfterLast('\\').substringBefore('?').substringBefore('#').trim()
    val extension = leaf.substringAfterLast('.', missingDelimiterValue = "").lowercase()
    return extension in streamFileExtensions && leaf.length <= 120 && !leaf.contains(' ')
}

/** Filename extensions [isStreamLocation] treats as a stream leaf. */
private val streamFileExtensions = setOf(
    "mp3", "aac", "ogg", "opus", "flac", "m4a", "m3u", "m3u8", "pls", "wav", "wma", "mp4", "asx",
)

/**
 * Value of an ICY StreamTitle field. Null when that field is absent.
 *
 * @param meta ICY metadata block.
 * @return the trimmed StreamTitle, or null when the field or its closing marker is absent.
 */
internal fun icyStreamTitle(meta: String): String? = icyStreamField(meta, "StreamTitle")

/**
 * Value of an ICY StreamUrl field from the same metadata block. Null when absent.
 *
 * @param meta ICY metadata block.
 * @return the trimmed StreamUrl, or null when the field or its closing marker is absent.
 */
internal fun icyStreamUrl(meta: String): String? = icyStreamField(meta, "StreamUrl")

/**
 * Reads `name='...';` from an ICY metadata block.
 * The search is the literal key and the next `';`. The middle is trimmed. Escapes are not interpreted.
 *
 * @param meta metadata block.
 * @param name field name, such as `StreamTitle`.
 * @return the trimmed value, or null when `name='` or the closing `';` is absent.
 */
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
