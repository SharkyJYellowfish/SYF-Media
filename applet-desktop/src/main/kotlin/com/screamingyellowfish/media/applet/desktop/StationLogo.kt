package com.screamingyellowfish.media.applet.desktop

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

internal data class StationLogoRequest(
    val uuid: String,
    val name: String,
    val faviconUrl: String,
    val homepage: String,
)

internal data class ResolvedLogo(
    val bytes: ByteArray,
    val source: String,
)

internal class LogoFetch(
    val status: Int,
    val contentType: String,
    val bytes: ByteArray,
    val finalUrl: String,
    val transient: Boolean,
    val error: String,
    val retryAfterMs: Long = 0,
)

internal interface LogoCache {
    fun read(uuid: String, signature: String): ByteArray?

    fun write(uuid: String, signature: String, bytes: ByteArray)
}

/**
 * Directory favicon first. A homepage icon is used only when that page
 * identifies the station, so a parked or unrelated site cannot supply artwork.
 * Successful bytes are cached. Transient transport failures are tried once more.
 * [cancelled] stops the attempt so a newer station is not kept waiting.
 */
internal fun resolveStationLogo(
    request: StationLogoRequest,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cache: LogoCache,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit = { Thread.sleep(it) },
): ResolvedLogo? {
    if (cancelled()) {
        return null
    }
    val signature = logoSignature(request)
    if (request.uuid.isNotEmpty()) {
        val stored = cache.read(request.uuid, signature)
        if (stored != null && stored.isNotEmpty()) {
            return ResolvedLogo(stored, "cache")
        }
    }
    val favicon = request.faviconUrl.trim()
    if (favicon.isNotEmpty()) {
        val image = fetchLogoImage(favicon, "directory", fetch, cancelled, pause)
        if (cancelled()) {
            return null
        }
        if (image != null) {
            store(cache, request, signature, image)
            return ResolvedLogo(image, "directory")
        }
    }
    val homepage = request.homepage.trim()
    if (homepage.isEmpty()) {
        if (favicon.isEmpty()) {
            DesktopTrace.event("playback logo", "result=missing")
        }
        return null
    }
    val page = fetchReady(homepage, fetch, cancelled, pause) ?: return null
    if (cancelled()) {
        return null
    }
    val direct = logoImageBytes(page)
    if (direct != null && sameSite(homepage, page.finalUrl)) {
        store(cache, request, signature, direct)
        return ResolvedLogo(direct, "site-icon")
    }
    if (!pageIsHtml(page)) {
        traceFetchFailure(page, "site-icon")
        return null
    }
    val html = page.bytes.toString(Charsets.UTF_8)
    val host = runCatching { URI(page.finalUrl).host }.getOrNull().orEmpty()
    if (!siteIdentifiesStation(request.name, host, html)) {
        DesktopTrace.event("playback logo", "result=unrelated-site")
        return null
    }
    val base = runCatching { URI(page.finalUrl) }.getOrNull() ?: return null
    val icons = iconLinks(html, base).ifEmpty { manifestIcons(html, base, fetch, cancelled, pause) }
    for (icon in icons) {
        if (cancelled()) {
            return null
        }
        val image = fetchLogoImage(icon, "site-icon", fetch, cancelled, pause)
        if (image != null) {
            store(cache, request, signature, image)
            return ResolvedLogo(image, "site-icon")
        }
    }
    return null
}

internal fun siteIdentifiesStation(name: String, host: String, html: String): Boolean {
    val tokens = stationTokens(name)
    if (tokens.isEmpty()) {
        return false
    }
    val title = tagText(html, "title")
    val named = metaContent(html, "og:site_name") + " " + metaContent(html, "application-name")
    val body = visibleText(html).take(4_000)
    val hostFlat = host.lowercase().filter { it.isLetterOrDigit() }
    val haystack = "$hostFlat $title $named $body".lowercase()
    return tokens.any { haystack.contains(it) }
}

internal fun stationTokens(name: String): List<String> {
    return name.lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 4 && it !in LogoStopWords }
        .distinct()
}

