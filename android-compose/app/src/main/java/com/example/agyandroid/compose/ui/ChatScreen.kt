package com.example.agyandroid.compose.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ConnState
import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.ConversationState
import com.example.agyandroid.compose.data.Diff
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.PendingCard
import com.example.agyandroid.compose.data.PermissionOption
import com.example.agyandroid.compose.data.QueuedSend
import com.example.agyandroid.compose.data.QuoteExport
import com.example.agyandroid.compose.data.Question
import com.example.agyandroid.compose.data.QuestionItem
import com.example.agyandroid.compose.data.QuestionOption
import com.example.agyandroid.compose.data.LeadingQuote
import com.example.agyandroid.compose.data.itemsOrSingle
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.SessionConfigRequest
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.Streaming
import com.example.agyandroid.compose.data.ToolCall
import com.example.agyandroid.compose.data.sessionDisplayTitle
import com.example.agyandroid.compose.data.sessionTitle
import com.example.agyandroid.compose.data.shouldAutoLoadOlder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Where the conversation is being shown (v1.3.0). [Detail] is the pushed
 * two-level page with its own title pill; [Home] is the companion home's
 * first tab, where the floating avatar bar owns the top of the screen and
 * this body must leave that room instead of drawing a second bar.
 */
enum class ChatHost { Detail, Home }

/**
 * Room the companion home's floating bar needs above the stream: the 64dp
 * avatar, the pill overlapping its lower edge by 8dp, and the breathing
 * space the reference design keeps under it. Both HomeScreen and the chat
 * body read this one number, so the two can never drift apart.
 */
val HOME_TOP_INSET = 116.dp

/**
 * Translate Compose's nested-scroll source into the policy's own mirror
 * enum, so the follow decision stays a pure function a JVM test can drive
 * (v1.5.0). Only a real finger is `UserInput`; a fling or a side effect
 * must never unpin a reader who is not touching the screen.
 */
internal fun mirrorGestureSource(source: NestedScrollSource): ChatScrollFollowPolicy.GestureSource =
    if (source == NestedScrollSource.UserInput) {
        ChatScrollFollowPolicy.GestureSource.UserInput
    } else {
        ChatScrollFollowPolicy.GestureSource.SideEffect
    }

/**
 * One conversation: the floating pill top bar over the message stream, the
 * waiting card above the island, and the 26dp input island. The assistant's
 * prose sits directly on the page — no boxed bubble.
 *
 * [listState] is hoisted so the home screen can keep the chat tab's scroll
 * position alive across tab switches (the tab is not composed while hidden,
 * so a state remembered in here would be dropped).
 */
