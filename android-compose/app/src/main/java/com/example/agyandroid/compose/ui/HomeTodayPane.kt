package com.example.agyandroid.compose.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.PendingPermissionItem
import com.example.agyandroid.compose.data.PendingQuestionItem
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.TodayWindow
import com.example.agyandroid.compose.data.isAllowOption
import com.example.agyandroid.compose.data.itemsOrSingle
import com.example.agyandroid.compose.data.sessionDisplayTitle
import com.example.agyandroid.compose.data.todayWindowLabel
import com.example.agyandroid.compose.data.todayWindowOf
import com.example.agyandroid.compose.data.visibleSessions
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.launch

/**
 * 今日 (phase 10, step 10.3): the all-source inbox. One scroll, two
 * sections — what waits on the user, and what moved today — with the
 * approval section pinned above the time filter so a card can never be
 * hidden by picking 昨天 or 更早.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeTodayPane(controller: AppController, palette: Palette) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    var window by remember { mutableStateOf(TodayWindow.Today) }
    var refreshing by remember { mutableStateOf(false) }
    // Stamps captured when a pull started, so the spinner ends on a real
    // answer instead of on the next unrelated store change.
    var askGeneration by remember { mutableStateOf(-1L) }
    var askActivityAt by remember { mutableStateOf(-1L) }

    val scope = rememberCoroutineScope()

    // Entering the pane and switching to it ask the host the same two
    // things: the all-source aggregate, and the session list.
    LaunchedEffect(Unit) {
        controller.refreshActivity()
        controller.refreshSessionsAsync(Source.Desktop)
    }
    LaunchedEffect(state.generation, state.activityFetchedAt) {
        if (!refreshing) return@LaunchedEffect
        if (state.generation != askGeneration || state.activityFetchedAt != askActivityAt) {
            refreshing = false
        }
    }

    val activity = state.activity
    val serverNow = activity?.serverNowMs ?: 0L
    // The aggregate is the answer once it exists. Until it does (a bridge
    // that predates /api/v1/activity), the cards already in the store — the
    // ones the subscribed sessions pushed — stand in, so the inbox is never
    // emptier than the badge.
    val permissions = remember(activity, state.perms) {
        activity?.permissions ?: state.perms.values.map { req ->
            PendingPermissionItem(
                source = req.source,
                cid = req.sessionId,
                sessionTitle = "",
                request = req
            )
        }
    }
    val questions = remember(activity, state.quests) {
        activity?.questions ?: state.quests.values.map { question ->
            PendingQuestionItem(
                source = question.source,
                cid = question.sessionId,
                sessionTitle = "",
                question = question
            )
        }
    }
    val pendingCount = HomeCounts.pendingCount(permissions.size, questions.size)
    val running = activity?.running.orEmpty()
    // The same definition the header stopwatch uses (v1.5.0): the host's
    // running list plus the conversations whose local send is still in
    // flight. Counting only the host list here made the pane say "0 个
    // 进行中" while the corner stopwatch was already green.
    val locallySending = remember(state.convs) {
        state.convs.filterValues { it.sending }.keys.toSet()
    }
    val runningCount = remember(running, locallySending) {
        HomeCounts.runningCount(running, locallySending)
    }

    // F5b: archived conversations leave the inbox — a pending approval or
    // question is the one exception visibleSessions keeps, so archiving can
    // never swallow a card that still needs an answer.
    val allRows = remember(state.sessions) {
        state.sessions.entries
            .flatMap { (source, rows) -> visibleSessions(rows, showArchived = false).map { source to it } }
            .sortedByDescending { it.second.updatedMs }
    }
    val activeToday = remember(allRows, serverNow) {
        allRows.count { todayWindowOf(it.second.updatedMs, serverNow) == TodayWindow.Today }
    }
    val visibleRows = remember(allRows, serverNow, window) {
        allRows.filter { todayWindowOf(it.second.updatedMs, serverNow) == window }
    }
    // How many rows the archive flag is holding back, so an inbox emptied by
    // archiving says so instead of claiming the host has no conversations.
    val archivedHidden = remember(state.sessions) {
        state.sessions.entries.flatMap { (_, rows) -> rows }.count { it.archived && !it.pending }
    }
    val homeCid = prefs.homeSessionCid

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
    ) {
        val ptrState = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                refreshing = true
                askGeneration = state.generation
                askActivityAt = state.activityFetchedAt
                scope.launch { controller.refreshActivity() }
                controller.refreshSessionsAsync(Source.Desktop)
            },
            state = ptrState,
            modifier = Modifier.fillMaxSize()
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    // Same band the chat tab reserves: status bar plus the
                    // floating header, so the first card starts under the pill.
                    .statusBarsPadding(),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 16.dp, end = 16.dp, top = HOME_TOP_INSET, bottom = 28.dp
                )
            ) {
                item(key = "today-head", contentType = "head") {
                    TodayHead(
                        serverNowMs = serverNow,
                        pending = pendingCount,
                        running = runningCount,
                        active = activeToday,
                        window = window,
                        palette = palette,
                        onPickWindow = { picked ->
                            controller.haptic()
                            window = picked
                        }
                    )
                }

                // 需要你处理: pinned above the time window, always.
                if (pendingCount > 0) {
                    item(key = "pending-label", contentType = "section") {
                        SectionHeader(
                            title = "需要你处理",
                            count = pendingCount,
                            palette = palette
                        )
                    }
                    // Indexed keys: a card whose host id is empty must never
                    // collapse two rows into one key.
                    itemsIndexed(
                        items = permissions,
                        key = { index, item -> "perm-$index-${item.request.id}" },
                        contentType = { _, _ -> "pending" }
                    ) { _, item ->
                        TodayPermissionCard(
                            controller = controller,
                            palette = palette,
                            item = item
                        )
                    }
                    itemsIndexed(
                        items = questions,
                        key = { index, item -> "quest-$index-${item.question.id}" },
                        contentType = { _, _ -> "pending" }
                    ) { _, item ->
                        TodayQuestionCard(
                            controller = controller,
                            palette = palette,
                            item = item
                        )
                    }
                }

                item(key = "activity-label", contentType = "section") {
                    SectionHeader(title = "活跃动态", count = 0, palette = palette)
                }
                if (visibleRows.isEmpty()) {
                    item(key = "activity-empty", contentType = "empty") {
                        Text(
                            text = when {
                                allRows.isNotEmpty() -> "这个时间段没有活动，换个时间窗看看。"
                                archivedHidden > 0 -> "没有待看的会话；已归档的在会话页的「已归档」里。"
                                else -> "还没有会话。电脑上开一个 agy 会话，或者直接在主屏发第一条消息。"
                            },
                            fontSize = 12.5.sp,
                            color = palette.muted,
                            modifier = Modifier.padding(horizontal = 4.dp, vertical = 14.dp)
                        )
                    }
                } else {
                    item(key = "activity-card", contentType = "card") {
                        GroupCard(palette) {
                            Column {
                                visibleRows.forEachIndexed { index, (source, row) ->
                                    if (index > 0) Hairline(palette, startIndent = 16.dp)
                                    ActivityRow(
                                        controller = controller,
                                        palette = palette,
                                        source = source,
                                        row = row,
                                        serverNowMs = serverNow,
                                        running = HomeCounts.isRunning(
                                            ConvKey(source, row.cid), running, locallySending
                                        ),
                                        isHome = homeCid.isNotEmpty() && row.cid == homeCid,
                                        unread = row.lastAssistantAt > 0 &&
                                            row.lastAssistantAt > prefs.readAt(source.wire, row.cid),
                                        pending = row.pending
                                    )
                                }
                            }
                        }
                    }
                }
                if (state.activityErr.isNotEmpty()) {
                    item(key = "activity-err", contentType = "err") {
                        Text(
                            text = state.activityErr,
                            fontSize = 12.sp,
                            color = palette.warning,
                            modifier = Modifier.padding(top = 10.dp, start = 4.dp)
                        )
                    }
                }
            }
        }
    }
}

/** `12月10日 周四`, from the host's clock when it has one. */
fun todayDateLabel(
    serverNowMs: Long,
    zone: ZoneId = ZoneId.systemDefault(),
    fallbackNowMs: Long = System.currentTimeMillis()
): String {
    val stamp = if (serverNowMs > 0) serverNowMs else fallbackNowMs
    val date = Instant.ofEpochMilli(stamp).atZone(zone)
    val weekday = when (date.dayOfWeek.value) {
        1 -> "周一"
        2 -> "周二"
        3 -> "周三"
        4 -> "周四"
        5 -> "周五"
        6 -> "周六"
        else -> "周日"
    }
    return "${date.monthValue}月${date.dayOfMonth}日 $weekday"
}

