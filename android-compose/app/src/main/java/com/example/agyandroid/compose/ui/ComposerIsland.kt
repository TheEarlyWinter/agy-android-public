package com.example.agyandroid.compose.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.compose.material3.ModalBottomSheet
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.changedToDownIgnoreConsumed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.AttachmentKind
import com.example.agyandroid.compose.data.AttachmentRules
import com.example.agyandroid.compose.data.ConnState
import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.ConversationState
import com.example.agyandroid.compose.data.Diff
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.PendingCard
import com.example.agyandroid.compose.data.PermissionOption
import com.example.agyandroid.compose.data.Question
import com.example.agyandroid.compose.data.QuestionOption
import com.example.agyandroid.compose.data.QuickPhrase
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.SessionConfigRequest
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.Streaming
import com.example.agyandroid.compose.data.ToolCall
import com.example.agyandroid.compose.data.attachmentKindOf
import com.example.agyandroid.compose.data.convKey
import com.example.agyandroid.compose.data.filterQuickPhrases
import com.example.agyandroid.compose.data.formatAttachmentBytes
import com.example.agyandroid.compose.data.isCodeAttachmentName
import com.example.agyandroid.compose.data.phraseDraftAfterPick
import com.example.agyandroid.compose.data.quickPhraseLabel
import com.example.agyandroid.compose.data.quickPhrasePreview
import com.example.agyandroid.compose.data.sessionTitle
import java.io.File
import kotlinx.coroutines.CoroutineScope
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import kotlinx.coroutines.launch

/**
 * The composer island: text field, slash menu, model/thought capsules,
 * context ring and the send circle. Split out of
 * ChatScreen.kt in v1.2.0 so the input deck can be tuned (and its
 * fixed-width right-hand controls protected) without scrolling a
 * 3000-line screen file. Business logic is unchanged.
 */

// ---------------------------------------------------------------------------
// Composer island
// ---------------------------------------------------------------------------

private data class SlashCommand(val name: String, val desc: String, val icon: androidx.compose.ui.graphics.vector.ImageVector)

private val slashCommands = listOf(
    SlashCommand("/compact", "压缩上下文", AppIcons.Shrink),
    SlashCommand("/plan", "先出计划", AppIcons.Compose),
    SlashCommand("/boost", "深度思考", AppIcons.ConsoleBolt),
    SlashCommand("/grill-me", "交互式对齐需求", AppIcons.Brain)
)

internal enum class SlashPanelMode { Closed, Slash, Menu }

internal enum class SlashTouchAction {
    Ignore,
    DismissPassThrough,
    DismissAndConsume
}

/**
 * Pure state machine for the composer's overflow / "/" floating panel.
 *
 * Replaces two loose booleans (`slashOpen` / `slashMenu`) that locked the
 * overflow menu open until an item inside it was tapped. Tracks explicit
 * dismissal of a "/" draft so typing a path like `/sdcard/a.txt` after
 * dismissing does not pop the panel back open on every keystroke.
 */
internal data class SlashPanelState(
    val mode: SlashPanelMode = SlashPanelMode.Closed,
    val slashDismissed: Boolean = false
) {
    val isOpen: Boolean get() = mode != SlashPanelMode.Closed
    val fromMenu: Boolean get() = mode == SlashPanelMode.Menu

    fun toggleMenu(): SlashPanelState = when (mode) {
        SlashPanelMode.Menu -> copy(mode = SlashPanelMode.Closed)
        SlashPanelMode.Closed, SlashPanelMode.Slash -> copy(mode = SlashPanelMode.Menu)
    }

    fun dismiss(draft: String): SlashPanelState = when (mode) {
        SlashPanelMode.Closed -> this
        SlashPanelMode.Slash -> SlashPanelState(
            mode = SlashPanelMode.Closed,
            slashDismissed = isSlashTokenDraft(draft)
        )
        SlashPanelMode.Menu -> copy(mode = SlashPanelMode.Closed)
    }

    fun closeForAction(): SlashPanelState =
        if (mode == SlashPanelMode.Closed) this else copy(mode = SlashPanelMode.Closed)

    fun onDraftChanged(draft: String): SlashPanelState {
        if (isSlashTokenDraft(draft)) {
            return when (mode) {
                SlashPanelMode.Slash -> this
                SlashPanelMode.Menu -> SlashPanelState(
                    mode = SlashPanelMode.Slash,
                    slashDismissed = false
                )
                SlashPanelMode.Closed -> if (slashDismissed) {
                    this
                } else {
                    SlashPanelState(mode = SlashPanelMode.Slash, slashDismissed = false)
                }
            }
        }
        return SlashPanelState(mode = SlashPanelMode.Closed, slashDismissed = false)
    }
}

internal fun isSlashTokenDraft(draft: String): Boolean =
    draft.startsWith("/") && !draft.contains(" ")

/**
 * Classifies a pointer-down at [positionInRoot] while [SlashPopup] is open.
 *
 * - Inside the popup card: ignore so scrolling and item clicks work normally.
 * - Inside the `...` button: ignore so its own click toggles [SlashPanelMode.Menu]
 *   without a dismiss-then-reopen race (and long-press still opens phrases).
 * - Inside the rest of the composer pill: dismiss without consuming in `Menu`
 *   mode (so tapping the text field or another tool button works on the first
 *   tap), and ignore in `Slash` mode (so cursor moves keep the filter open).
 * - Anywhere else on screen: dismiss and consume the gesture so underlying
 *   messages, links, or controls do not fire through the dismiss tap.
 */
