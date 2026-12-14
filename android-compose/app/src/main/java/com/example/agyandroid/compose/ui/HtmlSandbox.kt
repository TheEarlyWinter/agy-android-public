package com.example.agyandroid.compose.ui

import java.net.URLDecoder

/**
 * Relative-resource sandbox for HTML artifacts.
 *
 * An artifact document is rendered with `loadDataWithBaseURL` pointed at a
 * host that never resolves on the network ([SANDBOX_HOST]). Every request
 * the document makes for a sibling resource (its own stylesheet, script or
 * image) is therefore addressed to that host and is answered by the app
 * from the same session directory, through the already-signing artifact
 * endpoint. Nothing is ever loaded from the internet on behalf of the page,
 * and the file/content schemes stay unreachable.
 *
 * The module is deliberately pure Kotlin: no platform web classes, no
 * coroutines, no I/O. That is what lets the whole boundary be unit-tested
 * on the JVM, including every rejection rule below.
 */

/** Virtual origin for artifact documents; it is intentionally not resolvable. */
const val SANDBOX_HOST = "agy-artifact.invalid"

private const val SANDBOX_ORIGIN = "https://$SANDBOX_HOST"

private const val HEX = "0123456789ABCDEF"

private const val UNSET = '\u0000'

/**
 * Directories below an artifact root that must never be served, on top of
 * the blanket rule that no path segment may start with a dot. Kept explicit
 * so the intent survives future edits to the segment rule.
 */
private val HIDDEN_SEGMENTS = setOf(".system_generated", ".git", ".svn", ".hg")

/**
 * Base URL for an artifact document: the parent directory of
 * [artifactRelPath] under the sandbox origin, always ending in '/'.
 *
 * Each directory segment is percent-encoded, so a directory whose name
 * contains a space or a non-ASCII character still produces a URL the
 * document can resolve its siblings against. A file at the artifact root
 * (no parent directory) yields the bare origin with a slash.
 */
fun sandboxBaseUrl(artifactRelPath: String): String {
    val segments = artifactRelPath.split('/').filter { it.isNotEmpty() && it != "." }
    val dir = if (segments.isEmpty()) emptyList() else segments.dropLast(1)
    if (dir.isEmpty()) return "$SANDBOX_ORIGIN/"
    val sb = StringBuilder(SANDBOX_ORIGIN).append('/')
    for (segment in dir) sb.append(encodeSegment(segment)).append('/')
    return sb.toString()
}

/**
 * Maps a sandbox request URL to the session-relative path it addresses, or
 * null when the request must not be served at all.
 *
 * Accepted: `https` on exactly [SANDBOX_HOST] (case-insensitive, optional
 * `:443`). The path is percent-decoded first and then normalised with the
 * RFC 3986 dot-segment algorithm while tracking depth, so `..` that would
 * climb above the session root is rejected instead of silently clamped.
 *
 * Rejected outright, decoded or not: a NUL character, a backslash, a colon
 * (which is how a Windows drive prefix such as `C:` would arrive), any
 * segment whose first character is '.', and any request that normalises to
 * the bare root (no resource to serve).
 */
fun resolveSandboxRelativePath(requestUri: String): String? {
    val parts = splitUrl(requestUri) ?: return null
    if (parts.scheme != "https") return null
    if (!parts.host.equals(SANDBOX_HOST, ignoreCase = true)) return null
    if (parts.port.isNotEmpty() && parts.port != "443") return null

    val decoded = try {
        // '+' is a literal in a path, not a space; protect it before decoding.
        URLDecoder.decode(parts.path.replace("+", "%2B"), "UTF-8")
    } catch (_: IllegalArgumentException) {
        return null
    }

    if (decoded.indexOf(UNSET) >= 0) return null
    if (decoded.indexOf('\\') >= 0) return null
    if (decoded.indexOf(':') >= 0) return null

    val segments = normalizeSegments(decoded) ?: return null
    if (segments.isEmpty()) return null
    for (segment in segments) {
        if (segment.isEmpty()) return null
        if (segment.startsWith(".")) return null
        if (segment in HIDDEN_SEGMENTS) return null
    }
    return segments.joinToString("/")
}

/**
 * Whether the document's own frame may navigate to [url].
 *
 * Allowed: in-document fragments, the `about:`, `data:` and `blob:`
 * schemes, non-absolute references that stay on the page, and http(s) URLs
 * on the same host whose path is the document's own base path or below it.
 * Everything else - any other origin, and the `file:`, `content:` and
 * `intent:` schemes with their local-file reach - is refused. A null URL
 * is refused too: a client that cannot name the destination is not allowed
 * to move.
 */
