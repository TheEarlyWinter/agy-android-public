package com.example.agyandroid.compose.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ConnState
import com.example.agyandroid.compose.data.MessageSearchHit
import com.example.agyandroid.compose.data.Meta
import com.example.agyandroid.compose.data.SessionMetaPatch
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.archivedCount
import com.example.agyandroid.compose.data.cwdChipIndex
import com.example.agyandroid.compose.data.effectiveShowArchived
import com.example.agyandroid.compose.data.filterSessionsWithMeta
import com.example.agyandroid.compose.data.modelSuggestions
import com.example.agyandroid.compose.data.recentCwdSuggestions
import com.example.agyandroid.compose.data.sessionDisplayTitle
import com.example.agyandroid.compose.data.sessionTitle
import com.example.agyandroid.compose.data.sortSessionsWithMeta
import com.example.agyandroid.compose.data.trimSessionAlias
import com.example.agyandroid.compose.data.visibleSessions

/**
 * The home screen: floating header (back-to-last-chat, centered host name
 * with online dot, search circle), the full-width source capsule, the
 * grouped minimal list with 28dp fade strips, and the dock — joined pair
 * (settings + monitor) lower left, round compose lower right. One route,
 * no fixed bottom bar.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionsScreen(controller: AppController, palette: Palette) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    val source = state.source
    var searchOpen by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var refreshing by remember { mutableStateOf(false) }
    var refreshGeneration by remember { mutableStateOf(-1L) }
    var newSheetOpen by remember { mutableStateOf(false) }
    var drawerOpen by remember { mutableStateOf(false) }
    // v1.5.0 (F5): the active list or the 「已归档」 segment, plus the row whose
    // long-press sheet is open and the row being renamed.
    var showArchived by remember { mutableStateOf(false) }
    var actionRow by remember { mutableStateOf<SessionSummary?>(null) }
    var renameRow by remember { mutableStateOf<SessionSummary?>(null) }

    val allRows = remember(state.sessions[source], state.generation) {
        state.sessions[source].orEmpty()
    }
    val archivedTotal = remember(allRows) { archivedCount(allRows) }
    LaunchedEffect(archivedTotal) {
        if (archivedTotal == 0 && showArchived) showArchived = false
    }
    val showingArchived = effectiveShowArchived(showArchived, archivedTotal)
    val rows = remember(allRows, query, showingArchived) {
        filterSessionsWithMeta(
            sortSessionsWithMeta(visibleSessions(allRows, showingArchived)),
            query
        )
    }
    // Body search (v1.2.0 P1.1): the cache is queried on a 200 ms debounce,
    // never per keystroke, and the result is grouped by conversation. An
    // empty box shows no extra section at all.
    val bodyQuery = rememberDebouncedQuery(query)
    var bodyHits by remember { mutableStateOf<List<MessageSearchHit>>(emptyList()) }
    var bodySearching by remember { mutableStateOf(false) }
    LaunchedEffect(bodyQuery, state.generation) {
        if (bodyQuery.isBlank()) {
            bodyHits = emptyList()
            bodySearching = false
        } else {
            bodySearching = true
            bodyHits = runCatching {
                controller.localCache.searchGlobal(bodyQuery, limit = 80)
            }.getOrDefault(emptyList())
            bodySearching = false
        }
    }
    val bodyGroups = remember(bodyHits, state.sessions) {
        groupSearchHits(bodyHits).map { group ->
            val title = state.sessions[Source.fromWire(group.source)]
                ?.firstOrNull { it.cid == group.cid }
                ?.let { sessionTitle(it) }
                ?.takeIf { it.isNotBlank() }
                ?: group.cid
            group.copy(title = title)
        }
    }
    val errMsg = state.sessionsErr[source].orEmpty()
    val online = state.conn == ConnState.Online

    LaunchedEffect(state.generation) {
        if (refreshing && refreshGeneration >= 0 && state.generation != refreshGeneration) {
            refreshing = false
        }
    }

    // The drawer's "current" conversation for the dock's monitor button.
    val drawerCid = remember(prefs.lastCid, rows) {
        if (prefs.lastCid.isNotEmpty() && rows.any { it.cid == prefs.lastCid }) {
            prefs.lastCid
        } else {
            rows.firstOrNull()?.cid ?: prefs.lastCid
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
    ) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Header (floating pills over the canvas ground).
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Phase 10 (10.2.1): the full session list is now the second
                // level behind the companion home, so its header carries the
                // same 44dp back circle the detail page uses. The dock and the
                // round compose button below stay exactly where they were.
                // (A notification can still root the stack here; then there is
                // nothing to pop and the slot stays empty instead of dead.)
                if (controller.screens.value.size > 1) {
                    RoundIconButton(
                        size = 44.dp,
                        label = "返回主屏",
                        icon = AppIcons.Back,
                        iconSize = 20.dp,
                        ink = palette.text,
                        palette = palette
                    ) {
                        controller.haptic()
                        controller.pop()
                    }
                } else {
                    Spacer(modifier = Modifier.size(44.dp))
                }
                Row(
                    modifier = Modifier.weight(1f),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = controller.hostDisplayName(),
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.text,
                        maxLines = 1
                    )
                    Spacer(modifier = Modifier.size(6.dp))
                    Dot(
                        size = 7.dp,
                        color = if (online) palette.success else palette.muted
                    )
                    if (online) {
                        Spacer(modifier = Modifier.size(6.dp))
                        Icon(
                            imageVector = AppIcons.Wifi,
                            contentDescription = null,
                            tint = palette.muted,
                            modifier = Modifier.size(14.dp)
                        )
                    }
                }
                RoundIconButton(
                    size = 44.dp, label = "搜索会话", icon = AppIcons.Search,
                    iconSize = 20.dp, ink = palette.text, palette = palette
                ) {
                    controller.haptic()
                    searchOpen = !searchOpen
                }
            }

            if (searchOpen) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 10.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(38.dp)
                            .shadow(1.dp, RoundedCornerShape(999.dp))
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.elevated)
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Search,
                            contentDescription = null,
                            tint = palette.muted,
                            modifier = Modifier.size(16.dp)
                        )
                        PaletteTextField(
                            value = query,
                            onValueChange = { query = it },
                            placeholder = "搜索会话标题或工作目录",
                            palette = palette,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // v1.5.0 (F5): 全部 / 已归档 segment. Hidden entirely while nothing
            // is archived, so the everyday screen never grows a spare control.
            if (archivedTotal > 0) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SegmentPill("全部", !showingArchived, palette) { showArchived = false }
                    SegmentPill("已归档 $archivedTotal", showingArchived, palette) { showArchived = true }
                }
            }

            // No source switcher: this build speaks to the desktop host only,
            // so the list below is always the desktop session list.
            val (available, unavailableWhy) = remember(state.sources, source) {
                controller.store.sourceAvailable(source)
            }
            if (!available && unavailableWhy.isNotEmpty()) {
                Text(
                    text = unavailableWhy,
                    fontSize = 12.sp,
                    color = palette.warning,
                    maxLines = 2,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                )
            }
            if (errMsg.isNotEmpty()) {
                Text(
                    text = errMsg,
                    fontSize = 13.sp,
                    color = palette.danger,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                )
            }

            // Grouped list between two 28dp fade strips.
            Box(modifier = Modifier.weight(1f)) {
                val ptrState = rememberPullToRefreshState()
                PullToRefreshBox(
                    isRefreshing = refreshing,
                    onRefresh = {
                        refreshing = true
                        refreshGeneration = state.generation
                        controller.refreshSessionsAsync(source)
                    },
                    state = ptrState,
                    modifier = Modifier.fillMaxSize()
                ) {
                    val grouped = remember(rows, source) { groupSessions(rows) }
                    LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            bottom = 108.dp
                        )
                    ) {
                        if (grouped.isEmpty() && errMsg.isEmpty() && query.isBlank()) {
                            item(key = "empty", contentType = "empty") {
                                EmptySessions(
                                    palette = palette,
                                    connected = online,
                                    archivedSegment = showingArchived,
                                    onNew = { newSheetOpen = true }
                                )
                            }
                        } else if (grouped.isNotEmpty()) {
                            items(
                                items = grouped,
                                key = { item ->
                                    if (item.header != null) "header-${item.header}"
                                    else "row-${(item.row?.cid ?: "")}"
                                },
                                contentType = { item -> if (item.header != null) "header" else "row" }
                            ) { item ->
                                if (item.header != null) {
                                    Text(
                                        text = item.header,
                                        fontSize = 13.sp,
                                        color = palette.muted,
                                        modifier = Modifier.padding(
                                            start = 20.dp, end = 20.dp, top = 12.dp, bottom = 8.dp
                                        )
                                    )
                                } else if (item.row != null) {
                                    SessionRow(
                                        row = item.row,
                                        source = source,
                                        palette = palette,
                                        first = item.first,
                                        pendingLabel = controller.store.pendingLabel(source, item.row.cid),
                                        unread = item.row.lastAssistantAt > 0 &&
                                            item.row.lastAssistantAt > prefs.readAt(source.wire, item.row.cid),
                                        // The standing home conversation keeps its row
                                        // and gets the light 主对话 tag (phase 10, 10.2.1).
                                        isHome = prefs.homeSessionCid.isNotEmpty() &&
                                            item.row.cid == prefs.homeSessionCid,
                                        onClick = {
                                            controller.haptic()
                                            controller.openChat(source, item.row.cid)
                                        },
                                        // v1.5.0 (F5): long-press opens pin / rename /
                                        // archive for this row.
                                        onLongClick = {
                                            controller.haptic()
                                            actionRow = item.row
                                        }
                                    )
                                }
                            }
                        }
                        if (query.isNotBlank()) {
                            item(key = "body-label", contentType = "label") {
                                SearchSectionLabel(
                                    text = when {
                                        bodySearching -> "正在搜索消息正文…"
                                        bodyGroups.isEmpty() -> "没有匹配的消息正文"
                                        else -> "匹配消息正文"
                                    },
                                    palette = palette
                                )
                            }
                            bodyGroups.forEach { group ->
                                item(key = "body-g-${group.source}-${group.cid}", contentType = "label") {
                                    MessageHitGroupHeader(
                                        title = group.title,
                                        count = group.count,
                                        palette = palette
                                    )
                                }
                                items(
                                    items = group.hits,
                                    key = { hit -> "hit-${hit.source.wire}-${hit.cid}-${hit.seq}" },
                                    contentType = { "hit" }
                                ) { hit ->
                                    MessageHitRow(
                                        snippet = hit.snippet,
                                        matchStart = hit.matchStart,
                                        matchEnd = hit.matchEnd,
                                        palette = palette
                                    ) {
                                        controller.haptic()
                                        controller.openChatAtSeq(hit.source, hit.cid, hit.seq)
                                    }
                                }
                            }
                        }
                        item(key = "bottom-spacer", contentType = "spacer") {
                            Spacer(modifier = Modifier.height(0.dp))
                        }
                    }
                }
                FadeStrip(color = palette.canvas, bottom = false, modifier = Modifier.align(Alignment.TopCenter))
                FadeStrip(color = palette.canvas, bottom = true, modifier = Modifier.align(Alignment.BottomCenter))
            }
        }

        // Dock: joined pair lower left, compose lower right.
        Row(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .navigationBarsPadding()
                .padding(start = 16.dp, bottom = 26.dp)
                .height(48.dp)
                .shadow(2.dp, RoundedCornerShape(999.dp))
                .clip(RoundedCornerShape(999.dp))
                .background(palette.elevated)
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Box(contentAlignment = Alignment.Center) {
                RoundIconButtonPlain(
                    label = "连接与设置", icon = AppIcons.Settings, iconSize = 20.dp,
                    ink = palette.text, palette = palette, size = 42.dp
                ) {
                    controller.haptic()
                    controller.openSettings()
                }
                if (online) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(end = 9.dp, top = 9.dp)
                            .size(6.5.dp)
                            .clip(CircleShape)
                            .background(palette.success)
                    )
                }
            }
            RoundIconButtonPlain(
                label = "全局监控与配额", icon = AppIcons.Clock, iconSize = 20.dp,
                ink = palette.text, palette = palette, size = 42.dp
            ) {
                controller.haptic()
                drawerOpen = true
            }
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .navigationBarsPadding()
                .padding(end = 16.dp, bottom = 26.dp)
        ) {
            RoundIconButton(
                size = 48.dp, label = "新建对话", icon = AppIcons.Compose,
                iconSize = 20.dp, ink = palette.text, palette = palette
            ) {
                controller.haptic()
                newSheetOpen = true
            }
        }
    }

    if (newSheetOpen) {
        NewSessionSheet(
            controller = controller, source = source, palette = palette,
            meta = flags.meta,
            sessions = state.sessions[source].orEmpty(),
            onDismiss = { newSheetOpen = false }
        )
    }
    actionRow?.let { row ->
        SessionActionsSheet(
            row = row,
            palette = palette,
            onDismiss = { actionRow = null },
            onTogglePin = {
                actionRow = null
                controller.setSessionMeta(source, row.cid, SessionMetaPatch(pinned = !row.pinned))
            },
            onRename = {
                actionRow = null
                renameRow = row
            },
            onClearAlias = {
                actionRow = null
                controller.setSessionMeta(source, row.cid, SessionMetaPatch(customTitle = ""))
            },
            onToggleArchive = {
                actionRow = null
                controller.setSessionMeta(source, row.cid, SessionMetaPatch(archived = !row.archived))
            }
        )
    }
    renameRow?.let { row ->
        RenameSessionDialog(
            row = row,
            palette = palette,
            onDismiss = { renameRow = null },
            onConfirm = { alias ->
                renameRow = null
                controller.setSessionMeta(source, row.cid, SessionMetaPatch(customTitle = alias))
            }
        )
    }
    if (drawerOpen) {
        DrawerSheet(
            controller = controller,
            source = source,
            cid = drawerCid,
            palette = palette,
            open = drawerOpen,
            onOpenChange = { drawerOpen = it }
        )
    }
    // Referenced so the compiler keeps the flags read (dock pip + errors).
    if (flags.pairErr.isNotEmpty()) {
        Box(modifier = Modifier.size(0.dp))
    }
}

private data class ListItemRow(val header: String?, val row: SessionSummary?, val first: Boolean)

private fun groupSessions(rows: List<SessionSummary>): List<ListItemRow> {
    val out = mutableListOf<ListItemRow>()
    var current: String? = null
    for (row in rows) {
        val group = when {
            row.pending -> "进行中"
            sameDay(row.updatedMs) -> "今天"
            else -> "更早"
        }
        var first = false
        if (group != current) {
            out += ListItemRow(header = group, row = null, first = false)
            current = group
            first = true
        }
        out += ListItemRow(header = null, row = row, first = first)
    }
    return out
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SessionRow(
    row: SessionSummary,
    source: Source,
    palette: Palette,
    first: Boolean,
    pendingLabel: String,
    unread: Boolean,
    isHome: Boolean = false,
    onClick: () -> Unit,
    onLongClick: () -> Unit
) {
    val title = sessionDisplayTitle(row)
    val pending = row.pending || pendingLabel.isNotEmpty()
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(palette.surface)
    ) {
        if (!first) Hairline(palette, startIndent = 20.dp)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .combinedClickable(onClick = onClick, onLongClick = onLongClick)
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    // v1.5.0 (F5): a pinned row says so with a real vector pin
                    // in the accent color, not a pasted glyph.
                    if (row.pinned) {
                        Icon(
                            imageVector = AppIcons.Pin,
                            contentDescription = "已置顶",
                            tint = palette.accent,
                            modifier = Modifier.size(13.dp)
                        )
                    }
                    Text(
                        text = title,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = palette.text,
                        maxLines = 1,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                    if (isHome) HomeTag(palette)
                    if (row.archived) ArchiveTag(palette)
                }
                Spacer(modifier = Modifier.size(4.dp))
                val sub = buildString {
                    if (pending) {
                        append("待审批")
                    } else {
                        val t = ago(row.updatedMs)
                        if (t.isNotEmpty()) append(t)
                    }
                    if (row.cwd.isNotEmpty()) {
                        if (isNotEmpty()) append(" · ")
                        append(lastPathPart(row.cwd))
                    }
                    if (isEmpty()) append("暂无活动")
                }
                Text(
                    text = sub,
                    fontSize = 13.sp,
                    color = palette.muted,
                    maxLines = 1
                )
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                when {
                    pending -> Dot(size = 8.dp, color = palette.danger)
                    unread -> Dot(size = 8.dp, color = palette.accent)
                }
                Icon(
                    imageVector = AppIcons.ChevronRight,
                    contentDescription = null,
                    tint = palette.muted,
                    modifier = Modifier.size(16.dp)
                )
            }
        }
    }
}

/** v1.5.0 (F5): one segment of the 全部 / 已归档 switch. */
@Composable
private fun SegmentPill(
    label: String,
    selected: Boolean,
    palette: Palette,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) palette.accent else palette.elevated)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            fontSize = 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            color = if (selected) palette.accentFG else palette.muted,
            maxLines = 1
        )
    }
}

