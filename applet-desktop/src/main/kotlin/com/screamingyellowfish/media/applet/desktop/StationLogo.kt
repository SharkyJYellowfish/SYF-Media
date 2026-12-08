/**
 * HTTP fetch of station-logo bytes, and the same fetch models reused for track
 * artwork. A station logo fills [StationLogoRequest] with the directory fields.
 * A direct cover puts the image URL in `faviconUrl` and `verified` in `homepage`.
 * A catalog search puts the artist in `name`, the title in `faviconUrl`, and
 * `catalog` in `homepage`. Decoding and row subscriptions are not done here.
 */
package com.screamingyellowfish.media.applet.desktop

import com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicReference

/**
 * Station-logo trace gate. 0 emits nothing. Any positive value emits the existing
 * list-logo and playback-logo lines. Album artwork reads [avatarTraceLevel] instead.
 */
internal var logoTraceLevel: Int = 0

/**
 * Identity passed to logo resolution and, by reuse, to track artwork.
 * A station logo uses these fields as named. A direct cover puts the image URL
 * in [faviconUrl] and `verified` in [homepage]. A catalog search puts the artist
 * in [name], the title in [faviconUrl], and `catalog` in [homepage].
 */
internal data class StationLogoRequest(
    /** Station uuid. Empty skips the station-logo disk cache. Artwork uses a hash as the cache id instead. */
    val uuid: String,
    /** Station name, or the catalog artist when [homepage] is `catalog`. */
    val name: String,
    /** Directory favicon, a direct artwork URL, or the catalog title. */
    val faviconUrl: String,
    /** Station homepage, or the literal `verified` or `catalog` for track artwork. */
    val homepage: String,
)

/**
 * Image bytes a resolver accepted, with the source token later passed to the decoder.
 */
internal data class ResolvedLogo(
    /** Bytes not yet decoded. */
    val bytes: ByteArray,
    /**
     * Caller-defined token. [resolveStationLogo] uses `cache`, `directory`, or `site-icon`.
     * Track and catalog callers use `track` and `catalog`.
     */
    val source: String,
)

/**
 * One HTTP result from [httpFetch] or from a test double.
 * [httpFetch] leaves [bytes] empty unless it finished a 2xx body.
 */
internal class LogoFetch(
    /** Response status, or 0 when no status was reached. */
    val status: Int,
    /** Media type with parameters removed, trimmed and lowercased, or empty. */
    val contentType: String,
    /** Body bytes supplied with this result. */
    val bytes: ByteArray,
    /** URL after redirects followed inside this one fetch. */
    val finalUrl: String,
    /**
     * When true, and an attempt remains, [fetchWithAttempts] waits and requests the same URL again.
     * [httpFetch] sets this for a non-2xx status and for an [java.io.IOException].
     */
    val transient: Boolean,
    /**
     * Failure token, or empty when the caller should report [status].
     * The token `cancelled` makes [fetchWithAttempts] return before it logs the attempt.
     */
    val error: String,
    /**
     * Milliseconds from a numeric Retry-After, or 0.
     * Logo retries do not read this. [AlbumCatalog] does.
     */
    val retryAfterMs: Long = 0,
)

/**
 * Byte store keyed by an id and a signature. A different stored signature is a miss.
 * This type does not prescribe logging. [FileLogoCache] swallows I/O failures without a trace.
 */
internal interface LogoCache {
    /**
     * @param uuid Cache id. Station logos use the station uuid. Artwork and the catalog use a content hash.
     * @param signature Expected signature. A stored value that differs is a miss.
     * @return Stored bytes, or null on a miss.
     */
    fun read(uuid: String, signature: String): ByteArray?

    /**
     * Stores [bytes] and records [signature] for [uuid].
     *
     * @param uuid Cache id.
     * @param signature Signature written with the bytes.
     * @param bytes Payload to store.
     */
    fun write(uuid: String, signature: String, bytes: ByteArray)
}

/**
 * Directory favicon first. A homepage response that is already image bytes is
 * kept when [sameSite] accepts the final host. An HTML homepage supplies icons
 * only after [siteIdentifiesStation] accepts the page, so a parked or unrelated
 * page cannot supply them. Bytes from either source are stored when
 * [StationLogoRequest.uuid] is not empty. A cache hit for that uuid and
 * [logoSignature] returns with source `cache` and does not fetch.
 *
 * Each URL goes through [fetchWithAttempts]: [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.MaxAttempts]
 * calls, the first plus another only while [LogoFetch.transient] is true.
 * [httpFetch] marks statuses outside 200..299, including 404, as transient.
 * `too-large`, `empty`, `rejected-scheme`, `redirect`, and a non-[java.io.IOException]
 * are not transient and stop that URL. [cancelled] returns null so a newer station
 * is not kept waiting. The wait is [com.screamingyellowfish.media.applet.desktop.radio.NetworkRetry.delayMs],
 * not [LogoFetch.retryAfterMs].
 *
 * A cache hit, a cancellation, a cache read or write failure, and an HTML page
 * with no accepted icon are not given their own result line. Attempt lines omit
 * the URL. A kept logo is not logged as displayed. `rejected-scheme` is logged
 * from [httpFetch] and not again from [traceFetchFailure].
 *
 * @param request Station uuid, name, favicon, and homepage.
 * @param fetch One HTTP call. Tests pass a script. Production passes [httpFetch].
 * @param cache Signature-checked byte store. A read miss continues to the network.
 * @param cancelled When true, the current step returns null.
 * @param pause Wait between transient retries. The default is [Thread.sleep].
 * @return Bytes and `cache`, `directory`, or `site-icon`, or null when nothing was accepted.
 * @throws InterruptedException when the default [pause] is interrupted.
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
        if (logoTraceLevel > 0) {
            val reason = if (favicon.isEmpty()) "no-url" else "no-homepage"
            val source = if (favicon.isEmpty()) "none" else "site-icon"
            DesktopTrace.event("playback logo", "result=missing source=$source reason=$reason")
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
        if (logoTraceLevel > 0) {
            DesktopTrace.event("playback logo", "result=unrelated-site")
        }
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

/**
 * Where a list-logo fetch will resume. One URL keeps its own attempt index.
 * [resolveStationLogo] does not use this. Now-playing artwork does not use this.
 */
