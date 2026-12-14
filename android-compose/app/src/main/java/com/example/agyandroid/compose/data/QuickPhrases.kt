package com.example.agyandroid.compose.data

import kotlinx.serialization.Serializable

/**
 * One user shortcut for the composer (v1.5.0 F8): a short [label] the
 * slash panel and the picker show, the [content] it writes into the
 * draft, and whether tapping it sends immediately.
 *
 * Every field carries a default so a prefs file written by an older build
 * still decodes, and so a hand-edited row can never fail the whole file.
 */
@Serializable
data class QuickPhrase(
    val id: String = "",
    val label: String = "",
    val content: String = "",
    val autoSend: Boolean = false
)

/** How many shortcuts may exist at once. */
const val QUICK_PHRASES_MAX = 30

/** The longest accepted body of one shortcut, in characters. */
const val QUICK_PHRASE_CONTENT_MAX = 1000

/**
 * The five shortcuts a fresh install starts with: the daily round of
 * "keep going", "look at git", "run the tests", "summarise", "ship it".
 * All insert into the draft (autoSend off) — nothing is ever sent by a
 * single tap unless the user turned that on for that phrase.
 *
 * Ids are stable on purpose, so a later release can still recognise a
 * built-in row the user edited (see [restoreDefaultQuickPhrases]).
 */
val DEFAULT_QUICK_PHRASES: List<QuickPhrase> = listOf(
    QuickPhrase(id = "qp-default-1", label = "继续", content = "继续"),
    QuickPhrase(id = "qp-default-2", label = "看 git 状态", content = "帮我看一下当前 git status 和 git diff"),
    QuickPhrase(id = "qp-default-3", label = "跑全量测试", content = "跑一下当前项目的全量测试并汇报结果"),
    QuickPhrase(id = "qp-default-4", label = "总结进度", content = "总结一下目前完成的改动和剩余问题"),
    QuickPhrase(id = "qp-default-5", label = "提交推送", content = "确认无误，提交并推送")
)

/** The label to draw, with the body's first line standing in when blank. */
fun quickPhraseLabel(phrase: QuickPhrase): String {
    val label = phrase.label.trim()
    if (label.isNotEmpty()) return label
    return phrase.content.trim().lineSequence().firstOrNull()?.trim().orEmpty()
}

/** A one-line preview of the body, for list rows. */
fun quickPhrasePreview(phrase: QuickPhrase): String =
    phrase.content.trim().replace('\n', ' ')

/**
 * Why a draft of a shortcut may not be saved, or null when it may.
 * Kept pure so the sheet and the tests share one definition of "valid".
 */
fun quickPhraseRejection(label: String, content: String): String? = when {
    label.isBlank() -> "标题不能为空"
    content.isBlank() -> "正文不能为空"
    content.trim().length > QUICK_PHRASE_CONTENT_MAX ->
        "单条正文最多 $QUICK_PHRASE_CONTENT_MAX 字"
    else -> null
}

/**
 * A fresh id that no row in [phrases] uses. Deterministic (no clock, no
 * random source) so the ordering tests can assert exact ids.
 */
fun nextQuickPhraseId(phrases: List<QuickPhrase>): String {
    val used = phrases.mapTo(HashSet()) { it.id }
    var n = phrases.size + 1
    while (used.contains("qp-$n")) n++
    return "qp-$n"
}

/** The outcome of one add/edit: the new full list, or why it was refused. */
sealed class QuickPhrasesEdit {
    class Ok(val phrases: List<QuickPhrase>) : QuickPhrasesEdit()
    class Rejected(val reason: String) : QuickPhrasesEdit()
}

/** Appends a new shortcut at the end, trimmed, with a fresh id. */
fun addQuickPhrase(
    phrases: List<QuickPhrase>,
    label: String,
    content: String,
    autoSend: Boolean = false
): QuickPhrasesEdit {
    quickPhraseRejection(label, content)?.let { return QuickPhrasesEdit.Rejected(it) }
    if (phrases.size >= QUICK_PHRASES_MAX) {
        return QuickPhrasesEdit.Rejected("最多 $QUICK_PHRASES_MAX 条短语")
    }
    val phrase = QuickPhrase(
        id = nextQuickPhraseId(phrases),
        label = label.trim(),
        content = content.trim(),
        autoSend = autoSend
    )
    return QuickPhrasesEdit.Ok(phrases + phrase)
}