/** `N 件等你处理 · M 个进行中 · K 个今日活跃`. */
fun todaySubtitle(pending: Int, running: Int, active: Int): String =
    "$pending 件等你处理 · $running 个进行中 · $active 个今日活跃"

@Composable
private fun TodayHead(
    serverNowMs: Long,
    pending: Int,
    running: Int,
    active: Int,
    window: TodayWindow,
    palette: Palette,
    onPickWindow: (TodayWindow) -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 4.dp, bottom = 6.dp),
        verticalAlignment = Alignment.Top
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = todayDateLabel(serverNowMs),
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                color = palette.text,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(3.dp))
            Text(
                text = todaySubtitle(pending, running, active),
                fontSize = 12.5.sp,
                color = palette.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(palette.subtle)
                .padding(2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            TodayWindow.entries.forEach { candidate ->
                val chosen = candidate == window
                Box(
                    modifier = Modifier
                        .height(28.dp)
                        .then(
                            if (chosen) {
                                Modifier
                                    .shadow(1.dp, RoundedCornerShape(999.dp))
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(palette.elevated)
                            } else {
                                Modifier.clip(RoundedCornerShape(999.dp))
                            }
                        )
                        .clickable(enabled = !chosen) { onPickWindow(candidate) }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = todayWindowLabel(candidate),
                        fontSize = 12.sp,
                        fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (chosen) palette.text else palette.muted,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

@Composable
private fun SectionHeader(title: String, count: Int, palette: Palette) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 14.dp, bottom = 8.dp, start = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(7.dp)
    ) {
        Text(
            text = title,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.secondary
        )
        if (count > 0) {
            // Same badge, same red as the 今日 stop (v1.5.0): one waiting
            // card is one number in one colour. The old 18 dp amber box
            // here vs the 16 dp red box up top read as two different
            // states for the same card.
            CountBadge(
                count = count,
                background = palette.danger,
                contentDescription = "$title $count 件"
            )
        }
    }
}

/** One waiting approval: preview up top, 拒绝 / 允许 pinned at the bottom. */
@Composable
private fun TodayPermissionCard(
    controller: AppController,
    palette: Palette,
    item: PendingPermissionItem
) {
    val source = Source.fromWire(item.source) ?: Source.Desktop
    val req = item.request
    TodayApprovalCard(
        controller = controller,
        palette = palette,
        cardId = req.id,
        title = permissionCardTitle(req.toolName),
        sourceLabel = inboxSourceLabel(source, item.sessionTitle),
        bodyLines = req.command.takeIf { it.isNotEmpty() } ?: req.paths.joinToString("\n"),
        monospace = true,
        onOpenChat = {
            controller.haptic()
            controller.openChat(source, item.cid)
        }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val allow = req.options.firstOrNull { isAllowOption(it) }
            val deny = req.options.firstOrNull { !isAllowOption(it) }
            if (deny != null) {
                TodayAnswerButton(
                    controller = controller,
                    palette = palette,
                    cardId = req.id,
                    label = deny.name.ifEmpty { "拒绝" },
                    primary = false,
                    modifier = Modifier.weight(1f),
                    onClick = { controller.replyPermission(source, item.cid, req, deny) }
                )
            }
            if (allow != null) {
                TodayAnswerButton(
                    controller = controller,
                    palette = palette,
                    cardId = req.id,
                    label = allow.name.ifEmpty { "允许" },
                    primary = true,
                    modifier = Modifier.weight(1f),
                    onClick = { controller.replyPermission(source, item.cid, req, allow) }
                )
            }
        }
    }
}

/**
 * One waiting question (v1.4.1): a single single-select question answers
 * in place with one tap (plus an optional custom-answer row); multi-select
 * and multi-question asks collect in place and submit once every question
 * has an answer. The card header still jumps into the chat, where the
 * full card offers the same choices.
 */
@Composable
private fun TodayQuestionCard(
    controller: AppController,
    palette: Palette,
    item: PendingQuestionItem
) {
    val source = Source.fromWire(item.source) ?: Source.Desktop
    val question = item.question
    val items = question.itemsOrSingle()
    val picks = remember(question.id) { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    val customs = remember(question.id) { androidx.compose.runtime.mutableStateMapOf<String, String>() }
    fun valuesFor(qi: com.example.agyandroid.compose.data.QuestionItem): List<String> {
        val picked = qi.options
            .filter { picks["${qi.id}:${it.optionId}"] == true }
            .map { it.optionId }
        val custom = customs[qi.id]?.trim().orEmpty()
        return if (custom.isNotEmpty()) picked + custom else picked
    }
    val immediate = items.size == 1 && !items[0].multiSelect
    TodayApprovalCard(
        controller = controller,
        palette = palette,
        cardId = question.id,
        title = questionCardTitle(question.header),
        sourceLabel = inboxSourceLabel(source, item.sessionTitle),
        bodyLines = if (items.size > 1) {
            items.joinToString("\n") { it.question }
        } else {
            question.question
        },
        monospace = false,
        onOpenChat = {
            controller.haptic()
            controller.openChat(source, item.cid)
        }
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            if (immediate) {
                val qi = items[0]
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    qi.options.forEach { option ->
                        TodayAnswerButton(
                            controller = controller,
                            palette = palette,
                            cardId = question.id,
                            label = option.label.ifEmpty { option.optionId },
                            primary = qi.options.size == 1,
                            modifier = Modifier.weight(1f),
                            onClick = {
                                controller.replyQuestion(
                                    source, item.cid, question,
                                    listOf(option.optionId),
                                    mapOf(qi.id to listOf(option.optionId))
                                )
                            }
                        )
                    }
                }
                if (qi.allowCustom) {
                    TodayCustomRow(
                        value = customs[qi.id].orEmpty(),
                        onValueChange = { customs[qi.id] = it },
                        controller = controller,
                        palette = palette,
                        cardId = question.id,
                        onSubmit = {
                            val text = customs[qi.id].orEmpty().trim()
                            controller.replyQuestion(
                                source, item.cid, question,
                                listOf(text),
                                mapOf(qi.id to listOf(text))
                            )
                        }
                    )
                }
            } else {
                items.forEachIndexed { index, qi ->
                    if (items.size > 1) {
                        Text(
                            text = "第 ${index + 1} 题",
                            fontSize = 12.sp, color = palette.muted
                        )
                    }
                    for (option in qi.options) {
                        val key = "${qi.id}:${option.optionId}"
                        val checked = picks[key] == true
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (checked) palette.subtle else Color.Transparent)
                                .clickable {
                                    controller.haptic()
                                    if (qi.multiSelect) {
                                        picks[key] = !checked
                                    } else {
                                        for (other in qi.options) {
                                            picks["${qi.id}:${other.optionId}"] = false
                                        }
                                        picks[key] = true
                                        customs.remove(qi.id)
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .background(if (checked) palette.accent else palette.subtle)
                                    .border(0.5.dp, palette.borderFloat, CircleShape)
                            )
                            Text(
                                text = option.label.ifEmpty { option.optionId },
                                fontSize = 13.5.sp,
                                color = palette.text,
                                maxLines = 2
                            )
                        }
                    }
                    if (qi.allowCustom) {
                        TodayCustomRow(
                            value = customs[qi.id].orEmpty(),
                            onValueChange = { next ->
                                customs[qi.id] = next
                                if (!qi.multiSelect && next.isNotBlank()) {
                                    for (other in qi.options) {
                                        picks["${qi.id}:${other.optionId}"] = false
                                    }
                                }
                            },
                            controller = controller,
                            palette = palette,
                            cardId = question.id,
                            onSubmit = null
                        )
                    }
                }
                val allAnswered = items.all { valuesFor(it).isNotEmpty() }
                TodayAnswerButton(
                    controller = controller,
                    palette = palette,
                    cardId = question.id,
                    label = "提交",
                    primary = true,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = allAnswered,
                    onClick = {
                        val itemAnswers = items.associate { it.id to valuesFor(it) }
                        controller.replyQuestion(
                            source, item.cid, question,
                            itemAnswers[items.first().id].orEmpty(),
                            itemAnswers
                        )
                    }
                )
            }
        }
    }
}

