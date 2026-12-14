package com.example.agyandroid.compose.ui

import com.example.agyandroid.compose.data.Diff
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.ToolCall

/**
 * How a flat timeline becomes the chat's visual rows (v1.1.1 polish).
 *
 * Consecutive process items — tool calls, thought segments, and diff-only
 * assistant messages — collapse into one grouped card instead of a stack
 * of identical full-width bars. Consecutive assistant prose messages form
 * one turn under a single nameplate. Everything else (user lines, system
 * lines, an assistant message carrying both prose and a diff) stays a
 * single row rendered exactly as before.
 *
 * Pure and Compose-free so JVM unit tests can lock the grouping rules.
 */
sealed interface ChatDisplayRow {
    val messages: List<Message>
}

data class SingleChatRow(val message: Message) : ChatDisplayRow {
    override val messages: List<Message> get() = listOf(message)
}

/** Consecutive assistant prose under one nameplate. */
data class AssistantTurnRow(override val messages: List<Message>) : ChatDisplayRow

/** Consecutive thought segments only: one faint merged line. */
data class ThoughtGroupRow(override val messages: List<Message>) : ChatDisplayRow

/** A run of tool / diff / thought items between prose blocks. */
data class ProcessGroupRow(override val messages: List<Message>) : ChatDisplayRow

/**
 * The assistant turn header: ONE nameplate per reply turn, inserted right
 * after the user bubble (or at the head of a turn that has no user line).
 * Carries the turn's messages so the header can find every expandable key.
 *
 * [showExpandAll] is false for a plain prose reply or for a reply with a
 * single thought segment — the turn switch would only duplicate a control
 * that is already inline, so the header renders the nameplate alone.
 */
data class TurnHeaderRow(
    override val messages: List<Message>,
    val turnKey: String,
    val showExpandAll: Boolean = true
) : ChatDisplayRow

/** The stable list key of a row headed by [message] (its id, else a seq+role fallback). */
fun chatRowKeyOf(message: Message): String =
    message.id.ifEmpty { "row-${message.seq}-${message.role.name.lowercase()}" }

/** Every expandable key inside one turn, for the turn-level switch. */
data class TurnExpandables(
    val groupKeys: List<String>,
    val thoughtKeys: List<String>,
    val toolIds: List<String>,
    val diffIds: List<String>
)

/**
 * Collects the REAL expandable targets of already-grouped [rows] (A28):
 * exactly the controls the renderer paints — a tool row needs a non-null
 * tool, a diff needs a diff, keys are the same stable keys the toggles
 * store under (never a raw empty id shared by every id-less row).
 */
fun expandablesOfRows(rows: List<ChatDisplayRow>): TurnExpandables {
    val groups = mutableListOf<String>()
    val thoughts = mutableListOf<String>()
    val tools = mutableListOf<String>()
    val diffs = mutableListOf<String>()
    for (row in rows) {
        when (row) {
            is ProcessGroupRow -> {
                val key = chatRowKeyOf(row.messages.first())
                groups += key
                if (thoughtSegmentsOf(row.messages).isNotEmpty()) {
                    thoughts += "$key-thought"
                }
                for (m in row.messages) {
                    if (m.role == Role.Tool && m.tool != null) tools += chatRowKeyOf(m)
                    if (m.diff != null) diffs += chatRowKeyOf(m)
                }
            }
            is ThoughtGroupRow -> thoughts += chatRowKeyOf(row.messages.first())
            is SingleChatRow -> {
                val m = row.message
                if (m.role == Role.Tool && m.tool != null) tools += chatRowKeyOf(m)
                if (m.diff != null) diffs += chatRowKeyOf(m)
                if (m.role == Role.Thought) thoughts += chatRowKeyOf(m)
            }
            else -> Unit
        }
    }
    return TurnExpandables(groups, thoughts, tools, diffs)
}

/** Collects the expandable keys of a turn's messages (header click targets). */
fun turnExpandables(messages: List<Message>): TurnExpandables =
    expandablesOfRows(buildGroupedRows(messages))

fun TurnExpandables.isEmpty(): Boolean =
    groupKeys.isEmpty() && thoughtKeys.isEmpty() && toolIds.isEmpty() && diffIds.isEmpty()

/** Input-island context label, e.g. "82%". */
fun contextUsageLabel(usagePct: Double): String =
    "${kotlin.math.round(usagePct).toInt().coerceIn(0, 100)}%"

/** An assistant message whose only payload is a diff: a process item. */
fun Message.isDiffOnlyItem(): Boolean =
    role == Role.Assistant && diff != null && text.isBlank() && thought.isBlank()

private fun Message.isProcessItem(): Boolean =
    role == Role.Tool || role == Role.Thought || isDiffOnlyItem()

private fun Message.isAssistantProse(): Boolean =
    role == Role.Assistant && diff == null

/** The readable thought text of a thought message. */
fun thoughtTextOf(message: Message): String =
    message.thought.ifEmpty { message.text }