/** Rewrites one shortcut in place (order and id untouched). */
fun updateQuickPhrase(
    phrases: List<QuickPhrase>,
    id: String,
    label: String,
    content: String,
    autoSend: Boolean
): QuickPhrasesEdit {
    quickPhraseRejection(label, content)?.let { return QuickPhrasesEdit.Rejected(it) }
    val index = phrases.indexOfFirst { it.id == id }
    if (index < 0) return QuickPhrasesEdit.Ok(phrases)
    val next = phrases.toMutableList()
    next[index] = next[index].copy(
        label = label.trim(),
        content = content.trim(),
        autoSend = autoSend
    )
    return QuickPhrasesEdit.Ok(next)
}

/** Drops one shortcut. An empty result is a legitimate state. */
fun deleteQuickPhrase(phrases: List<QuickPhrase>, id: String): List<QuickPhrase> =
    phrases.filterNot { it.id == id }

/** Moves one row from [from] to [to]; out-of-range moves change nothing. */
fun moveQuickPhrase(phrases: List<QuickPhrase>, from: Int, to: Int): List<QuickPhrase> {
    if (from !in phrases.indices || to !in phrases.indices || from == to) return phrases
    val next = phrases.toMutableList()
    next.add(to, next.removeAt(from))
    return next
}

/**
 * Puts the five built-ins back at the top (original text, autoSend off)
 * and keeps every row the user wrote of their own — restoring must never
 * be a silent way to lose custom shortcuts. A row whose label matches a
 * built-in counts as that built-in and is replaced by the canonical one.
 *
 * Matching is by label AND by id: a built-in the user renamed keeps its
 * `qp-default-N` id under the new title, and filtering on the label alone
 * would keep that renamed row next to the restored canonical one — two
 * rows sharing one id, so the sheet would expand and delete both at once.
 * Any other duplicate ids already in the list collapse to their first row.
 */
fun restoreDefaultQuickPhrases(current: List<QuickPhrase>): List<QuickPhrase> {
    val builtInLabels = DEFAULT_QUICK_PHRASES.mapTo(HashSet()) { it.label }
    val builtInIds = DEFAULT_QUICK_PHRASES.mapTo(HashSet()) { it.id }
    val seenIds = HashSet<String>()
    val custom = current.filter { row ->
        if (row.label.trim() in builtInLabels || row.id in builtInIds) {
            false
        } else if (row.id.isEmpty()) {
            true
        } else {
            seenIds.add(row.id)
        }
    }
    return (DEFAULT_QUICK_PHRASES + custom).take(QUICK_PHRASES_MAX)
}

/** Keyword filter over label and body; a blank query shows everything. */
fun filterQuickPhrases(phrases: List<QuickPhrase>, query: String): List<QuickPhrase> {
    val needle = query.trim().lowercase()
    if (needle.isEmpty()) return phrases
    return phrases.filter {
        it.label.lowercase().contains(needle) || it.content.lowercase().contains(needle)
    }
}

/**
 * Joins a shortcut body onto the current draft: an empty draft becomes the
 * body, a draft already ending in whitespace is extended as is, and
 * anything else gets one newline between.
 */
fun appendToDraft(draft: String, content: String): String {
    val body = content.trim()
    if (body.isEmpty()) return draft
    if (draft.isBlank()) return body
    return if (draft.last().isWhitespace()) draft + body else draft + "\n" + body
}

/**
 * Drops a leading `/token` from the draft. The slash panel is opened by
 * typing `/foo`, so picking a phrase there must replace that token rather
 * than append after it. A draft without a leading slash is returned as is.
 */
fun stripLeadingSlashToken(draft: String): String {
    val lead = draft.takeWhile { it.isWhitespace() }
    val rest = draft.substring(lead.length)
    if (!rest.startsWith("/")) return draft
    return rest.dropWhile { !it.isWhitespace() }.trimStart()
}

/** What the draft becomes when [phrase] is picked, slash token included. */
fun phraseDraftAfterPick(draft: String, content: String, fromSlash: Boolean): String {
    val base = if (fromSlash) stripLeadingSlashToken(draft) else draft
    return appendToDraft(base, content)
}

/**
 * One-shot default fill. A missing field decodes to the built-in list with
 * [AppPrefs.quickPhrasesInitialized] false, so the first launch after the
 * upgrade lands here; afterwards the flag is true and this is a no-op —
 * which is what keeps "the user deleted every phrase" deleted.
 */
fun AppPrefs.withQuickPhrasesSeeded(): AppPrefs {
    if (quickPhrasesInitialized) return this
    return copy(
        quickPhrases = if (quickPhrases.isEmpty()) DEFAULT_QUICK_PHRASES else quickPhrases,
        quickPhrasesInitialized = true
    )
}

/** Writes the list and stamps the marker, so clearing all sticks. */
fun AppPrefs.withQuickPhrases(phrases: List<QuickPhrase>): AppPrefs =
    copy(quickPhrases = phrases, quickPhrasesInitialized = true)