@OptIn(
    ExperimentalMaterial3Api::class,
    androidx.compose.foundation.ExperimentalFoundationApi::class,
    androidx.compose.foundation.layout.ExperimentalLayoutApi::class
)
@Composable
fun ChatScreen(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    host: ChatHost = ChatHost.Detail,
    hoistedListState: LazyListState = rememberLazyListState(),
    dismissSignal: SlashDismissSignal? = null
) {
    val context = LocalContext.current
    val state by controller.store.state.collectAsStateWithLifecycle()
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    val key = ConvKey(source, cid)
    val conv = state.convs[key] ?: ConversationState(source = source, cid = cid)
    // F5b: the header shows the row's alias first (the same name the list
    // shows), then whatever the conversation itself was opened as.
    val title = remember(state.sessions[source], conv.title, cid) {
        val row = state.sessions[source].orEmpty().firstOrNull { it.cid == cid }
        if (row != null && row.customTitle.isNotBlank()) {
            sessionDisplayTitle(row)
        } else {
            conv.title.trim().ifEmpty { row?.let { sessionTitle(it) } ?: "新对话" }
        }
    }
    val cards = remember(state.perms, state.quests, source, cid) {
        controller.store.pendingCards(source, cid)
    }
    // A live question card is pinned above the composer: tapping its
    // ask_question tool row then hints at it instead of expanding the
    // (static, unanswerable) option dump (v1.4.1, fix 4.3).
    val hasLiveQuestion = cards.any { it is PendingCard.QuestionCard }
    val density = androidx.compose.ui.platform.LocalDensity.current
    val keyboardVisible = WindowInsets.ime.getBottom(density) > 0
    val chrome = IslandChrome(
        keyboard = keyboardVisible,
        approval = cards.firstOrNull() is PendingCard.PermissionCard,
        question = cards.firstOrNull() is PendingCard.QuestionCard,
        queued = conv.queued > 0,
        offline = state.conn == ConnState.Offline || state.conn == ConnState.Reconnecting,
        streaming = conv.sending || conv.stream != null
    )
    val draft = controller.drafts[key] ?: controller.draftText(source, cid)

    var exportMode by remember(key) { mutableStateOf("") }
    var exportSeed by remember(key) { mutableStateOf<Message?>(null) }
    if (exportMode.isNotEmpty()) {
        ExportStudio(controller, source, cid, title, prefs.name(), prefs.effectiveChatAvatarPath(),
            palette, exportMode, exportSeed, conv.messages, { copyTextDeferred ->
                val clip = android.content.ClipData.newPlainText("对话", copyTextDeferred)
                context.getSystemService(android.content.ClipboardManager::class.java).setPrimaryClip(clip)
                controller.showToast("已复制")
            }) { exportMode = ""; exportSeed = null }
    }
    var msgSheet by remember { mutableStateOf<Message?>(null) }
    var lightboxRef by remember { mutableStateOf<String?>(null) }
    var drawerOpen by remember { mutableStateOf(false) }
    var toastVisible by remember { mutableStateOf(false) }
    // Hoisted from ComposerIsland so outside taps anywhere on ChatScreen and
    // system Back dismiss SlashPopup cleanly without stealing IME focus.
    var slashPanel by remember(key) { mutableStateOf(SlashPanelState()) }
    val slashBounds = remember(key) { SlashBoundsHolder() }
    SlashPanelHostEffects(
        panel = slashPanel,
        draft = draft,
        dismissSignal = dismissSignal,
        bounds = slashBounds,
        onPanelChange = { slashPanel = it }
    )
    val listState = hoistedListState
    val coroutineScope = androidx.compose.runtime.rememberCoroutineScope()
    // Open-state maps are scoped to this conversation (A28): a direct
    // chat→chat transition must not carry another session's expansions.
    val thoughtOpen = remember(source, cid) { mutableStateMapOf<String, Boolean>() }
    val groupOpen = remember(source, cid) { mutableStateMapOf<String, Boolean>() }
    val toolOpen = remember(source, cid) { mutableStateMapOf<String, Boolean>() }
    val diffOpen = remember(source, cid) { mutableStateMapOf<String, Boolean>() }
    val anchorHolder = remember(source, cid) { AnchorCompensationHolder() }

    LaunchedEffect(flags.toastSeq) {
        if (flags.toastSeq > 0 && flags.toast.isNotEmpty()) {
            toastVisible = true
            delay(1600)
            toastVisible = false
        }
    }
    LaunchedEffect(key) {
        // ONE first-load trigger per open (bug 1): openChat no longer
        // calls loadConversation itself, so a fresh open cannot race two
        // loads in the same frame (the second one used to run
        // fillIncremental, write the cursor, and make the first one's
        // fresh-baseline CAS fail -> "保存历史失败，请重试" + a dropped tail).
        controller.loadConversation(source, cid)
    }
    // Strict end-of-list (v1.1.1): the newest row fully showing. This one
    // definition drives the floating down button, the new-messages pill,
    // and every auto-follow decision below; see ChatScrollFollowPolicy.
    val atEnd by remember(listState) {
        androidx.compose.runtime.derivedStateOf {
            ChatScrollFollowPolicy.isAtEnd(
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset
            )
        }
    }
    var hasNewBelow by remember(key) { mutableStateOf(false) }
    // In-chat find (v1.2.0 P1.1). The bar itself is stateless; all state
    // lives here so closing it drops everything and leaves the follow
    // policy exactly as it was.
    var findOpen by remember(key) { mutableStateOf(false) }
    var findQuery by remember(key) { mutableStateOf("") }
    var findSeqs by remember(key) { mutableStateOf<List<Long>>(emptyList()) }
    var findIndex by remember(key) { mutableStateOf(0) }
    var findFocusSeq by remember(key) { mutableStateOf(0L) }
    var jumpLoads by remember(key) { mutableStateOf(0) }
    // Where the reader chose to be, not where the insertion left them
    // (v1.2.0, bug 2). See ChatFollowTracker.
    val followTracker = remember(key) { ChatFollowTracker(initiallyAtEnd = true) }
    // Gate 2 (v1.5.0): exactly one follow coroutine at a time. The old
    // shape launched a fresh `scrollToItem(0)` on every 24 ms stream frame
    // behind a bare Boolean, so a dozen coroutines could be queued on the
    // scroll mutex — and each one that woke up after the reader grabbed the
    // list shoved the viewport back to index 0.
    var followJob by remember(key) { mutableStateOf<Job?>(null) }
    var programmaticFollowDepth by remember(key) { mutableStateOf(0) }
    // Set from the nested-scroll pre-scroll hook and cleared when the list
    // stops: a finger on the glass vetoes every programmatic follow.
    var userPointerDragging by remember(key) { mutableStateOf(false) }

    fun isProgrammaticFollow(): Boolean = programmaticFollowDepth > 0

    fun cancelFollow() {
        followJob?.cancel()
        followJob = null
    }

    /**
     * Gate 3 (v1.5.0): every follow passes the same door.
     *
     * A follow is launched from a state change, so it may start one or more
     * frames later — by then the reader may have grabbed the list. Unless
     * the reader themselves asked for the bottom ([force]: send, pill, down
     * button), the scroll is abandoned unless the pinned state still holds,
     * no finger is down, and no foreign scroll is in flight.
     */
    fun launchFollow(animate: Boolean, force: Boolean = false) {
        cancelFollow()
        val userScrolling = listState.isScrollInProgress && !isProgrammaticFollow()
        if (!force && !ChatScrollFollowPolicy.canTakeOverFollow(
                followTracker.stickyAtEnd,
                userPointerDragging,
                userScrolling
            )
        ) return
        followJob = coroutineScope.launch {
            programmaticFollowDepth += 1
            try {
                runCatching {
                    if (animate) listState.animateScrollToItem(0)
                    else listState.scrollToItem(0)
                }
            } finally {
                programmaticFollowDepth -= 1
            }
        }
    }

    fun applyFollowDecision(
        decision: ChatScrollFollowPolicy.Decision,
        animate: Boolean
    ) {
        when (decision.action) {
            ChatScrollFollowPolicy.Action.FollowToBottom -> {
                hasNewBelow = false
                launchFollow(animate = animate)
            }
            ChatScrollFollowPolicy.Action.ShowNewBelow -> hasNewBelow = true
            ChatScrollFollowPolicy.Action.None -> Unit
        }
    }

    // A local send re-pins the follow state (bug 2, clause 2): the reader
    // is the author, so the optimistic row and the reply that follows are
    // never "new content below".
    fun pinToEnd() {
        followTracker.onLocalSend()
        hasNewBelow = false
        launchFollow(animate = false, force = true)
    }

    /**
     * Gate 1 (v1.5.0): first-pixel intent.
     *
     * The reverse list reports a finger drag toward history as a positive
     * `available.y` in pre-scroll — before the list moves, and before the
     * next 24 ms stream frame can re-pin anything. Acting here is the only
     * place that beats the race the old 48 px sample-based check always
     * lost: a reader who dragged 30 px was still "at end" by policy while
     * an in-flight `scrollToItem(0)` held the scroll mutex, so the pinned
     * state never cleared and the stream yanked them back.
     */
    val chatNestedScroll = remember(listState, followTracker) {
        object : NestedScrollConnection {
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                val mirrored = mirrorGestureSource(source)
                if (ChatScrollFollowPolicy.isDragTowardHistory(mirrored, available.y) &&
                    listState.canScrollForward
                ) {
                    followTracker.onUserScrollAway()
                    userPointerDragging = true
                    cancelFollow()
                } else if (mirrored == ChatScrollFollowPolicy.GestureSource.UserInput &&
                    available.y < 0f
                ) {
                    // Dragging back toward the tail: the finger is still down
                    // but it is no longer reading up, so stop vetoing.
                    // Without this the flag could only ever be cleared by the
                    // isScrollInProgress effect — which never re-runs when
                    // the content is shorter than one screen, leaving a
                    // permanent ghost veto.
                    userPointerDragging = false
                }
                return Offset.Zero
            }

            override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
                // The gesture is over, fling or not. If it was returning
                // toward the tail (not dragging toward history) and landed
                // at the end, clear the detach state here too: a fast fling
                // can zero the offset and end isScrollInProgress on the
                // same frame before the effect samples both true.
                val draggedTowardHistory = userPointerDragging
                userPointerDragging = false
                if (!draggedTowardHistory &&
                    ChatScrollFollowPolicy.isAtEnd(
                        listState.firstVisibleItemIndex,
                        listState.firstVisibleItemScrollOffset
                    )
                ) {
                    followTracker.onUserReachedEnd()
                    hasNewBelow = false
                }
                return Velocity.Zero
            }
        }
    }

    // Belt and braces: the veto also ends whenever the list stops scrolling.
    LaunchedEffect(listState.isScrollInProgress) {
        if (!listState.isScrollInProgress) userPointerDragging = false
    }

    val maxSeq = conv.messages.maxOfOrNull { it.seq } ?: 0L
    var lastMaxSeq by remember(key) { mutableStateOf(maxSeq) }
    // First-load baseline gate (v1.4.1, fix 6.2): until the initial load
    // settles, maxSeq movements only re-baseline lastMaxSeq. The old
    // `lastMaxSeq > 0` test could never pass on a brand-new conversation
    // (it starts at 0), so its first turn never lit the new-below pill
    // for a reader who had scrolled up.
    var baselineSettled by remember(key) { mutableStateOf(conv.loaded) }
    val streamText = conv.stream?.text ?: ""
    val streamThought = conv.stream?.thought ?: ""
    val streamLen = streamText.length + streamThought.length
    var lastStreamLen by remember(key) { mutableStateOf(0) }
    val tailMessage = conv.messages.lastOrNull()
    val tailId = tailMessage?.id ?: ""
    val msgCount = conv.messages.size
    val tailSeq = tailMessage?.seq ?: 0L
    val tailLen = (tailMessage?.text?.length ?: 0) + (tailMessage?.thought?.length ?: 0)
    // Phase 11: a tool row can change under the same seq without a single
    // character of readable text changing — running turns into completed.
    // Tracked separately so that change is classified as progress, never as
    // new content that would move the reader or light the pill.
    val tailToolSig = tailMessage?.tool?.let { tool ->
        "${tool.status}|${tool.output.length}|${tool.atMs}"
    } ?: ""
    var prevTailId by remember(key) { mutableStateOf(tailId) }
    var prevMsgCount by remember(key) { mutableStateOf(msgCount) }
    var prevTailSeq by remember(key) { mutableStateOf(0L) }
    var prevTailLen by remember(key) { mutableStateOf(0) }
    var prevTailToolSig by remember(key) { mutableStateOf("") }
    // Was a turn active at the previous effect run? The active ->
    // finished transition is its own TailUpdated signal (v1.4.1): a
    // reader parked up-history must end the turn with the pill lit.
    val turnActive = conv.sending || conv.stream != null
    var prevTurnActive by remember(key) { mutableStateOf(turnActive) }

    // ONE effect owns the ordering (bug 2): a signal that inserts rows is
    // noted BEFORE the position is sampled, so the index jump Compose
    // performs to anchor the previously visible key can never be read as
    // "the reader scrolled up" and flash the pill at a reader who is at
    // the true end.
    //
    // Signals, in priority order: server maxSeq advanced (history_sync,
    // onResume, fresh tail — handles a longer stale cache being replaced,
    // where count may shrink while maxSeq rises); streamed text grew;
    // a new seq=0 tail message landed (local echo or flushStream on
    // turn_done while server seq is still pending); the tail row grew
    // under the same seq (tool state, more text). None of them fire on an
    // initial seed, prependOlder (tailId unchanged), or rollback (count drops).
    val programmaticActive = programmaticFollowDepth > 0
    LaunchedEffect(maxSeq, streamLen, tailId, msgCount, tailSeq, tailLen, tailToolSig, atEnd, listState.isScrollInProgress, programmaticActive, userPointerDragging, turnActive, conv.loaded) {
        val userScrolling = listState.isScrollInProgress && !programmaticActive
        // Wait for the initial load frame to re-baseline lastMaxSeq first
        // (baselineSettled flips true at the end of that frame), so opening
        // an existing history never fires a spurious MaxSeqAdvanced.
        val settledNow = baselineSettled
        val tailAppended = prevTailId.isNotEmpty() && tailId.isNotEmpty() &&
            tailId != prevTailId && msgCount >= prevMsgCount &&
            (tailSeq == 0L || tailSeq >= prevTailSeq)
        val tailGrewText = prevTailSeq > 0L && tailSeq == prevTailSeq && tailLen > prevTailLen
        val tailToolOnly = prevTailSeq > 0L && tailSeq == prevTailSeq &&
            !tailGrewText && tailToolSig != prevTailToolSig
        val turnJustFinished = prevTurnActive && !turnActive && msgCount > 0
        val signal = when {
            settledNow && maxSeq > lastMaxSeq -> ChatScrollFollowPolicy.Signal.MaxSeqAdvanced
            // The turn ending is content landing below a detached
            // reader: decide() turns TailUpdated into ShowNewBelow
            // whenever they are not pinned, and never launches a follow
            // for them (v1.4.1).
            turnJustFinished -> ChatScrollFollowPolicy.Signal.TailUpdated
            conv.stream != null && streamLen > lastStreamLen -> ChatScrollFollowPolicy.Signal.StreamGrew
            tailAppended -> ChatScrollFollowPolicy.Signal.TailUpdated
            tailGrewText -> ChatScrollFollowPolicy.Signal.TailUpdated
            // Same seq, same text, only the tool outcome moved (running ->
            // completed): progress, not content. Never steals the reader's
            // place, never lights the pill.
            tailToolOnly -> ChatScrollFollowPolicy.Signal.TailStatusOnly
            else -> null
        }
        if (signal != null) {
            followTracker.noteTailInsert()
            applyFollowDecision(
                ChatScrollFollowPolicy.decide(
                    signal,
                    followTracker.stickyAtEnd,
                    userScrolling,
                    hasNewBelow,
                    atEnd = atEnd
                ),
                animate = signal != ChatScrollFollowPolicy.Signal.StreamGrew
            )
        }
        followTracker.onPositionSample(atEnd, listState.isScrollInProgress, programmaticActive)
        // A passive at-end frame clears the pill only for a reader who
        // is actually pinned (v1.4.1): a user-detached reader keeps the
        // pill through layout churn until they deliberately return.
        if (atEnd && !userScrolling && !followTracker.detachedByUser) {
            hasNewBelow =
                ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(atEnd, hasNewBelow)
        }
        if (maxSeq > lastMaxSeq) lastMaxSeq = maxSeq
        if (conv.loaded) baselineSettled = true
        lastStreamLen = streamLen
        prevTailId = tailId
        prevMsgCount = msgCount
        prevTailSeq = tailSeq
        prevTailLen = tailLen
        prevTailToolSig = tailToolSig
        prevTurnActive = turnActive
    }

    fun copyText(text: String) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("agy", text))
        controller.haptic()
        controller.showToast("已复制")
    }

    // Grouped display rows: consecutive tool/thought/diff items collapse
    // into one process card and consecutive assistant prose shares one
    // nameplate (see ChatDisplayRows.kt).
    val displayRows = remember(conv.messages) {
        buildChatDisplayRows(conv.messages)
    }
    // A live reply whose tools already landed owns a header row in the
    // list; the stream block must then skip its own nameplate instead of
    // painting a second one (see StreamingBlock).
    val liveTurnHasHeader = remember(displayRows) { turnAlreadyHasHeader(displayRows) }
    // The stream row sits above index 0 in the reverse list; every jump
    // index has to account for it.
    val streamItemOffset =
        if (conv.stream != null || conv.sending) 1 else 0

    /** Scrolls to [seq] when its row is loaded, and highlights it briefly. */
    fun jumpToSeq(seq: Long) {
        val index = reverseIndexOfSeq(displayRows, seq, streamItemOffset) ?: return
        findFocusSeq = seq
        coroutineScope.launch {
            runCatching { listState.animateScrollToItem(index) }
        }
    }

    // Find query: 200 ms debounce, then the loaded rows plus the cached
    // ones for this conversation, newest first and de-duplicated.
    val findSettled = rememberDebouncedQuery(findQuery)
    LaunchedEffect(findSettled, conv.messages.size) {
        val q = findSettled.trim()
        if (q.isEmpty()) {
            findSeqs = emptyList()
            findIndex = 0
            return@LaunchedEffect
        }
        val loaded = conv.messages.asReversed()
            .filter { it.seq > 0 && (it.text.contains(q, true) || it.thought.contains(q, true)) }
            .map { it.seq }
        val cached = runCatching {
            controller.localCache
                .searchInConversation(source, cid, q, limit = 100)
                .map { it.seq }
        }.getOrDefault(emptyList())
        val merged = mergeFindSeqs(loaded, cached)
        findSeqs = merged
        findIndex = 0
        merged.firstOrNull()?.let { jumpToSeq(it) }
    }

    // "Open this conversation and jump here" from the session list's body
    // search: consume the pending target once its row is on screen, paging
    // through the cache a few times when it sits above the loaded window.
    LaunchedEffect(conv.messages.size, conv.loaded, displayRows.size) {
        val target = controller.peekJumpTarget(source, cid) ?: return@LaunchedEffect
        if (reverseIndexOfSeq(displayRows, target, streamItemOffset) != null) {
            controller.takeJumpTarget(source, cid)
            jumpLoads = 0
            jumpToSeq(target)
        } else if (jumpLoads < 3 && conv.loaded) {
            val oldest = conv.messages.firstOrNull()?.seq ?: 0L
            if (oldest > 1L && oldest > target) {
                jumpLoads += 1
                controller.loadOlder(source, cid)
            } else {
                // Nothing older to load: land on the tail page instead of
                // silently doing nothing.
                controller.takeJumpTarget(source, cid)
            }
        }
    }

    LaunchedEffect(findFocusSeq) {
        if (findFocusSeq > 0L) {
            delay(1600)
            findFocusSeq = 0L
        }
    }

    // -- Silent upward pagination (v1.3.0, 10.5.3) ---------------------------
    // No button, no skeleton, no viewport motion: the reverse list's
    // visually topmost row is its largest visible index, so scrolling into
    // the last six rows quietly asks for the next page. [olderRequestedFor]
    // remembers which oldest seq was already asked for, so a jitter at the
    // top (or a delivered page that left the window exactly where it was)
    // can never fire the same request twice.
    val oldestSeq = conv.messages.firstOrNull()?.seq ?: 0L
    val contentItems = displayRows.size + streamItemOffset
    var olderRequestedFor by remember(key) { mutableStateOf(0L) }
    LaunchedEffect(
        key, conv.partial, conv.loadingOlder, conv.loadOlderErr, contentItems, oldestSeq
    ) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.maxOfOrNull { it.index } ?: -1
        }.collect { maxVisibleIndex ->
            val start = shouldAutoLoadOlderNow(
                partial = conv.partial,
                loadingOlder = conv.loadingOlder,
                hasError = conv.loadOlderErr.isNotEmpty(),
                totalItems = contentItems,
                maxVisibleIndex = maxVisibleIndex,
                oldestSeq = oldestSeq,
                lastRequestedOldestSeq = olderRequestedFor
            )
            if (start) {
                olderRequestedFor = oldestSeq
                controller.loadOlder(source, cid)
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.surface)
            .dismissSlashOnOutsideTap(
                panel = slashPanel,
                draft = draft,
                bounds = slashBounds,
                onPanelChange = { slashPanel = it }
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
        ) {
            // v1.2.0 (bug 3): the floating top bar sits inside
            // statusBarsPadding(); this placeholder has to reserve the
            // SAME inset. Bare 60.dp put the offline banner and conv.err
            // at y=[153,173] on the 408 dpi device, where the bar covered
            // about four fifths of them.
            // v1.3.0: the companion home owns the top of the screen there
            // (floating avatar + three-way pill), so the body reserves its
            // own taller band and lets HomeScreen draw the chrome.
            Spacer(
                modifier = if (host == ChatHost.Home) {
                    Modifier.statusBarsPadding().height(HOME_TOP_INSET)
                } else {
                    Modifier.statusBarsPadding().height(60.dp)
                }
            )
            if (findOpen) {
                // Directly under the floating top bar (statusBarsPadding +
                // 60 dp), so the three top-bar controls stay untouched.
                ChatFindBar(
                    query = findQuery,
                    onQueryChange = { findQuery = it },
                    current = findIndex,
                    total = findSeqs.size,
                    palette = palette,
                    onPrev = {
                        val next = findStep(findIndex, findSeqs.size, -1)
                        findIndex = next
                        findSeqs.getOrNull(next)?.let { jumpToSeq(it) }
                    },
                    onNext = {
                        val next = findStep(findIndex, findSeqs.size, 1)
                        findIndex = next
                        findSeqs.getOrNull(next)?.let { jumpToSeq(it) }
                    },
                    onClose = {
                        findOpen = false
                        findQuery = ""
                        findSeqs = emptyList()
                        findIndex = 0
                        findFocusSeq = 0L
                    }
                )
            }
            if (state.conn == ConnState.Offline || state.conn == ConnState.Reconnecting) {
                val bannerText = if (state.conn == ConnState.Offline) {
                    "没有连上宿主机"
                } else {
                    "连接断了，正在重连…"
                } + state.connErr.takeIf { it.isNotEmpty() }?.let { " · $it" }.orEmpty()
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(palette.warning.copy(alpha = 0.14f))
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = bannerText,
                        fontSize = 12.sp, color = palette.text,
                        modifier = Modifier.weight(1f), maxLines = 2
                    )
                }
            }
            if (conv.err.isNotEmpty() && flags.sendFailedFor != key) {
                Text(
                    text = conv.err,
                    fontSize = 13.sp, color = palette.danger,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 8.dp)
                )
            }
            // Message stream (reverse layout keeps the tail anchored).
            Box(modifier = Modifier.weight(1f)) {
                LazyColumn(
                    state = listState,
                    reverseLayout = true,
                    // Gate 1 lives here: the pre-scroll hook sees the very
                    // first pixel of a reader's drag toward history.
                    modifier = Modifier
                        .fillMaxSize()
                        .nestedScroll(chatNestedScroll),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(
                        start = 20.dp, end = 20.dp, top = 14.dp, bottom = 24.dp
                    ),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    val streaming = conv.stream
                    val thinking = conv.sending && streaming == null
                    if (streaming != null || thinking) {
                        // The streaming row's key IS the stream id (v1.4.1,
                        // fix 6.2): flushStream turns the stream into a
                        // Message carrying that same id as its row's first
                        // message, so Compose reuses this very item instead
                        // of dropping the reader's anchor and snapping to
                        // index 0. Only the bare thinking placeholder
                        // keeps the synthetic key.
                        val streamKey = streaming?.id?.takeIf { it.isNotEmpty() } ?: "stream-thinking"
                        item(key = streamKey, contentType = "stream") {
                            if (streaming != null) {
                                StreamingBlock(
                                    controller = controller, palette = palette, conv = conv,
                                    stream = streaming,
                                    turnAlreadyHasHeader = liveTurnHasHeader,
                                    thoughtOpen = thoughtOpen,
                                    onCopyCode = { copyText(it) },
                                    onLongPress = { msg -> msgSheet = msg }
                                )
                            } else {
                                // Same rule as the live block: once the
                                // turn's tools landed, the header above is
                                // the nameplate and this is a bare spinner.
                                ThinkingBlock(controller, palette, liveTurnHasHeader)
                            }
                        }
                    }
                    val streamItemOffset = if (streaming != null || thinking) 1 else 0
                    // Defensive de-dup (v1.4.1): the streaming row above
                    // already carries stream.id as its key, so a landed
                    // row with the same id must not enter the list again
                    // (Compose would crash on the duplicate key). The
                    // store never holds both at once; this is belt and
                    // braces for the flush frame.
                    val streamId = streaming?.id?.takeIf { it.isNotEmpty() }
                    val rowsForList = if (streamId != null) {
                        displayRows.filter { row -> row.messages.none { it.id == streamId } }
                    } else {
                        displayRows
                    }
                    itemsIndexed(
                        items = rowsForList.asReversed(),
                        key = { revIndex, row ->
                            if (row is TurnHeaderRow) {
                                "turn-${row.turnKey}"
                            } else {
                                val first = row.messages.firstOrNull()
                                if (first != null && first.id.isNotEmpty()) {
                                    first.id
                                } else if (first != null) {
                                    // Id-less rows still need a unique key;
                                    // the stable state key plus position.
                                    "${chatRowKeyOf(first)}#$revIndex"
                                } else {
                                    "row-$revIndex"
                                }
                            }
                        },
                        contentType = { _, row -> row.javaClass.simpleName }
                    ) { revIndex, row ->
                        val rowKey = if (row is TurnHeaderRow) {
                            "turn-${row.turnKey}"
                        } else {
                            row.messages.firstOrNull()?.let { chatRowKeyOf(it) } ?: "row-$revIndex"
                        }
                        // Find hits get a soft band for a moment after the
                        // jump (v1.2.0 P1.1); everything else keeps the
                        // exact layout it had. A turn header carries the
                        // whole turn's messages, so it must never take the
                        // band meant for the content row below it.
                        val focused = findFocusSeq > 0L &&
                            row !is TurnHeaderRow &&
                            row.messages.any { it.seq == findFocusSeq }
                        Box(
                            modifier = if (focused) {
                                Modifier
                                    .fillMaxWidth()
                                    .background(palette.accent.copy(alpha = 0.12f), RoundedCornerShape(12.dp))
                                    .padding(vertical = 2.dp)
                            } else {
                                Modifier.fillMaxWidth()
                            }
                        ) {
                            ChatDisplayRowView(
                                controller = controller, palette = palette, conv = conv,
                                row = row, rowKey = rowKey,
                                listState = listState, listIndex = revIndex + streamItemOffset,
                                restoreScope = coroutineScope, anchorHolder = anchorHolder,
                                thoughtOpen = thoughtOpen, groupOpen = groupOpen,
                                toolOpen = toolOpen,
                                diffOpen = diffOpen,
                                onCopyCode = { copyText(it) },
                                onLongPress = { msgSheet = it },
                                onOpenImage = { lightboxRef = it },
                                liveQuestionPending = hasLiveQuestion
                            )
                        }
                    }
                    if (!conv.loaded && conv.messages.isEmpty() && !thinking && streaming == null) {
                        item(key = "loading", contentType = "loading") {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 40.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Text(text = "正在读取这次会话…", fontSize = 13.sp, color = palette.muted)
                                PillButton(label = "重试", height = 36.dp, bg = palette.subtle, fg = palette.text) {
                                    controller.retryLoad(source, cid)
                                }
                            }
                        }
                    }
                    // Oldest slot (the visually topmost row of a reverse
                    // list). An idle transcript renders nothing at all here,
                    // so there is no placeholder to shift the viewport; a
                    // page in flight shows a hairline spinner, and only a
                    // failure shows a tappable pill.
                    if (conv.loadingOlder) {
                        item(key = "older-loading", contentType = "older") {
                            OlderLoadingSlot(palette)
                        }
                    } else if (conv.loadOlderErr.isNotEmpty()) {
                        item(key = "older-retry", contentType = "older") {
                            OlderRetrySlot(palette) { controller.retryOlder(source, cid) }
                        }
                    }
                }
                FadeStrip(color = palette.surface, bottom = false, modifier = Modifier.align(Alignment.TopCenter))
                FadeStrip(
                    color = palette.surface, bottom = true, height = 12.dp,
                    modifier = Modifier.align(Alignment.BottomCenter)
                )
                // True floating overlay over the stream's bottom edge: it
                // takes no vertical space, so scrolling up never pushes the
                // list or leaves a blank band above the input island. New
                // below shows only the centered pill; plain scrolling away
                // from the end shows only the round down button.
                if (hasNewBelow) {
                    Row(
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp)
                            .height(36.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.elevated)
                            .border(0.5.dp, palette.borderFloat, RoundedCornerShape(999.dp))
                            // The reader asked for the bottom: re-pin and
                            // force past the follow gate (v1.5.0).
                            .clickable {
                                controller.haptic()
                                hasNewBelow = ChatScrollFollowPolicy.onPillTapped().hasNewBelow
                                followTracker.onLocalSend()
                                launchFollow(animate = true, force = true)
                            }
                            .padding(horizontal = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.ScrollDown, contentDescription = null,
                            tint = palette.text, modifier = Modifier.size(14.dp)
                        )
                        Text(text = "有新消息", fontSize = 12.5.sp, color = palette.text)
                    }
                } else if (!atEnd) {
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(end = 16.dp, bottom = 12.dp)
                    ) {
                        RoundIconButton(
                            size = 36.dp, label = "回到底部", icon = AppIcons.ScrollDown,
                            iconSize = 16.dp, ink = palette.text, palette = palette
                        ) {
                            controller.haptic()
                            followTracker.onLocalSend()
                            launchFollow(animate = true, force = true)
                        }
                    }
                }
            }

            if (conv.queued > 0) {
                Text(
                    text = "排队中 · ${conv.queued} 条待追加",
                    fontSize = 12.sp, color = palette.muted,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 2.dp)
                )
            }
            val firstCard = cards.firstOrNull()
            if (firstCard != null) {
                PendingCardView(
                    controller = controller, source = source, cid = cid,
                    card = firstCard, waiting = cards.size, palette = palette,
                    onCopy = { copyText(it) }
                )
            }
            if (conv.externalBusyText.isNotEmpty() || conv.externalBusyMsg.isNotEmpty()) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = palette.elevated,
                    shadowElevation = 2.dp,
                    border = androidx.compose.foundation.BorderStroke(0.5.dp, palette.borderFloat),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = "电脑端刚刚有新输出，已同步最新回复",
                            fontSize = 12.5.sp, color = palette.text,
                            modifier = Modifier.weight(1f)
                        )
                        Text(
                            text = "仍要发送", fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                            color = palette.accent,
                            modifier = Modifier
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                                .clickable {
                                    controller.haptic()
                                    controller.resendBusyForce(source, cid)
                                }
                        )
                        Text(
                            text = "取消", fontSize = 13.sp, color = palette.secondary,
                            modifier = Modifier
                                .padding(horizontal = 6.dp, vertical = 4.dp)
                                .clickable {
                                    controller.haptic()
                                    controller.dismissExternalBusy(source, cid)
                                }
                        )
                    }
                }
            }
            // The desktop turn's todo checklist (问题 5): one collapsed
            // line above the queue/composer stack, expanded on demand.
            // An empty plan draws nothing (no gap, no placeholder).
            if (conv.steps.isNotEmpty()) {
                TodoStepsBar(
                    steps = conv.steps, palette = palette,
                    turnActive = turnActive,
                    modifier = Modifier.padding(horizontal = 14.dp),
                    conversationKey = cid
                )
            }
            // Desktop-busy queue (v1.3.0, 10.5.2 · plan 2A): the bridge is
            // holding this message until the desktop's own turn finishes.
            // It rides directly above the island and only ever lists what
            // the host still holds, so the receipt that clears it on the
            // host makes it disappear by itself.
            if (conv.queuedSends.isNotEmpty()) {
                QueuedSendBar(
                    controller = controller, source = source, cid = cid,
                    items = conv.queuedSends, palette = palette
                )
            }
            ComposerIsland(
                controller = controller, source = source, cid = cid, palette = palette,
                conv = conv, chrome = chrome, draft = draft,
                onOpenDrawer = { drawerOpen = true },
                onLocalSend = { pinToEnd() },
                onExport = { exportMode = "all" },
                onOpenFind = { findOpen = true },
                slashPanel = slashPanel,
                onSlashPanelChange = { slashPanel = it },
                onSlashPopupBounds = { slashBounds.popupBounds = it },
                onComposerBounds = { slashBounds.composerBounds = it },
                onDotsBounds = { slashBounds.dotsBounds = it }
            )
        }

        // Floating top bar (detail page only: the home tab draws its own).
        if (host == ChatHost.Detail) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .statusBarsPadding()
                    .padding(start = 14.dp, end = 14.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                RoundIconButton(
                    size = 44.dp, label = "返回会话列表", icon = AppIcons.Back,
                    iconSize = 20.dp, ink = palette.text, palette = palette
                ) {
                    controller.haptic()
                    controller.pop()
                }
                if (cards.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .height(44.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(palette.elevated)
                            .border(0.5.dp, palette.borderFloat, RoundedCornerShape(999.dp))
                            .padding(horizontal = 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Dot(size = 7.dp, color = palette.danger)
                        Text(
                            text = cards.size.toString(),
                            fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(44.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.elevated)
                        .border(0.5.dp, palette.borderFloat, RoundedCornerShape(999.dp))
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = title,
                        fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.text,
                        maxLines = 1
                    )
                }
                val hasArtifacts = state.artifacts[key].orEmpty().isNotEmpty()
                RoundIconButton(
                    size = 44.dp, label = "监控与画廊", icon = AppIcons.Folder,
                    iconSize = 20.dp, ink = palette.text, palette = palette,
                    showDot = hasArtifacts, dotColor = palette.accent
                ) {
                    controller.haptic()
                    drawerOpen = true
                }
            }
        }

        if (toastVisible && flags.toast.isNotEmpty()) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 64.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.elevated)
                    .border(0.5.dp, palette.borderFloat, RoundedCornerShape(999.dp))
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                Text(text = flags.toast, fontSize = 13.sp, color = palette.text)
            }
        }
    }

    if (drawerOpen) {
        DrawerSheet(
            controller = controller, source = source, cid = cid, palette = palette,
            open = drawerOpen, onOpenChange = { drawerOpen = it }
        )
    }

    val openLightbox = lightboxRef
    if (openLightbox != null) {
        ImageLightboxDialog(
            controller = controller, source = source, cid = cid,
            relPath = openLightbox,
            title = openLightbox.substringAfterLast('/'),
            onDismiss = { lightboxRef = null }
        )
    }

    val sheetMessage = msgSheet
    if (sheetMessage != null) {
        MessageActionSheet(
            controller = controller, source = source, cid = cid, palette = palette,
            message = sheetMessage,
            onExport = { exportSeed = sheetMessage; exportMode = it; msgSheet = null },
            aiName = prefs.name(),
            onDismiss = { msgSheet = null },
            onCopy = { text -> copyText(text) },
            onReedit = {
                controller.setDraft(source, cid, sheetMessage.text)
                msgSheet = null
            },
            onQuote = {
                controller.quoteMessage(
                    source, cid,
                    QuoteExport.roleLabel(sheetMessage.role, prefs.name()),
                    if (sheetMessage.role == Role.User) skillDisplay(sheetMessage.text) else sheetMessage.text
                )
                msgSheet = null
            }
        )
    }
}

