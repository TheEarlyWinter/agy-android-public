package com.example.agyandroid.compose.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.agyandroid.compose.data.MessageSearchHit
import kotlinx.coroutines.delay

/**
 * Local full-text search UI (v1.2.0, P1.1).
 *
 * Two entry points share this file: the session list's global body search
 * and the in-chat find bar. The pure helpers below are the ones the JVM
 * tests pin — the composables are thin shells over them.
 */

/**
 * Debounce for the search fields (200 ms as specified): typing must not
 * re-query SQLite on every keystroke, but the list has to feel live.
 */
@Composable
fun rememberDebouncedQuery(raw: String, delayMs: Long = 200L): String {
    var settled by remember { mutableStateOf(raw) }
    LaunchedEffect(raw) {
        if (raw.isEmpty()) {
            settled = ""
        } else {
            delay(delayMs)
            settled = raw
        }
    }
    return settled
}

/** One conversation's worth of hits, newest first. */
data class MessageHitGroup(
    val source: String,
    val cid: String,
    val title: String,
    val hits: List<MessageSearchHit>
) {
    val count: Int get() = hits.size
}

/**
 * Group hits by conversation while preserving the incoming (newest-first)
 * order both across and inside groups, so the list reads chronologically
 * and a conversation never appears twice.
 */
fun groupSearchHits(hits: List<MessageSearchHit>): List<MessageHitGroup> {
    val order = mutableListOf<String>()
    val buckets = LinkedHashMap<String, MutableList<MessageSearchHit>>()
    for (hit in hits) {
        val key = "${hit.source.wire}\u0000${hit.cid}"
        val bucket = buckets.getOrPut(key) {
            order += key
            mutableListOf()
        }
        bucket += hit
    }
    return order.map { key ->
        val group = buckets.getValue(key)
        val first = group.first()
        MessageHitGroup(
            source = first.source.wire,
            cid = first.cid,
            title = first.cid,
            hits = group
        )
    }
}

/** Wrap-around stepping for the "第 i / N 条" counter. */
fun findStep(current: Int, total: Int, delta: Int): Int {
    if (total <= 0) return 0
    val next = (current + delta) % total
    return if (next < 0) next + total else next
}

/** De-duplicate seqs and keep the newest-first order the caller produced. */
fun mergeFindSeqs(vararg lists: List<Long>): List<Long> {
    val seen = HashSet<Long>()
    val out = ArrayList<Long>()
    for (list in lists) {
        for (seq in list) {
            if (seq > 0 && seen.add(seq)) out += seq
        }
    }
    return out
}

/**
 * Index of the display row holding [seq] in the reverse-laid-out list, or
 * null when the row is not loaded yet. Screen rows are keyed by their first
 * message, so a grouped row matches when any of its messages does.
 *
 * A TurnHeaderRow carries its whole turn's messages, so it would always win
 * the race against the content row that actually holds [seq]. The find
 * jump lands on the content row; the header is only a fallback for a turn
 * whose content row is gone.
 */
fun reverseIndexOfSeq(rows: List<ChatDisplayRow>, seq: Long, streamOffset: Int): Int? {
    if (seq <= 0L) return null
    fun indexOf(strict: Boolean): Int? {
        for (index in rows.indices) {
            val row = rows[index]
            if (strict && row is TurnHeaderRow) continue
            if (row.messages.any { it.seq == seq }) return index
        }
        return null
    }
    val index = indexOf(strict = true) ?: indexOf(strict = false) ?: return null
    return rows.size - 1 - index + streamOffset
}

/** Body text of one snippet with the matched range emphasised. */
@Composable
fun SnippetLine(
    snippet: String,
    matchStart: Int,
    matchEnd: Int,
    palette: Palette,
    modifier: Modifier = Modifier
) {
    val start = matchStart.coerceIn(0, snippet.length)
    val end = matchEnd.coerceIn(start, snippet.length)
    val annotated = remember(snippet, start, end, palette.accent) {
        buildAnnotatedString {
            if (start > 0) append(snippet.substring(0, start))
            if (end > start) {
                withStyle(
                    SpanStyle(
                        background = palette.accent.copy(alpha = 0.22f),
                        fontWeight = FontWeight.SemiBold,
                        color = palette.text
                    )
                ) { append(snippet.substring(start, end)) }
            }
            if (end < snippet.length) append(snippet.substring(end))
        }
    }
    Text(
        text = annotated,
        fontSize = 12.5.sp,
        color = palette.muted,
        maxLines = 2,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier
    )
}

/** One conversation group under the "匹配消息正文" heading. */
@Composable
fun MessageHitGroupHeader(
    title: String,
    count: Int,
    palette: Palette,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 10.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            text = title,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.text,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
        Text(text = "$count 条", fontSize = 11.sp, color = palette.muted)
    }
}

/** One hit inside a group: snippet first, conversation title above it. */
@Composable
fun MessageHitRow(
    snippet: String,
    matchStart: Int,
    matchEnd: Int,
    palette: Palette,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(start = 20.dp, end = 20.dp, top = 6.dp, bottom = 6.dp)
    ) {
        SnippetLine(
            snippet = snippet,
            matchStart = matchStart,
            matchEnd = matchEnd,
            palette = palette,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * The in-chat find bar: one line under the floating top bar. It owns no
 * state — the screen does — so closing it can simply drop the state and
 * leave the follow policy untouched.
 */
@Composable
fun ChatFindBar(
    query: String,
    onQueryChange: (String) -> Unit,
    current: Int,
    total: Int,
    palette: Palette,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onClose: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 6.dp)
            .height(38.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(palette.elevated)
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = AppIcons.Search,
            contentDescription = null,
            tint = palette.muted,
            modifier = Modifier.size(16.dp)
        )
        PaletteTextField(
            value = query,
            onValueChange = onQueryChange,
            placeholder = "查找聊天记录",
            palette = palette,
            modifier = Modifier.weight(1f)
        )
        if (query.isNotEmpty()) {
            Text(
                text = if (total > 0) "${current + 1} / $total" else "无匹配",
                fontSize = 11.sp,
                color = palette.muted,
                maxLines = 1,
                modifier = Modifier.widthIn(max = 72.dp)
            )
        }
        FindStepButton(AppIcons.ChevronUp, "上一条", total > 0, palette, onPrev)
        FindStepButton(AppIcons.ChevronDown, "下一条", total > 0, palette, onNext)
        FindStepButton(AppIcons.Close, "关闭查找", true, palette, onClose)
    }
}

@Composable
private fun FindStepButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    enabled: Boolean,
    palette: Palette,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(26.dp)
            .clip(CircleShape)
            .clickable(enabled = enabled) { if (enabled) onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (enabled) palette.text else palette.muted.copy(alpha = 0.4f),
            modifier = Modifier.size(15.dp)
        )
    }
}

/** Row spacer used between the two search sections. */
@Composable
fun SearchSectionLabel(text: String, palette: Palette) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, top = 14.dp, bottom = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = text, fontSize = 12.sp, fontWeight = FontWeight.Medium, color = palette.muted)
        Spacer(modifier = Modifier.size(8.dp))
    }
}
