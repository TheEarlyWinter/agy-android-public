package com.example.agyandroid.compose.data

/**
 * One excerpt of a message body around its first hit, plus the highlight
 * range inside [snippet] (`[matchStart, matchEnd)`, end exclusive).
 */
data class SnippetSlice(val snippet: String, val matchStart: Int, val matchEnd: Int)

/** U+2026, appended to any side the excerpt had to cut. */
private const val ELLIPSIS = "\u2026"

/**
 * First hit of [query] in [text], case-insensitive for the half/full width
 * scripts the app stores, with up to [radius] characters of context on each
 * side. The search is plain `indexOf`: Chinese needs no tokenizer, and the
 * like-for-like substring semantics keep the highlight honest.
 *
 * Cut points never split a surrogate pair, and any cut side gets a trailing
 * "…" whose length is counted into [SnippetSlice.matchStart] so the highlight
 * always indexes the returned text, not the original.
 *
 * Null when either side is empty or nothing matches; the match itself is
 * always kept whole.
 */
fun buildSearchSnippet(text: String, query: String, radius: Int = 36): SnippetSlice? {
    if (text.isEmpty() || query.isEmpty()) return null
    val hit = text.indexOf(query, ignoreCase = true)
    if (hit < 0) return null
    val matchEnd = hit + query.length
    val window = if (radius > 0) radius else 0

    var start = (hit - window).coerceAtLeast(0)
    var end = (matchEnd + window).coerceAtMost(text.length)
    // A cut inside a surrogate pair would emit a lone half (and Android
    // renders the replacement glyph); step back one so the pair survives.
    if (start > 0 && start < text.length && Character.isLowSurrogate(text[start])) start--
    if (end < text.length && end > 0 && Character.isLowSurrogate(text[end])) end--
    // The window is never allowed to eat into the match itself.
    if (start > hit) start = hit
    if (end < matchEnd) end = matchEnd

    val head = if (start > 0) ELLIPSIS else ""
    val tail = if (end < text.length) ELLIPSIS else ""
    val snippet = head + text.substring(start, end) + tail
    return SnippetSlice(
        snippet = snippet,
        matchStart = head.length + (hit - start),
        matchEnd = head.length + (matchEnd - start)
    )
}