// ---------------------------------------------------------------------------
// Silent upward pagination (v1.3.0, 10.5.3)
// ---------------------------------------------------------------------------

/**
 * The scroll watcher's whole trigger rule, pure and JVM-testable:
 * [shouldAutoLoadOlder] decides the buffer band, and the oldest-seq guard
 * stops one boundary being asked for twice — a delivered page leaves the
 * window exactly where it was, which reads as "entered the band" again.
 */
internal fun shouldAutoLoadOlderNow(
    partial: Boolean,
    loadingOlder: Boolean,
    hasError: Boolean,
    totalItems: Int,
    maxVisibleIndex: Int,
    oldestSeq: Long,
    lastRequestedOldestSeq: Long,
    threshold: Int = 6
): Boolean {
    // seq 1 is the conversation's first message: nothing exists above it.
    if (oldestSeq <= 1L) return false
    if (oldestSeq == lastRequestedOldestSeq) return false
    return shouldAutoLoadOlder(
        partial, loadingOlder, hasError, totalItems, maxVisibleIndex, threshold
    )
}

/** Hairline "loading older" row: a 16dp spinner, no card, no border. */
@Composable
private fun OlderLoadingSlot(palette: Palette) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            color = palette.muted,
            strokeWidth = 1.5.dp
        )
        Spacer(modifier = Modifier.width(8.dp))
        Text(text = "加载更早…", fontSize = 12.sp, color = palette.muted)
    }
}