/** Builds display rows from the oldest-first timeline. */
fun buildChatDisplayRows(messages: List<Message>): List<ChatDisplayRow> {
    val base = buildGroupedRows(messages)
    return insertTurnHeaders(base)
}

/**
 * Whether the header's turn-level switch is worth showing at all (pure,
 * unit-locked): a real operation group / tool / diff, or at least two
 * separate thought blocks. A plain prose reply and a reply with one lone
 * thought segment keep the right-hand side of the header empty.
 */
fun shouldShowExpandAll(expandables: TurnExpandables): Boolean =
    expandables.groupKeys.isNotEmpty() ||
        expandables.toolIds.isNotEmpty() ||
        expandables.diffIds.isNotEmpty() ||
        expandables.thoughtKeys.size >= 2

/** A row that only exists because the assistant produced something. */
private fun ChatDisplayRow.isAssistantOutput(): Boolean = when (this) {
    is AssistantTurnRow, is ThoughtGroupRow, is ProcessGroupRow -> true
    is SingleChatRow -> message.role != Role.User && message.role != Role.System
    is TurnHeaderRow -> false
}

/**
 * True when the live turn — every row after the last user bubble — already
 * owns a [TurnHeaderRow] (its tools already landed, so only the final
 * prose is still streaming). The streaming block must not paint a second
 * nameplate in that case.
 */
fun turnAlreadyHasHeader(rows: List<ChatDisplayRow>): Boolean {
    for (index in rows.indices.reversed()) {
        val row = rows[index]
        if (row is SingleChatRow && row.message.role == Role.User) return false
        if (row is TurnHeaderRow) return true
    }
    return false
}

/**
 * Inserts ONE TurnHeaderRow at the head of every turn (a user message and
 * everything after it, up to the next user message) that contains any
 * assistant output. The header sits right after the user row so it reads
 * as that reply's nameplate, not as part of the previous turn. A turn of
 * pure user messages / system notices gets no header.
 */
private fun insertTurnHeaders(base: List<ChatDisplayRow>): List<ChatDisplayRow> {
    val out = mutableListOf<ChatDisplayRow>()
    var turn = mutableListOf<ChatDisplayRow>()
    fun flushTurn() {
        if (turn.isEmpty()) return
        val hasOutput = turn.any { it.isAssistantOutput() }
        if (!hasOutput) {
            out.addAll(turn)
            turn = mutableListOf()
            return
        }
        // Same collection the header click uses (A28): the switch appears
        // only for targets that really paint a control.
        val showExpandAll = shouldShowExpandAll(expandablesOfRows(turn))
        // The header belongs directly above the reply it names: after the
        // user bubble and after any system notice opening the turn, never
        // on top of either (a System-first turn used to get it at index 0).
        val insertAt = turn.indexOfFirst { it.isAssistantOutput() }.coerceAtLeast(0)
        val turnMessages = turn.flatMap { it.messages }
        val userMessage = turn.filterIsInstance<SingleChatRow>()
            .firstOrNull { it.message.role == Role.User }?.message
        val turnKey = chatRowKeyOf(userMessage ?: turnMessages.first())
        out.addAll(turn.subList(0, insertAt))
        out += TurnHeaderRow(turnMessages, turnKey, showExpandAll)
        out.addAll(turn.subList(insertAt, turn.size))
        turn = mutableListOf()
    }
    for (row in base) {
        if (row is SingleChatRow && row.message.role == Role.User && turn.isNotEmpty()) {
            flushTurn()
        }
        turn += row
    }
    flushTurn()
    return out
}

private fun buildGroupedRows(messages: List<Message>): List<ChatDisplayRow> {
    val out = mutableListOf<ChatDisplayRow>()
    var i = 0
    while (i < messages.size) {
        val first = messages[i]
        when {
            first.isAssistantProse() -> {
                val run = mutableListOf<Message>()
                while (i < messages.size && messages[i].isAssistantProse()) {
                    run += messages[i]
                    i++
                }
                out += AssistantTurnRow(run)
            }
            first.isProcessItem() -> {
                val run = mutableListOf<Message>()
                while (i < messages.size && messages[i].isProcessItem()) {
                    run += messages[i]
                    i++
                }
                out += if (run.all { it.role == Role.Thought }) {
                    ThoughtGroupRow(run)
                } else {
                    ProcessGroupRow(run)
                }
            }
            else -> {
                out += SingleChatRow(first)
                i++
            }
        }
    }
    return out
}

/** The one-line status a process group header reports (null when no tools). */
fun processStatusLabel(messages: List<Message>): String? {
    val tools = messages.mapNotNull { it.tool }
    if (tools.isEmpty()) return null
    return when {
        tools.any { it.status == "failed" } -> "有失败"
        tools.any { it.status != "completed" } -> "进行中"
        else -> "全部完成"
    }
}