/**
 * The free-form answer row: a text field counting as the question's
 * answer, with its own submit button in tap-to-answer mode ([onSubmit]
 * null when the card's pinned submit row owns it).
 */
@Composable
private fun TodayCustomRow(
    value: String,
    onValueChange: (String) -> Unit,
    controller: AppController,
    palette: Palette,
    cardId: String,
    onSubmit: (() -> Unit)?
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        androidx.compose.foundation.text.BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.5.sp, color = palette.text),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(palette.accent),
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.subtle)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(text = "自定义回答（可选）", fontSize = 13.5.sp, color = palette.muted)
                }
                inner()
            }
        )
        if (onSubmit != null) {
            TodayAnswerButton(
                controller = controller,
                palette = palette,
                cardId = cardId,
                label = "提交自定义",
                primary = true,
                enabled = value.isNotBlank(),
                onClick = onSubmit
            )
        }
    }
}

/**
 * The shell both waiting cards share: a 20dp borderless card whose preview
 * is capped at five lines and whose actions row is the last child, so the
 * buttons are always on screen however long the command is.
 */
@Composable
private fun TodayApprovalCard(
    controller: AppController,
    palette: Palette,
    cardId: String,
    title: String,
    sourceLabel: String,
    bodyLines: String,
    monospace: Boolean,
    onOpenChat: () -> Unit,
    actions: @Composable () -> Unit
) {
    val submitting = controller.store.pendingSubmitting(cardId)
    val truncated = commandPreviewTruncated(bodyLines)
    GroupCard(modifier = Modifier.padding(bottom = 10.dp), palette = palette) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 15.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { onOpenChat() },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = title,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = sourceLabel,
                    fontSize = 11.5.sp,
                    color = palette.muted,
                    maxLines = 1
                )
            }
            if (bodyLines.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.subtle)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = bodyLines,
                        fontSize = if (monospace) 12.sp else 13.5.sp,
                        fontFamily = if (monospace) FontFamily.Monospace else FontFamily.Default,
                        color = palette.secondary,
                        maxLines = 5,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { onOpenChat() }
                    )
                    if (truncated) {
                        Text(
                            text = "点卡片看完整命令",
                            fontSize = 11.sp,
                            color = palette.muted
                        )
                    }
                }
            }
            // Actions last: nothing above can push them off the card.
            if (submitting) {
                Text(
                    text = "处理中…",
                    fontSize = 12.5.sp,
                    color = palette.muted,
                    modifier = Modifier.padding(vertical = 6.dp)
                )
            } else {
                actions()
            }
        }
    }
}

