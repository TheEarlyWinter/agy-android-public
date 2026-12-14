package com.example.agyandroid.compose.ui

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ConnState
import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.HOME_TABS
import com.example.agyandroid.compose.data.HomeTab
import com.example.agyandroid.compose.data.Screen
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.homeTabLabel
import com.example.agyandroid.compose.data.newTopicPlan
import com.example.agyandroid.compose.data.shouldOfferNewTopic
import kotlinx.coroutines.launch

/**
 * The companion home (phase 10, steps 10.2.1 / 10.2.2): one first-level
 * page with three zero-rebuild tabs over a soft top fog.
 *
 * The floating header is three zones — the 全部会话 circle upper left, the
 * 64dp companion avatar dead centre, the new-topic/folder/stopwatch/
 * settings cluster upper right — with the three-way pill sitting 8dp
 * below the avatar. Nothing else is pinned to the top: the chat tab hands its
 * own body to [ChatScreen] with [ChatHost.Home], so the conversation keeps
 * exactly the stream, cards and composer it has on the detail page.
 */
@Composable
fun HomeScreen(controller: AppController, palette: Palette) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val tab by controller.homeTab.collectAsStateWithLifecycle()

    // Hoisted so switching away from 对话 and back lands exactly where the
    // reader left the stream: the tab is not composed while hidden, so a
    // state remembered inside ChatScreen would be dropped.
    val hoistedListState = remember { LazyListState() }

    var drawerOpen by remember { mutableStateOf(false) }
    var runningOpen by remember { mutableStateOf(false) }
    val slashDismissSignal = remember { SlashDismissSignal() }

    // The launch policy's answer. Re-asked whenever the binding or a session
    // list changes, never during composition (it may clear a dead binding).
    var target by remember { mutableStateOf(controller.homeTarget()) }
    LaunchedEffect(
        prefs.homeLaunchMode, prefs.homeSessionCid, prefs.homeSessionSource,
        prefs.lastCid, prefs.lastSource, state.generation
    ) {
        target = controller.homeTarget()
    }
    // The session this launch created with its first message (dedicated and
    // fresh both create lazily; only dedicated then persists the binding).
    var launched by remember { mutableStateOf<ConvKey?>(null) }
    // The header's 新话题 tap: locally park the tab on the blank casual-ask
    // state without touching the old conversation (it stays in the full
    // list). Cleared by the first send and by a launch-mode switch; for
    // resume this is purely local until the next cold start re-derives.
    var topicCleared by remember { mutableStateOf(false) }
    LaunchedEffect(prefs.homeLaunchMode) { topicCleared = false }
    // "更换新主对话" clears the binding while this screen holds the session
    // the last message created: that clear means "start over", so the tab
    // returns to its clean ready-to-send state instead of keeping the old
    // conversation on screen. A binding going empty -> filled is the first
    // send and must not clear anything.
    var bindingSeen by remember { mutableStateOf(prefs.homeSessionCid) }
    LaunchedEffect(prefs.homeSessionCid) {
        if (bindingSeen.isNotEmpty() && prefs.homeSessionCid.isEmpty()) launched = null
        bindingSeen = prefs.homeSessionCid
    }

    // The home is the app's root now, so it also owns the session list the
    // launch policy and the monitor fallback read. Entering it (cold start,
    // back from settings, back from a work conversation) refreshes it —
    // and the activity aggregate too (v1.4.1, fix 7.1): without it the
    // badges sat at their stale values until some other surface happened
    // to poll.
    LaunchedEffect(Unit) {
        controller.refreshSessionsAsync(Source.Desktop)
        controller.refreshActivity()
    }

    val homeKey: ConvKey? =
        if (topicCleared) null else launched ?: target.source?.let { ConvKey(it, target.cid) }
    val conv = homeKey?.let { state.convs[it] }
    val streaming = conv?.let { it.sending || it.stream != null } == true
    // Derived straight from the collected state (v1.4.1), sharing the
    // pane's arithmetic: a non-state read (controller.pendingCount())
    // could miss a recomposition and leave the badge disagreeing with
    // the 今日 subtitle on the same screen.
    val pending = remember(state.activity, state.perms, state.quests) {
        val act = state.activity
        if (act != null) {
            HomeCounts.pendingCount(act.permissions.size, act.questions.size)
        } else {
            state.perms.size + state.quests.size
        }
    }

    // The blink timer is only armed while this app is actually resumed.
    var foreground by remember { mutableStateOf(controller.appForeground) }
    val homeScope = rememberCoroutineScope()
    var lastResumeRefreshAt by remember { mutableStateOf(0L) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        foreground = true
        // Foreground calibration (v1.4.1), debounced to 2 s so a chatty
        // resume/pause churn cannot storm the activity endpoint.
        val now = System.currentTimeMillis()
        if (now - lastResumeRefreshAt >= 2_000L) {
            lastResumeRefreshAt = now
            homeScope.launch { runCatching { controller.refreshActivity() } }
        }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { foreground = false }

    // One definition of "running" (v1.5.0): the header stopwatch, the 今日
    // subtitle and each row's green dot all read HomeCounts, so the number
    // in the corner can no longer disagree with the number in the pane.
    val locallySending = remember(state.convs) {
        state.convs.filterValues { it.sending }.keys.toSet()
    }
    val runningCount = remember(state.activity, locallySending) {
        HomeCounts.runningCount(state.activity?.running.orEmpty(), locallySending)
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(if (tab == HomeTab.Chat) palette.surface else palette.canvas)
    ) {
        when (tab) {
            HomeTab.Today -> HomeTodayPane(controller, palette)
            HomeTab.Monitor -> HomeMonitorPane(controller, palette, homeKey)
            HomeTab.Chat -> if (homeKey != null) {
                ChatScreen(
                    controller = controller,
                    source = homeKey.source,
                    cid = homeKey.cid,
                    palette = palette,
                    host = ChatHost.Home,
                    hoistedListState = hoistedListState,
                    dismissSignal = slashDismissSignal
                )
            } else {
                HomeEmptyChat(
                    controller = controller,
                    palette = palette,
                    onFirstSend = { source, cid ->
                        topicCleared = false
                        launched = ConvKey(source, cid)
                    }
                )
            }
        }

        // The soft fog the stream dissolves into under the floating header.
        // A gradient fill, never a live blur: two colour stops of alpha cost
        // nothing per frame, and the chat body already reserves this band.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .height(HOME_TOP_INSET)
                .background(homeFogBrush(palette, tab == HomeTab.Chat))
        )

        HomeHeader(
            controller = controller,
            palette = palette,
            tab = tab,
            pending = pending,
            running = runningCount,
            streaming = streaming,
            foreground = foreground,
            avatarPath = prefs.avatarPath,
            showFolder = tab == HomeTab.Chat && homeKey != null,
            showNewTopic = shouldOfferNewTopic(tab == HomeTab.Chat, homeKey != null),
            onNewTopic = {
                // Back to the blank casual-ask state; the old conversation
                // stays untouched in the full list. Dedicated also unbinds
                // the saved home session so the next send binds a new one.
                topicCleared = true
                launched = null
                if (newTopicPlan(prefs.homeLaunchMode).unbindHomeSession) {
                    controller.resetHomeSession()
                }
            },
            onOpenRunning = { runningOpen = true },
            onOpenDrawer = { drawerOpen = true },
            onHeaderTouch = { slashDismissSignal.dismiss() }
        )
    }

    val current = homeKey
    if (drawerOpen && current != null) {
        // The header's folder button is the gallery: the same sheet the
        // detail page opens, started on its 画廊 segment.
        DrawerSheet(
            controller = controller,
            source = current.source,
            cid = current.cid,
            palette = palette,
            open = drawerOpen,
            onOpenChange = { drawerOpen = it },
            initialPane = DrawerPane.Gallery
        )
    }
    if (runningOpen) {
        RunningTasksSheet(
            controller = controller,
            palette = palette,
            open = runningOpen,
            onOpenChange = { runningOpen = it }
        )
    }
}