internal class ListLogoCursor {
    /** Next stage. Favicon, then the homepage, then its manifest, then its icons. */
    var phase: Int = PHASE_FAVICON
    /** Zero-based index of the next attempt for the current URL. */
    var attempt: Int = 0
    /** Icon URLs already parsed from the homepage, in the order [iconLinks] returns. */
    var icons: List<String> = emptyList()
    /** Index into [icons] of the URL that will be fetched next. */
    var iconIndex: Int = 0
    /** Manifest address found on the homepage, or null when the page has none. */
    var manifestUrl: String? = null
    /** True after the manifest body has been fetched and its icons appended. */
    var manifestRead: Boolean = false

    companion object {
        const val PHASE_FAVICON = 0
        const val PHASE_HOMEPAGE = 1
        const val PHASE_MANIFEST = 2
        const val PHASE_ICON = 3
    }
}

/**
 * One step of a list-logo fetch. The caller releases the network slot before
 * waiting or starting another station. [resolveStationLogo] is not involved.
 */
internal sealed class ListLogoStep {
    /** The station is finished. [logo] is null when no image was accepted. */
    class Done(val logo: ResolvedLogo?) : ListLogoStep()
    /**
     * The same URL should run again after [delayMs]. [nextAttempt] is the
     * zero-based index of that later call. The delay is [NetworkRetry.delayMs]
     * of the attempt that just failed. Logo retries do not apply Retry-After.
     */
    class Retry(val delayMs: Long, val nextAttempt: Int, val source: String) : ListLogoStep()
    /** The next source is ready now and should be queued behind work that is already ready. */
    object Continue : ListLogoStep()
}

/**
 * One network attempt, or a source change that does not touch the network.
 *
 * Favicon, homepage, manifest, and each icon keep a separate five-attempt budget.
 * A transient failure returns [ListLogoStep.Retry] without sleeping. A finished
 * URL returns [ListLogoStep.Continue] so the next source starts only after the
 * caller has released the slot. Cancellation returns [ListLogoStep.Done] with
 * no logo. The attempt line matches [fetchWithAttempts] and does not include the URL.
 *
 * @param cursor Resume point. Updated before this method returns.
 * @param request Station identity. Its favicon and homepage select the sources.
 * @param fetch One HTTP call. Not wrapped in [fetchWithAttempts].
 * @param cache Store for an accepted image. A read is not performed here.
 * @param cancelled When true, the step returns [ListLogoStep.Done] and does not fetch.
 * @param jobLabel Trace token. Not a URL.
 * @return The next action for this station.
 */
internal fun stepListLogoNetwork(
    cursor: ListLogoCursor,
    request: StationLogoRequest,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cache: LogoCache,
    cancelled: () -> Boolean,
    jobLabel: String,
): ListLogoStep {
    if (cancelled()) {
        return ListLogoStep.Done(null)
    }
    return when (cursor.phase) {
        ListLogoCursor.PHASE_FAVICON -> stepFavicon(cursor, request, fetch, cache, cancelled, jobLabel)
        ListLogoCursor.PHASE_HOMEPAGE -> stepHomepage(cursor, request, fetch, cache, cancelled, jobLabel)
        ListLogoCursor.PHASE_MANIFEST -> stepManifest(cursor, request, fetch, cancelled, jobLabel)
        else -> stepIcon(cursor, request, fetch, cache, cancelled, jobLabel)
    }
}

/**
 * Directory favicon, or a move to the homepage when the favicon is blank.
 */
private fun stepFavicon(
    cursor: ListLogoCursor,
    request: StationLogoRequest,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cache: LogoCache,
    cancelled: () -> Boolean,
    jobLabel: String,
): ListLogoStep {
    val url = request.faviconUrl.trim()
    if (url.isEmpty()) {
        cursor.phase = ListLogoCursor.PHASE_HOMEPAGE
        cursor.attempt = 0
        return ListLogoStep.Continue
    }
    return oneLogoAttempt(cursor, url, "directory", fetch, cancelled, jobLabel) { result ->
        val image = logoImageBytes(result)
        if (image != null) {
            store(cache, request, logoSignature(request), image)
            ListLogoStep.Done(ResolvedLogo(image, "directory"))
        } else {
            traceFetchFailure(result, "directory")
            cursor.phase = ListLogoCursor.PHASE_HOMEPAGE
            cursor.attempt = 0
            ListLogoStep.Continue
        }
    }
}

/**
 * Homepage document. An image body can be the logo. HTML is parsed into icon
 * URLs stored on [cursor], and the icon fetches happen on later steps.
 */