internal fun classifySlashTouch(
    positionInRoot: Offset,
    popupBounds: Rect,
    composerBounds: Rect,
    dotsBounds: Rect,
    mode: SlashPanelMode
): SlashTouchAction {
    if (mode == SlashPanelMode.Closed) return SlashTouchAction.Ignore
    if (!popupBounds.isEmpty && popupBounds.contains(positionInRoot)) {
        return SlashTouchAction.Ignore
    }
    if (!dotsBounds.isEmpty && dotsBounds.contains(positionInRoot)) {
        return SlashTouchAction.Ignore
    }
    if (!composerBounds.isEmpty && composerBounds.contains(positionInRoot)) {
        return if (mode == SlashPanelMode.Menu) {
            SlashTouchAction.DismissPassThrough
        } else {
            SlashTouchAction.Ignore
        }
    }
    return SlashTouchAction.DismissAndConsume
}

/**
 * Mutable, non-recomposition holder for root-space bounds checked on pointer
 * down. Keeping layout bounds out of Compose state avoids extra recompositions
 * during 90 Hz scrolling and keeps `ChatScreen` free of extra inline-class
 * wide constants.
 */
internal class SlashBoundsHolder {
    var hostOrigin: Offset = Offset.Zero
    var popupBounds: Rect = Rect.Zero
    var composerBounds: Rect = Rect.Zero
    var dotsBounds: Rect = Rect.Zero
}

/**
 * Lightweight callback slot so an ancestor outside `ChatScreen` (e.g.
 * `HomeHeader`) can dismiss an open `SlashPopup` on touch without triggering
 * parent recompositions.
 */
class SlashDismissSignal {
    internal var onDismiss: (() -> Unit)? = null
    fun dismiss() {
        onDismiss?.invoke()
    }
}

@Composable
internal fun SlashPanelHostEffects(
    panel: SlashPanelState,
    draft: String,
    dismissSignal: SlashDismissSignal?,
    bounds: SlashBoundsHolder,
    onPanelChange: (SlashPanelState) -> Unit
) {
    val currentPanel by rememberUpdatedState(panel)
    val currentDraft by rememberUpdatedState(draft)
    val currentOnChange by rememberUpdatedState(onPanelChange)

    LaunchedEffect(panel.isOpen) {
        if (!panel.isOpen) bounds.popupBounds = Rect.Zero
    }
    DisposableEffect(dismissSignal) {
        if (dismissSignal != null) {
            dismissSignal.onDismiss = {
                val active = currentPanel
                if (active.isOpen) currentOnChange(active.dismiss(currentDraft))
            }
        }
        onDispose {
            if (dismissSignal != null) dismissSignal.onDismiss = null
        }
    }
    // Composed only while open so its OnBackPressedCallback is pushed onto
    // the dispatcher LIFO stack AFTER MainActivity.onCreate's backCallback.
    if (panel.isOpen) {
        BackHandler {
            currentOnChange(currentPanel.dismiss(currentDraft))
        }
    }
}