internal fun iconLinks(html: String, base: URI): List<String> {
    val ranked = mutableListOf<Pair<Int, String>>()
    for (tag in tagsNamed(html, "link")) {
        val rel = attr(tag, "rel").lowercase()
        val href = decodeHref(attr(tag, "href"))
        if (href.isBlank() || !rel.contains("icon")) {
            continue
        }
        val absolute = absoluteHttp(base, href) ?: continue
        val rank = when {
            rel.contains("apple-touch-icon") -> 0
            href.contains(".png") || href.contains(".jpg") || href.contains(".jpeg") || href.contains(".webp") -> 1
            else -> 2
        }
        ranked += rank to absolute
    }
    return ranked.sortedBy { it.first }.map { it.second }.distinct()
}

internal fun logoImageBytes(fetch: LogoFetch): ByteArray? {
    if (fetch.error.isNotEmpty() || fetch.status !in 200..299 || fetch.bytes.isEmpty()) {
        return null
    }
    val type = fetch.contentType
    if (type == "image/svg+xml" || type.startsWith("text/")) {
        return null
    }
    val png = embeddedPng(fetch.bytes)
    if (png != null) {
        return png
    }
    if (looksLikeMarkup(fetch.bytes)) {
        return null
    }
    if (type.startsWith("image/") || looksLikeBitmap(fetch.bytes)) {
        return fetch.bytes
    }
    return null
}

internal fun embeddedPng(bytes: ByteArray): ByteArray? {
    if (bytes.size < 6 || bytes[0].toInt() != 0 || bytes[1].toInt() != 0) {
        return null
    }
    if (u16(bytes, 2) != 1) {
        return null
    }
    val count = u16(bytes, 4)
    var best: ByteArray? = null
    for (index in 0 until count) {
        val entry = 6 + index * 16
        if (entry + 16 > bytes.size) {
            break
        }
        val size = u32(bytes, entry + 8)
        val offset = u32(bytes, entry + 12)
        if (size <= 0 || offset < 0 || offset > bytes.size || size > bytes.size - offset) {
            continue
        }
        val image = bytes.copyOfRange(offset, offset + size)
        if (image.size >= 8 && image[0] == 0x89.toByte() && image[1] == 0x50.toByte()) {
            if (best == null || image.size > best.size) {
                best = image
            }
        }
    }
    return best
}

internal fun httpFetch(
    url: String,
    cancelled: () -> Boolean,
    slot: AtomicReference<HttpURLConnection?>?,
    accept: String = "image/*,*/*;q=0.1",
    userAgent: String = LOGO_USER_AGENT,
): LogoFetch {
    var current = url.trim()
    val scheme = current.substringBefore(':', missingDelimiterValue = "").lowercase()
    if (scheme != "http" && scheme != "https") {
        DesktopTrace.event("playback logo", "result=rejected-scheme")
        return LogoFetch(0, "", ByteArray(0), current, false, "rejected-scheme")
    }
    var redirects = 0
    while (redirects <= MAX_LOGO_REDIRECTS) {
        if (cancelled()) {
            return LogoFetch(0, "", ByteArray(0), current, false, "cancelled")
        }
        val connection = openLogo(current) ?: return LogoFetch(0, "", ByteArray(0), current, true, "IOException")
        slot?.set(connection)
        try {
            connection.instanceFollowRedirects = false
            connection.connectTimeout = LOGO_TIMEOUT_MS
            connection.readTimeout = LOGO_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", userAgent)
            connection.setRequestProperty("Accept", accept)
            val status = connection.responseCode
            if (status == 301 || status == 302 || status == 303 || status == 307 || status == 308) {
                val location = connection.getHeaderField("Location").orEmpty()
                val next = absoluteHttp(URI(current), location)
                if (next == null) {
                    DesktopTrace.event("playback logo", "result=rejected-scheme")
                    return LogoFetch(status, "", ByteArray(0), current, false, "rejected-scheme")
                }
                current = next
                redirects++
                continue
            }
            val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (status !in 200..299) {
                val transient = status == 408 || status == 429 || status in 500..599
                return LogoFetch(status, type, ByteArray(0), current, transient, "", retryAfterMillis(connection))
            }
            val stream = connection.inputStream
            val bytes = stream.use { input ->
                val buffer = ByteArrayOutputStream()
                val chunk = ByteArray(8_192)
                var total = 0
                while (!cancelled()) {
                    val read = input.read(chunk)
                    if (read < 0) {
                        break
                    }
                    total += read
                    if (total > MAX_LOGO_BYTES) {
                        return LogoFetch(status, type, ByteArray(0), current, false, "too-large")
                    }
                    buffer.write(chunk, 0, read)
                }
                if (cancelled()) {
                    return LogoFetch(status, type, ByteArray(0), current, false, "cancelled")
                }
                buffer.toByteArray()
            }
            if (bytes.isEmpty()) {
                return LogoFetch(status, type, bytes, current, false, "empty")
            }
            return LogoFetch(status, type, bytes, current, false, "")
        } catch (ex: Exception) {
            if (cancelled()) {
                return LogoFetch(0, "", ByteArray(0), current, false, "cancelled")
            }
            return LogoFetch(0, "", ByteArray(0), current, ex is IOException, ex.javaClass.simpleName)
        } finally {
            slot?.compareAndSet(connection, null)
            connection.disconnect()
        }
    }
    return LogoFetch(0, "", ByteArray(0), current, false, "redirect")
}

