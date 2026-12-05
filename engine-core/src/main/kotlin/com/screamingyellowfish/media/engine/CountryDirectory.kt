/**
 * Packaged country names for [Engine]. This is not the radio-browser station
 * directory. [StationCatalog] stores station pages a caller supplies; it does
 * not fetch them.
 */
package com.screamingyellowfish.media.engine

import java.text.Normalizer

/**
 * Country names supplied to the Web Radio applet.
 * The engine depends on this boundary, not on a file path or a process working directory.
 */
interface CountryDirectory {
    /**
     * Returns the cached snapshot after the first successful or failed read.
     * Later calls do not re-read the resource. Safe to call on the thread that owns the engine.
     */
    fun load(): CountryDirectorySnapshot
}

/**
 * One packaged country. [code] is the selection suffix after `country-`.
 * [name] is the label sorted with accents stripped.
 */
data class Country(
    /** Country code stored in countries.json. Not validated as ISO here. */
    val code: String,
    /** Display name. Not empty for entries accepted by [CountryJson]. */
    val name: String,
)

/**
 * A loaded directory. [error] is null when [countries] can be shown.
 * A non-null message is host-visible when the packaged resource is missing or invalid.
 * An empty list is not a success; the parser rejects it.
 */
data class CountryDirectorySnapshot(
    /** Countries in accent-insensitive order. Empty when [error] is non-null. */
    val countries: List<Country>,
    /** Failure text, or null when [countries] is usable. Not an empty string on success. */
    val error: String?,
)

/**
 * Reads countries.json from the engine classpath once for this instance.
 * Accent marks are ignored while sorting so Türkiye stays with the other T names.
 */
class ClasspathCountryDirectory : CountryDirectory {
    /** First read, kept for the life of this instance. Null until [load] runs. */
    private var snapshot: CountryDirectorySnapshot? = null

    /**
     * Reads [ResourcePath] once. A missing or invalid file is cached as a snapshot
     * with a non-null error, so a later [load] does not retry the classpath.
     */
    override fun load(): CountryDirectorySnapshot {
        snapshot?.let { return it }
        val loaded = read()
        snapshot = loaded
        return loaded
    }

    /**
     * Opens the classpath resource and parses it. Does not cache.
     * [RuntimeException] from [CountryJson] becomes the invalid-directory snapshot.
     */
    private fun read(): CountryDirectorySnapshot {
        val stream = javaClass.getResourceAsStream(ResourcePath)
            ?: return CountryDirectorySnapshot(emptyList(), MissingMessage)
        return try {
            val text = stream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val countries = CountryJson.parse(text).sortedBy { sortKey(it.name) }
            CountryDirectorySnapshot(countries, null)
        } catch (_: RuntimeException) {
            CountryDirectorySnapshot(emptyList(), InvalidMessage)
        }
    }

    /**
     * Lowercase name with Unicode marks removed, so Türkiye sorts with T.
     * The displayed name is unchanged.
     */
    private fun sortKey(name: String): String {
        val decomposed = Normalizer.normalize(name, Normalizer.Form.NFD)
        return decomposed.replace(MarkPattern, "").lowercase()
    }

    /** Classpath path, the two read-failure messages, and the mark pattern [sortKey] removes. */
    private companion object {
        /** Classpath path of the packaged country array. */
        const val ResourcePath = "/countries.json"
        /** Snapshot error when the resource stream is absent. */
        const val MissingMessage = "Country directory is not available."
        /** Snapshot error when the bytes are not the expected array. */
        const val InvalidMessage = "Country directory could not be read."
        /** Combining marks stripped from the sort key. */
        val MarkPattern = Regex("\\p{M}+")
    }
}

/**
 * Accepts the packaged array of code/name objects and rejects anything else.
 */
internal object CountryJson {
    /** One flat JSON object. Nested braces are not matched. */
    private val entryPattern = Regex("\\{[^{}]*}")
    /** Captures the code string. Escapes inside the string are not decoded. */
    private val codePattern = Regex("\"code\"\\s*:\\s*\"([^\"]*)\"")
    /** Captures the name string. Escapes inside the string are not decoded. */
    private val namePattern = Regex("\"name\"\\s*:\\s*\"([^\"]*)\"")

    /**
     * Parses a JSON array of `{"code","name"}` objects with a small pattern, not a JSON library.
     * Objects nested inside strings are not supported; the packaged file has none.
     *
     * @param text Full resource text.
     * @return Non-empty country list.
     * @throws IllegalArgumentException when the text is not an array, an entry lacks code or name, or the array is empty.
     */
    fun parse(text: String): List<Country> {
        val trimmed = text.trim()
        if (!trimmed.startsWith("[") || !trimmed.endsWith("]")) {
            throw IllegalArgumentException("Country directory is not a JSON array.")
        }

        val countries = entryPattern.findAll(trimmed).map { match ->
            val body = match.value
            val code = codePattern.find(body)?.groupValues?.get(1)?.trim().orEmpty()
            val name = namePattern.find(body)?.groupValues?.get(1)?.trim().orEmpty()
            if (code.isEmpty() || name.isEmpty()) {
                throw IllegalArgumentException("A country entry is incomplete.")
            }
            Country(code, name)
        }.toList()

        if (countries.isEmpty()) {
            throw IllegalArgumentException("Country directory is empty.")
        }
        return countries
    }
}