private fun stepHomepage(
    cursor: ListLogoCursor,
    request: StationLogoRequest,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cache: LogoCache,
    cancelled: () -> Boolean,
    jobLabel: String,
): ListLogoStep {
    val homepage = request.homepage.trim()
    if (homepage.isEmpty()) {
        if (logoTraceLevel > 0) {
            val favicon = request.faviconUrl.trim()
            val reason = if (favicon.isEmpty()) "no-url" else "no-homepage"
            val source = if (favicon.isEmpty()) "none" else "site-icon"
            DesktopTrace.event("playback logo", "result=missing source=$source reason=$reason")
        }
        return ListLogoStep.Done(null)
    }
    return oneLogoAttempt(cursor, homepage, "logo", fetch, cancelled, jobLabel) { page ->
        if (cancelled()) {
            return@oneLogoAttempt ListLogoStep.Done(null)
        }
        val direct = logoImageBytes(page)
        if (direct != null && sameSite(homepage, page.finalUrl)) {
            store(cache, request, logoSignature(request), direct)
            return@oneLogoAttempt ListLogoStep.Done(ResolvedLogo(direct, "site-icon"))
        }
        if (!pageIsHtml(page)) {
            traceFetchFailure(page, "site-icon")
            return@oneLogoAttempt ListLogoStep.Done(null)
        }
        val html = page.bytes.toString(Charsets.UTF_8)
        val host = runCatching { URI(page.finalUrl).host }.getOrNull().orEmpty()
        if (!siteIdentifiesStation(request.name, host, html)) {
            if (logoTraceLevel > 0) {
                DesktopTrace.event("playback logo", "result=unrelated-site")
            }
            return@oneLogoAttempt ListLogoStep.Done(null)
        }
        val base = runCatching { URI(page.finalUrl) }.getOrNull()
            ?: return@oneLogoAttempt ListLogoStep.Done(null)
        val linked = iconLinks(html, base)
        if (linked.isNotEmpty()) {
            cursor.icons = linked
            cursor.iconIndex = 0
            cursor.phase = ListLogoCursor.PHASE_ICON
            cursor.attempt = 0
            return@oneLogoAttempt ListLogoStep.Continue
        }
        cursor.manifestUrl = manifestAddress(html, base)
        cursor.phase = ListLogoCursor.PHASE_MANIFEST
        cursor.attempt = 0
        ListLogoStep.Continue
    }
}

/**
 * One attempt of the manifest URL. A finished body contributes icon URLs.
 * A failure ends the station. There is no second source after the manifest.
 */
private fun stepManifest(
    cursor: ListLogoCursor,
    request: StationLogoRequest,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    jobLabel: String,
): ListLogoStep {
    val manifestUrl = cursor.manifestUrl
    if (manifestUrl == null) {
        return ListLogoStep.Done(null)
    }
    return oneLogoAttempt(cursor, manifestUrl, "logo", fetch, cancelled, jobLabel) { manifest ->
        if (manifest.error.isNotEmpty() || manifest.status !in 200..299) {
            return@oneLogoAttempt ListLogoStep.Done(null)
        }
        val text = manifest.bytes.toString(Charsets.UTF_8)
        val ranked = Regex("\"src\"\\s*:\\s*\"([^\"]+)\"").findAll(text).mapNotNull { match ->
            val raw = decodeHref(match.groupValues[1])
            val absolute = absoluteHttp(URI(manifestUrl), raw) ?: return@mapNotNull null
            val rank = if (raw.contains(".png") || raw.contains(".jpg") || raw.contains(".webp")) 0 else 1
            rank to absolute
        }.sortedBy { it.first }.map { it.second }.distinct().toList()
        if (ranked.isEmpty()) {
            return@oneLogoAttempt ListLogoStep.Done(null)
        }
        cursor.icons = ranked
        cursor.iconIndex = 0
        cursor.manifestRead = true
        cursor.phase = ListLogoCursor.PHASE_ICON
        cursor.attempt = 0
        ListLogoStep.Continue
    }
}

/**
 * The next parsed icon. Each icon has its own five-attempt budget.
 * A usable image is stored. An exhausted icon moves to the next one.
 */
private fun stepIcon(
    cursor: ListLogoCursor,
    request: StationLogoRequest,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cache: LogoCache,
    cancelled: () -> Boolean,
    jobLabel: String,
): ListLogoStep {
    if (cursor.iconIndex >= cursor.icons.size) {
        return ListLogoStep.Done(null)
    }
    val url = cursor.icons[cursor.iconIndex]
    return oneLogoAttempt(cursor, url, "site-icon", fetch, cancelled, jobLabel) { result ->
        val image = logoImageBytes(result)
        if (image != null) {
            store(cache, request, logoSignature(request), image)
            ListLogoStep.Done(ResolvedLogo(image, "site-icon"))
        } else {
            traceFetchFailure(result, "site-icon")
            cursor.iconIndex++
            cursor.attempt = 0
            if (cursor.iconIndex >= cursor.icons.size) {
                ListLogoStep.Done(null)
            } else {
                ListLogoStep.Continue
            }
        }
    }
}

/**
 * Manifest href from the first matching link, or null when the page has none.
 */
private fun manifestAddress(html: String, base: URI): String? {
    val href = tagsNamed(html, "link").firstNotNullOfOrNull { tag ->
        val rel = attr(tag, "rel").lowercase()
        val raw = decodeHref(attr(tag, "href"))
        if (rel.split(Regex("\\s+")).contains("manifest") && raw.isNotBlank()) raw else null
    } ?: return null
    return absoluteHttp(base, href)
}

/**
 * Fetch [url] once at [ListLogoCursor.attempt]. A transient result with attempts
 * left returns [ListLogoStep.Retry]. Otherwise [accept] sees the terminal body.
 * The start line is written before [fetch], so a lookup that has not returned
 * is still an outstanding attempt.
 */
