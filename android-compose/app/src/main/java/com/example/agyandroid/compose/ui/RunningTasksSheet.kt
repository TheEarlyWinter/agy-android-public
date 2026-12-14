package com.example.agyandroid.compose.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.RunningSessionItem
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.sessionDisplayTitle
import com.example.agyandroid.compose.data.visibleSessions

/**
 * 运行中的任务 (phase 10, step 10.3): the stopwatch behind the home header.
 *
 * Upper half: what runs right now — the host's own running turns plus every
 * conversation this phone is in the middle of sending — each with a stop
 * button and a tap that goes straight there. Lower half: the five most
 * recently active conversations, one tap away. No numbers are invented: a
 * turn shows the elapsed time only because the host stamped its start.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RunningTasksSheet(
    controller: AppController,
    palette: Palette,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit
) {
    if (!open) return
    val state by controller.store.state.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val serverNow = state.activity?.serverNowMs ?: 0L
    val runningOnHost = state.activity?.running.orEmpty()
    // Local sends that have not settled yet, deduplicated against what the
    // host already reported so one active turn never renders twice. The
    // dedupe is HomeCounts.hostReportsRunning (v1.5.0) — a fourth, hand-
    // rolled copy of the running vocabulary lived here, and it dropped the
    // host's source-less rows, so "host already reports it + this phone is
    // still sending" listed the same turn twice in this sheet while the
    // header counted it once.
    val localSending = remember(state.convs, runningOnHost) {
        state.convs.entries
            .filter { (key, conv) ->
                conv.sending && !HomeCounts.hostReportsRunning(key, runningOnHost)
            }
            .map { (key, conv) -> key to conv.title }
    }
    // F5b: 「最近活跃」 follows the same archive filter as the home inbox —
    // archived rows stay out of the everyday list, pending ones never do.
    // 「正在进行」 above reads the host's running list, not this one, so an
    // archived conversation that is actually running still shows up there.
    val recent = remember(state.sessions) {
        state.sessions.entries
            .flatMap { (source, rows) -> visibleSessions(rows, showArchived = false).map { source to it } }
            .sortedByDescending { it.second.updatedMs }
            .take(5)
    }
    val anyArchived = remember(state.sessions) {
        state.sessions.values.any { rows -> rows.any { it.archived && !it.pending } }
    }
    val nothingRunning = runningOnHost.isEmpty() && localSending.isEmpty()

    ModalBottomSheet(
        onDismissRequest = { onOpenChange(false) },
        sheetState = sheetState,
        containerColor = palette.canvas,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 26.dp)
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = "运行中的任务",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.text,
                    textAlign = TextAlign.Center,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 72.dp)
                )
                PillButton(
                    label = "完成",
                    height = 32.dp,
                    bg = palette.elevated,
                    fg = palette.text,
                    modifier = Modifier.align(Alignment.CenterEnd)
                ) {
                    controller.haptic()
                    onOpenChange(false)
                }
            }
            Spacer(modifier = Modifier.height(14.dp))

            Text(
                text = "正在进行",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.secondary,
                modifier = Modifier.padding(start = 2.dp, bottom = 8.dp)
            )
            GroupCard(palette) {
                Column {
                    if (nothingRunning) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 20.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.Center
                        ) {
                            Icon(
                                imageVector = AppIcons.CircleCheck,
                                contentDescription = null,
                                tint = palette.muted,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(modifier = Modifier.size(8.dp))
                            Text(
                                text = "没有在运行的任务",
                                fontSize = 13.5.sp,
                                color = palette.muted
                            )
                        }
                    } else {
                        var first = true
                        for (item in runningOnHost) {
                            if (!first) Hairline(palette, startIndent = 16.dp)
                            first = false
                            RunningRow(
                                controller = controller,
                                palette = palette,
                                source = Source.fromWire(item.source) ?: Source.Desktop,
                                cid = item.cid,
                                title = item.title.ifBlank { shortCid(item.cid) },
                                sub = runningSubtitle(item, serverNow),
                                onStop = {
                                    controller.haptic()
                                    controller.cancelTurn(
                                        Source.fromWire(item.source) ?: Source.Desktop,
                                        item.cid
                                    )
                                },
                                onOpen = { onOpenChange(false) }
                            )
                        }
                        for ((key, title) in localSending) {
                            if (!first) Hairline(palette, startIndent = 16.dp)
                            first = false
                            RunningRow(
                                controller = controller,
                                palette = palette,
                                source = key.source,
                                cid = key.cid,
                                title = title.ifBlank { shortCid(key.cid) },
                                sub = "本机正在发送 · " + sourceLabelOf(key.source),
                                onStop = {
                                    controller.haptic()
                                    controller.cancelTurn(key.source, key.cid)
                                },
                                onOpen = { onOpenChange(false) }
                            )
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            Text(
                text = "最近活跃",
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.secondary,
                modifier = Modifier.padding(start = 2.dp, bottom = 8.dp)
            )
            GroupCard(palette) {
                Column {
                    if (recent.isEmpty()) {
                        Text(
                            text = if (anyArchived) {
                                "最近的会话都归档了，可在会话页的「已归档」里恢复。"
                            } else {
                                "还没有会话记录。"
                            },
                            fontSize = 12.5.sp,
                            color = palette.muted,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 16.dp)
                        )
                    } else {
                        recent.forEachIndexed { index, (source, row) ->
                            if (index > 0) Hairline(palette, startIndent = 16.dp)
                            RecentRow(
                                controller = controller,
                                palette = palette,
                                source = source,
                                row = row,
                                onOpen = { onOpenChange(false) }
                            )
                        }
                    }
                }
            }
        }
    }
}

/** `桌面端 · 已运行 42 秒`. */
fun runningSubtitle(item: RunningSessionItem, serverNowMs: Long): String {
    val source = "桌面端"
    if (item.startedMs <= 0 || serverNowMs <= 0) return source
    val elapsed = (serverNowMs - item.startedMs).coerceAtLeast(0)
    return "$source · 已运行 ${shortDuration(elapsed)}"
}