/** The light 已归档 tag inside the archived segment's rows. */
@Composable
private fun ArchiveTag(palette: Palette) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.subtle)
            .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Text(
            text = "已归档",
            fontSize = 10.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.muted,
            maxLines = 1
        )
    }
}

/** v1.5.0 (F5): the long-press sheet — pin, rename, archive, nothing destructive. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SessionActionsSheet(
    row: SessionSummary,
    palette: Palette,
    onDismiss: () -> Unit,
    onTogglePin: () -> Unit,
    onRename: () -> Unit,
    onClearAlias: () -> Unit,
    onToggleArchive: () -> Unit
) {
    val sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)) {
            Text(
                text = sessionDisplayTitle(row),
                fontSize = 13.sp,
                color = palette.muted,
                maxLines = 1,
                modifier = Modifier.padding(bottom = 6.dp)
            )
            SheetAction(
                label = if (row.pinned) "取消置顶" else "置顶会话",
                icon = AppIcons.Pin,
                palette = palette,
                onClick = onTogglePin
            )
            SheetAction(
                label = "重命名",
                icon = AppIcons.Compose,
                palette = palette,
                onClick = onRename
            )
            if (row.customTitle.isNotEmpty()) {
                SheetAction(
                    label = "恢复原标题",
                    icon = AppIcons.Refresh,
                    palette = palette,
                    onClick = onClearAlias
                )
            }
            SheetAction(
                label = if (row.archived) "取消归档" else "归档隐藏",
                icon = AppIcons.Archive,
                palette = palette,
                onClick = onToggleArchive
            )
            Text(
                text = "归档只是从列表里收起来，不会删除电脑上的任何会话数据，随时可以恢复。",
                fontSize = 12.sp,
                color = palette.muted,
                modifier = Modifier.padding(top = 8.dp, bottom = 18.dp)
            )
        }
    }
}

@Composable
private fun SheetAction(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    palette: Palette,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .clickable { onClick() }
            .padding(horizontal = 4.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = palette.text,
            modifier = Modifier.size(18.dp)
        )
        Text(text = label, fontSize = 15.sp, color = palette.text, maxLines = 1)
    }
}

/** The alias editor: saving an empty box restores the host's own title. */
@Composable
private fun RenameSessionDialog(
    row: SessionSummary,
    palette: Palette,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember(row.cid) { mutableStateOf(row.customTitle) }
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.elevated,
        title = {
            Text(text = "重命名会话", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PaletteTextField(
                    value = text,
                    onValueChange = { if (it.length <= 200) text = it },
                    placeholder = sessionTitle(row),
                    palette = palette
                )
                Text(
                    text = "留空即恢复宿主机的原标题；最多 80 个字符，超出部分自动截断。",
                    fontSize = 12.sp,
                    color = palette.muted
                )
            }
        },
        confirmButton = {
            androidx.compose.material3.TextButton(onClick = { onConfirm(trimSessionAlias(text)) }) {
                Text(text = "保存", color = palette.accent, fontWeight = FontWeight.SemiBold)
            }
        },
        dismissButton = {
            androidx.compose.material3.TextButton(onClick = onDismiss) {
                Text(text = "取消", color = palette.muted)
            }
        }
    )
}