@Composable
internal fun Modifier.dismissSlashOnOutsideTap(
    panel: SlashPanelState,
    draft: String,
    bounds: SlashBoundsHolder,
    onPanelChange: (SlashPanelState) -> Unit
): Modifier {
    val currentPanel by rememberUpdatedState(panel)
    val currentDraft by rememberUpdatedState(draft)
    val currentOnChange by rememberUpdatedState(onPanelChange)
    return this
        .onGloballyPositioned { coords ->
            if (coords.isAttached) bounds.hostOrigin = coords.positionInRoot()
        }
        .pointerInput(bounds) {
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    val active = currentPanel
                    if (!active.isOpen) continue
                    val down = event.changes.firstOrNull { it.changedToDownIgnoreConsumed() }
                        ?: continue
                    val rootPos = down.position + bounds.hostOrigin
                    when (
                        classifySlashTouch(
                            positionInRoot = rootPos,
                            popupBounds = bounds.popupBounds,
                            composerBounds = bounds.composerBounds,
                            dotsBounds = bounds.dotsBounds,
                            mode = active.mode
                        )
                    ) {
                        SlashTouchAction.Ignore -> Unit
                        SlashTouchAction.DismissPassThrough -> {
                            currentOnChange(active.dismiss(currentDraft))
                        }
                        SlashTouchAction.DismissAndConsume -> {
                            event.changes.forEach { it.consume() }
                            currentOnChange(active.dismiss(currentDraft))
                            do {
                                val next = awaitPointerEvent(PointerEventPass.Initial)
                                next.changes.forEach { it.consume() }
                            } while (next.changes.any { it.pressed })
                        }
                    }
                }
            }
        }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerIsland(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    conv: ConversationState,
    chrome: IslandChrome,
    draft: String,
    onOpenDrawer: () -> Unit,
    // Fired after a successful local send so the screen can pin its follow
    // state back to the true end (bug 2).
    onLocalSend: () -> Unit = {},
    // "查找聊天记录" (v1.2.0 P1.1): lives in the same overflow menu as the
    // execution modes, so the floating top bar keeps its three controls.
    onExport: () -> Unit = {},
    onOpenFind: () -> Unit = {},
    slashPanel: SlashPanelState = SlashPanelState(),
    onSlashPanelChange: (SlashPanelState) -> Unit = {},
    onSlashPopupBounds: (Rect) -> Unit = {},
    onComposerBounds: (Rect) -> Unit = {},
    onDotsBounds: (Rect) -> Unit = {}
) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val monitor = state.monitors[ConvKey(source, cid)]
    var modelOpen by remember { mutableStateOf(false) }
    var thoughtOpenSheet by remember { mutableStateOf(false) }
    var modeOpen by remember { mutableStateOf(false) }
    var swarmExpanded by remember { mutableStateOf(false) }
    // v1.5.0 F8: the one-tap phrase list and the management sheet. Both
    // live here (not in ChatScreen) so the composer owns insert-vs-send.
    var skill by remember(source, cid) { mutableStateOf<String?>(null) }
    var skillQuery by remember(source, cid) { mutableStateOf<String?>(null) }
    val fromSlash = skillQuery != null && isSlashTokenDraft(draft)
    // If a sent skill message comes back into the draft (external_busy rollback,
    // queue-timeout restore, or message re-edit), lift the hidden trigger back
    // into the skill pill so the raw prefix never leaks or doubles up.
    LaunchedEffect(source, cid, draft) {
        val parsed = extractLeadingSkill(draft)
        if (parsed != null) {
            skill = parsed.name
            controller.setDraft(source, cid, parsed.body)
        }
    }
    skillQuery?.let { search ->
        SkillCenter(controller, source, cid, search, palette, { skillQuery = null }) {
            skill = it
            if (fromSlash) controller.setDraft(source, cid, "")
            skillQuery = null
        }
    }
    var phrasePickerOpen by remember { mutableStateOf(false) }
    var phrasesSheetOpen by remember { mutableStateOf(false) }

    /**
     * Picking a phrase: safe by default (write into the draft), or send
     * straight away when the user turned that on for this one phrase. A
     * slash-typed draft has its "/token" dropped first, otherwise the
     * command prefix would ride along in the sent text.
     */
    fun applyPhrase(phrase: QuickPhrase, fromSlash: Boolean) {
        val text = phraseDraftAfterPick(draft, phrase.content, fromSlash)
        if (phrase.autoSend && skill == null) {
            // A send that never left (offline, no route) must not swallow
            // the words: they land back in the draft for a manual retry.
            if (controller.submit(source, cid, text)) {
                onLocalSend()
            } else if (text.isNotBlank()) {
                controller.setDraft(source, cid, text)
            }
        } else {
            controller.setDraft(source, cid, text)
        }
    }

    // v1.5.0 F7: the staged quote owns the strip above the text field.
    // Reading the snapshot map here recomposes on stage/clear. Focus is
    // only pulled when a quote is picked WHILE this composer is on screen:
    // re-entering a chat that still has one staged must not pop the IME.
    val quoted = controller.quotedReply(source, cid)
    val quoteSig = quoted?.let { it.roleLabel + "\u0000" + it.fullText }
    val inputFocus = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current
    var lastQuoteSig by remember(source, cid) { mutableStateOf(quoteSig) }
    LaunchedEffect(quoteSig) {
        if (quoteSig != null && quoteSig != lastQuoteSig) {
            runCatching { inputFocus.requestFocus() }
            keyboard?.show()
        }
        lastQuoteSig = quoteSig
    }

    var lastDraft by remember(source, cid) { mutableStateOf(draft) }
    LaunchedEffect(source, cid, draft) {
        if (draft != lastDraft) {
            lastDraft = draft
            val next = slashPanel.onDraftChanged(draft)
            if (next != slashPanel) onSlashPanelChange(next)
        }
    }

    // -- v1.5.0 attachment entry points -----------------------------------
    // The + button opens a three-way menu instead of jumping straight to the
    // gallery: multiple pictures, one camera capture, or one document.
    val context = LocalContext.current
    var attachSheetOpen by remember { mutableStateOf(false) }
    val attachSheetState = rememberModalBottomSheetState()
    val galleryPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(AttachmentRules.MAX_PER_MESSAGE)
    ) { uris -> if (uris.isNotEmpty()) controller.uploadAttachments(source, cid, uris) }

    // Camera: our FileProvider hands the system camera app a file inside
    // cache/camera/; TakePicture fills it and we upload it under its own name.
    // Saveable, not plain remember: launching the system camera can get this
    // process rebuilt under memory pressure, and a forgotten target would
    // silently lose the photo the user just took.
    var cameraTarget by rememberSaveable { mutableStateOf<File?>(null) }
    val cameraLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.TakePicture()
    ) { saved ->
        val file = cameraTarget
        cameraTarget = null
        if (saved && file != null && file.length() > 0L) {
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
            controller.uploadAttachment(source, cid, uri, file.name)
        } else {
            file?.delete()
        }
    }
    fun launchCamera() {
        val dir = File(context.cacheDir, "camera")
        if (!dir.exists()) dir.mkdirs()
        // Captures are cache, not storage: keep roughly the last half day.
        val cutoff = System.currentTimeMillis() - 12L * 60 * 60 * 1000
        dir.listFiles()?.forEach { if (it.isFile && it.lastModified() < cutoff) it.delete() }
        // A readable, ASCII-only name: it becomes the attachment's display
        // name and the host-side file name the agent reads.
        val stamp = java.text.SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.US)
            .format(java.util.Date())
        val file = File(dir, "IMG_$stamp.jpg")
        cameraTarget = file
        runCatching {
            cameraLauncher.launch(FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file))
        }.onFailure {
            cameraTarget = null
            file.delete()
            Toast.makeText(context, "打不开相机", Toast.LENGTH_SHORT).show()
        }
    }
    val cameraPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            launchCamera()
        } else {
            Toast.makeText(context, "没有相机权限，去系统设置里开启", Toast.LENGTH_SHORT).show()
        }
    }
    fun requestCamera() {
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) launchCamera() else cameraPermission.launch(Manifest.permission.CAMERA)
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let { controller.uploadAttachment(source, cid, it) } }

    // Collected, not read once: the strip must appear and retire by itself.
    val uploads by controller.attachmentUploads.collectAsStateWithLifecycle()
    val attachmentInfos by controller.attachmentInfo.collectAsStateWithLifecycle()
    val pendingUploads = uploads.filter { it.conv == convKey(source.wire, cid) }
    // Cat ears sit flush on the island's top edge: when they show, the
    // island's own top padding drops to zero so no greyed gap opens above
    // them; without ears a slim 4dp stays.
    val earsH = chrome.earsHeight(controller.prefs.value.catEars)
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
            .padding(
                start = 14.dp, end = 14.dp,
                top = if (earsH > 0f) 0.dp else 4.dp, bottom = 10.dp
            ),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        val swarmMonitor = monitor?.takeIf { it.swarmActive }
        if (swarmMonitor != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.elevated)
                        .border(0.5.dp, palette.borderFloat, RoundedCornerShape(999.dp))
                        .clickable { swarmExpanded = !swarmExpanded }
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(imageVector = AppIcons.Check, contentDescription = null, tint = palette.text, modifier = Modifier.size(14.dp))
                        Icon(imageVector = AppIcons.Check, contentDescription = null, tint = palette.text, modifier = Modifier.size(14.dp))
                        Text(
                            text = "蜂群 · ${swarmMonitor.swarmMembers.size}",
                            fontSize = 12.5.sp, color = palette.secondary, maxLines = 1
                        )
                    }
                    Icon(imageVector = AppIcons.ChevronRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(14.dp))
                }
            }
            if (swarmExpanded && swarmMonitor.swarmMembers.isNotEmpty()) {
                Text(
                    text = "成员：" + swarmMonitor.swarmMembers.joinToString("、"),
                    fontSize = 12.sp, color = palette.muted, maxLines = 2
                )
            }
        }

        if (flags.sendFailedFor == ConvKey(source, cid)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(36.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.subtle)
                    .clickable {
                        if (controller.submit(source, cid, draft)) {
                            // Draft cleared by the controller on success.
                        }
                    }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Dot(size = 8.dp, color = palette.danger)
                Text(text = "网络波动未送达 · 点此重试", fontSize = 13.sp, color = palette.secondary)
            }
        }

        if (slashPanel.isOpen) {
            SlashPopup(
                controller = controller, source = source, cid = cid, palette = palette,
                fromMenu = slashPanel.fromMenu, draft = draft,
                phrases = prefs.quickPhrases,
                modifier = Modifier.onGloballyPositioned { coords ->
                    if (coords.isAttached) onSlashPopupBounds(coords.boundsInRoot())
                },
                onQuickSkill = { name ->
                    recordRecentSkill(context, name)
                    skill = name
                    onSlashPanelChange(slashPanel.closeForAction())
                    if (!slashPanel.fromMenu) controller.setDraft(source, cid, "")
                },
                onSkills = { query ->
                    onSlashPanelChange(slashPanel.dismiss(draft))
                    skillQuery = query
                },
                onExport = {
                    onSlashPanelChange(slashPanel.dismiss(draft))
                    onExport()
                },
                onPickMode = {
                    onSlashPanelChange(slashPanel.closeForAction())
                    modeOpen = true
                },
                onOpenFind = {
                    onSlashPanelChange(slashPanel.closeForAction())
                    onOpenFind()
                },
                onPickPhrase = { phrase ->
                    // A "/" panel keeps its prefix out of the text; the
                    // overflow menu never typed one either.
                    applyPhrase(phrase, fromSlash = !slashPanel.fromMenu)
                    onSlashPanelChange(slashPanel.closeForAction())
                },
                onManagePhrases = {
                    onSlashPanelChange(slashPanel.closeForAction())
                    phrasesSheetOpen = true
                },
                onClose = { onSlashPanelChange(slashPanel.closeForAction()) }
            )
        }

        if (conv.recoveredSends.isNotEmpty()) {
            // Independent recovery tray (A06 round 3): each displaced send
            // keeps its own text + picks with its own restore entry; the
            // composer itself is never overwritten to make room.
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = palette.elevated,
                border = androidx.compose.foundation.BorderStroke(0.5.dp, palette.borderFloat)
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "待恢复的未送达消息（${conv.recoveredSends.size}），不会自动重发",
                        fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text
                    )
                    for (item in conv.recoveredSends) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.text.ifEmpty { "（仅附件）" },
                                    fontSize = 12.5.sp, color = palette.text, maxLines = 2
                                )
                                if (item.attachments.isNotEmpty()) {
                                    Text(
                                        text = "附件 ${item.attachments.size} 个",
                                        fontSize = 11.sp, color = palette.muted
                                    )
                                }
                            }
                            PillButton(label = "恢复到输入框", height = 32.dp, bg = palette.accent, fg = palette.accentFG) {
                                controller.restoreRecoveredSend(source, cid, item.clientMessageId)
                            }
                            PillButton(label = "丢弃", height = 32.dp, bg = palette.subtle, fg = palette.text) {
                                controller.discardRecoveredSend(source, cid, item.clientMessageId)
                            }
                        }
                    }
                }
            }
        }

        Column(modifier = Modifier.fillMaxWidth()) {
            if (earsH > 0f) {
                CatEars(palette = palette)
            }
            Surface(
                modifier = Modifier.onGloballyPositioned { coords ->
                    if (coords.isAttached) onComposerBounds(coords.boundsInRoot())
                },
                shape = RoundedCornerShape(26.dp),
                color = palette.elevated,
                shadowElevation = 4.dp,
                border = androidx.compose.foundation.BorderStroke(0.5.dp, palette.borderFloat)
            ) {
                Column(
                    modifier = Modifier.padding(start = 16.dp, end = 12.dp, top = 13.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (quoted != null) {
                        // Compact quote strip: accent rule on the left, the
                        // speaker plus one line of the message, close on the
                        // right. It never grows past one line — the full
                        // text is already staged in the controller.
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(palette.subtle),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Box(
                                modifier = Modifier
                                    .padding(start = 10.dp, top = 8.dp, bottom = 8.dp)
                                    .width(2.5.dp)
                                    .height(28.dp)
                                    .background(palette.accent, RoundedCornerShape(999.dp))
                            )
                            Column(
                                modifier = Modifier
                                    .weight(1f)
                                    .padding(start = 9.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(1.dp)
                            ) {
                                Text(
                                    text = "引用 " + quoted.roleLabel,
                                    fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold,
                                    color = palette.accent, maxLines = 1
                                )
                                Text(
                                    text = quoted.preview.replace('\n', ' '),
                                    fontSize = 12.sp, color = palette.secondary,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis
                                )
                            }
                            Box(
                                modifier = Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .clickable { controller.clearQuote(source, cid) },
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = AppIcons.Close, contentDescription = "取消引用",
                                    tint = palette.muted, modifier = Modifier.size(14.dp)
                                )
                            }
                        }
                    }
                    if (conv.attachments.isNotEmpty() || pendingUploads.isNotEmpty()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            for (attachment in conv.attachments) {
                                val info = attachmentInfos[attachment.id]
                                val kind = info?.kind ?: attachmentKindOf(attachment.name)
                                if (kind == AttachmentKind.Image && attachment.localUri.isNotEmpty()) {
                                    ImageAttachmentChip(palette, attachment.localUri) {
                                        controller.removeAttachment(source, cid, attachment.id)
                                    }
                                } else {
                                    FileAttachmentChip(
                                        palette = palette,
                                        name = attachment.name,
                                        bytes = info?.bytes ?: 0L
                                    ) {
                                        controller.removeAttachment(source, cid, attachment.id)
                                    }
                                }
                            }
                            for (upload in pendingUploads) {
                                UploadingAttachmentChip(palette, upload.name)
                            }
                            if (conv.attachments.isNotEmpty()) {
                                PillButton(label = "清空", height = 28.dp, bg = palette.subtle, fg = palette.text) {
                                    controller.clearAttachments(source, cid)
                                }
                            }
                        }
                    }
                    skill?.let { name ->
                        SkillTagStrip(name = name, palette = palette) {
                            controller.haptic()
                            skill = null
                        }
                    }
                    BasicTextField(
                        value = draft,
                        onValueChange = { controller.onDraftChanged(source, cid, it) },
                        textStyle = TextStyle(
                            fontSize = 15.sp, lineHeight = 21.75.sp, color = palette.text
                        ),
                        cursorBrush = SolidColor(palette.accent),
                        maxLines = 6,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 24.dp, max = 132.dp)
                            .focusRequester(inputFocus),
                        decorationBox = { inner ->
                            Box {
                                if (draft.isEmpty()) {
                                    Text(text = "说点什么…", fontSize = 15.sp, color = palette.muted)
                                }
                                inner()
                            }
                        }
                    )
                    IslandToolRow(
                        controller = controller, source = source, cid = cid, palette = palette,
                        conv = conv, draft = if (draft.isNotBlank() || (!conv.sending && conv.attachments.isNotEmpty())) skillPrompt(skill, draft) else draft, monitor = monitor,
                        onAttach = {
                            onSlashPanelChange(slashPanel.closeForAction())
                            attachSheetOpen = true
                        },
                        onOpenSlashMenu = { onSlashPanelChange(slashPanel.toggleMenu()) },
                        // Long press on "..." skips the panel and opens the
                        // phrase list directly (v1.5.0 F8).
                        onOpenPhrases = {
                            onSlashPanelChange(slashPanel.closeForAction())
                            phrasePickerOpen = true
                        },
                        onOpenThought = {
                            onSlashPanelChange(slashPanel.closeForAction())
                            thoughtOpenSheet = true
                        },
                        onOpenModel = {
                            onSlashPanelChange(slashPanel.closeForAction())
                            modelOpen = true
                        },
                        onSent = {
                            skill = null
                            onSlashPanelChange(slashPanel.closeForAction())
                            onLocalSend()
                        },
                        onOpenDrawer = {
                            onSlashPanelChange(slashPanel.closeForAction())
                            onOpenDrawer()
                        },
                        onDotsBounds = onDotsBounds
                    )
                }
            }
        }
    }

    if (attachSheetOpen) {
        ModalBottomSheet(
            onDismissRequest = { attachSheetOpen = false },
            sheetState = attachSheetState,
            containerColor = palette.elevated
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "添加附件",
                    fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                    modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
                )
                AttachSheetRow(
                    label = "相册多图", hint = "一次最多 ${AttachmentRules.MAX_PER_MESSAGE} 张",
                    icon = AppIcons.Gallery, palette = palette
                ) {
                    attachSheetOpen = false
                    galleryPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
                AttachSheetRow(
                    label = "拍照", hint = "用系统相机拍一张",
                    icon = AppIcons.Camera, palette = palette
                ) {
                    attachSheetOpen = false
                    requestCamera()
                }
                AttachSheetRow(
                    label = "选择文件", hint = "PDF / 文本 / 代码",
                    icon = AppIcons.File, palette = palette
                ) {
                    attachSheetOpen = false
                    filePicker.launch(arrayOf("*/*"))
                }
            }
        }
    }
    if (modelOpen) {
        ConfigSheet(
            title = "模型", palette = palette,
            options = conv.config.models.map { it.name.ifEmpty { it.id } to (it.id == conv.config.model) },
            onDismiss = { modelOpen = false }
        ) { index ->
            val model = conv.config.models[index]
            controller.applyConfig(source, cid, SessionConfigRequest(model = model.id))
            modelOpen = false
        }
    }
    if (phrasePickerOpen) {
        QuickPhrasePickerSheet(
            controller = controller,
            palette = palette,
            draft = draft,
            fromSlash = false,
            onPick = { phrase ->
                applyPhrase(phrase, fromSlash = false)
                phrasePickerOpen = false
            },
            onManage = {
                phrasePickerOpen = false
                phrasesSheetOpen = true
            },
            onDismiss = { phrasePickerOpen = false }
        )
    }
    if (phrasesSheetOpen) {
        QuickPhrasesSheet(
            controller = controller,
            palette = palette,
            onDismiss = { phrasesSheetOpen = false }
        )
    }
    if (thoughtOpenSheet) {
        val levels = conv.config.thoughtLevels.ifEmpty {
            listOf("low", "medium", "high", "xhigh").map {
                com.example.agyandroid.compose.data.ConfigOption(it, thoughtLabel(it))
            }
        }
        ConfigSheet(
            title = "思考等级", palette = palette,
            options = levels.map { it.name to (it.id == conv.config.thoughtLevel) },
            onDismiss = { thoughtOpenSheet = false }
        ) { index ->
            controller.applyConfig(source, cid, SessionConfigRequest(thoughtLevel = levels[index].id))
            thoughtOpenSheet = false
        }
    }
    if (modeOpen) {
        val modes = conv.config.modes.ifEmpty {
            listOf(
                com.example.agyandroid.compose.data.ConfigOption("default", "默认"),
                com.example.agyandroid.compose.data.ConfigOption("accept-edits", "接受改动"),
                com.example.agyandroid.compose.data.ConfigOption("plan", "规划")
            )
        }
        ConfigSheet(
            title = "执行模式", palette = palette,
            options = modes.map { it.name to (it.id == conv.config.mode) },
            onDismiss = { modeOpen = false }
        ) { index ->
            controller.applyConfig(source, cid, SessionConfigRequest(mode = modes[index].id))
            modeOpen = false
        }
    }
}