/** The only thing the oldest slot ever shows on failure: one tappable pill. */
@Composable
private fun OlderRetrySlot(palette: Palette, onRetry: () -> Unit) {
    Box(
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        contentAlignment = Alignment.Center
    ) {
        PillButton(label = "加载失败，点此重试", height = 32.dp, bg = palette.subtle, fg = palette.text) {
            onRetry()
        }
    }
}

// ---------------------------------------------------------------------------
// Desktop-busy queue (v1.3.0, 10.5.2 · plan 2A)
// ---------------------------------------------------------------------------

/** How many held messages get their own row before the bar just counts. */
internal const val QUEUED_SEND_VISIBLE = 2

/**
 * The one line a held message shows: its first non-blank line, cut at
 * [maxChars] whole characters (a broken surrogate pair would render as a
 * replacement box) and marked with an ellipsis.
 */
internal fun queuedSendSummary(text: String, maxChars: Int = 28): String {
    val line = text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return ""
    if (line.codePointCount(0, line.length) <= maxChars) return line
    var end = 0
    var seen = 0
    while (end < line.length && seen < maxChars) {
        end += Character.charCount(line.codePointAt(end))
        seen++
    }
    return line.substring(0, end).trimEnd() + "…"
}

/**
 * The queue bar above the island: what the host is holding for us, and the
 * two ways out of it — withdraw the message back into the composer, or
 * withdraw it and go out now with force.
 */
@Composable
private fun QueuedSendBar(
    controller: AppController,
    source: Source,
    cid: String,
    items: List<QueuedSend>,
    palette: Palette
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 4.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(palette.subtle)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(1.dp)
    ) {
        Text(
            text = "电脑端正在干活，消息已排队，本轮结束后自动发出",
            fontSize = 12.sp, color = palette.secondary, maxLines = 2
        )
        items.take(QUEUED_SEND_VISIBLE).forEach { item ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = queuedSendSummary(item.text)
                        .ifEmpty { if (item.images.isNotEmpty()) "仅图片" else "空消息" },
                    fontSize = 11.5.sp, color = palette.muted,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                when {
                    item.dispatching -> Text(
                        text = "发送中…",
                        fontSize = 12.sp, color = palette.muted
                    )
                    item.withdrawing -> Text(
                        text = "撤回中…",
                        fontSize = 12.sp, color = palette.muted
                    )
                    item.needsConfirm -> {
                        QuietAction("恢复草稿", palette.secondary) {
                            controller.haptic()
                            controller.restoreQueuedSend(source, cid, item.queueId)
                        }
                        QuietAction("仍要另起一轮", palette.text, bold = true) {
                            controller.haptic()
                            controller.forceQueuedSend(source, cid, item.queueId)
                        }
                        QuietAction("丢弃", palette.muted) {
                            controller.haptic()
                            controller.discardQueuedSend(source, cid, item.queueId)
                        }
                    }
                    else -> {
                        QuietAction("取消", palette.secondary) {
                            controller.haptic()
                            controller.cancelQueuedSend(source, cid, item.queueId)
                        }
                        QuietAction("仍要另起一轮", palette.text, bold = true) {
                            controller.haptic()
                            controller.forceQueuedSend(source, cid, item.queueId)
                        }
                    }
                }
            }
        }
        if (items.size > QUEUED_SEND_VISIBLE) {
            Text(
                text = "还有 ${items.size - QUEUED_SEND_VISIBLE} 条",
                fontSize = 11.sp, color = palette.muted
            )
        }
    }
}

/** A borderless text action: no pill, no outline, just the word. */
@Composable
private fun QuietAction(
    label: String,
    ink: Color,
    bold: Boolean = false,
    onClick: () -> Unit
) {
    Text(
        text = label,
        fontSize = 12.5.sp,
        color = ink,
        fontWeight = if (bold) FontWeight.SemiBold else FontWeight.Normal,
        maxLines = 1,
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .clickable { onClick() }
            .padding(horizontal = 7.dp, vertical = 5.dp)
    )
}

/**
 * The quoted block inside the sender's own bubble (v1.5.0 F7): accent rule,
 * speaker, one line of the quoted text. The full quote is still there in
 * the message text — long-press copies everything.
 */
@Composable
private fun UserQuoteStrip(leading: LeadingQuote, palette: Palette) {
    Row(
        modifier = Modifier.widthIn(max = 260.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .width(2.5.dp)
                .height(26.dp)
                .background(palette.accent, RoundedCornerShape(999.dp))
        )
        Column(modifier = Modifier.padding(start = 7.dp)) {
            Text(
                text = "引用 " + leading.roleLabel,
                fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold,
                color = palette.accent, maxLines = 1
            )
            Text(
                text = leading.body.replace('\n', ' '),
                fontSize = 11.5.sp, color = palette.muted,
                maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun MessageRow(
    controller: AppController,
    palette: Palette,
    conv: ConversationState,
    message: Message,
    thoughtOpen: MutableMap<String, Boolean>,
    toolOpen: MutableMap<String, Boolean>,
    diffOpen: MutableMap<String, Boolean>,
    onCopyCode: (String) -> Unit,
    onLongPress: (Message) -> Unit,
    onOpenImage: (String) -> Unit,
    listState: LazyListState,
    listIndex: Int,
    restoreScope: CoroutineScope,
    anchorHolder: AnchorCompensationHolder,
    anchorKey: String,
    liveQuestionPending: Boolean = false
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (message.role) {
            Role.User -> Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.End,
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (message.images.isNotEmpty()) {
                    UserMessageImages(
                        controller = controller, palette = palette,
                        source = conv.source, cid = conv.cid,
                        images = message.images, onOpenImage = onOpenImage
                    )
                }
                // Pure-image messages draw no empty air bubble.
                if (message.text.isNotBlank()) {
                    // v1.5.0 F7: a message sent as a quoted reply opens with
                    // its quote block. Draw that block as a compact strip so
                    // the bubble shows the same shape as the desktop, not a
                    // wall of raw `>` markers.
                    val leading = remember(message.text) { QuoteExport.leadingQuote(message.text) }
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 6.dp, bottomEnd = 18.dp))
                            .background(palette.userBubble)
                            .combinedClickable(onClick = {}, onLongClick = { onLongPress(message) })
                            .padding(horizontal = 15.dp, vertical = 10.dp)
                    ) {
                        // Native selection stays available on the user's own line too.
                        SelectionContainer {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                if (leading != null) {
                                    UserQuoteStrip(leading, palette)
                                }
                                val shown = skillDisplay(leading?.remainder ?: message.text)
                                if (shown.isNotBlank()) {
                                    Text(text = shown, fontSize = 15.sp, color = palette.text)
                                }
                            }
                        }
                    }
                }
            }
            Role.Assistant -> AssistantBlock(
                palette, message.id, message.text, streaming = false,
                onCopyCode, { onLongPress(message) }
            )
            // A lone thought strip sits in the same 30dp text column as the
            // grouped thought line and the prose below it.
            Role.Thought -> Box(modifier = Modifier.padding(start = 30.dp)) {
                ThoughtStrip(
                    palette = palette, prefsPaw = controller.prefs.value.pawIcon,
                    id = message.id, text = message.thought.ifEmpty { message.text },
                    open = thoughtOpen.getOrPut(chatRowKeyOf(message)) { false }
                ) { thoughtOpen[chatRowKeyOf(message)] = it }
            }
            Role.Tool -> message.tool?.let { tool ->
                ToolCard(
                    palette, message.id, tool, toolOpen.getOrPut(chatRowKeyOf(message)) { false },
                    onAskQuestionTap = if (liveQuestionPending && isAskQuestionTool(tool)) {
                        {
                            controller.haptic()
                            controller.showToast("请在输入框上方的提问卡里作答")
                        }
                    } else {
                        null
                    }
                ) { next ->
                    val beforeTop = captureAnchorTop(listState, anchorKey)
                    toolOpen[chatRowKeyOf(message)] = next
                    if (beforeTop != null) {
                        restoreAnchorAfterToggle(restoreScope, listState, anchorKey, beforeTop, anchorHolder)
                    }
                }
            }
            Role.System -> Text(
                text = message.text,
                fontSize = 12.sp, color = palette.muted,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                modifier = Modifier.fillMaxWidth()
            )
        }
        message.diff?.let { diff ->
            DiffCard(palette, message.id, diff, diffOpen.getOrPut(chatRowKeyOf(message)) { false }) { next ->
                val beforeTop = captureAnchorTop(listState, anchorKey)
                diffOpen[chatRowKeyOf(message)] = next
                if (beforeTop != null) {
                    restoreAnchorAfterToggle(restoreScope, listState, anchorKey, beforeTop, anchorHolder)
                }
            }
        }
    }
}

/**
 * Viewport anchor for expand/collapse toggles (A19/A27, unified for
 * single rows and the turn-level switch). In the reverse list a tapped
 * row that grows or shrinks otherwise pushes its own header out of the
 * viewport. The anchor is resolved by its STABLE LAZY KEY every frame
 * (never by a captured index, which stream inserts/prepends invalidate),
 * there is at most one compensation job per list (a new toggle cancels
 * the previous), and a user drag aborts it immediately.
 */
private class AnchorCompensationHolder {
    var job: kotlinx.coroutines.Job? = null
}

/** Visual top of [anchorKey] right now, or null when it is not laid out
 *  (or the reader is pinned at the end, where follow logic owns the
 *  position and compensation must not fight it). */
private fun captureAnchorTop(listState: LazyListState, anchorKey: Any): Int? {
    val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == anchorKey } ?: return null
    val first = listState.layoutInfo.visibleItemsInfo.firstOrNull()
    if (first != null && ChatScrollFollowPolicy.isAtEnd(first.index, first.offset)) return null
    return AnchorMath.visualTop(listState.layoutInfo.viewportEndOffset, info.offset, info.size)
}