/** Thought segments worth showing in a merged line (blank ones dropped). */
fun thoughtSegmentsOf(messages: List<Message>): List<String> =
    messages.filter { it.role == Role.Thought }
        .map { thoughtTextOf(it) }
        .filter { it.isNotBlank() }

/** Added / removed counts of already-computed preview [lines] (A20). */
fun diffLineStatsOf(lines: List<DiffLine>): Pair<Int, Int> {
    var added = 0
    var removed = 0
    for (line in lines) {
        when (line.kind) {
            DiffLineKind.Added -> added++
            DiffLineKind.Removed -> removed++
            DiffLineKind.Context -> Unit
        }
    }
    return added to removed
}

/** Added / removed line counts of one diff (same capped lines the card paints). */
fun diffLineStats(diff: Diff): Pair<Int, Int> =
    diffLineStatsOf(computeDiffLines(diff.oldText, diff.newText))

/** File name tail of a path (either separator), "" for an empty path. */
fun fileNameOf(p: String): String {
    val trimmed = p.trim().replace('\\', '/').trimEnd('/')
    if (trimmed.isEmpty()) return ""
    return trimmed.substringAfterLast('/')
}

/** Parent directory of a path in slash form, "" when there is none. */
fun parentDirOf(p: String): String {
    val trimmed = p.trim().replace('\\', '/').trimEnd('/')
    val idx = trimmed.lastIndexOf('/')
    return if (idx > 0) trimmed.substring(0, idx) else ""
}

/** Chinese action label for a tool kind, "" when the kind has none. */
fun toolKindActionLabel(kind: String): String = when (kind.lowercase()) {
    "read" -> "读取"
    "edit" -> "编辑"
    "execute" -> "执行"
    "fetch" -> "获取"
    "think" -> "思考"
    "search" -> "搜索"
    else -> ""
}

/** Whitespace-normalized single-line text for echo comparisons (A21). */
fun normalizeEchoText(raw: String): String =
    raw.trim().replace(Regex("\\s+"), " ")

/**
 * True only when the tool title is the command echoed back: an exact
 * (whitespace-normalized) match, or a title carrying a truncation
 * ellipsis whose core is a prefix of the command. A bare prefix in
 * either direction ("Get" vs "Get-ChildItem …", "git status" vs
 * "git status：提交前检查") carries information and must be kept.
 */
fun toolTitleEchoesCommand(tool: ToolCall): Boolean {
    val rawTitle = tool.title.trim()
    val titleTruncated = rawTitle.endsWith("...") || rawTitle.endsWith("…")
    val title = normalizeEchoText(
        rawTitle.removeSuffix("...").removeSuffix("…").trim()
    )
    val command = normalizeEchoText(
        tool.command.trim().lineSequence().firstOrNull()?.trim().orEmpty()
    )
    if (title.isEmpty() || command.isEmpty()) return false
    if (title == command) return true
    return titleTruncated && title.length >= 8 && command.startsWith(title)
}

/**
 * Middle-elides a long directory/label to at most [max] characters, keeping
 * both ends (the drive/user head and the meaningful tail) instead of
 * trailing off into ellipsis at the end only.
 */
fun middleElide(text: String, max: Int = 38): String {
    val t = text.trim()
    if (t.length <= max || max < 8) return t
    val head = max / 2 - 1
    val tail = max - head - 1
    return t.take(head) + "…" + t.takeLast(tail)
}

/** The two text lines of one grouped tool row: name first, detail second. */
data class ChatToolRowText(
    val primary: String,
    val secondary: String,
    val actionLabel: String,
    val monoPrimary: Boolean
)

/**
 * Filename-first row text: a file tool leads with the file name and demotes
 * the directory to a muted second line; a command leads with the command
 * itself (monospace) and demotes its title or kind.
 */
fun toolRowText(tool: ToolCall): ChatToolRowText {
    val action = toolKindActionLabel(tool.kind)
    val path = tool.path.trim()
    if (path.isNotEmpty()) {
        return ChatToolRowText(
            primary = fileNameOf(path).ifEmpty { path },
            secondary = parentDirOf(path),
            actionLabel = action,
            monoPrimary = false
        )
    }
    val command = tool.command.trim()
    if (command.isNotEmpty()) {
        // Many agents echo the (truncated) command as the tool title; showing
        // it again as the secondary line just repeats the primary, and the
        // kind action already appears as the row's right-hand label. Leave
        // the secondary line empty in that case (a clean single-line row).
        val title = tool.title.trim()
        return ChatToolRowText(
            primary = command.lineSequence().first(),
            secondary = if (title.isEmpty() || toolTitleEchoesCommand(tool)) "" else title,
            actionLabel = action,
            monoPrimary = true
        )
    }
    val title = tool.title.trim().ifEmpty { tool.kind.trim() }.ifEmpty { "工具" }
    return ChatToolRowText(
        primary = title,
        secondary = action,
        actionLabel = action,
        monoPrimary = false
    )
}