@Composable
private fun AttachSheetRow(
    label: String,
    hint: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    palette: Palette,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clip(RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Icon(imageVector = icon, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(20.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = label, fontSize = 14.5.sp, color = palette.text)
            Text(text = hint, fontSize = 11.5.sp, color = palette.muted)
        }
        Icon(imageVector = AppIcons.ChevronRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(16.dp))
    }
}

/** One staged picture: a real thumbnail, so a multi-image pick is readable. */
@Composable
private fun ImageAttachmentChip(palette: Palette, localUri: String, onRemove: () -> Unit) {
    Box(modifier = Modifier.size(52.dp)) {
        AsyncImage(
            model = ImageRequest.Builder(LocalContext.current).data(localUri).crossfade(true).build(),
            contentDescription = "已选图片",
            contentScale = ContentScale.Crop,
            modifier = Modifier
                .fillMaxSize()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.subtle)
        )
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .size(18.dp)
                .clip(CircleShape)
                .background(palette.elevated)
                .border(0.5.dp, palette.borderFloat, CircleShape)
                .clickable { onRemove() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.Close, contentDescription = "移除附件",
                tint = palette.secondary, modifier = Modifier.size(11.dp)
            )
        }
    }
}

/** One staged document: icon, name, size and a remove cross. */
@Composable
private fun FileAttachmentChip(palette: Palette, name: String, bytes: Long, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.subtle)
            .padding(start = 10.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            imageVector = if (isCodeAttachmentName(name)) AppIcons.Code else AppIcons.File,
            contentDescription = null, tint = palette.secondary, modifier = Modifier.size(16.dp)
        )
        Column(modifier = Modifier.widthIn(max = 150.dp)) {
            Text(
                text = name, fontSize = 12.sp, color = palette.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            if (bytes > 0) {
                Text(
                    text = formatAttachmentBytes(bytes), fontSize = 10.5.sp,
                    color = palette.muted, maxLines = 1
                )
            }
        }
        Box(
            modifier = Modifier
                .size(24.dp)
                .clip(CircleShape)
                .clickable { onRemove() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.Close, contentDescription = "移除附件",
                tint = palette.muted, modifier = Modifier.size(12.dp)
            )
        }
    }
}