private fun sourceLabelOf(source: Source): String = "桌面端"

private fun shortCid(cid: String): String = if (cid.length > 8) cid.substring(0, 8) else cid

@Composable
private fun RunningRow(
    controller: AppController,
    palette: Palette,
    source: Source,
    cid: String,
    title: String,
    sub: String,
    onStop: () -> Unit,
    onOpen: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                controller.haptic()
                onOpen()
                controller.openChat(source, cid)
            }
            .padding(start = 16.dp, end = 10.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        PulseDot(palette)
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = sub,
                fontSize = 12.sp,
                color = palette.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Box(
            modifier = Modifier
                .height(26.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(palette.danger.copy(alpha = 0.12f))
                .clickable { onStop() }
                .padding(horizontal = 10.dp),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = "停止",
                fontSize = 11.5.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.danger,
                maxLines = 1
            )
        }
    }
}

@Composable
private fun RecentRow(
    controller: AppController,
    palette: Palette,
    source: Source,
    row: SessionSummary,
    onOpen: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                controller.haptic()
                onOpen()
                controller.openChat(source, row.cid)
            }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Box(
            modifier = Modifier
                .size(7.dp)
                .clip(CircleShape)
                .background(palette.success)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = sessionDisplayTitle(row),
                fontSize = 14.5.sp,
                fontWeight = FontWeight.Medium,
                color = palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = listOf(sourceLabelOf(source), ago(row.updatedMs))
                    .filter { it.isNotEmpty() }
                    .joinToString(" · "),
                fontSize = 12.sp,
                color = palette.muted,
                maxLines = 1
            )
        }
        Icon(
            imageVector = AppIcons.ChevronRight,
            contentDescription = null,
            tint = palette.muted,
            modifier = Modifier.size(16.dp)
        )
    }
}
