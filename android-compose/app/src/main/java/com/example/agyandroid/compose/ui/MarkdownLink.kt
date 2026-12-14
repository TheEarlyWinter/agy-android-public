package com.example.agyandroid.compose.ui

// F1: markdown links become tappable, but only the harmless ones leave the
// app. Every rule lives in this file as a pure function so the security
// behaviour (no file: opened, no javascript:/intent:/content:/data: URI
// handed to the system) is unit-tested on the JVM; LinkOpener.kt only
// carries out the verdict.

/** What a tapped markdown link is allowed to do. */
sealed interface MarkdownLinkAction {
    /** http:// https:// mailto: — hand the URI to an external app. */
    data class Open(val uri: String) : MarkdownLinkAction

    /**
     * file:// pointing at the host machine. The phone never tries to open
     * it (or to expose it as a URI); the path is copied instead and the
     * toast names [basename].
     */
    data class CopyPath(val path: String, val basename: String) : MarkdownLinkAction

    /** Every other scheme, and anything that is not absolute: refused. */
    data class Refuse(val note: String) : MarkdownLinkAction
}

const val LINK_REFUSED_NOTE: String = "不支持打开该类型链接"
const val LINK_COPIED_PREFIX: String = "已复制电脑端路径："

/**
 * Decides what tapping [raw] may do.
 *
 * Only `http`, `https` and `mailto` are ever opened. `file` is downgraded to
 * a clipboard copy of the host path. Everything else — `javascript:`,
 * `intent:`, `content:`, `data:` and any scheme this build has never heard
 * of — is refused, so a model that emits a hostile link cannot make the app
 * fire an Intent.
 */
fun classifyMarkdownLink(raw: String): MarkdownLinkAction {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return MarkdownLinkAction.Refuse(LINK_REFUSED_NOTE)
    val colon = trimmed.indexOf(':')
    // No scheme at all (relative path, "#anchor", plain word): nothing to open.
    if (colon <= 0) return MarkdownLinkAction.Refuse(LINK_REFUSED_NOTE)
    val scheme = trimmed.substring(0, colon).lowercase()
    if (!scheme.all { it.isLetterOrDigit() || it == '+' || it == '-' || it == '.' }) {
        return MarkdownLinkAction.Refuse(LINK_REFUSED_NOTE)
    }
    val rest = trimmed.substring(colon + 1)
    return when (scheme) {
        "http", "https", "mailto" ->
            // "https://" alone has no destination: refuse instead of
            // launching a browser on an empty page.
            if (rest.any { it.isLetterOrDigit() }) {
                MarkdownLinkAction.Open(trimmed)
            } else {
                MarkdownLinkAction.Refuse(LINK_REFUSED_NOTE)
            }
        "file" -> {
            val path = hostPathOf(trimmed)
            if (path.isEmpty()) {
                MarkdownLinkAction.Refuse(LINK_REFUSED_NOTE)
            } else {
                MarkdownLinkAction.CopyPath(path, basenameOf(path))
            }
        }
        else -> MarkdownLinkAction.Refuse(LINK_REFUSED_NOTE)
    }
}

/**
 * The path carried by a `file:` URI, with the protocol and the leading
 * slashes of the authority form removed: `file:///C:/a/b.pdf` and
 * `file://C:/a/b.pdf` both give `C:/a/b.pdf`. Percent escapes are kept
 * verbatim — the point is to hand back exactly what the model wrote.
 */
internal fun hostPathOf(raw: String): String {
    var path = raw.substringAfter(':', "").trim()
    if (path.startsWith("//")) path = path.substring(2)
    if (path.length >= 3 && path[0] == '/' && path[1].isLetter() && path[2] == ':') {
        path = path.substring(1)
    }
    return path
}

/** Last segment of [path], for the "copied" toast. */
internal fun basenameOf(path: String): String {
    val cut = path.trimEnd('/', '\\')
    val index = maxOf(cut.lastIndexOf('/'), cut.lastIndexOf('\\'))
    val name = if (index >= 0) cut.substring(index + 1) else cut
    return name.ifEmpty { cut }
}

/**
 * True for a character that can still belong to a bare URL: printable
 * ASCII. Any non-ASCII character ends the URL, which is what keeps
 * `看https://example.com就行` from swallowing the Chinese sentence that
 * follows and makes the trailing-punctuation pass (below) a belt-and-braces
 * second line of defence.
 */
internal fun isBareUrlChar(c: Char): Boolean = c.code in 0x21..0x7E

/** Trailing marks that end the sentence, not the URL. */
private const val TRAILING_URL_PUNCT = ".,;:!?'\"…。，、；：！？）】」』》〉"

/**
 * Drops the sentence punctuation a bare URL picked up: `https://a.com。`
 * and `(see https://a.com)` keep only the URL. Closing brackets are removed
 * only while they are unbalanced, so a Wikipedia URL such as
 * `https://en.wikipedia.org/wiki/Kotlin_(programming_language)` survives
 * whole.
 */
fun trimBareUrlEnd(raw: String): String {
    var url = raw
    while (url.isNotEmpty()) {
        val last = url.last()
        val drop = when {
            TRAILING_URL_PUNCT.indexOf(last) >= 0 -> true
            last == ')' -> url.count { it == ')' } > url.count { it == '(' }
            last == ']' -> url.count { it == ']' } > url.count { it == '[' }
            last == '}' -> url.count { it == '}' } > url.count { it == '{' }
            else -> false
        }
        if (!drop) break
        url = url.dropLast(1)
    }
    return url
}

/**
 * The bare URL that starts at [start] in [text], or "" when the run is not
 * a link the classifier would open (`https://` on its own, `https://...`).
 * Pure, so parseInline stays testable without composing anything.
 */
fun bareLinkAt(text: String, start: Int): String {
    if (!text.startsWith("http://", start, ignoreCase = true) &&
        !text.startsWith("https://", start, ignoreCase = true)
    ) {
        return ""
    }
    var end = start
    while (end < text.length && isBareUrlChar(text[end])) end++
    val url = trimBareUrlEnd(text.substring(start, end))
    return if (classifyMarkdownLink(url) is MarkdownLinkAction.Open) url else ""
}