private fun oneLogoAttempt(
    cursor: ListLogoCursor,
    url: String,
    source: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    jobLabel: String,
    accept: (LogoFetch) -> ListLogoStep,
): ListLogoStep {
    if (cancelled()) {
        return ListLogoStep.Done(null)
    }
    val index = cursor.attempt
    if (logoTraceLevel > 0) {
        DesktopTrace.event(
            "list logo",
            "attempt start job=$jobLabel attempt=${index + 1} source=$source",
        )
    }
    val result = if (!ProfileSession.enabled) {
        fetch(url, cancelled)
    } else {
        ProfileSession.timeHttp(index > 0, jobLabel.hashCode()) { fetch(url, cancelled) }
    }
    if (result.error == "cancelled" || cancelled()) {
        return ListLogoStep.Done(null)
    }
    val retry = result.transient && index + 1 < NetworkRetry.MaxAttempts
    if (logoTraceLevel > 0) {
        val reason = result.error.ifBlank { "status=${result.status}" }
        DesktopTrace.event(
            "playback logo",
            "attempt=${index + 1}/${NetworkRetry.MaxAttempts} source=$source retry=$retry reason=$reason",
        )
    }
    if (!retry) {
        return accept(result)
    }
    val delay = NetworkRetry.delayMs(index)
    cursor.attempt = index + 1
    return ListLogoStep.Retry(delay, cursor.attempt, source)
}

/**
 * Whether [html] from [host] may supply icons for [name].
 * [stationTokens] must be non-empty, and one token must occur in the host with
 * non-letters and non-digits removed, the title text, `og:site_name`,
 * `application-name`, or the first 4000 characters of [visibleText]. The check
 * is case-insensitive. A direct image response does not call this.
 *
 * @param name Station name the tokens are taken from.
 * @param host Final page host. An empty host contributes nothing.
 * @param html Page body, decoded by the caller as UTF-8.
 * @return True when at least one token is found in that combined text.
 */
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

/**
 * Lowercase letter-and-digit pieces of [name] at least four characters long,
 * excluding [LogoStopWords], in first-seen order.
 *
 * @param name Station name. Split on runs that are not ASCII letters or digits.
 * @return Distinct tokens. Empty when every piece is short or a stop word.
 */
internal fun stationTokens(name: String): List<String> {
    return name.lowercase()
        .split(Regex("[^a-z0-9]+"))
        .filter { it.length >= 4 && it !in LogoStopWords }
        .distinct()
}

/**
 * Absolute http(s) targets of `link` tags whose `rel` contains `icon`.
 * `apple-touch-icon` ranks first, then an href containing `.png`, `.jpg`,
 * `.jpeg`, or `.webp`, then any other icon. `data:` hrefs are dropped.
 * Duplicate URLs are removed after that sort. This is a tag scan, not a DOM parser.
 *
 * @param html Page markup.
 * @param base Base used by [absoluteHttp], normally the final page URL.
 * @return Ranked icon URLs, possibly empty.
 */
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

/**
 * Bytes accepted as a logo or cover. Null when [LogoFetch.error] is not empty,
 * the status is outside 200..299, or the body is empty. `image/svg+xml` and any
 * type starting with `text/` are rejected before the byte checks. An ICO-style
 * body returns the largest embedded PNG from [embeddedPng]. Markup that is not
 * that PNG is rejected. Any remaining `image/` type, or bytes [looksLikeBitmap]
 * accepts, is returned whole.
 *
 * @param fetch Response to inspect.
 * @return Accepted bytes, or null.
 */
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

/**
 * Largest PNG stored in an ICO-style container: bytes 0 and 1 are 0, the
 * little-endian type at byte 2 is 1, and the count at byte 4 selects 16-byte
 * entries. Each entry's size and offset are little-endian at bytes 8 and 12.
 * A slice is a candidate when it fits and begins with 0x89, 0x50. Entries that
 * do not fit are skipped. The rest of the PNG signature is not checked.
 *
 * @param bytes Container, often an `.ico` body.
 * @return The largest matching slice, or null when the header or entries do not match.
 */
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

/**
 * Logs `result=rejected-scheme`. Catalog fetches use [CATALOG_USER_AGENT] and follow
 * [avatarTraceLevel]. Station-logo fetches follow [logoTraceLevel].
 */
private fun traceRejectedScheme(userAgent: String) {
    val artwork = userAgent == CATALOG_USER_AGENT
    if (if (artwork) avatarTraceLevel > 0 else logoTraceLevel > 0) {
        DesktopTrace.event("playback logo", "result=rejected-scheme")
    }
}