internal class FileLogoCache(private val root: Path) : LogoCache {
    override fun read(uuid: String, signature: String): ByteArray? {
        if (!safeLogoId(uuid)) {
            return null
        }
        return try {
            val signaturePath = root.resolve("$uuid.sig")
            val imagePath = root.resolve("$uuid.img")
            if (!Files.isRegularFile(signaturePath) || !Files.isRegularFile(imagePath)) {
                return null
            }
            if (Files.readString(signaturePath).trim() != signature) {
                return null
            }
            val bytes = Files.readAllBytes(imagePath)
            if (bytes.isEmpty() || bytes.size > MAX_LOGO_BYTES) null else bytes
        } catch (_: Exception) {
            null
        }
    }

    override fun write(uuid: String, signature: String, bytes: ByteArray) {
        if (!safeLogoId(uuid) || bytes.isEmpty() || bytes.size > MAX_LOGO_BYTES) {
            return
        }
        try {
            Files.createDirectories(root)
            Files.write(root.resolve("$uuid.img"), bytes)
            Files.writeString(root.resolve("$uuid.sig"), signature)
        } catch (_: Exception) {
        }
    }
}

internal fun productionResolve(
    request: StationLogoRequest,
    cancelled: () -> Boolean,
    slot: AtomicReference<HttpURLConnection?>,
): ResolvedLogo? {
    return resolveStationLogo(
        request = request,
        fetch = { url, stop -> httpFetch(url, stop, slot) },
        cache = productionLogoCache(),
        cancelled = cancelled,
    )
}

internal fun productionLogoCache(): LogoCache {
    val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "."
    return FileLogoCache(Path.of(base, "ScreamingYellowFish", "SYF-Media", "logos"))
}

internal fun productionArtworkCache(): LogoCache {
    val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "."
    return FileLogoCache(Path.of(base, "ScreamingYellowFish", "SYF-Media", "artwork"))
}

/**
 * Image bytes for a cover address the current track supplied. A page, an SVG,
 * or a failed download returns null. The result is cached apart from station logos.
 */
internal fun resolveTrackArtwork(
    url: String,
    cache: LogoCache,
    cancelled: () -> Boolean,
    slot: AtomicReference<HttpURLConnection?>?,
    fetch: (String, () -> Boolean) -> LogoFetch = { address, stop -> httpFetch(address, stop, slot) },
    pause: (Long) -> Unit = { Thread.sleep(it) },
): ByteArray? {
    val trimmed = url.trim()
    val scheme = trimmed.substringBefore(':', missingDelimiterValue = "").lowercase()
    if (scheme != "http" && scheme != "https") {
        return null
    }
    val key = artworkCacheKey(trimmed)
    cache.read(key, key)?.let { return it }
    val fetched = artworkFetch(trimmed, fetch, cancelled, pause) ?: return null
    val image = logoImageBytes(fetched)
    if (image == null) {
        DesktopTrace.event(
            "playback artwork",
            "result=unusable status=${fetched.status} type=${fetched.contentType.ifBlank { "unknown" }}",
        )
        return null
    }
    if (cancelled()) {
        return null
    }
    cache.write(key, key, image)
    DesktopTrace.event("playback artwork", "result=displayed bytes=${image.size}")
    return image
}