fun isAllowedMainFrameNavigation(url: String?, baseUrl: String): Boolean {
    val raw = url?.trim() ?: return false
    if (raw.isEmpty()) return false

    // Same-document fragment: never leaves the page.
    if (raw.startsWith("#")) return true

    val schemeLength = schemeLengthOf(raw)
    if (schemeLength == 0) {
        // A reference without a scheme stays relative - except a
        // protocol-relative URL, whose host is chosen by the document.
        return !raw.startsWith("//")
    }

    val scheme = raw.substring(0, schemeLength).lowercase()
    when (scheme) {
        "about", "data", "blob" -> return true
        "http", "https" -> Unit
        else -> return false
    }

    val base = splitUrl(baseUrl) ?: return false
    val target = splitUrl(raw) ?: return false
    if (base.host.isEmpty() || target.host.isEmpty()) return false
    if (!base.host.equals(target.host, ignoreCase = true)) return false
    return target.path.startsWith(base.path)
}

/**
 * Content type (and charset, when the type is text) for a session-relative
 * path. Unknown and binary types get the generic type with no charset.
 */
fun guessSandboxMime(relPath: String): Pair<String, String?> {
    val name = relPath.substringAfterLast('/')
    val ext = name.substringAfterLast('.', "").lowercase()
    return when (ext) {
        "html", "htm" -> "text/html" to "UTF-8"
        "css" -> "text/css" to "UTF-8"
        "js", "mjs" -> "application/javascript" to "UTF-8"
        "json" -> "application/json" to "UTF-8"
        "svg" -> "image/svg+xml" to "UTF-8"
        "txt" -> "text/plain" to "UTF-8"
        "png" -> "image/png" to null
        "jpg", "jpeg" -> "image/jpeg" to null
        "webp" -> "image/webp" to null
        "gif" -> "image/gif" to null
        "woff" -> "font/woff" to null
        "woff2" -> "font/woff2" to null
        "ttf" -> "font/ttf" to null
        else -> "application/octet-stream" to null
    }
}

// ---------------------------------------------------------------------------
// internals
// ---------------------------------------------------------------------------

private class UrlParts(val scheme: String, val host: String, val port: String, val path: String)

/**
 * Length of a leading `scheme:` prefix, or 0 when [url] is not absolute.
 * A single letter counts as a scheme only when followed by more than just
 * a separator, so `C:/tmp` is treated as an opaque scheme and refused
 * further up rather than being mistaken for a relative path.
 */
private fun schemeLengthOf(url: String): Int {
    val colon = url.indexOf(':')
    if (colon <= 0) return 0
    for (i in 0 until colon) {
        val c = url[i]
        val alpha = c in 'a'..'z' || c in 'A'..'Z'
        if (i == 0) {
            if (!alpha) return 0
            continue
        }
        if (!alpha && c !in '0'..'9' && c != '+' && c != '-' && c != '.') return 0
    }
    return colon
}

/**
 * Splits an absolute URL into scheme/host/port/path for the checks above.
 * Fragments and queries are dropped, a URL with an authority but no path
 * is treated as '/', and an authority carrying user info is refused (it
 * would otherwise be a way to display one host while addressing another).
 * Non-hierarchical URLs (`about:`, `data:`, `blob:`) come back with an
 * empty host and path.
 */
private fun splitUrl(url: String): UrlParts? {
    val colon = schemeLengthOf(url)
    if (colon <= 0) return null
    val scheme = url.substring(0, colon).lowercase()
    val rest = url.substring(colon + 1)
    if (!rest.startsWith("//")) return UrlParts(scheme, "", "", "")

    val afterSlashes = rest.substring(2)
    val authorityEnd = afterSlashes.indexOfFirst { it == '/' || it == '?' || it == '#' }
    val authority = if (authorityEnd < 0) afterSlashes else afterSlashes.substring(0, authorityEnd)
    if (authority.indexOf('@') >= 0) return null

    var path = if (authorityEnd < 0) "/" else afterSlashes.substring(authorityEnd)
    val suffix = path.indexOfAny(charArrayOf('?', '#'))
    if (suffix >= 0) path = path.substring(0, suffix)
    if (path.isEmpty()) path = "/"

    val host = authority.substringBefore(':').lowercase()
    val port = if (authority.indexOf(':') >= 0) authority.substringAfter(':') else ""
    return UrlParts(scheme, host, port, path)
}

/**
 * RFC 3986 removeDotSegments, but refusing instead of clamping: a `..`
 * that would step above the root returns null, so an escape attempt can
 * never be mistaken for a path inside the session.
 */
private fun normalizeSegments(decodedPath: String): List<String>? {
    val out = ArrayList<String>()
    for (segment in decodedPath.removePrefix("/").split('/')) {
        when (segment) {
            "", "." -> continue
            ".." -> {
                if (out.isEmpty()) return null
                out.removeAt(out.size - 1)
            }
            else -> out.add(segment)
        }
    }
    return out
}

/** Percent-encodes everything outside the RFC 3986 unreserved set. */
private fun encodeSegment(segment: String): String {
    val sb = StringBuilder(segment.length + 8)
    for (byte in segment.toByteArray(Charsets.UTF_8)) {
        val value = byte.toInt() and 0xFF
        val c = value.toChar()
        val keep = c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' ||
            c == '-' || c == '.' || c == '_' || c == '~'
        if (keep) {
            sb.append(c)
        } else {
            sb.append('%').append(HEX[value shr 4]).append(HEX[value and 0x0F])
        }
    }
    return sb.toString()
}
