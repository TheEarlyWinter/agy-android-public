package com.example.agyandroid.compose.data

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * One message picked for a quoted reply (v1.5.0 F7).
 *
 * [preview] is the one-line bar above the composer, [fullText] is what
 * gets prefixed onto the next send. Both are code-point truncated, so a
 * surrogate pair (an emoji, a rare CJK ext-B glyph) is never cut in half.
 */
data class QuotedReply(
    val roleLabel: String,
    val preview: String,
    val fullText: String
)

/**
 * A quote block that a message opens with, split back apart for display.
 * [body] is the quoted lines with the `> ` markers removed, [remainder] is
 * what the author actually typed.
 */
data class LeadingQuote(
    val roleLabel: String,
    val body: String,
    val remainder: String
)

/**
 * Pure formatting rules behind "引用回复" and "导出 Markdown" (v1.5.0 F7).
 *
 * Nothing here touches the protocol: a quote is only text this device
 * prepends to the prompt it was going to send anyway, and an export is
 * only a local file handed to the system share sheet. Keeping the rules
 * free of Android types lets the JVM tests pin them exactly.
 */
object QuoteExport {

    /** One-line bar budget, in code points. */
    const val PREVIEW_LIMIT = 120

    /** What actually rides along in the prompt, in code points. */
    const val FULL_LIMIT = 800

    /** Longest sanitised file-name stem, in code points. */
    const val PREFIX_LIMIT = 40

    /** How many exported .md files we let pile up in the share cache. */
    const val KEEP_EXPORTS = 20

    const val FALLBACK_PREFIX = "message"
    const val FALLBACK_ROLE = "消息"

    private const val ELLIPSIS = "…"
    private val ILLEGAL_NAME_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F]")
    private val WHITESPACE_RUN = Regex("\\s+")
    private val DASH_RUN = Regex("-{2,}")
    private val STAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss")

    /** Speaker name shown inside the quote header. */
    fun roleLabel(role: Role, aiName: String): String = when (role) {
        Role.User -> "我"
        Role.Assistant -> aiName.trim().ifEmpty { FALLBACK_ROLE }
        else -> FALLBACK_ROLE
    }

    /**
     * Builds the stored quote, or null when the message carries no text
     * (a pure tool/attachment bubble is not worth quoting).
     */
    fun quotedFrom(roleLabel: String, text: String): QuotedReply? {
        val body = text.trim()
        if (body.isEmpty()) return null
        val label = roleLabel.trim()
            .replace('\n', ' ')
            .replace('\r', ' ')
            .ifEmpty { FALLBACK_ROLE }
        return QuotedReply(
            roleLabel = label,
            preview = truncate(body, PREVIEW_LIMIT),
            fullText = truncate(body, FULL_LIMIT)
        )
    }

    /**
     * Code-point truncation. The result is at most [maxCodePoints] code
     * points plus one trailing ellipsis, and never ends on half a
     * surrogate pair.
     */
    fun truncate(text: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        if (text.codePointCount(0, text.length) <= maxCodePoints) return text
        return takeCodePoints(text, maxCodePoints) + ELLIPSIS
    }

    /**
     * The Markdown block for one quote:
     *
     * ```
     * > 引用（AGY）：
     * > 第一行
     * > 第二行
     * ```
     *
     * Every body line carries its own `> ` marker, so blank lines inside
     * the quoted text stay inside the quote when the host renders it.
     */
    fun quoteBlock(quote: QuotedReply): String {
        val body = quote.fullText.ifEmpty { quote.preview }
        val lines = body.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        return buildString {
            append("> 引用（").append(quote.roleLabel).append("）：")
            for (line in lines) {
                append('\n').append("> ").append(line)
            }
        }
    }

    /**
     * The text that actually leaves the phone. A blank input yields ""
     * even when a quote is staged — a bare quote block is never sent.
     */
    fun composedMessage(quote: QuotedReply?, input: String): String {
        val body = input.trim()
        if (body.isEmpty()) return ""
        if (quote == null) return body
        return quoteBlock(quote) + "\n\n" + body
    }

    /**
     * Splits a message that opens with our own quote block back into
     * (label, quoted body, typed text) so the bubble can draw the quote as
     * a strip instead of showing raw `>` markers. Only the exact header
     * produced by [quoteBlock] is recognised, so a hand-typed `>` line
     * stays plain text.
     */
    fun leadingQuote(text: String): LeadingQuote? {
        val lines = text.replace("\r\n", "\n").replace('\r', '\n').split('\n')
        val header = HEADER.matchEntire(lines.firstOrNull() ?: return null) ?: return null
        val body = mutableListOf<String>()
        var index = 1
        while (index < lines.size) {
            val line = lines[index]
            when {
                line == ">" -> body += ""
                line.startsWith("> ") -> body += line.substring(2)
                else -> break
            }
            index += 1
        }
        if (body.isEmpty()) return null
        val remainder = lines.drop(index).joinToString("\n").trim()
        return LeadingQuote(header.groupValues[1].trim(), body.joinToString("\n"), remainder)
    }

    private val HEADER = Regex("^> 引用（([^）\\n]{1,60})）：$")

    /** Strips path separators and control characters; never empty. */
    fun safeFilePrefix(raw: String): String {
        var name = ILLEGAL_NAME_CHARS.replace(raw, " ")
        name = WHITESPACE_RUN.replace(name, "-")
        name = DASH_RUN.replace(name, "-")
        name = name.trim('-', '.', ' ')
        if (name.codePointCount(0, name.length) > PREFIX_LIMIT) {
            name = takeCodePoints(name, PREFIX_LIMIT).trim('-', '.', ' ')
        }
        return name.ifEmpty { FALLBACK_PREFIX }
    }

    /** `cacheDir/shared/<safe-prefix>-<timestamp>.md`, local time. */
    fun exportFileName(
        prefix: String,
        epochMs: Long,
        zone: ZoneId = ZoneId.systemDefault()
    ): String {
        val stamp = STAMP.format(Instant.ofEpochMilli(epochMs).atZone(zone))
        return safeFilePrefix(prefix) + "-" + stamp + ".md"
    }

    /**
     * Markdown bytes: LF only, one trailing newline, no BOM. A leading
     * U+FEFF is dropped because some clipboard paths smuggle one in, and
     * a BOM inside a .md is just an invisible typo.
     */
    fun markdownBytes(text: String): ByteArray = normalizeMarkdown(text).toByteArray(Charsets.UTF_8)

    fun normalizeMarkdown(text: String): String {
        var body = text.replace("\r\n", "\n").replace('\r', '\n')
        while (body.startsWith("\uFEFF")) body = body.substring(1)
        body = body.trimEnd('\n')
        return if (body.isEmpty()) "" else body + "\n"
    }

    /**
     * Names to delete so at most [keep] exports survive in the share
     * cache: oldest (smallest timestamp) first. Input pairs are
     * (file name, last-modified millis).
     */
    fun exportsToPrune(
        existing: List<Pair<String, Long>>,
        keep: Int = KEEP_EXPORTS
    ): List<String> {
        if (keep < 0) return emptyList()
        if (existing.size <= keep) return emptyList()
        return existing.sortedBy { it.second }.take(existing.size - keep).map { it.first }
    }

    private fun takeCodePoints(text: String, maxCodePoints: Int): String {
        if (maxCodePoints <= 0) return ""
        if (text.codePointCount(0, text.length) <= maxCodePoints) return text
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints))
    }
}