/** One rejection/approval/answer capsule: equal width, 36dp, always visible. */
@Composable
private fun TodayAnswerButton(
    controller: AppController,
    palette: Palette,
    cardId: String,
    label: String,
    primary: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val submitting = controller.store.pendingSubmitting(cardId)
    val usable = enabled && !submitting
    Box(
        modifier = modifier
            .height(36.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(
                when {
                    !usable -> palette.btnDisabled
                    primary -> palette.accent
                    else -> palette.subtle
                }
            )
            .clickable(enabled = usable) {
                controller.haptic()
                onClick()
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = if (submitting) "处理中…" else label,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = when {
                !usable -> palette.btnDisabledFG
                primary -> palette.accentFG
                else -> palette.text
            },
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** One row of 活跃动态: source mark, title (with the home tag), time, unread. */
@Composable
private fun ActivityRow(
    controller: AppController,
    palette: Palette,
    source: Source,
    row: SessionSummary,
    serverNowMs: Long,
    running: Boolean,
    isHome: Boolean,
    unread: Boolean,
    pending: Boolean
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable {
                controller.haptic()
                controller.openChat(source, row.cid)
            }
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        Box(
            modifier = Modifier
                .size(32.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.subtle),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.Desktop,
                contentDescription = null,
                tint = palette.secondary,
                modifier = Modifier.size(17.dp)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = sessionDisplayTitle(row),
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (isHome) HomeTag(palette)
            }
            Spacer(modifier = Modifier.height(2.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                if (running) PulseDot(palette)
                Text(
                    text = activityRowSubtitle(
                        updatedMs = row.updatedMs,
                        serverNowMs = serverNowMs,
                        source = source,
                        cwd = row.cwd,
                        running = running
                    ),
                    fontSize = 12.sp,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        when {
            pending -> Dot(size = 8.dp, color = palette.danger)
            unread -> Dot(size = 8.dp, color = palette.text)
        }
        Icon(
            imageVector = AppIcons.ChevronRight,
            contentDescription = null,
            tint = palette.muted,
            modifier = Modifier.size(16.dp)
        )
    }
}

/** The very light 主对话 tag a row carries when it is the home conversation. */
@Composable
fun HomeTag(palette: Palette) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.accentSoft)
            .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Text(
            text = "主对话",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.accent,
            maxLines = 1
        )
    }
}

/** The breathing green dot a running row carries. */
@Composable
fun PulseDot(palette: Palette) {
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha by transition.animateFloat(
        initialValue = 1f,
        targetValue = 0.35f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse-alpha"
    )
    Box(
        modifier = Modifier
            .size(7.dp)
            .alpha(alpha)
            .clip(CircleShape)
            .background(palette.success)
    )
}

/** `工作中… · 桌面端 · agy-android` — the row's one-line context. */
fun activityRowSubtitle(
    updatedMs: Long,
    serverNowMs: Long,
    source: Source,
    cwd: String,
    running: Boolean,
    nowMs: Long = System.currentTimeMillis()
): String {
    val parts = mutableListOf<String>()
    if (running) {
        parts += "工作中…"
    } else {
        val clock = if (serverNowMs > 0) serverNowMs else nowMs
        val whenLabel = ago(updatedMs, clock)
        if (whenLabel.isNotEmpty()) parts += whenLabel
    }
    parts += inboxSourceLabel(source, "")
    val dir = lastPathPartOf(cwd)
    if (dir.isNotEmpty()) parts += dir
    return parts.joinToString(" · ")
}

/**
 * "桌面端", with the session name appended when one is known. Kept taking
 * the source so every call site reads the same and a future second source
 * only has to change this one line back.
 */
fun inboxSourceLabel(source: Source, sessionTitle: String): String {
    val base = "桌面端"
    val title = sessionTitle.trim()
    return if (title.isEmpty()) base else "$base · $title"
}

/** `允许执行命令 · run_command`, or the bare verb when no tool is named. */
fun permissionCardTitle(toolName: String): String {
    val name = toolName.trim()
    return if (name.isEmpty()) "允许执行命令" else "允许执行命令 · $name"
}

fun questionCardTitle(header: String): String {
    val name = header.trim()
    return if (name.isEmpty()) "需要你回答" else name
}

/**
 * Whether the five-line preview is hiding part of the body, so the card can
 * offer its "点卡片看完整命令" hint instead of pretending the preview is
 * whole. Wrapped lines count as lines: a 300-character single-line command
 * fills the preview just as surely as six short ones.
 */
fun commandPreviewTruncated(body: String, maxLines: Int = 5, columnsPerLine: Int = 40): Boolean {
    if (body.isEmpty()) return false
    val renderedLines = body.lines().sumOf { line ->
        if (line.isEmpty()) 1 else (line.length + columnsPerLine - 1) / columnsPerLine
    }
    return renderedLines > maxLines
}

/** The last path part of a working directory, for the row's subtitle. */
fun lastPathPartOf(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    if (trimmed.isEmpty()) return ""
    val cut = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    return if (cut >= 0 && cut + 1 < trimmed.length) trimmed.substring(cut + 1) else trimmed
}