private fun restoreAnchorAfterToggle(
    scope: CoroutineScope,
    listState: LazyListState,
    anchorKey: Any,
    beforeTop: Int,
    holder: AnchorCompensationHolder
) {
    holder.job?.cancel()
    holder.job = scope.launch {
        // Per-frame synced compensation: while the anchored row's height
        // animates (animateContentSize, ~300ms), scroll so its visual top
        // returns to the tapped position, frame by frame. No fixed
        // delays, no neighbour-index guessing.
        var stableFrames = 0
        var guard = 0
        while (stableFrames < 12 && guard < 180) {
            guard++
            withFrameMillis { }
            if (AnchorMath.shouldAbort(listState.isScrollInProgress)) break
            val info = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == anchorKey }
                ?: continue // anchor pushed off-screen: keep waiting briefly, then give up
            val nowTop = AnchorMath.visualTop(
                listState.layoutInfo.viewportEndOffset, info.offset, info.size
            )
            val delta = AnchorMath.scrollDelta(beforeTop, nowTop)
            if (delta != 0f) {
                runCatching {
                    listState.scroll(androidx.compose.foundation.MutatePriority.Default) {
                        scrollBy(delta)
                    }
                }
                stableFrames = 0
            } else {
                stableFrames++
            }
        }
    }
}

/** Shared expand/collapse height motion for every toggleable chat row. */
private val chatToggleAnimSpec =
    tween<androidx.compose.ui.unit.IntSize>(durationMillis = 300, easing = FastOutSlowInEasing)

@Composable
private fun ChatDisplayRowView(
    controller: AppController,
    palette: Palette,
    conv: ConversationState,
    row: ChatDisplayRow,
    rowKey: String,
    listState: LazyListState,
    listIndex: Int,
    restoreScope: CoroutineScope,
    anchorHolder: AnchorCompensationHolder,
    thoughtOpen: MutableMap<String, Boolean>,
    groupOpen: MutableMap<String, Boolean>,
    toolOpen: MutableMap<String, Boolean>,
    diffOpen: MutableMap<String, Boolean>,
    onCopyCode: (String) -> Unit,
    onLongPress: (Message) -> Unit,
    onOpenImage: (String) -> Unit,
    liveQuestionPending: Boolean = false
) {
    when (row) {
        is SingleChatRow -> MessageRow(
            controller = controller, palette = palette, conv = conv,
            message = row.message,
            thoughtOpen = thoughtOpen, toolOpen = toolOpen, diffOpen = diffOpen,
            onCopyCode = onCopyCode, onLongPress = onLongPress, onOpenImage = onOpenImage,
            listState = listState, listIndex = listIndex,
            restoreScope = restoreScope, anchorHolder = anchorHolder, anchorKey = rowKey,
            liveQuestionPending = liveQuestionPending
        )
        is AssistantTurnRow -> AssistantTurnView(
            controller = controller, palette = palette,
            messages = row.messages, onCopyCode = onCopyCode, onLongPress = onLongPress
        )
        is ThoughtGroupRow -> ThoughtGroupView(
            palette = palette, prefsPaw = controller.prefs.value.pawIcon,
            messages = row.messages, indented = true,
            listState = listState, listIndex = listIndex,
            open = thoughtOpen.getOrPut(rowKey) { false },
            restoreScope = restoreScope, anchorHolder = anchorHolder, anchorKey = rowKey
        ) { thoughtOpen[rowKey] = it }
        is TurnHeaderRow -> TurnAllHeaderView(
            controller = controller, palette = palette, conv = conv,
            turnMessages = row.messages, turnKey = row.turnKey,
            showExpandAll = row.showExpandAll,
            listState = listState, listIndex = listIndex, restoreScope = restoreScope,
            anchorHolder = anchorHolder,
            thoughtOpen = thoughtOpen, groupOpen = groupOpen,
            toolOpen = toolOpen, diffOpen = diffOpen
        )
        is ProcessGroupRow -> ProcessGroupView(
            controller = controller, palette = palette,
            messages = row.messages, rowKey = rowKey,
            listState = listState, listIndex = listIndex,
            restoreScope = restoreScope, anchorHolder = anchorHolder,
            thoughtOpen = thoughtOpen, groupOpen = groupOpen, toolOpen = toolOpen, diffOpen = diffOpen,
            liveQuestionPending = liveQuestionPending
        )
    }
}

/**
 * Consecutive assistant prose of one turn, indented to its text column.
 * The turn's ONE nameplate lives in the TurnHeaderRow above it, so this
 * block never draws one.
 */
@Composable
private fun AssistantTurnView(
    controller: AppController,
    palette: Palette,
    messages: List<Message>,
    onCopyCode: (String) -> Unit,
    onLongPress: (Message) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        for (message in messages) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .combinedClickable(onClick = {}, onLongClick = { onLongPress(message) })
            ) {
                // Prose aligns under the name, past the avatar column.
                Box(modifier = Modifier.padding(start = 30.dp)) {
                    MarkdownText(
                        id = message.id, text = message.text, palette = palette,
                        onCopyCode = onCopyCode
                    )
                }
            }
        }
    }
}

/**
 * Merged thought segments: one faint line ("思考过程 · N 段已合并") in
 * place of a pill per segment. Expanding lists each segment's text.
 */
@Composable
private fun ThoughtGroupView(
    palette: Palette,
    prefsPaw: Boolean,
    messages: List<Message>,
    indented: Boolean,
    listState: LazyListState,
    listIndex: Int,
    open: Boolean,
    restoreScope: CoroutineScope? = null,
    anchorHolder: AnchorCompensationHolder? = null,
    anchorKey: String? = null,
    onOpenChange: (Boolean) -> Unit
) {
    val segments = thoughtSegmentsOf(messages)
    if (segments.isEmpty()) return
    Column(
        modifier = Modifier
            .then(if (indented) Modifier.padding(start = 30.dp) else Modifier)
            .animateContentSize(chatToggleAnimSpec)
    ) {
        ThoughtGroupContent(palette = palette, prefsPaw = prefsPaw, segments = segments, open = open) {
            val key = anchorKey
            val beforeTop = if (key != null) captureAnchorTop(listState, key) else null
            onOpenChange(!open)
            if (key != null && beforeTop != null && restoreScope != null && anchorHolder != null) {
                restoreAnchorAfterToggle(restoreScope, listState, key, beforeTop, anchorHolder)
            }
        }
    }
}

/**
 * The merged thought line and its expanded body. Shared verbatim by the
 * landed ThoughtGroupRow and by the live stream, so a thought line does not
 * change shape (or height) when the reply lands.
 */
@Composable
private fun ThoughtGroupContent(
    palette: Palette,
    prefsPaw: Boolean,
    segments: List<String>,
    open: Boolean,
    onToggle: () -> Unit
) {
    if (segments.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .clickable { onToggle() }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (prefsPaw) {
                Icon(
                    imageVector = AppIcons.Paw, contentDescription = null,
                    tint = palette.muted, modifier = Modifier.size(13.dp)
                )
            } else {
                Icon(
                    imageVector = AppIcons.Brain, contentDescription = null,
                    tint = palette.muted, modifier = Modifier.size(13.dp)
                )
            }
            Text(
                text = if (segments.size == 1) {
                    "思考过程 · ${segments[0].length} 字"
                } else {
                    "思考过程 · ${segments.size} 段已合并"
                },
                fontSize = 12.sp, color = palette.muted
            )
            Icon(
                imageVector = AppIcons.ChevronRight, contentDescription = null,
                tint = palette.muted,
                modifier = Modifier
                    .size(12.dp)
                    .graphicsLayer { rotationZ = if (open) 90f else 0f }
            )
        }
        if (open) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 300.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
            for ((index, segment) in segments.withIndex()) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    if (segments.size > 1) {
                        Text(
                            text = "第 ${index + 1} 段 · ${segment.length} 字",
                            fontSize = 11.5.sp, color = palette.muted
                        )
                    }
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.codeBlock)
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(text = segment, fontSize = 13.sp, color = palette.muted)
                    }
                }
            }
            }
        }
    }
}

/**
 * The turn's single nameplate row, and — only when [showExpandAll] — the
 * turn-level switch: one tap expands or collapses every expandable row
 * (groups, tool details, diffs, thought segments) in this turn, instead
 * of opening them one by one. After the toggle the header row is scrolled
 * back into view so the reader's place is kept.
 *
 * The row is nudged a few dp down so the gap to the thought line / prose
 * it labels reads like the 10dp rhythm inside a turn rather than the
 * list's 16dp gap between turns.
 */
@Composable
private fun TurnAllHeaderView(
    controller: AppController,
    palette: Palette,
    conv: ConversationState,
    turnMessages: List<Message>,
    turnKey: String,
    showExpandAll: Boolean,
    listState: LazyListState,
    listIndex: Int,
    restoreScope: CoroutineScope,
    anchorHolder: AnchorCompensationHolder,
    thoughtOpen: MutableMap<String, Boolean>,
    groupOpen: MutableMap<String, Boolean>,
    toolOpen: MutableMap<String, Boolean>,
    diffOpen: MutableMap<String, Boolean>
) {
    val expandables = remember(turnMessages) { turnExpandables(turnMessages) }
    val anyCollapsed = expandables.groupKeys.any { groupOpen[it] != true } ||
        expandables.thoughtKeys.any { thoughtOpen[it] != true } ||
        expandables.toolIds.any { toolOpen[it] != true } ||
        expandables.diffIds.any { diffOpen[it] != true }
    val anchorKey = "turn-$turnKey"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Nameplate(controller, palette, conv)
        if (showExpandAll) Row(
            modifier = Modifier
                .clickable {
                    controller.haptic()
                    // Same key-anchored compensation as single rows (A27):
                    // capture this header's visual top by its stable key,
                    // flip every target, then per-frame restore the top.
                    // No fixed delay, no predecessor-index guessing; a
                    // rapid re-tap cancels the previous job via the holder.
                    val beforeTop = captureAnchorTop(listState, anchorKey)
                    if (anyCollapsed) {
                        expandables.groupKeys.forEach { groupOpen[it] = true }
                        expandables.thoughtKeys.forEach { thoughtOpen[it] = true }
                        expandables.toolIds.forEach { toolOpen[it] = true }
                        expandables.diffIds.forEach { diffOpen[it] = true }
                    } else {
                        expandables.groupKeys.forEach { groupOpen[it] = false }
                        expandables.thoughtKeys.forEach { thoughtOpen[it] = false }
                        expandables.toolIds.forEach { toolOpen[it] = false }
                        expandables.diffIds.forEach { diffOpen[it] = false }
                    }
                    if (beforeTop != null) {
                        restoreAnchorAfterToggle(
                            restoreScope, listState, anchorKey, beforeTop, anchorHolder
                        )
                    }
                }
                .padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Icon(
                imageVector = AppIcons.ChevronRight, contentDescription = null,
                tint = palette.muted,
                modifier = Modifier
                    .size(12.dp)
                    .graphicsLayer { rotationZ = if (anyCollapsed) 90f else -90f }
            )
            Text(
                text = if (anyCollapsed) "展开全部" else "收起全部",
                fontSize = 12.sp, color = palette.muted
            )
        }
    }
}

/**
 * One run of process items as a single summary card: header with the
 * count and overall status, the merged thought line when the run had
 * thoughts, and compact filename-first rows — two preview rows until
 * expanded. Indented to the prose column like the thought line.
 */