/**
 * The top fog: the page's own colour at 0.98 down to fully clear, with the
 * two middle stops non-linear so the fade reads as mist rather than a
 * ruler. [chatMode] picks the chat page's surface white (the reference's
 * `chat-fog`) over the list pages' canvas.
 */
fun homeFogBrush(palette: Palette, chatMode: Boolean): Brush {
    val base = if (chatMode) palette.surface else palette.canvas
    return Brush.verticalGradient(
        colorStops = arrayOf(
            0.0f to base.copy(alpha = 0.98f),
            0.52f to base.copy(alpha = 0.90f),
            0.78f to base.copy(alpha = 0.48f),
            1.0f to base.copy(alpha = 0f)
        )
    )
}

/** The floating header: 全部会话 · avatar · folder/stopwatch/settings, then the pill. */
@Composable
private fun HomeHeader(
    controller: AppController,
    palette: Palette,
    tab: HomeTab,
    pending: Int,
    running: Int,
    streaming: Boolean,
    foreground: Boolean,
    avatarPath: String,
    showFolder: Boolean,
    showNewTopic: Boolean,
    onNewTopic: () -> Unit,
    onOpenRunning: () -> Unit,
    onOpenDrawer: () -> Unit,
    onHeaderTouch: () -> Unit = {}
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        if (event.changes.any { it.changedToDownIgnoreConsumed() }) {
                            onHeaderTouch()
                        }
                    }
                }
            },
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(64.dp),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 14.dp)
            ) {
                // No pending dot here (v1.5.0): the 今日 stop is the single
                // strong red reminder. Four red marks for one waiting card
                // made the badge mean nothing.
                RoundIconButton(
                    size = 44.dp,
                    label = "全部会话",
                    icon = AppIcons.Bubbles,
                    iconSize = 20.dp,
                    ink = palette.text,
                    palette = palette
                ) {
                    controller.haptic()
                    controller.push(Screen.Sessions)
                }
            }

            // Four stops (新话题 + 画廊 + 秒表 + 设置) shrink one notch so
            // the cluster clears the centred 64dp avatar even at 360dp wide.
            val flatSize = if (showNewTopic) 30.dp else 36.dp
            Row(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                if (showNewTopic) {
                    FlatHeaderButton(
                        label = "新话题",
                        icon = AppIcons.Compose,
                        ink = palette.text,
                        palette = palette,
                        size = flatSize
                    ) {
                        controller.haptic()
                        onNewTopic()
                    }
                }
                if (showFolder) {
                    FlatHeaderButton(
                        label = "当前会话画廊",
                        icon = AppIcons.Folder,
                        ink = palette.text,
                        palette = palette,
                        size = flatSize
                    ) {
                        controller.haptic()
                        onOpenDrawer()
                    }
                }
                // The stopwatch speaks only about running turns (v1.5.0),
                // and it speaks green — the same colour as the row's
                // "工作中…" pulse. A turn being in progress is not a
                // dangerous state, so it must not borrow the approval red.
                FlatHeaderButton(
                    label = "运行中的任务",
                    icon = AppIcons.Stopwatch,
                    ink = palette.text,
                    palette = palette,
                    size = flatSize,
                    dotColor = if (running > 0) palette.success else null
                ) {
                    controller.haptic()
                    onOpenRunning()
                }
                RoundIconButton(
                    size = if (showNewTopic) 36.dp else 40.dp,
                    label = "设置与连接",
                    icon = AppIcons.Person,
                    iconSize = 18.dp,
                    ink = palette.text,
                    palette = palette
                ) {
                    controller.haptic()
                    controller.openSettings()
                }
            }

            CompanionAvatarView(
                palette = palette,
                hasPending = pending > 0,
                streaming = streaming,
                foreground = foreground,
                avatarPath = avatarPath,
                size = 64.dp,
                onClick = {
                    controller.haptic()
                    if (pending > 0) {
                        // A waiting card anywhere: the avatar says where to
                        // go without navigating there behind the user's back.
                        controller.showToast("去「今日」处理待办")
                    }
                }
            )
        }

        // A clear 8dp of air under the avatar (64 + 8 + 38 = 110dp stays
        // inside HOME_TOP_INSET): the chin is never covered by the pill.
        HomeTabPill(
            selected = tab,
            pending = pending,
            palette = palette,
            modifier = Modifier.padding(top = 8.dp),
            onPick = { picked ->
                controller.haptic()
                controller.setHomeTab(picked)
            }
        )
    }
}