internal fun artworkCacheKey(url: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(url.trim().toByteArray(Charsets.UTF_8))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun artworkFetch(
    url: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
): LogoFetch? {
    var attempt = 0
    var last: LogoFetch? = null
    while (attempt < 2) {
        if (cancelled()) {
            return null
        }
        val result = fetch(url, cancelled)
        last = result
        if (result.error == "cancelled" || cancelled()) {
            return null
        }
        if (result.transient && attempt == 0) {
            DesktopTrace.event("playback artwork", "result=retry error=${result.error.ifBlank { "status=${result.status}" }}")
            var waited = 0
            while (waited < LOGO_RETRY_MS) {
                if (cancelled()) {
                    return null
                }
                pause(50)
                waited += 50
            }
            attempt++
            continue
        }
        return result
    }
    return last
}

internal fun logoSignature(request: StationLogoRequest): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(request.faviconUrl.trim().toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(request.homepage.trim().toByteArray(Charsets.UTF_8))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

private fun fetchLogoImage(
    url: String,
    source: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
): ByteArray? {
    val result = fetchReady(url, fetch, cancelled, pause) ?: return null
    val image = logoImageBytes(result)
    if (image != null) {
        return image
    }
    traceFetchFailure(result, source)
    return null
}

private fun fetchReady(
    url: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
): LogoFetch? {
    var attempt = 0
    var last: LogoFetch? = null
    while (attempt < 2) {
        if (cancelled()) {
            return null
        }
        val result = fetch(url, cancelled)
        last = result
        if (result.error == "cancelled" || cancelled()) {
            return null
        }
        if (result.transient && attempt == 0) {
            val detail = result.error.ifBlank { "status=${result.status}" }
            DesktopTrace.event("playback logo", "result=retry error=$detail")
            var waited = 0
            while (waited < LOGO_RETRY_MS) {
                if (cancelled()) {
                    return null
                }
                val step = 50L
                pause(step)
                waited += step.toInt()
            }
            attempt++
            continue
        }
        return result
    }
    return last
}

private fun traceFetchFailure(result: LogoFetch, source: String) {
    val detail = when {
        result.error == "too-large" -> "result=too-large source=$source"
        result.error == "empty" -> "result=empty source=$source"
        result.error == "rejected-scheme" -> return
        result.status !in 200..299 && result.status != 0 -> "result=http status=${result.status} source=$source"
        result.error.isNotEmpty() -> "result=io error=${result.error} source=$source"
        result.contentType == "image/svg+xml" || result.contentType.startsWith("text/") ->
            "result=unsupported-type type=${result.contentType.ifBlank { "unknown" }} source=$source"
        looksLikeMarkup(result.bytes) -> "result=unsupported-type type=markup source=$source"
        else -> "result=unsupported-type type=${result.contentType.ifBlank { "unknown" }} source=$source"
    }
    DesktopTrace.event("playback logo", detail)
}

private fun store(cache: LogoCache, request: StationLogoRequest, signature: String, bytes: ByteArray) {
    if (request.uuid.isNotEmpty()) {
        cache.write(request.uuid, signature, bytes)
    }
}

private fun pageIsHtml(fetch: LogoFetch): Boolean {
    if (fetch.error.isNotEmpty() || fetch.status !in 200..299) {
        return false
    }
    if (fetch.contentType.startsWith("text/html") || fetch.contentType == "application/xhtml+xml") {
        return true
    }
    return looksLikeMarkup(fetch.bytes) && !looksLikeBitmap(fetch.bytes)
}

private fun manifestIcons(
    html: String,
    base: URI,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
): List<String> {
    val href = tagsNamed(html, "link").firstNotNullOfOrNull { tag ->
        val rel = attr(tag, "rel").lowercase()
        val raw = decodeHref(attr(tag, "href"))
        if (rel.split(Regex("\\s+")).contains("manifest") && raw.isNotBlank()) raw else null
    } ?: return emptyList()
    val manifestUrl = absoluteHttp(base, href) ?: return emptyList()
    val manifest = fetchReady(manifestUrl, fetch, cancelled, pause) ?: return emptyList()
    if (manifest.error.isNotEmpty() || manifest.status !in 200..299) {
        return emptyList()
    }
    val text = manifest.bytes.toString(Charsets.UTF_8)
    val ranked = Regex("\"src\"\\s*:\\s*\"([^\"]+)\"").findAll(text).mapNotNull { match ->
        val raw = decodeHref(match.groupValues[1])
        val absolute = absoluteHttp(URI(manifestUrl), raw) ?: return@mapNotNull null
        val rank = if (raw.contains(".png") || raw.contains(".jpg") || raw.contains(".webp")) 0 else 1
        rank to absolute
    }.sortedBy { it.first }.map { it.second }.distinct().toList()
    return ranked
}

private fun retryAfterMillis(connection: HttpURLConnection): Long {
    val raw = connection.getHeaderField("Retry-After")?.trim().orEmpty()
    val seconds = raw.toLongOrNull() ?: return 0L
    if (seconds <= 0L) {
        return 0L
    }
    return seconds.coerceAtMost(120) * 1_000L
}

private fun absoluteHttp(base: URI, href: String): String? {
    if (href.isBlank() || href.startsWith("data:", ignoreCase = true)) {
        return null
    }
    val resolved = try {
        base.resolve(href).toString()
    } catch (_: Exception) {
        return null
    }
    val scheme = resolved.substringBefore(':', missingDelimiterValue = "").lowercase()
    if (scheme != "http" && scheme != "https") {
        return null
    }
    return resolved
}

private fun sameSite(original: String, finalUrl: String): Boolean {
    val left = runCatching { URI(original).host }.getOrNull()?.lowercase().orEmpty()
    val right = runCatching { URI(finalUrl).host }.getOrNull()?.lowercase().orEmpty()
    if (left.isEmpty() || right.isEmpty()) {
        return false
    }
    return left == right || right.endsWith(".$left") || left.endsWith(".$right")
}

private fun openLogo(url: String): HttpURLConnection? {
    return try {
        URI(url).toURL().openConnection() as? HttpURLConnection
    } catch (_: Exception) {
        null
    }
}

private fun tagsNamed(html: String, name: String): List<String> {
    return Regex("<$name\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).map { it.value }.toList()
}

private fun attr(tag: String, name: String): String {
    val match = Regex("""$name\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE).find(tag) ?: return ""
    return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
}

private fun decodeHref(value: String): String {
    return value.trim().replace("&amp;", "&")
}

private fun tagText(html: String, name: String): String {
    val match = Regex("<$name\\b[^>]*>(.*?)</$name>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)
    return match?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), " ")?.trim().orEmpty()
}

private fun metaContent(html: String, key: String): String {
    return tagsNamed(html, "meta").firstNotNullOfOrNull { tag ->
        val property = attr(tag, "property").ifBlank { attr(tag, "name") }
        if (property.equals(key, ignoreCase = true)) attr(tag, "content") else null
    }.orEmpty()
}

private fun visibleText(html: String): String {
    val withoutCode = Regex("<(script|style)\\b[^>]*>.*?</\\1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        .replace(html, " ")
    return withoutCode.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
}

private fun looksLikeMarkup(bytes: ByteArray): Boolean {
    val start = bytes.indexOfFirst { it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() && it != '\t'.code.toByte() }
    return start >= 0 && bytes[start] == '<'.code.toByte()
}

private fun looksLikeBitmap(bytes: ByteArray): Boolean {
    if (bytes.size >= 8 && bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte()) {
        return true
    }
    if (bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte()) {
        return true
    }
    if (bytes.size >= 6 && bytes[0] == 'G'.code.toByte() && bytes[1] == 'I'.code.toByte() && bytes[2] == 'F'.code.toByte()) {
        return true
    }
    if (bytes.size >= 12 && bytes[0] == 'R'.code.toByte() && bytes[1] == 'I'.code.toByte() &&
        bytes[8] == 'W'.code.toByte() && bytes[9] == 'E'.code.toByte()
    ) {
        return true
    }
    return bytes.size >= 4 && bytes[0] == 0.toByte() && bytes[1] == 0.toByte() && bytes[2] == 1.toByte() && bytes[3] == 0.toByte()
}

private fun safeLogoId(uuid: String): Boolean {
    return uuid.isNotEmpty() && uuid.all { it.isLetterOrDigit() || it == '-' }
}

private fun u16(bytes: ByteArray, offset: Int): Int {
    return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}

private fun u32(bytes: ByteArray, offset: Int): Int {
    return (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}

private val LogoStopWords = setOf("radio", "music", "station", "official", "live", "with", "from", "and", "the")

private const val LOGO_TIMEOUT_MS = 4_000
private const val LOGO_RETRY_MS = 400
private const val MAX_LOGO_REDIRECTS = 5
private const val LOGO_USER_AGENT = "SYF-Media-Desktop/1.0"
internal const val MAX_LOGO_BYTES = 1_048_576