@Composable
private fun ProcessGroupView(
    controller: AppController,
    palette: Palette,
    messages: List<Message>,
    rowKey: String,
    listState: LazyListState,
    listIndex: Int,
    restoreScope: CoroutineScope,
    anchorHolder: AnchorCompensationHolder,
    thoughtOpen: MutableMap<String, Boolean>,
    groupOpen: MutableMap<String, Boolean>,
    toolOpen: MutableMap<String, Boolean>,
    diffOpen: MutableMap<String, Boolean>,
    liveQuestionPending: Boolean = false
) {
    val actions = messages.filter { it.role == Role.Tool || it.isDiffOnlyItem() }
    val thoughts = messages.filter { it.role == Role.Thought }
    val status = processStatusLabel(messages)
    val expanded = groupOpen[rowKey] ?: false
    val allDiffs = actions.isNotEmpty() && actions.all { it.isDiffOnlyItem() }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 30.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(palette.elevated)
                .border(0.5.dp, palette.borderFloat, RoundedCornerShape(16.dp))
                .animateContentSize(chatToggleAnimSpec)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.subtle)
                    .clickable {
                        controller.haptic()
                        val beforeTop = captureAnchorTop(listState, rowKey)
                        groupOpen[rowKey] = !expanded
                        if (beforeTop != null) {
                            restoreAnchorAfterToggle(restoreScope, listState, rowKey, beforeTop, anchorHolder)
                        }
                    }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = AppIcons.Terminal, contentDescription = null,
                    tint = palette.muted, modifier = Modifier.size(16.dp)
                )
                Text(
                    text = if (allDiffs) "改动" else "操作记录",
                    fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text
                )
                Text(
                    text = "共 ${actions.size} 项",
                    fontSize = 12.sp, color = palette.muted
                )
                Spacer(modifier = Modifier.weight(1f))
                if (status != null) {
                    val statusColor = when (status) {
                        "全部完成" -> palette.success
                        "有失败" -> palette.danger
                        else -> palette.muted
                    }
                    if (status == "全部完成") {
                        Icon(
                            imageVector = AppIcons.Check, contentDescription = null,
                            tint = statusColor, modifier = Modifier.size(13.dp)
                        )
                    } else {
                        Dot(size = 7.dp, color = statusColor)
                    }
                    Text(text = status, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = statusColor)
                }
                Icon(
                    imageVector = AppIcons.ChevronRight, contentDescription = null,
                    tint = palette.muted,
                    modifier = Modifier
                        .size(13.dp)
                        .graphicsLayer { rotationZ = if (expanded) 90f else 0f }
                )
            }
            if (thoughts.isNotEmpty()) {
                Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                    ThoughtGroupView(
                        palette = palette, prefsPaw = controller.prefs.value.pawIcon,
                        messages = thoughts, indented = false,
                        listState = listState, listIndex = listIndex,
                        open = thoughtOpen.getOrPut("$rowKey-thought") { false },
                        restoreScope = restoreScope, anchorHolder = anchorHolder, anchorKey = rowKey
                    ) { thoughtOpen["$rowKey-thought"] = it }
                }
            }
            val shown = if (expanded) actions else actions.take(2)
            for ((actionIndex, message) in shown.withIndex()) {
                if (actionIndex > 0) {
                    HorizontalDivider(
                        color = palette.hairline, thickness = 0.5.dp,
                        modifier = Modifier.padding(start = 54.dp)
                    )
                }
                val tool = message.tool
                if (message.role == Role.Tool && tool != null) {
                    ToolGroupRow(
                        palette = palette, tool = tool,
                        open = toolOpen.getOrPut(chatRowKeyOf(message)) { false },
                        onAskQuestionTap = if (liveQuestionPending && isAskQuestionTool(tool)) {
                            {
                                controller.haptic()
                                controller.showToast("请在输入框上方的提问卡里作答")
                            }
                        } else {
                            null
                        }
                    ) {
                        controller.haptic()
                        val beforeTop = captureAnchorTop(listState, rowKey)
                        toolOpen[chatRowKeyOf(message)] = !(toolOpen[chatRowKeyOf(message)] ?: false)
                        if (beforeTop != null) {
                            restoreAnchorAfterToggle(restoreScope, listState, rowKey, beforeTop, anchorHolder)
                        }
                    }
                } else if (message.isDiffOnlyItem()) {
                    val diff = message.diff
                    if (diff != null) {
                        DiffGroupRow(
                            palette = palette, diff = diff,
                            open = diffOpen.getOrPut(chatRowKeyOf(message)) { false }
                        ) {
                            controller.haptic()
                            val beforeTop = captureAnchorTop(listState, rowKey)
                            diffOpen[chatRowKeyOf(message)] = !(diffOpen[chatRowKeyOf(message)] ?: false)
                            if (beforeTop != null) {
                                restoreAnchorAfterToggle(restoreScope, listState, rowKey, beforeTop, anchorHolder)
                            }
                        }
                    }
                }
            }
            if (!expanded && actions.size > 2) {
                HorizontalDivider(color = palette.hairline, thickness = 0.5.dp)
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            controller.haptic()
                            val beforeTop = captureAnchorTop(listState, rowKey)
                            groupOpen[rowKey] = true
                            if (beforeTop != null) {
                                restoreAnchorAfterToggle(restoreScope, listState, rowKey, beforeTop, anchorHolder)
                            }
                        }
                        .padding(vertical = 10.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = "展开全部 ${actions.size} 项",
                        fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = palette.accent
                    )
                }
            }
        }
    }
}

/** One compact tool line inside a process group: file name first, detail below on tap. */
@Composable
private fun ToolGroupRow(
    palette: Palette,
    tool: ToolCall,
    open: Boolean,
    onAskQuestionTap: (() -> Unit)? = null,
    onToggle: () -> Unit
) {
    val texts = toolRowText(tool)
    val dotColor = when (tool.status) {
        "completed" -> palette.success
        "failed" -> palette.danger
        else -> palette.muted
    }
    Column(modifier = Modifier.animateContentSize(chatToggleAnimSpec)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // While its question card is live below, tapping this row
                // points at the card instead of expanding a static dump
                // of the options nobody can tap (v1.4.1, fix 4.3).
                .clickable { onAskQuestionTap?.invoke() ?: onToggle() }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(palette.subtle),
                contentAlignment = Alignment.Center
            ) {
                if (texts.monoPrimary) {
                    Text(
                        text = ">_", fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace, color = palette.muted
                    )
                } else {
                    Icon(
                        imageVector = AppIcons.File, contentDescription = null,
                        tint = palette.muted, modifier = Modifier.size(15.dp)
                    )
                }
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = texts.primary,
                    fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                    maxLines = 1,
                    fontFamily = if (texts.monoPrimary) FontFamily.Monospace else FontFamily.Default,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                if (texts.secondary.isNotEmpty()) {
                    Text(
                        text = middleElide(texts.secondary),
                        fontSize = 11.5.sp, color = palette.muted,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
            if (texts.actionLabel.isNotEmpty()) {
                Text(text = texts.actionLabel, fontSize = 11.5.sp, color = palette.secondary)
            }
            Dot(size = 7.dp, color = dotColor)
        }
        if (open) {
            Column(
                modifier = Modifier
                    .heightIn(max = 240.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(start = 54.dp, end = 14.dp, bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                if (tool.command.isNotEmpty() && !texts.monoPrimary) {
                    Text(
                        text = "$ ${tool.command}", fontSize = 12.sp,
                        fontFamily = FontFamily.Monospace, color = palette.text
                    )
                }
                if (tool.path.isNotEmpty() && texts.monoPrimary) {
                    Text(text = tool.path, fontSize = 11.5.sp, color = palette.muted)
                }
                if (tool.path.isNotEmpty() && !texts.monoPrimary && tool.command.isEmpty()) {
                    Text(text = tool.path, fontSize = 11.5.sp, color = palette.muted)
                }
                if (tool.output.isNotEmpty()) {
                    Text(text = tool.output, fontSize = 12.sp, color = palette.muted)
                }
                if (tool.title.isNotEmpty() && !toolTitleEchoesCommand(tool) && texts.secondary != tool.title) {
                    Text(text = tool.title, fontSize = 11.5.sp, color = palette.muted)
                }
            }
        }
    }
}

/** One compact diff line inside a process group, with its line stats. */
@Composable
private fun DiffGroupRow(
    palette: Palette,
    diff: Diff,
    open: Boolean,
    onToggle: () -> Unit
) {
    // One computation serves both the counts and (when open) the lines (A20).
    val diffLines = remember(diff.oldText, diff.newText) { computeDiffLines(diff.oldText, diff.newText) }
    val (added, removed) = remember(diffLines) { diffLineStatsOf(diffLines) }
    val capped = remember(diff.oldText, diff.newText, diff.truncated) { diffIsCapped(diff) }
    Column(modifier = Modifier.animateContentSize(chatToggleAnimSpec)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggle() }
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .clip(RoundedCornerShape(9.dp))
                    .background(palette.subtle),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = AppIcons.File, contentDescription = null,
                    tint = palette.muted, modifier = Modifier.size(15.dp)
                )
            }
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = fileNameOf(diff.path).ifEmpty { diff.path },
                    fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                    maxLines = 1,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                val dir = parentDirOf(diff.path)
                if (dir.isNotEmpty()) {
                    Text(
                        text = middleElide(dir), fontSize = 11.5.sp, color = palette.muted,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                    )
                }
            }
            if (capped) {
                Text(text = "预览", fontSize = 11.sp, color = palette.muted)
            }
            Text(text = "+$added", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.success)
            Text(text = "-$removed", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.danger)
        }
        if (open) {
            Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)) {
                DiffLinesView(palette, diff, diffLines)
            }
        }
    }
}

/**
 * A user message's pictures, right-aligned above its text bubble: one
 * large frame (at most 220x180dp), or a compact two-column grid of 108dp
 * squares for several. Server pictures stream as signed 360px thumbnails
 * through Coil's cache; a phone-local content:// preview (the optimistic
 * echo of a just-picked image) loads straight from that URI. A tap opens
 * the shared original-size lightbox.
 */
@Composable
private fun UserMessageImages(
    controller: AppController,
    palette: Palette,
    source: Source,
    cid: String,
    images: List<String>,
    onOpenImage: (String) -> Unit
) {
    val refs = images.filter { it.isNotBlank() }
    if (refs.isEmpty()) return
    if (refs.size == 1) {
        UserImageCell(
            controller, source, cid, refs[0], palette,
            Modifier.size(width = 220.dp, height = 180.dp), onOpenImage
        )
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            for (rowRefs in refs.chunked(2)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (ref in rowRefs) {
                        UserImageCell(
                            controller, source, cid, ref, palette,
                            Modifier.size(108.dp), onOpenImage
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun UserImageCell(
    controller: AppController,
    source: Source,
    cid: String,
    ref: String,
    palette: Palette,
    modifier: Modifier,
    onOpenImage: (String) -> Unit
) {
    val shape = RoundedCornerShape(14.dp)
    val routeKey by controller.flags.collectAsStateWithLifecycle()
    val model: Any? = if (userImageIsLocal(ref)) {
        ref
    } else {
        remember(source, cid, ref, routeKey.activeRouteLabel, controller.api.routeEpoch) {
            controller.api.artifactUrl(source, cid, ref, 360)
        }
    }
    if (model == null) {
        // No route has been picked yet: hold the frame's shape so the
        // bubble does not jump when the signed URL lands.
        Box(
            modifier = modifier
                .clip(shape)
                .background(palette.subtle)
                .border(0.5.dp, palette.borderFloat, shape)
        )
        return
    }
    val context = LocalContext.current
    val request = remember(model) {
        ImageRequest.Builder(context)
            .data(model)
            .size(360)
            .crossfade(false)
            .build()
    }
    AsyncImage(
        model = request,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        modifier = modifier
            .clip(shape)
            .background(palette.subtle)
            .border(0.5.dp, palette.borderFloat, shape)
            .clickable {
                controller.haptic()
                onOpenImage(ref)
            }
    )
}

/**
 * One assistant prose block in the turn's text column. The turn's nameplate
 * lives in the TurnHeaderRow above it, so this never draws one.
 */
@Composable
private fun AssistantBlock(
    palette: Palette,
    id: String,
    text: String,
    streaming: Boolean,
    onCopyCode: (String) -> Unit,
    onLongPress: (Message) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .combinedClickable(onClick = {}, onLongClick = {
                if (!streaming) onLongPress(Message(id = id, role = Role.Assistant, text = text))
            }),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Prose aligns under the name, past the avatar column.
        Box(modifier = Modifier.padding(start = 30.dp)) {
            MarkdownText(id = id, text = text, palette = palette, onCopyCode = onCopyCode, streaming = streaming)
        }
    }
}

@Composable
private fun Nameplate(controller: AppController, palette: Palette, conv: ConversationState) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AvatarView(palette = palette, aiName = prefs.name(), avatarPath = prefs.effectiveChatAvatarPath(), size = 22.dp)
        Text(
            text = prefs.name(),
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.secondary
        )
    }
}

/**
 * The live reply, laid out exactly like the rows it becomes once it lands:
 * nameplate on top, the thought line under it, the prose at the bottom —
 * all three in the same 30dp column. When this turn's tools already landed
 * as history rows the header above owns the nameplate ([turnAlreadyHasHeader]),
 * so no second avatar is drawn here and the switch to the finished state
 * does not shift a single line.
 */
@Composable
private fun StreamingBlock(
    controller: AppController,
    palette: Palette,
    conv: ConversationState,
    stream: Streaming,
    turnAlreadyHasHeader: Boolean,
    thoughtOpen: MutableMap<String, Boolean>,
    onCopyCode: (String) -> Unit,
    onLongPress: (Message) -> Unit
) {
    // 16dp — the LazyColumn's own item gap — so the live block keeps the
    // landed rows' rhythm and the switch to them moves nothing.
    Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
        if (!turnAlreadyHasHeader) {
            if (stream.text.isEmpty() && stream.thought.isEmpty()) {
                // Nothing produced yet: the avatar + spinner row.
                ThinkingRow(controller, palette)
            } else {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Nameplate(controller, palette, conv)
                    // Still thinking while only the thought line streams.
                    if (stream.text.isEmpty()) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(13.dp),
                            strokeWidth = 2.dp,
                            color = palette.muted
                        )
                    }
                }
            }
        } else if (stream.text.isEmpty() && stream.thought.isEmpty()) {
            // The header above is already the nameplate; keep a bare
            // indented spinner so the turn does not look finished.
            IndentedSpinner(palette)
        }
        // The live thought line always sits UNDER the nameplate row, in the
        // landed rows' own 30dp column and the landed rows' own shape.
        if (stream.thought.isNotEmpty()) {
            Column(modifier = Modifier.padding(start = 30.dp)) {
                ThoughtGroupContent(
                    palette = palette,
                    prefsPaw = controller.prefs.value.pawIcon,
                    segments = listOf(stream.thought),
                    open = thoughtOpen["stream-thought"] == true
                ) { thoughtOpen["stream-thought"] = thoughtOpen["stream-thought"] != true }
            }
        }
        // Prose in the same column, never a second nameplate.
        if (stream.text.isNotEmpty()) {
            AssistantBlock(palette, stream.id, stream.text, streaming = true, onCopyCode, onLongPress)
        }
    }
}