/**
 * One GET, following at most [MAX_LOGO_REDIRECTS] of 301, 302, 303, 307, and 308
 * inside this call. Redirects do not each spend an attempt in [fetchWithAttempts].
 * `instanceFollowRedirects` is false. Connect and read timeouts are [LOGO_TIMEOUT_MS].
 * A scheme other than http or https returns `rejected-scheme` without connecting
 * and logs `result=rejected-scheme`. A Location that [absoluteHttp] rejects does
 * the same. Passing the redirect bound returns error `redirect`, which is not transient.
 *
 * A status outside 200..299 is transient, carries [retryAfterMillis], and does
 * not read the body. A body larger than [MAX_LOGO_BYTES] returns `too-large`
 * and is not transient. An empty 2xx body returns `empty` and is not transient.
 * A failed [openLogo] is reported as error `IOException` and is transient, even
 * though [openLogo] has already swallowed the original exception. An
 * [java.io.IOException] from the read is transient; any other [Exception] is not.
 * The error token is that exception's simple class name. [cancelled] during the
 * read or before a request returns error `cancelled` and is not transient.
 * [slot] holds the open connection so the caller can disconnect it, and is
 * cleared before [java.net.HttpURLConnection.disconnect].
 *
 * @param url Address to request. Trimmed. Only http and https proceed.
 * @param cancelled Checked before each request and between body reads.
 * @param slot Connection slot, or null when the caller does not need to disconnect.
 * @param accept Value of the Accept header.
 * @param userAgent Value of the User-Agent header.
 * @return The terminal [LogoFetch] for this URL. Does not throw for the failures above.
 */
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
        traceRejectedScheme(userAgent)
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
                    traceRejectedScheme(userAgent)
                    return LogoFetch(status, "", ByteArray(0), current, false, "rejected-scheme")
                }
                current = next
                redirects++
                continue
            }
            val type = connection.contentType?.substringBefore(';')?.trim()?.lowercase().orEmpty()
            if (status !in 200..299) {
                return LogoFetch(status, type, ByteArray(0), current, true, "", retryAfterMillis(connection))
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

/**
 * Two files per id under [root]: `[uuid].img` and `[uuid].sig`.
 * [safeLogoId] must accept the id. A read needs both regular files, a trimmed
 * signature match, and a non-empty image no larger than [MAX_LOGO_BYTES].
 * Any read exception returns null and is not logged. A write creates [root],
 * writes the image, then the signature. An unsafe id, an empty body, a body
 * over [MAX_LOGO_BYTES], or any write exception returns without a log.
 *
 * @param root Directory. Created on write, not on construction.
 */
internal class FileLogoCache(private val root: Path) : LogoCache {
    /**
     * @param uuid File id. Rejected by [safeLogoId] as a miss.
     * @param signature Compared with the trimmed contents of `[uuid].sig`.
     * @return Image bytes, or null on a miss, a mismatch, an empty or oversized file, or an I/O exception.
     */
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

    /**
     * Writes `[uuid].img`, then `[uuid].sig`. Failures are ignored and not logged.
     *
     * @param uuid File id. An id [safeLogoId] rejects is not written.
     * @param signature Text stored beside the image.
     * @param bytes Image bytes. Empty or larger than [MAX_LOGO_BYTES] is not written.
     */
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

/**
 * [resolveStationLogo] using [httpFetch], [productionLogoCache], and [Thread.sleep].
 *
 * @param request Station to resolve.
 * @param cancelled Passed through to [resolveStationLogo] and [httpFetch].
 * @param slot Connection slot [httpFetch] publishes so the caller can disconnect it.
 * @return The resolved logo, or null.
 * @throws InterruptedException when the sleep between retries is interrupted.
 */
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

/**
 * Station-logo cache at `%LOCALAPPDATA%/ScreamingYellowFish/SYF-Media/logos`.
 * A missing or blank `LOCALAPPDATA` uses `.` as the base.
 *
 * @return A [FileLogoCache] for that directory.
 */
internal fun productionLogoCache(): LogoCache {
    val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "."
    return FileLogoCache(Path.of(base, "ScreamingYellowFish", "SYF-Media", "logos"))
}

/**
 * Cover cache at `%LOCALAPPDATA%/ScreamingYellowFish/SYF-Media/artwork`.
 * The blank-`LOCALAPPDATA` fallback matches [productionLogoCache]. Station logos are not stored here.
 *
 * @return A [FileLogoCache] for that directory.
 */
internal fun productionArtworkCache(): LogoCache {
    val base = System.getenv("LOCALAPPDATA")?.takeIf { it.isNotBlank() } ?: "."
    return FileLogoCache(Path.of(base, "ScreamingYellowFish", "SYF-Media", "artwork"))
}

/**
 * Image bytes for a cover address the current track supplied. A page, an SVG,
 * or a failed download returns null. The result is cached apart from station logos.
 *
 * The cache id and the signature are both [artworkCacheKey] of the trimmed URL.
 * A hit returns those bytes and does not fetch. A scheme other than http or https
 * returns null and is not logged. Attempts go through [artworkFetch]. A body
 * [logoImageBytes] rejects is logged as `result=unusable` with status and type
 * and is not stored. After a usable read, [cancelled] returns null and does not
 * write. A stored image is logged as `result=displayed` with the byte count.
 * The URL is not part of either line.
 *
 * @param url Cover address.
 * @param cache Artwork cache, not the station-logo cache.
 * @param cancelled Stops the attempts and skips the write.
 * @param slot Connection slot for the default [httpFetch]. Unused when [fetch] ignores it.
 * @param fetch One HTTP call. The default is [httpFetch].
 * @param pause Wait between transient retries. The default is [Thread.sleep].
 * @return Accepted image bytes, or null.
 * @throws InterruptedException when the default [pause] is interrupted.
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
        if (avatarTraceLevel > 0) {
            DesktopTrace.event(
                "playback artwork",
                "result=unusable status=${fetched.status} type=${fetched.contentType.ifBlank { "unknown" }}",
            )
        }
        return null
    }
    if (cancelled()) {
        return null
    }
    cache.write(key, key, image)
    if (avatarTraceLevel > 0) {
        DesktopTrace.event("playback artwork", "result=displayed bytes=${image.size}")
    }
    return image
}

/**
 * SHA-256 hex of the trimmed URL, lowercase. [resolveTrackArtwork] uses this
 * string as both the cache id and the signature.
 *
 * @param url Cover address. Trimmed before hashing. Not otherwise normalized.
 * @return 64 hexadecimal characters.
 */
internal fun artworkCacheKey(url: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(url.trim().toByteArray(Charsets.UTF_8))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * [fetchWithAttempts] for a cover. The log operation is `artwork` and the source is `track`.
 *
 * @param url Cover address.
 * @param fetch One HTTP call.
 * @param cancelled Ends the budget without an attempt line.
 * @param pause Wait between transient retries.
 * @return The fetch that stops the budget, or null when cancelled.
 * @throws InterruptedException when [pause] throws it. The default sleep does.
 */
private fun artworkFetch(
    url: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
): LogoFetch? {
    return fetchWithAttempts("artwork", "track", url, fetch, cancelled, pause)
}

/**
 * SHA-256 hex of the trimmed favicon URL, a zero byte, then the trimmed homepage.
 * The station uuid and name are not part of the hash. [FileLogoCache] stores this
 * beside the image and treats a different value as a miss.
 *
 * @param request Favicon and homepage that identify the cached bytes.
 * @return 64 hexadecimal characters.
 */
internal fun logoSignature(request: StationLogoRequest): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(request.faviconUrl.trim().toByteArray(Charsets.UTF_8))
    digest.update(0)
    digest.update(request.homepage.trim().toByteArray(Charsets.UTF_8))
    return digest.digest().joinToString("") { "%02x".format(it) }
}

/**
 * Fetches [url] and returns bytes [logoImageBytes] accepts.
 * A finished body that is not an image is passed to [traceFetchFailure], and this returns null.
 * Cancellation returns null and does not call [traceFetchFailure].
 *
 * @param url Address to fetch.
 * @param source Attempt-log source, `directory` or `site-icon` from [resolveStationLogo].
 * @param fetch One HTTP call.
 * @param cancelled Ends the attempt budget.
 * @param pause Wait between transient retries.
 * @return Accepted image bytes, or null.
 * @throws InterruptedException when [pause] throws it.
 */
private fun fetchLogoImage(
    url: String,
    source: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
): ByteArray? {
    val result = fetchReady(url, fetch, cancelled, pause, source) ?: return null
    val image = logoImageBytes(result)
    if (image != null) {
        return image
    }
    traceFetchFailure(result, source)
    return null
}

/**
 * [fetchWithAttempts] for a logo URL. The log operation is `logo`.
 *
 * @param url Address to fetch.
 * @param fetch One HTTP call.
 * @param cancelled Ends the budget without an attempt line.
 * @param pause Wait between transient retries.
 * @param source Value written as `source=` on each attempt line. The homepage document uses the default `logo`.
 * @return The fetch that stops the budget, or null when cancelled.
 * @throws InterruptedException when [pause] throws it.
 */
private fun fetchReady(
    url: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
    source: String = "logo",
): LogoFetch? {
    return fetchWithAttempts("logo", source, url, fetch, cancelled, pause)
}

/**
 * Up to [NetworkRetry.MaxAttempts] fetches of one URL. That is the first call
 * plus another only while [LogoFetch.transient] is true and an attempt remains.
 * The wait is [NetworkRetry.delayMs] for the attempt index that just failed,
 * polled in 50 ms steps so [cancelled] can return during the wait.
 * [LogoFetch.retryAfterMs] is not read here.
 *
 * An attempt that is not cancelled is logged as `playback` plus [operation],
 * with the attempt numbers, [source], whether another try will follow, and a
 * reason. The reason is [LogoFetch.error], or `status=` plus the status when
 * the error is empty. The URL, the body, the content type, and the delay are
 * not on that line. Cancellation before the log returns null and writes nothing.
 * The last attempt is not retried, so a transient failure still returns that
 * last [LogoFetch] rather than null.
 *
 * @param operation Log name after `playback`, `logo` or `artwork`.
 * @param source Log field `source=`.
 * @param url Address passed to [fetch] unchanged.
 * @param fetch One HTTP call.
 * @param cancelled Checked before each attempt and during the wait.
 * @param pause Sleep used for each 50 ms step.
 * @return The fetch that will not be retried, or null when cancelled.
 * @throws InterruptedException when [pause] throws it.
 */
private fun fetchWithAttempts(
    operation: String,
    source: String,
    url: String,
    fetch: (String, () -> Boolean) -> LogoFetch,
    cancelled: () -> Boolean,
    pause: (Long) -> Unit,
): LogoFetch? {
    var last: LogoFetch? = null
    for (attempt in 0 until NetworkRetry.MaxAttempts) {
        if (cancelled()) {
            return null
        }
        val result = if (!ProfileSession.enabled) {
            fetch(url, cancelled)
        } else {
            ProfileSession.timeHttp(attempt > 0, null) { fetch(url, cancelled) }
        }
        last = result
        if (result.error == "cancelled" || cancelled()) {
            return null
        }
        val retry = result.transient && attempt + 1 < NetworkRetry.MaxAttempts
        val traced = if (operation == "artwork") avatarTraceLevel > 0 else logoTraceLevel > 0
        if (traced) {
            val reason = result.error.ifBlank { "status=${result.status}" }
            DesktopTrace.event(
                "playback $operation",
                "attempt=${attempt + 1}/${NetworkRetry.MaxAttempts} source=$source retry=$retry reason=$reason",
            )
        }
        if (!retry) {
            return result
        }
        var waited = 0L
        val delay = NetworkRetry.delayMs(attempt)
        ProfileSession.retryScheduled(delay)
        while (waited < delay) {
            if (cancelled()) {
                return null
            }
            val step = minOf(50L, delay - waited)
            pause(step)
            waited += step
        }
    }
    return last
}

/**
 * Logs why a finished logo fetch was not used as an image.
 * Error `rejected-scheme` returns without a line, because [httpFetch] already
 * logged `result=rejected-scheme`. The other branches log one `playback logo`
 * line: `too-large`, `empty`, an HTTP status, an I/O token, or `unsupported-type`.
 * The URL is not included. Markup is reported as `type=markup`.
 *
 * @param result Fetch [logoImageBytes] rejected, or a homepage response that was not HTML.
 * @param source Appended as `source=` on the line that is logged.
 */
private fun traceFetchFailure(result: LogoFetch, source: String) {
    if (logoTraceLevel <= 0) {
        return
    }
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

/**
 * Writes [bytes] when [StationLogoRequest.uuid] is not empty.
 * An empty uuid is skipped and not logged. Limits and I/O failures belong to [cache].
 *
 * @param cache Destination. Production uses [FileLogoCache].
 * @param request Supplies the uuid.
 * @param signature [logoSignature] of [request].
 * @param bytes Image bytes to store.
 */
private fun store(cache: LogoCache, request: StationLogoRequest, signature: String, bytes: ByteArray) {
    if (request.uuid.isNotEmpty()) {
        cache.write(request.uuid, signature, bytes)
    }
}

/**
 * Whether [fetch] can be scanned for icon links.
 * An error or a status outside 200..299 is false. `text/html` and
 * `application/xhtml+xml` are true. Otherwise the body must [looksLikeMarkup]
 * and must not [looksLikeBitmap].
 *
 * @param fetch Homepage or similar response.
 * @return True when [resolveStationLogo] may read it as HTML.
 */
private fun pageIsHtml(fetch: LogoFetch): Boolean {
    if (fetch.error.isNotEmpty() || fetch.status !in 200..299) {
        return false
    }
    if (fetch.contentType.startsWith("text/html") || fetch.contentType == "application/xhtml+xml") {
        return true
    }
    return looksLikeMarkup(fetch.bytes) && !looksLikeBitmap(fetch.bytes)
}

/**
 * Icon URLs from the first `link` whose `rel` tokens include `manifest`.
 * The manifest is fetched with the logo attempt budget. A non-2xx body, an
 * error, or a cancel returns an empty list and does not call [traceFetchFailure].
 * `"src"` values are taken with a regular expression, not a JSON parser.
 * An href containing `.png`, `.jpg`, or `.webp` ranks ahead of the others.
 * Results are absolute http(s) URLs with duplicates removed. [resolveStationLogo]
 * calls this only when [iconLinks] is empty.
 *
 * @param html Page that contained the manifest link.
 * @param base Base for the manifest href, normally the final page URL.
 * @param fetch One HTTP call, wrapped by [fetchReady].
 * @param cancelled Ends the manifest fetch.
 * @param pause Wait between transient retries of the manifest.
 * @return Ranked icon URLs, or an empty list.
 * @throws InterruptedException when [pause] throws it.
 */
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

/**
 * Numeric `Retry-After` seconds, as milliseconds, capped at 120 seconds.
 * A missing header, a non-integer value, or a value at most zero yields 0.
 * An HTTP-date value is not parsed. Logo retries do not apply this delay.
 *
 * @param connection Response that may carry the header.
 * @return Milliseconds, or 0.
 */
private fun retryAfterMillis(connection: HttpURLConnection): Long {
    val raw = connection.getHeaderField("Retry-After")?.trim().orEmpty()
    val seconds = raw.toLongOrNull() ?: return 0L
    if (seconds <= 0L) {
        return 0L
    }
    return seconds.coerceAtMost(120) * 1_000L
}

/**
 * [href] resolved against [base], kept only for http and https.
 * Blank text, a `data:` href, and a resolution that throws return null.
 *
 * @param base Page or manifest URI.
 * @param href Raw href, already passed through [decodeHref] by the callers.
 * @return Absolute http(s) URL, or null.
 */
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

/**
 * Host string check for a homepage that returned image bytes directly.
 * Both hosts must be non-empty. They match when equal, or when one host
 * ends with a dot plus the other. This is not a public-suffix comparison.
 * An empty or unparsable host is false.
 *
 * @param original Homepage URL before the fetch.
 * @param finalUrl [LogoFetch.finalUrl] after redirects.
 * @return True when the two hosts meet that rule.
 */
private fun sameSite(original: String, finalUrl: String): Boolean {
    val left = runCatching { URI(original).host }.getOrNull()?.lowercase().orEmpty()
    val right = runCatching { URI(finalUrl).host }.getOrNull()?.lowercase().orEmpty()
    if (left.isEmpty() || right.isEmpty()) {
        return false
    }
    return left == right || right.endsWith(".$left") || left.endsWith(".$right")
}

/**
 * Opens [url] as an [HttpURLConnection]. Any exception returns null and is not logged.
 * [httpFetch] then reports that null as error `IOException`.
 *
 * @param url Absolute URL already checked for an http(s) scheme.
 * @return The connection, or null.
 */
private fun openLogo(url: String): HttpURLConnection? {
    return try {
        URI(url).toURL().openConnection() as? HttpURLConnection
    } catch (_: Exception) {
        null
    }
}

/**
 * Opening tags named [name], case-insensitive, including the angle brackets.
 * Closing tags and quoted `>` inside an attribute are not handled specially.
 *
 * @param html Markup to scan.
 * @param name Tag name without brackets.
 * @return Each matched opening tag, in order.
 */
private fun tagsNamed(html: String, name: String): List<String> {
    return Regex("<$name\\b[^>]*>", RegexOption.IGNORE_CASE).findAll(html).map { it.value }.toList()
}

/**
 * Double-quoted or single-quoted value of [name] in [tag].
 * The first non-empty capture is used. A missing attribute returns an empty string.
 *
 * @param tag One opening tag from [tagsNamed].
 * @param name Attribute name, matched case-insensitively.
 * @return The attribute value, or an empty string.
 */
private fun attr(tag: String, name: String): String {
    val match = Regex("""$name\s*=\s*(?:"([^"]*)"|'([^']*)')""", RegexOption.IGNORE_CASE).find(tag) ?: return ""
    return match.groupValues.drop(1).firstOrNull { it.isNotEmpty() }.orEmpty()
}

/**
 * Trims [value] and replaces `&amp;` with `&`. No other entities are decoded.
 *
 * @param value Raw attribute or manifest string.
 * @return The trimmed string with that one replacement.
 */
private fun decodeHref(value: String): String {
    return value.trim().replace("&amp;", "&")
}

/**
 * Text of the first [name] element. Nested tags are replaced with a space.
 * A missing element returns an empty string.
 *
 * @param html Markup to scan.
 * @param name Element name.
 * @return Trimmed text, or an empty string.
 */
private fun tagText(html: String, name: String): String {
    val match = Regex("<$name\\b[^>]*>(.*?)</$name>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)).find(html)
    return match?.groupValues?.get(1)?.replace(Regex("<[^>]+>"), " ")?.trim().orEmpty()
}

/**
 * `content` of the first `meta` whose `property` or `name` equals [key], ignoring case.
 *
 * @param html Markup to scan.
 * @param key Meta property or name, such as `og:site_name`.
 * @return The content, or an empty string when no tag matches.
 */
private fun metaContent(html: String, key: String): String {
    return tagsNamed(html, "meta").firstNotNullOfOrNull { tag ->
        val property = attr(tag, "property").ifBlank { attr(tag, "name") }
        if (property.equals(key, ignoreCase = true)) attr(tag, "content") else null
    }.orEmpty()
}

/**
 * Markup with `script` and `style` elements removed, then remaining tags removed,
 * then whitespace collapsed. The caller takes the first 4000 characters.
 *
 * @param html Page body.
 * @return The flattened text, possibly empty.
 */
private fun visibleText(html: String): String {
    val withoutCode = Regex("<(script|style)\\b[^>]*>.*?</\\1>", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        .replace(html, " ")
    return withoutCode.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
}

/**
 * True when the first byte that is not space, newline, carriage return, or tab is `<`.
 *
 * @param bytes Body to inspect. An empty body is false.
 * @return True when the body starts like markup.
 */
private fun looksLikeMarkup(bytes: ByteArray): Boolean {
    val start = bytes.indexOfFirst { it != ' '.code.toByte() && it != '\n'.code.toByte() && it != '\r'.code.toByte() && it != '\t'.code.toByte() }
    return start >= 0 && bytes[start] == '<'.code.toByte()
}

/**
 * Magic-byte check for PNG (0x89, 0x50), JPEG (0xFF, 0xD8), GIF (`GIF`),
 * WEBP (`RIFF` at 0 and `WE` at 8), or ICO (0, 0, 1, 0). Only those leading
 * bytes are inspected.
 *
 * @param bytes Body to inspect.
 * @return True when one of those prefixes matches.
 */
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

/**
 * Cache-file id: non-empty, and every character a letter, a digit, or `-`.
 * [FileLogoCache] uses this so the id cannot add a path segment.
 *
 * @param uuid Proposed file id.
 * @return True when the id can be used as a file name.
 */
private fun safeLogoId(uuid: String): Boolean {
    return uuid.isNotEmpty() && uuid.all { it.isLetterOrDigit() || it == '-' }
}

/**
 * Little-endian unsigned 16-bit value at [offset].
 *
 * @param bytes Array that must contain [offset] and the next byte.
 * @param offset First byte.
 * @return The value in 0..65535.
 * @throws IndexOutOfBoundsException when [offset] is out of range.
 */
private fun u16(bytes: ByteArray, offset: Int): Int {
    return (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}

/**
 * Little-endian 32-bit value at [offset], returned as a signed [Int].
 * [embeddedPng] rejects a negative size or offset before slicing.
 *
 * @param bytes Array that must contain four bytes at [offset].
 * @param offset First byte.
 * @return The bit pattern as an [Int].
 * @throws IndexOutOfBoundsException when [offset] is out of range.
 */
private fun u32(bytes: ByteArray, offset: Int): Int {
    return (bytes[offset].toInt() and 0xFF) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}

/** Tokens [stationTokens] drops. Comparison is on the already-lowercased piece. */
private val LogoStopWords = setOf("radio", "music", "station", "official", "live", "with", "from", "and", "the")

/** Connect timeout and read timeout, in milliseconds, set on every [httpFetch] connection. */
private const val LOGO_TIMEOUT_MS = 4_000
/**
 * Redirect hops [httpFetch] will follow inside one fetch. The loop condition is
 * `redirects <=` this value, so one further redirect response ends the fetch
 * with error `redirect` and does not spend another [fetchWithAttempts] try.
 */
private const val MAX_LOGO_REDIRECTS = 5
/** User-Agent [httpFetch] sends unless the caller passes another. */
private const val LOGO_USER_AGENT = "SYF-Media-Desktop/1.0"
/**
 * Largest body [httpFetch] will keep, and the largest image [FileLogoCache] will read or write.
 * A larger download returns error `too-large` and is not retried.
 */
internal const val MAX_LOGO_BYTES = 1_048_576