/** One attachment still on the wire: a spinner, never a fake percentage. */
@Composable
private fun UploadingAttachmentChip(palette: Palette, name: String) {
    Row(
        modifier = Modifier
            .height(44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(palette.subtle)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(12.dp), strokeWidth = 1.6.dp, color = palette.accent
        )
        Column(modifier = Modifier.widthIn(max = 150.dp)) {
            Text(
                text = name, fontSize = 12.sp, color = palette.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(text = "上传中…", fontSize = 10.5.sp, color = palette.muted, maxLines = 1)
        }
    }
}

@Composable
private fun SlashPopup(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    fromMenu: Boolean,
    draft: String,
    phrases: List<QuickPhrase>,
    modifier: Modifier = Modifier,
    onQuickSkill: (String) -> Unit,
    onSkills: (String) -> Unit,
    onExport: () -> Unit,
    onPickMode: () -> Unit,
    onOpenFind: () -> Unit,
    onPickPhrase: (QuickPhrase) -> Unit,
    onManagePhrases: () -> Unit,
    onClose: () -> Unit
) {
    val filter = if (!fromMenu) draft.trim().removePrefix("/") else ""
    // v1.5.0 F8: two sections in one panel. The command list keeps its old
    // prefix filter; the phrase list takes the same text as a keyword.
    val commands = slashCommands.filter {
        filter.isEmpty() || it.name.removePrefix("/").startsWith(filter)
    }
    val phraseHits = filterQuickPhrases(phrases, filter)
    var available by remember(source, cid) { mutableStateOf(emptyList<com.example.agyandroid.compose.data.ComputerSkill>()) }
    LaunchedEffect(source, cid, fromMenu) {
        if (!fromMenu) {
            kotlinx.coroutines.delay(250)
            try { available = controller.api.skills(source, cid) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { /* manual refresh remains available in the center */ }
        }
    }
    val suggestions = if (!fromMenu && filter.isNotEmpty()) {
        available.filter { (it.name + " " + it.description).contains(filter, ignoreCase = true) }.take(3)
    } else {
        emptyList()
    }
    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(20.dp),
        color = palette.elevated,
        shadowElevation = 4.dp,
        border = androidx.compose.foundation.BorderStroke(0.5.dp, palette.borderFloat)
    ) {
        Column(
            modifier = Modifier
                .padding(8.dp)
                .heightIn(max = 320.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            if (fromMenu) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { controller.haptic(); onPickMode() }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(imageVector = AppIcons.Dots, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(18.dp))
                    Text(text = "执行模式", fontSize = 14.5.sp, color = palette.text, modifier = Modifier.weight(1f))
                    Text(
                        text = modeLabelText(controller.store.conversation(source, cid).config.mode),
                        fontSize = 12.5.sp, color = palette.muted
                    )
                }
            }
            if (fromMenu) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { controller.haptic(); onOpenFind() }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(imageVector = AppIcons.Search, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(18.dp))
                    Text(text = "查找聊天记录", fontSize = 14.5.sp, color = palette.text, modifier = Modifier.weight(1f))
                }
            }
            if (fromMenu) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(44.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable { controller.haptic(); onExport() }
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(imageVector = AppIcons.File, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(18.dp))
                    Text(text = "导出整场对话 / 多选", fontSize = 14.5.sp, color = palette.text, modifier = Modifier.weight(1f))
                }
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { controller.haptic(); onSkills(filter) }
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(imageVector = AppIcons.Spark, contentDescription = null, tint = palette.accent, modifier = Modifier.size(18.dp))
                Text(
                    text = if (filter.isBlank()) "电脑技能" else "搜索电脑技能 · $filter",
                    fontSize = 14.5.sp,
                    color = palette.accent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Icon(imageVector = AppIcons.ChevronRight, contentDescription = null, tint = palette.muted, modifier = Modifier.size(14.dp))
            }
            if (suggestions.isNotEmpty()) {
                SlashSectionLabel("电脑技能", palette)
                for (item in suggestions) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { controller.haptic(); onQuickSkill(item.name) }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(imageVector = AppIcons.Spark, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(16.dp))
                        Text(
                            text = item.name,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.text,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Text(text = item.origin, fontSize = 11.5.sp, color = palette.muted)
                    }
                }
            }
            // Nothing matched at all (a "/zzz" with no command or phrase):
            // say so instead of showing an empty card.
            if (!fromMenu && suggestions.isEmpty() && commands.isEmpty() && phraseHits.isEmpty() && phrases.isNotEmpty()) {
                Text(
                    text = "没有匹配的命令或短语",
                    fontSize = 12.5.sp, color = palette.muted,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                )
            }

            if (commands.isNotEmpty()) {
                SlashSectionLabel("斜杠命令", palette)
                for (command in commands) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                controller.haptic()
                                controller.setDraft(source, cid, command.name + " ")
                                onClose()
                            }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(imageVector = command.icon, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(16.dp))
                        Text(text = command.name, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
                        Text(text = command.desc, fontSize = 12.5.sp, color = palette.muted, modifier = Modifier.weight(1f))
                    }
                }
            }

            // The phrase section: keyword-filtered by the same text the user
            // typed after "/", plus the management entry at its foot. The
            // menu always shows it (that is how a phrase is reached without
            // typing "/"), even when the list is still empty.
            if (phrases.isNotEmpty() || fromMenu) {
                if (phraseHits.isNotEmpty() || fromMenu) {
                    SlashSectionLabel("快捷短语", palette)
                    if (phraseHits.isEmpty()) {
                        Text(
                            text = if (phrases.isEmpty()) {
                                "还没有短语，去「管理快捷短语」加一条"
                            } else {
                                "没有匹配的短语"
                            },
                            fontSize = 12.5.sp, color = palette.muted,
                            modifier = Modifier.padding(start = 12.dp, top = 2.dp, bottom = 4.dp)
                        )
                    }
                    for (phrase in phraseHits) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .clickable {
                                    controller.haptic()
                                    onPickPhrase(phrase)
                                }
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(imageVector = AppIcons.Tag, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(16.dp))
                            Text(
                                text = quickPhraseLabel(phrase),
                                fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                                maxLines = 1, overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = quickPhrasePreview(phrase),
                                fontSize = 12.5.sp, color = palette.muted,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (phrase.autoSend) {
                                Text(text = "直发", fontSize = 11.sp, color = palette.muted)
                            }
                        }
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(40.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .clickable { controller.haptic(); onManagePhrases() }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Text(
                            text = "管理快捷短语",
                            fontSize = 13.sp, color = palette.secondary,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = AppIcons.ChevronRight, contentDescription = null,
                            tint = palette.muted, modifier = Modifier.size(14.dp)
                        )
                    }
                }
            }
        }
    }
}