@Composable
private fun ThinkingRow(controller: AppController, palette: Palette) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(16.dp),
            strokeWidth = 2.dp,
            color = palette.muted
        )
        // The waiting row is the one place the companion wears its
        // thinking frame; every ordinary nameplate keeps the idle art.
        AvatarView(
            palette = palette, aiName = prefs.name(), avatarPath = prefs.effectiveChatAvatarPath(),
            size = 22.dp, thinking = true
        )
        Text(text = "正在思考…", fontSize = 13.sp, color = palette.muted)
    }
}

/**
 * The "waiting for the first event" row of the live turn. When this turn's
 * tools already landed as history rows, the turn header above is already
 * the nameplate — a second avatar would just duplicate it, so only a bare
 * indented spinner is drawn.
 */
@Composable
private fun ThinkingBlock(controller: AppController, palette: Palette, turnAlreadyHasHeader: Boolean) {
    if (turnAlreadyHasHeader) {
        IndentedSpinner(palette)
    } else {
        ThinkingRow(controller, palette)
    }
}

/** A quiet progress dot in the 30dp text column. */
@Composable
private fun IndentedSpinner(palette: Palette) {
    Box(modifier = Modifier.padding(start = 30.dp)) {
        CircularProgressIndicator(
            modifier = Modifier.size(14.dp),
            strokeWidth = 2.dp,
            color = palette.muted
        )
    }
}

@Composable
private fun ThoughtStrip(
    palette: Palette,
    prefsPaw: Boolean,
    id: String,
    text: String,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit
) {
    if (text.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(palette.subtle)
                .clickable { onOpenChange(!open) }
                .padding(horizontal = 10.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (prefsPaw) {
                Icon(
                    imageVector = AppIcons.Paw, contentDescription = null,
                    tint = palette.muted, modifier = Modifier.size(14.dp)
                )
            }
            Text(text = "思考过程", fontSize = 12.5.sp, color = palette.muted)
            Text(text = "· ${text.length} 字", fontSize = 12.sp, color = palette.muted)
        }
        if (open) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.codeBlock)
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(text = text, fontSize = 13.sp, color = palette.muted)
            }
        }
    }
}

/**
 * A lone tool message outside any group run: the same compact
 * filename-first row the group card shows, without the card chrome.
 */
@Composable
private fun ToolCard(
    palette: Palette, id: String, tool: ToolCall, open: Boolean,
    onAskQuestionTap: (() -> Unit)? = null,
    onOpenChange: (Boolean) -> Unit
) {
    ToolGroupRow(
        palette = palette, tool = tool, open = open,
        onAskQuestionTap = onAskQuestionTap
    ) { onOpenChange(!open) }
}

/** Whether this tool row is an ask_question the phone is answering below. */
private fun isAskQuestionTool(tool: ToolCall): Boolean =
    tool.title.contains("ask_question", ignoreCase = true) ||
        tool.kind.equals("ask_question", ignoreCase = true)

/** A standalone diff as a one-line summary card (file name + line stats), expandable to the lines. */
@Composable
private fun DiffCard(palette: Palette, id: String, diff: Diff, open: Boolean, onOpenChange: (Boolean) -> Unit) {
    val diffLines = remember(diff.oldText, diff.newText) { computeDiffLines(diff.oldText, diff.newText) }
    val (added, removed) = remember(diffLines) { diffLineStatsOf(diffLines) }
    val capped = remember(diff.oldText, diff.newText, diff.truncated) { diffIsCapped(diff) }
    val fileName = fileNameOf(diff.path).ifEmpty { diff.path }
    val label = "改动 · $fileName" + if (capped) "（预览前 $DIFF_PREVIEW_LINES 行）" else ""
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 30.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(palette.elevated)
                .border(0.5.dp, palette.borderFloat, RoundedCornerShape(16.dp))
                .animateContentSize(chatToggleAnimSpec)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(palette.subtle)
                    .clickable { onOpenChange(!open) }
                    .padding(horizontal = 14.dp, vertical = 11.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = AppIcons.File, contentDescription = null,
                    tint = palette.muted, modifier = Modifier.size(15.dp)
                )
                Text(
                    text = label, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold,
                    color = palette.text, maxLines = 1,
                    modifier = Modifier.weight(1f),
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis
                )
                Text(text = "+$added", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.success)
                Text(text = "-$removed", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.danger)
                Icon(
                    imageVector = AppIcons.ChevronRight, contentDescription = null,
                    tint = palette.muted,
                    modifier = Modifier
                        .size(13.dp)
                        .graphicsLayer { rotationZ = if (open) 90f else 0f }
                )
            }
            if (open) {
                Box(modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
                    DiffLinesView(palette, diff, diffLines)
                }
            }
        }
    }
}

/** The scrollable added/removed/context lines of one diff. */
@Composable
private fun DiffLinesView(palette: Palette, diff: Diff, precomputed: List<DiffLine>? = null) {
    val lines = precomputed
        ?: remember(diff.oldText, diff.newText) { computeDiffLines(diff.oldText, diff.newText) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(max = 220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.codeBlock)
            .verticalScroll(rememberScrollState())
            .padding(vertical = 6.dp)
    ) {
        val shown = lines.take(160)
        for (line in shown) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        when (line.kind) {
                            DiffLineKind.Added -> palette.success.copy(alpha = 0.12f)
                            DiffLineKind.Removed -> palette.danger.copy(alpha = 0.12f)
                            DiffLineKind.Context -> Color.Transparent
                        }
                    )
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 10.dp, vertical = 2.dp)
            ) {
                Text(
                    text = when (line.kind) {
                        DiffLineKind.Added -> "+"
                        DiffLineKind.Removed -> "-"
                        DiffLineKind.Context -> " "
                    },
                    fontSize = 11.5.sp, fontFamily = FontFamily.Monospace,
                    color = palette.muted,
                    modifier = Modifier.width(14.dp)
                )
                Text(
                    text = line.text,
                    fontSize = 11.5.sp, fontFamily = FontFamily.Monospace,
                    color = palette.text
                )
            }
        }
        if (lines.size > shown.size) {
            Text(
                text = "…其余 ${lines.size - shown.size} 行",
                fontSize = 11.sp, color = palette.muted,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
            )
        }
    }
}

enum class DiffLineKind { Added, Removed, Context }

data class DiffLine(val kind: DiffLineKind, val text: String)

/** Line-based LCS diff, capped work for the sizes a bridge preview carries. */
/** Preview cap for diff line math (A20): both the DP and the counts. */
const val DIFF_PREVIEW_LINES = 400

/** True when either side exceeds the preview cap (counts are partial). */
fun diffIsCapped(diff: Diff): Boolean =
    diff.oldText.count { it == '\n' } + 1 > DIFF_PREVIEW_LINES ||
        diff.newText.count { it == '\n' } + 1 > DIFF_PREVIEW_LINES ||
        diff.truncated

fun computeDiffLines(oldText: String, newText: String): List<DiffLine> {
    // Cap BEFORE the empty-side fast paths too (A20): an all-additions
    // huge file otherwise allocates and counts unbounded lines.
    val oldLines = if (oldText.isEmpty()) emptyList() else oldText.split("\n").take(DIFF_PREVIEW_LINES)
    val newLines = if (newText.isEmpty()) emptyList() else newText.split("\n").take(DIFF_PREVIEW_LINES)
    if (oldLines.isEmpty()) return newLines.map { DiffLine(DiffLineKind.Added, it) }
    if (newLines.isEmpty()) return oldLines.map { DiffLine(DiffLineKind.Removed, it) }
    // Cap the DP table; previews arrive already truncated by the bridge.
    val cappedOld = oldLines
    val cappedNew = newLines
    val n = cappedOld.size
    val m = cappedNew.size
    val dp = Array(n + 1) { IntArray(m + 1) }
    for (i in n - 1 downTo 0) {
        for (j in m - 1 downTo 0) {
            dp[i][j] = if (cappedOld[i] == cappedNew[j]) {
                dp[i + 1][j + 1] + 1
            } else {
                maxOf(dp[i + 1][j], dp[i][j + 1])
            }
        }
    }
    val out = mutableListOf<DiffLine>()
    var i = 0
    var j = 0
    while (i < n && j < m) {
        when {
            cappedOld[i] == cappedNew[j] -> {
                out += DiffLine(DiffLineKind.Context, cappedOld[i]); i++; j++
            }
            dp[i + 1][j] >= dp[i][j + 1] -> {
                out += DiffLine(DiffLineKind.Removed, cappedOld[i]); i++
            }
            else -> {
                out += DiffLine(DiffLineKind.Added, cappedNew[j]); j++
            }
        }
    }
    while (i < n) { out += DiffLine(DiffLineKind.Removed, cappedOld[i]); i++ }
    while (j < m) { out += DiffLine(DiffLineKind.Added, cappedNew[j]); j++ }
    return out
}

// ---------------------------------------------------------------------------
// Pending cards (approval / question) above the island
// ---------------------------------------------------------------------------

/**
 * The card's height budget (v1.3.0, 10.5.4): 42% of the screen it sits on,
 * clamped so a short script card is never needlessly tall and a 500-line one
 * never eats the composer. A pure function so the clamp is testable.
 */
internal fun pendingCardMaxHeightDp(screenHeightDp: Int): Int {
    val raw = (screenHeightDp * 0.42f).toInt()
    return raw.coerceIn(220, 380)
}

/**
 * One waiting approval or question, in three sections (10.5.4):
 *  1. a fixed header — dot, tool name, source, how many are still queued;
 *  2. a scrollable middle — title, command, paths, question and options;
 *  3. a pinned action row — 允许 / 拒绝 / 提交, always on screen.
 * Before this, a long script pushed the buttons off the display and the
 * card became unanswerable.
 */
@Composable
private fun PendingCardView(
    controller: AppController,
    source: Source,
    cid: String,
    card: PendingCard,
    waiting: Int,
    palette: Palette,
    onCopy: (String) -> Unit = {}
) {
    val screenHeightDp = androidx.compose.ui.platform.LocalConfiguration.current.screenHeightDp
    val maxHeight = pendingCardMaxHeightDp(screenHeightDp).dp
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 14.dp, vertical = 6.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = palette.elevated,
            shadowElevation = 4.dp,
            border = androidx.compose.foundation.BorderStroke(0.5.dp, palette.borderFloat)
        ) {
            // Bounded max height, then padding: the whole card (chrome
            // included) never exceeds the budget.
            Column(
                modifier = Modifier
                    .heightIn(max = maxHeight)
                    .padding(horizontal = 16.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                val submitting = controller.store.pendingSubmitting(card.id)
                when (card) {
                    is PendingCard.PermissionCard -> PermissionCardBody(
                        controller, source, cid, card.req, waiting, palette, submitting, onCopy
                    )
                    is PendingCard.QuestionCard -> QuestionCardBody(
                        controller, source, cid, card.q, waiting, palette, submitting
                    )
                }
            }
        }
    }
}

/** Section 1: never scrolls away — what is being asked, and by whom. */
@Composable
private fun PendingCardHeader(
    label: String,
    toolName: String,
    source: Source,
    waiting: Int,
    palette: Palette
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Dot(size = 7.dp, color = palette.warning)
        Text(
            text = label,
            fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.text
        )
        if (toolName.isNotEmpty()) {
            Text(
                text = "· $toolName",
                fontSize = 13.sp, color = palette.text, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
        }
        Spacer(modifier = Modifier.weight(1f))
        Text(
            text = "桌面端",
            fontSize = 12.sp, color = palette.muted
        )
        if (waiting > 1) {
            Text(text = "还有 ${waiting - 1} 个", fontSize = 12.sp, color = palette.muted)
        }
    }
}

/** A [androidx.compose.foundation.layout.ColumnScope] body: the middle
 *  section is a weighted child of the card's own Column. */