private fun lastPathPart(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    val cut = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    return if (cut >= 0 && cut + 1 < trimmed.length) trimmed.substring(cut + 1) else trimmed
}

@Composable
private fun EmptySessions(
    palette: Palette,
    connected: Boolean,
    archivedSegment: Boolean = false,
    onNew: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 24.dp, vertical = 40.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = if (archivedSegment) "还没有归档的会话" else "还没有会话",
            fontSize = 17.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.text
        )
        Text(
            text = if (archivedSegment) {
                "长按任意会话，选「归档隐藏」就会收在这里；数据不会删除。"
            } else if (connected) {
                "在电脑上开一个 agy 会话，或者点右下角新建。"
            } else {
                "还没连上宿主机 —— 点左下角设置去配对，或插上 USB 后下拉刷新。"
            },
            fontSize = 13.sp,
            color = palette.muted,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center
        )
        PillButton(label = "新建会话", height = 44.dp, bg = palette.accent, fg = palette.accentFG, onClick = onNew)
    }
}

/**
 * Asks for the working directory and, optionally, a model — with the folders
 * and models the host already knows as one-tap chips (F2, v1.5.0), and the
 * editable field kept for anything else. An empty directory still means "use
 * whatever the host is sitting in"; an empty model still means "host default".
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun NewSessionSheet(
    controller: AppController,
    source: Source,
    meta: Meta,
    sessions: List<SessionSummary>,
    palette: Palette,
    onDismiss: () -> Unit
) {
    // Starting from the host's own default means the field already says the
    // path that will be used, instead of a placeholder the user has to guess
    // about. meta arrives asynchronously, so re-seed when it lands.
    var cwd by remember(meta.defaultCwd) { mutableStateOf(meta.defaultCwd) }
    var model by remember { mutableStateOf("") }
    val cwdChips = remember(meta.defaultCwd, meta.recentCwds, sessions) {
        recentCwdSuggestions(meta.recentCwds, meta.defaultCwd, sessions)
    }
    val modelChips = remember(meta.models) { modelSuggestions(meta.models) }
    val pickedIndex = remember(cwd, cwdChips) { cwdChipIndex(cwd, cwdChips) }
    val pickedPath = cwdChips.getOrNull(pickedIndex)?.path
    val sheetState = androidx.compose.material3.rememberModalBottomSheetState(skipPartiallyExpanded = true)
    androidx.compose.material3.ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(text = "新建会话", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            Text(
                text = "挑一个最近用过的目录，或者在下面直接改路径。",
                fontSize = 13.sp, color = palette.muted
            )
            Text(text = "工作目录", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.secondary)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                cwdChips.forEachIndexed { index, chip ->
                    SuggestChip(
                        label = if (chip.isDefault) "默认目录" else chip.label,
                        selected = index == pickedIndex,
                        palette = palette
                    ) {
                        controller.haptic()
                        cwd = chip.path
                    }
                }
            }
            Text(
                text = pickedPath?.takeIf { it.isNotEmpty() } ?: "留空就用宿主机当前目录",
                fontSize = 12.sp,
                color = if (pickedPath.isNullOrEmpty()) palette.muted else palette.secondary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            PaletteTextField(
                value = cwd,
                onValueChange = { cwd = it },
                placeholder = "C:\\work\\proj",
                palette = palette
            )
            Text(text = "模型", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.secondary)
            if (meta.models.isEmpty()) {
                // An older bridge or a cold catalog: no chips to draw, so the
                // field stays and its placeholder says what empty means.
                PaletteTextField(
                    value = model,
                    onValueChange = { model = it },
                    placeholder = "宿主机默认",
                    palette = palette
                )
            } else {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    modelChips.forEach { chip ->
                        SuggestChip(label = chip.label, selected = chip.id == model, palette = palette) {
                            controller.haptic()
                            model = chip.id
                        }
                    }
                }
            }
            PillButton(label = "创建并进入", height = 48.dp, bg = palette.accent, fg = palette.accentFG, modifier = Modifier.fillMaxWidth()) {
                controller.haptic()
                onDismiss()
                controller.createSession(source, cwd, model)
            }
        }
    }
}

/**
 * One chip in the new-session sheet. Selected chips take the accent wash and
 * a hairline border; the label is always the short name (a full Windows path
 * would push every other chip off screen), and the full path of the chosen
 * one is printed above the text field.
 */
@Composable
private fun SuggestChip(label: String, selected: Boolean, palette: Palette, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .widthIn(max = 220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) palette.accentSoft else palette.subtle)
            .border(
                width = 0.5.dp,
                color = if (selected) palette.accent else palette.hairline,
                shape = RoundedCornerShape(10.dp)
            )
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 7.dp)
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = if (selected) palette.text else palette.secondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Circle button without its own shadow/border pair (dock internals). */
@Composable
private fun RoundIconButtonPlain(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconSize: androidx.compose.ui.unit.Dp,
    ink: Color,
    palette: Palette,
    size: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = ink, modifier = Modifier.size(iconSize))
    }
}