/** The small group caption inside the slash panel. */
@Composable
private fun SlashSectionLabel(text: String, palette: Palette) {
    Text(
        text = text,
        fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = palette.muted,
        modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 2.dp)
    )
}

@Composable
private fun IslandToolRow(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    conv: ConversationState,
    draft: String,
    monitor: com.example.agyandroid.compose.data.MonitorStatus?,
    onAttach: () -> Unit,
    onOpenSlashMenu: () -> Unit,
    onOpenPhrases: () -> Unit,
    onOpenThought: () -> Unit,
    onOpenModel: () -> Unit,
    onOpenDrawer: () -> Unit,
    onSent: () -> Unit = {},
    onDotsBounds: (Rect) -> Unit = {}
) {
    // v1.2.0 (bug 4): the tool row yields width on the LEFT and protects
    // the right-hand controls. At 360 dp with the longest model name plus
    // the context ring and a 100% label, the old fixed layout squeezed
    // the send circle into an ellipse. The model capsule is now the only
    // weighted child (so it is the only one that can give way), the send
    // circle is requiredSize (never compressed) and the trailing cluster
    // is measured with a bounded wrap so it keeps its intrinsic width.
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        IslandIconButton(label = "添加附件", icon = AppIcons.Plus, iconSize = 20.dp, ink = palette.secondary) {
            controller.haptic(); onAttach()
        }
        IslandIconButton(
            label = "执行模式", icon = AppIcons.Dots, iconSize = 18.dp, ink = palette.secondary,
            modifier = Modifier.onGloballyPositioned { coords ->
                if (coords.isAttached) onDotsBounds(coords.boundsInRoot())
            },
            // Long press goes straight to the shortcuts list (v1.5.0 F8).
            onLongClick = { controller.haptic(); onOpenPhrases() }
        ) {
            controller.haptic(); onOpenSlashMenu()
        }
        val thought = thoughtLabel(conv.config.thoughtLevel).ifEmpty { "思考" }
        Row(
            modifier = Modifier
                .height(32.dp)
                .clip(RoundedCornerShape(999.dp))
                .clickable { controller.haptic(); onOpenThought() }
                .padding(horizontal = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Icon(imageVector = AppIcons.Brain, contentDescription = "思考等级", tint = palette.secondary, modifier = Modifier.size(16.dp))
            Text(text = thought, fontSize = 12.5.sp, color = palette.secondary, maxLines = 1)
        }
        val model = conv.config.model.ifEmpty { "模型" }
        // Fill-weighted container absorbs slack so the trailing cluster and
        // SendCircle stay flush to the right edge on wide/typing rows, while
        // the inner capsule shrinks with ellipsis on narrow rows (bug 4).
        Box(
            modifier = Modifier.weight(1f),
            contentAlignment = Alignment.CenterStart
        ) {
            Row(
                modifier = Modifier
                    .height(32.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .clickable { controller.haptic(); onOpenModel() }
                    .padding(horizontal = 5.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Icon(imageVector = AppIcons.Spark, contentDescription = "切换模型", tint = palette.secondary, modifier = Modifier.size(16.dp))
                Text(
                    text = model, fontSize = 12.5.sp, color = palette.secondary,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                Icon(imageVector = AppIcons.ChevronDown, contentDescription = null, tint = palette.secondary, modifier = Modifier.size(14.dp))
            }
        }
        Row(
            modifier = Modifier.wrapContentWidth(unbounded = false),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            CtxRing(monitor = monitor, palette = palette) {
                controller.haptic(); onOpenDrawer()
            }
            monitor?.context?.let { ctx ->
                Text(
                    text = contextUsageLabel(ctx.usagePct),
                    fontSize = 11.sp, color = palette.muted,
                    maxLines = 1, softWrap = false
                )
            }
        }
        SendCircle(controller, source, cid, palette, conv, draft, onSent)
    }
}

@Composable
private fun IslandIconButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    iconSize: androidx.compose.ui.unit.Dp,
    ink: Color,
    modifier: Modifier = Modifier,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .size(32.dp)
            .clip(CircleShape)
            .then(
                if (onLongClick == null) Modifier.clickable { onClick() }
                else Modifier.combinedClickable(onClick = { onClick() }, onLongClick = onLongClick)
            ),
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = ink, modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun SendCircle(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    conv: ConversationState,
    draft: String,
    onSent: () -> Unit = {}
) {
    val text = draft.trim()
    val (bg, fg, icon, label) = when {
        conv.sending && text.isEmpty() -> SendStyle(palette.danger, Color.White, AppIcons.Stop, "停止")
        conv.sending -> SendStyle(palette.accent, palette.accentFG, AppIcons.SendUp, "追加")
        text.isNotEmpty() -> SendStyle(palette.accent, palette.accentFG, AppIcons.SendUp, "发送")
        else -> SendStyle(palette.btnDisabled, palette.btnDisabledFG, AppIcons.SendUp, "发送")
    }
    val enabled = !(text.isEmpty() && !conv.sending)
    Box(
        // requiredSize, not size: the circle must stay a circle even when
        // the row is at its tightest (bug 4).
        modifier = Modifier
            .requiredSize(36.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(enabled = enabled) {
                controller.haptic()
                if (conv.sending && text.isEmpty()) {
                    controller.cancelTurn(source, cid)
                } else if (controller.submit(source, cid, text)) {
                    // The reader just became the author: pin the follow
                    // state back to the true end so the optimistic row and
                    // the reply that follows are never treated as
                    // "new content below" (bug 2, clause 2).
                    onSent()
                }
            },
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = icon, contentDescription = label, tint = fg,
            modifier = Modifier.size(if (icon == AppIcons.Stop) 14.dp else 16.dp)
        )
    }
}

private data class SendStyle(val bg: Color, val fg: Color, val icon: androidx.compose.ui.graphics.vector.ImageVector, val label: String)

@Composable
private fun CtxRing(monitor: com.example.agyandroid.compose.data.MonitorStatus?, palette: Palette, onClick: () -> Unit) {
    val usage = clamp01(monitor?.context?.usagePct?.div(100.0) ?: 0.0).toFloat()
    Box(
        modifier = Modifier
            .size(24.dp)
            .clip(CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(22.dp)) {
            val stroke = 2.4.dp.toPx()
            val r = (size.minDimension - stroke) / 2f
            val topLeft = Offset((size.width - r * 2) / 2f, (size.height - r * 2) / 2f)
            drawArc(
                color = palette.barTrack, startAngle = 0f, sweepAngle = 360f, useCenter = false,
                topLeft = topLeft, size = androidx.compose.ui.geometry.Size(r * 2, r * 2),
                style = Stroke(width = stroke)
            )
            if (usage > 0f) {
                drawArc(
                    color = palette.accent, startAngle = -90f, sweepAngle = 360f * usage, useCenter = false,
                    topLeft = topLeft, size = androidx.compose.ui.geometry.Size(r * 2, r * 2),
                    style = Stroke(width = stroke, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                )
            }
        }
    }
}