/** A borderless header icon (36dp, or 30dp in the four-stop cluster) with an optional corner dot. */
@Composable
private fun FlatHeaderButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    ink: Color,
    palette: Palette,
    size: androidx.compose.ui.unit.Dp = 36.dp,
    dotColor: Color? = null,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = ink, modifier = Modifier.size(20.dp))
        if (dotColor != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = 6.dp, end = 6.dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
                    .border(1.5.dp, palette.surface, CircleShape)
            )
        }
    }
}

/**
 * The floating three-way pill: 对话 · 今日 · 监控, the 今日 stop carrying the
 * pending count. The chosen segment is the elevated surface with a light
 * shadow; the rest are transparent on the track.
 */
@Composable
fun HomeTabPill(
    selected: HomeTab,
    pending: Int,
    palette: Palette,
    modifier: Modifier = Modifier,
    onPick: (HomeTab) -> Unit
) {
    Row(
        modifier = modifier
            .height(38.dp)
            .shadow(1.5.dp, RoundedCornerShape(999.dp))
            .clip(RoundedCornerShape(999.dp))
            .background(palette.subtle)
            .border(0.5.dp, palette.borderFloat, RoundedCornerShape(999.dp))
            .padding(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        HOME_TABS.forEach { candidate ->
            val chosen = candidate == selected
            Row(
                modifier = Modifier
                    .height(32.dp)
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
                    .clickable(enabled = !chosen) { onPick(candidate) }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                Text(
                    text = homeTabLabel(candidate),
                    fontSize = 13.5.sp,
                    fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium,
                    color = if (chosen) palette.text else palette.secondary,
                    maxLines = 1
                )
                if (candidate == HomeTab.Today && pending > 0) {
                    PendingCountBadge(count = pending, palette = palette)
                }
            }
        }
    }
}

/**
 * The compact red count on the 今日 stop (empty when nothing waits).
 *
 * Kept as a named call site so the tab reads as one thing; the geometry and
 * the centring now come from the shared [CountBadge] (v1.5.0). The old
 * 16 dp box + line-box overflow is exactly why the digit sat high here.
 */
@Composable
fun PendingCountBadge(count: Int, palette: Palette) {
    CountBadge(
        count = count,
        background = palette.danger,
        contentDescription = "待处理 $count 件"
    )
}

/**
 * The badge's text: nothing at zero, the count itself up to 99, then "99+"
 * so the pill never grows a second line on a busy host.
 */
fun pendingBadgeLabel(count: Int): String = when {
    count <= 0 -> ""
    count > 99 -> "99+"
    else -> count.toString()
}

/**
 * The 对话 tab's unbound state: the companion's name, one greeting, and the
 * composer. No shell session is created here — the first message is what
 * creates it, exactly as the launch policy promises.
 */
@Composable
private fun HomeEmptyChat(
    controller: AppController,
    palette: Palette,
    onFirstSend: (Source, String) -> Unit
) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    val state by controller.store.state.collectAsStateWithLifecycle()
    var text by remember { mutableStateOf("") }
    var skill by remember { mutableStateOf<String?>(null) }
    var skillOpen by remember { mutableStateOf(false) }
    val creating = flags.homeCreating

    if (skillOpen) {
        SkillCenter(
            controller = controller,
            source = Source.Desktop,
            cid = null,
            initial = "",
            p = palette,
            close = { skillOpen = false },
            choose = { picked ->
                skill = picked
                skillOpen = false
            }
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .imePadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .padding(top = HOME_TOP_INSET, start = 28.dp, end = 28.dp, bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(modifier = Modifier.height(28.dp))
            Text(
                text = prefs.name(),
                fontSize = 19.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.text,
                maxLines = 1
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = homeEmptyGreeting(prefs.name()),
                fontSize = 14.sp,
                color = palette.secondary,
                textAlign = TextAlign.Center,
                maxLines = 3
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "发出第一条消息后会在电脑端建一个会话，不会提前占位。",
                fontSize = 12.5.sp,
                color = palette.muted,
                textAlign = TextAlign.Center,
                maxLines = 3
            )
            Spacer(modifier = Modifier.weight(1f))
            if (state.conn == ConnState.Offline) {
                Text(
                    text = "现在没有连上宿主机，连上后重发即可。",
                    fontSize = 12.5.sp,
                    color = palette.warning,
                    modifier = Modifier.padding(bottom = 8.dp)
                )
            }
            HomeEmptyComposer(
                controller = controller,
                palette = palette,
                text = text,
                onTextChange = { text = it },
                skill = skill,
                onOpenSkills = { skillOpen = true },
                onClearSkill = { skill = null },
                catEars = prefs.catEars,
                busy = creating,
                onSend = {
                    val body = text.trim()
                    if (body.isNotEmpty() && !creating) {
                        val outgoing = skillPrompt(skill, body)
                        controller.haptic()
                        controller.ensureHomeSession { source, cid ->
                            onFirstSend(source, cid)
                            controller.submit(source, cid, outgoing)
                            // Cleared only once the session exists, so a
                            // failed creation never eats the user's words.
                            text = ""
                            skill = null
                        }
                    }
                }
            )
        }
    }
}

/** The one greeting the empty state shows, in the companion's own voice. */
fun homeEmptyGreeting(aiName: String): String =
    "我是$aiName。现在想聊点什么，或者要我盯一下电脑上的活？"

/**
 * The empty state's minimal island: the same 26dp shape, hairline float and
 * cat ears as the full composer, reduced to a text field and one send
 * circle. Once the first message binds a real session this is replaced by
 * the full [ComposerIsland].
 */
@Composable
private fun HomeEmptyComposer(
    controller: AppController,
    palette: Palette,
    text: String,
    onTextChange: (String) -> Unit,
    skill: String?,
    onOpenSkills: () -> Unit,
    onClearSkill: () -> Unit,
    catEars: Boolean,
    busy: Boolean,
    onSend: () -> Unit
) {
    val sendable = text.trim().isNotEmpty() && !busy
    Column(modifier = Modifier.fillMaxWidth()) {
        if (catEars) {
            CatEars(palette)
        }
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .shadow(2.dp, RoundedCornerShape(26.dp))
                .clip(RoundedCornerShape(26.dp))
                .background(palette.elevated)
                .border(0.5.dp, palette.borderFloat, RoundedCornerShape(26.dp))
                .padding(start = 14.dp, end = 8.dp, top = 12.dp, bottom = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            skill?.let { name ->
                SkillTagStrip(name = name, palette = palette) {
                    controller.haptic()
                    onClearSkill()
                }
            }
            BasicTextField(
                value = text,
                onValueChange = onTextChange,
                textStyle = TextStyle(fontSize = 15.sp, color = palette.text),
                cursorBrush = SolidColor(palette.accent),
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
                decorationBox = { inner ->
                    Box(modifier = Modifier.heightIn(min = 24.dp), contentAlignment = Alignment.CenterStart) {
                        if (text.isEmpty()) {
                            Text(
                                text = if (busy) "正在建主对话…" else "说点什么",
                                fontSize = 15.sp,
                                color = palette.muted,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        inner()
                    }
                }
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = "桌面端",
                    fontSize = 12.sp,
                    color = palette.muted
                )
                Row(
                    modifier = Modifier
                        .height(28.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.subtle)
                        .clickable { controller.haptic(); onOpenSkills() }
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.Spark,
                        contentDescription = null,
                        tint = if (skill != null) palette.accent else palette.secondary,
                        modifier = Modifier.size(13.dp)
                    )
                    Text(
                        text = if (skill != null) "换技能" else "电脑技能",
                        fontSize = 12.sp,
                        color = if (skill != null) palette.accent else palette.secondary,
                        maxLines = 1
                    )
                }
                Spacer(modifier = Modifier.weight(1f))
                // 36dp is the floor the 408dpi device needs: the circle must
                // stay round and tappable, never squeezed by the row.
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(if (sendable) palette.accent else palette.subtle)
                        .clickable(enabled = sendable) { onSend() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = AppIcons.SendUp,
                        contentDescription = "发送",
                        tint = if (sendable) palette.accentFG else palette.muted,
                        modifier = Modifier.size(17.dp)
                    )
                }
            }
        }
    }
}