@Composable
private fun ColumnScope.PermissionCardBody(
    controller: AppController,
    source: Source,
    cid: String,
    req: com.example.agyandroid.compose.data.PermissionRequest,
    waiting: Int,
    palette: Palette,
    submitting: Boolean = false,
    onCopy: (String) -> Unit = {}
) {
    PendingCardHeader(
        label = if (submitting) "提交中…" else "待审批",
        toolName = req.toolName.ifEmpty { "工具" },
        source = source,
        waiting = waiting,
        palette = palette
    )
    // Section 2: every stretchable part scrolls on its own, inside the
    // card's height budget, and takes no room it does not need.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f, fill = false)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (req.title.isNotEmpty()) {
            Text(text = req.title, fontSize = 13.sp, color = palette.text)
        }
        if (req.command.isNotEmpty()) {
            val cmd = if (req.command.trim().startsWith("$")) req.command else "$ ${req.command}"
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.codeBlock)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 11.dp, end = 3.dp, top = 3.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "命令",
                        fontSize = 11.sp, color = palette.muted,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(
                        onClick = { onCopy(req.command) },
                        modifier = Modifier.width(28.dp).height(28.dp)
                    ) {
                        Icon(
                            imageVector = AppIcons.Copy,
                            contentDescription = "复制命令",
                            tint = palette.muted,
                            modifier = Modifier.width(14.dp).height(14.dp)
                        )
                    }
                }
                // Its own bounded scroller in both directions: a 500-line
                // script neither blows the card up nor loses a line, and a
                // 200-column command slides instead of wrapping into soup.
                Text(
                    text = cmd,
                    fontSize = 12.5.sp,
                    color = palette.text,
                    fontFamily = FontFamily.Monospace,
                    softWrap = false,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 160.dp)
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .padding(start = 11.dp, end = 11.dp, bottom = 9.dp)
                )
            }
        }
        if (req.paths.isNotEmpty()) {
            // No maxLines here any more: the paths scroll with the middle.
            Text(
                text = req.paths.joinToString("\n"),
                fontSize = 12.sp, color = palette.muted
            )
        }
    }
    // Section 3: pinned. Always reachable, whatever the middle holds.
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        for (opt in req.options) {
            val allow = isAllowKind(opt)
            PillButton(
                label = opt.name.ifEmpty { opt.optionId },
                height = 38.dp,
                bg = if (allow) palette.accent else palette.subtle,
                fg = if (allow) palette.accentFG else palette.text,
                modifier = Modifier.weight(1f),
                enabled = !submitting
            ) {
                controller.haptic()
                controller.replyPermission(source, cid, req, opt)
            }
        }
    }
}

private fun isAllowKind(option: PermissionOption): Boolean {
    val kind = option.kind.lowercase()
    if (kind.contains("reject") || kind.contains("deny")) return false
    if (kind.contains("allow") || kind.contains("accept")) return true
    val name = option.name.lowercase()
    return name.contains("允许") || name.contains("allow")
}

@Composable
private fun ColumnScope.QuestionCardBody(
    controller: AppController,
    source: Source,
    cid: String,
    question: Question,
    waiting: Int,
    palette: Palette,
    submitting: Boolean = false
) {
    PendingCardHeader(
        label = if (submitting) "提交中…" else "待回答",
        toolName = question.header,
        source = source,
        waiting = waiting,
        palette = palette
    )
    // Every question of the ask (v1.4.1): one item on older frames, the
    // full list on multi-question asks. Picks are keyed per question so
    // two questions offering the same label never share state.
    val items = question.itemsOrSingle()
    val picks = remember(question.id) { mutableStateMapOf<String, Boolean>() }
    val customs = remember(question.id) { mutableStateMapOf<String, String>() }
    fun valuesFor(item: QuestionItem): List<String> {
        val picked = item.options
            .filter { picks["${item.id}:${it.optionId}"] == true }
            .map { it.optionId }
        val custom = customs[item.id]?.trim().orEmpty()
        return if (custom.isNotEmpty()) picked + custom else picked
    }
    fun submitAll() {
        val itemAnswers = items.associate { it.id to valuesFor(it) }
        controller.haptic()
        controller.replyQuestion(
            source, cid, question,
            itemAnswers[items.first().id].orEmpty(),
            itemAnswers
        )
    }
    // One single-select question keeps the tap-to-answer feel; anything
    // else (a multi-select, or several questions) collects first and
    // submits from the pinned row once every question has an answer.
    val immediate = items.size == 1 && !items[0].multiSelect
    // Section 2: the questions scroll together inside the card budget.
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .weight(1f, fill = false)
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        items.forEachIndexed { index, item ->
            if (items.size > 1) {
                Text(
                    text = "第 ${index + 1} 题（共 ${items.size} 题）",
                    fontSize = 12.sp, color = palette.muted
                )
            }
            QuestionItemBody(
                controller = controller,
                item = item,
                palette = palette,
                picks = picks,
                customs = customs,
                submitting = submitting,
                onImmediate = if (immediate) { values ->
                    controller.haptic()
                    controller.replyQuestion(
                        source, cid, question, values,
                        mapOf(item.id to values)
                    )
                } else {
                    null
                }
            )
        }
    }
    // Section 3: pinned submit for collected answers.
    if (!immediate) {
        val allAnswered = items.all { valuesFor(it).isNotEmpty() }
        PillButton(
            label = if (submitting) "提交中…" else "提交", height = 44.dp,
            bg = palette.accent, fg = palette.accentFG,
            modifier = Modifier.fillMaxWidth(), enabled = allAnswered && !submitting
        ) {
            if (allAnswered) submitAll()
        }
    }
}

/**
 * One question of a card: its text, its options, and (when the bridge
 * offers the desktop's "Other" row) a custom-answer field. In immediate
 * mode (single question, single select) an option tap submits at once
 * and the custom field carries its own submit button; otherwise options
 * are picked in place and the card's pinned row submits everything.
 */
@Composable
private fun QuestionItemBody(
    controller: AppController,
    item: QuestionItem,
    palette: Palette,
    picks: MutableMap<String, Boolean>,
    customs: MutableMap<String, String>,
    submitting: Boolean,
    onImmediate: ((List<String>) -> Unit)?
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(text = item.question, fontSize = 15.sp, color = palette.text)
        if (onImmediate != null) {
            for (opt in item.options) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    PillButton(
                        label = opt.label.ifEmpty { opt.optionId },
                        height = 44.dp, bg = palette.subtle, fg = palette.text,
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !submitting
                    ) {
                        onImmediate(listOf(opt.optionId))
                    }
                    if (opt.description.isNotEmpty()) {
                        Text(
                            text = opt.description,
                            fontSize = 12.sp, color = palette.muted,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    }
                }
            }
        } else {
            for (opt in item.options) {
                val key = "${item.id}:${opt.optionId}"
                val checked = picks[key] == true
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !submitting) {
                            if (item.multiSelect) {
                                picks[key] = !checked
                            } else {
                                for (other in item.options) {
                                    picks["${item.id}:${other.optionId}"] = false
                                }
                                picks[key] = true
                                customs.remove(item.id)
                            }
                            controller.haptic()
                        }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (item.multiSelect) {
                        Checkbox(
                            checked = checked,
                            onCheckedChange = { picks[key] = it },
                            enabled = !submitting,
                            colors = CheckboxDefaults.colors(
                                checkedColor = palette.accent,
                                uncheckedColor = palette.muted,
                                checkmarkColor = palette.accentFG
                            )
                        )
                    } else {
                        RadioButton(
                            selected = checked,
                            onClick = {
                                for (other in item.options) {
                                    picks["${item.id}:${other.optionId}"] = false
                                }
                                picks[key] = true
                                customs.remove(item.id)
                                controller.haptic()
                            },
                            enabled = !submitting,
                            colors = androidx.compose.material3.RadioButtonDefaults.colors(
                                selectedColor = palette.accent,
                                unselectedColor = palette.muted
                            )
                        )
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = opt.label.ifEmpty { opt.optionId },
                            fontSize = 14.5.sp, color = palette.text
                        )
                        if (opt.description.isNotEmpty()) {
                            Text(
                                text = opt.description,
                                fontSize = 12.sp, color = palette.muted
                            )
                        }
                    }
                }
            }
        }
        if (item.allowCustom) {
            QuestionCustomRow(
                value = customs[item.id].orEmpty(),
                onValueChange = { next ->
                    customs[item.id] = next
                    if (!item.multiSelect && next.isNotBlank()) {
                        for (other in item.options) {
                            picks["${item.id}:${other.optionId}"] = false
                        }
                    }
                },
                palette = palette,
                submitting = submitting,
                onSubmit = onImmediate?.let { submit ->
                    { submit(listOf(customs[item.id].orEmpty().trim())) }
                }
            )
        }
    }
}

/**
 * The free-form answer field. In collected mode its text simply counts
 * as the question's answer; in immediate mode it gets a submit button
 * (the tap-to-answer options above have no pinned row to ride on).
 */
@Composable
private fun QuestionCustomRow(
    value: String,
    onValueChange: (String) -> Unit,
    palette: Palette,
    submitting: Boolean,
    onSubmit: (() -> Unit)?
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            enabled = !submitting,
            singleLine = true,
            textStyle = TextStyle(fontSize = 14.sp, color = palette.text),
            cursorBrush = SolidColor(palette.accent),
            modifier = Modifier
                .weight(1f)
                .clip(RoundedCornerShape(10.dp))
                .background(palette.subtle)
                .padding(horizontal = 10.dp, vertical = 9.dp),
            decorationBox = { inner ->
                if (value.isEmpty()) {
                    Text(text = "自定义回答（可选）", fontSize = 14.sp, color = palette.muted)
                }
                inner()
            }
        )
        if (onSubmit != null) {
            PillButton(
                label = "提交自定义",
                height = 38.dp, bg = palette.accent, fg = palette.accentFG,
                enabled = value.isNotBlank() && !submitting
            ) {
                onSubmit()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ConfigSheet(
    title: String,
    palette: Palette,
    options: List<Pair<String, Boolean>>,
    onDismiss: () -> Unit,
    onPick: (Int) -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = title, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            if (options.isEmpty()) {
                Text(text = "宿主机还没报上可用的模型。", fontSize = 13.sp, color = palette.muted)
            }
            options.forEachIndexed { index, (label, selected) ->
                ChoiceRow(label, selected, palette) { onPick(index) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MessageActionSheet(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    message: Message,
    aiName: String,
    onDismiss: () -> Unit,
    onCopy: (String) -> Unit,
    onExport: (String) -> Unit,
    onReedit: () -> Unit,
    onQuote: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val code = remember(message.text) { lastCodeBlock(message.text) }
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            // v1.5.0 F7 grew this sheet to six rows; scroll so a short
            // screen never clips the last action.
            modifier = Modifier
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(text = "消息操作", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            for (label in listOf("复制纯文本", "生成长图", "多选导出")) {
                PillButton(label = label, height = 46.dp, bg = palette.subtle, fg = palette.text, modifier = Modifier.fillMaxWidth()) {
                    when (label) {
                        "复制纯文本" -> { onCopy(cleanText(message.text)); onDismiss() }
                        "生成长图" -> onExport("image")
                        else -> onExport("pick")
                    }
                }
            }
            PillButton(label = "复制全文", height = 48.dp, bg = palette.subtle, fg = palette.text, modifier = Modifier.fillMaxWidth()) {
                onCopy(message.text)
                onDismiss()
            }
            if (code.isNotEmpty()) {
                PillButton(label = "复制最后一段代码", height = 48.dp, bg = palette.subtle, fg = palette.text, modifier = Modifier.fillMaxWidth()) {
                    onCopy(code)
                    onDismiss()
                }
            }
            // v1.5.0 F7: quoting works for both sides — quoting your own
            // message is how you re-ask with more context.
            if (message.text.isNotBlank()) {
                PillButton(label = "引用回复", height = 48.dp, bg = palette.subtle, fg = palette.text, modifier = Modifier.fillMaxWidth()) {
                    onQuote()
                }
                PillButton(label = "分享文本", height = 48.dp, bg = palette.subtle, fg = palette.text, modifier = Modifier.fillMaxWidth()) {
                    controller.shareMessageText(message.text)
                    onDismiss()
                }
                PillButton(label = "导出为 .md 文件", height = 48.dp, bg = palette.subtle, fg = palette.text, modifier = Modifier.fillMaxWidth()) {
                    controller.exportMessageMarkdown(
                        message.text,
                        QuoteExport.roleLabel(message.role, aiName)
                    )
                    onDismiss()
                }
            }
            if (message.role == Role.User) {
                PillButton(label = "重新编辑发送", height = 48.dp, bg = palette.accent, fg = palette.accentFG, modifier = Modifier.fillMaxWidth()) {
                    controller.haptic()
                    onReedit()
                }
            }
        }
    }
}
