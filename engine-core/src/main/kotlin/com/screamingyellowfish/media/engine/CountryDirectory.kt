package com.screamingyellowfish.media.engine

import java.text.Normalizer

/**
 * Country names supplied to the Web Radio applet.
 * The engine depends on this boundary, not on a file path or a process working directory.
 */
interface CountryDirectory {
    fun load(): CountryDirectorySnapshot
}

data class Country(
    val code: String,
    val name: String,
)

/**
 * A loaded directory. [error] is empty when [countries] can be shown.
 * The message is host-visible when the packaged resource is missing or invalid.
 */
data class CountryDirectorySnapshot(
    val countries: List<Country>,
    val error: String?,
)

/**
 * Reads countries.json from the engine classpath once for this instance.
 * Accent marks are ignored while sorting so Türkiye stays with the other T names.
 */
class ClasspathCountryDirectory : CountryDirectory {
    private var snapshot: CountryDirectorySnapshot? = null

    override fun load(): CountryDirectorySnapshot {
        snapshot?.let { return it }
        val loaded = read()
        snapshot = loaded
        return loaded
    }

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

    private fun sortKey(name: String): String {
        val decomposed = Normalizer.normalize(name, Normalizer.Form.NFD)
        return decomposed.replace(MarkPattern, "").lowercase()
    }

    private companion object {
        const val ResourcePath = "/countries.json"
        const val MissingMessage = "Country directory is not available."
        const val InvalidMessage = "Country directory could not be read."
        val MarkPattern = Regex("\\p{M}+")
    }
}

/**
 * Accepts the packaged array of code/name objects and rejects anything else.
 */
internal object CountryJson {
    private val entryPattern = Regex("\\{[^{}]*}")
    private val codePattern = Regex("\"code\"\\s*:\\s*\"([^\"]*)\"")
    private val namePattern = Regex("\"name\"\\s*:\\s*\"([^\"]*)\"")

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
