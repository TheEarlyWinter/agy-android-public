package com.example.agyandroid.compose.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.QUICK_PHRASES_MAX
import com.example.agyandroid.compose.data.QUICK_PHRASE_CONTENT_MAX
import com.example.agyandroid.compose.data.QuickPhrase
import com.example.agyandroid.compose.data.QuickPhrasesEdit
import com.example.agyandroid.compose.data.addQuickPhrase
import com.example.agyandroid.compose.data.deleteQuickPhrase
import com.example.agyandroid.compose.data.filterQuickPhrases
import com.example.agyandroid.compose.data.moveQuickPhrase
import com.example.agyandroid.compose.data.quickPhraseLabel
import com.example.agyandroid.compose.data.quickPhrasePreview
import com.example.agyandroid.compose.data.restoreDefaultQuickPhrases
import com.example.agyandroid.compose.data.updateQuickPhrase
import com.example.agyandroid.compose.data.withQuickPhrases

/**
 * The two surfaces of the custom shortcuts (v1.5.0 F8):
 *
 *  - [QuickPhrasePickerSheet] is the one-tap list the composer opens from
 *    its "..." menu (and on a long press of that button), so a phrase is
 *    never more than two taps away. Picking calls back into the composer,
 *    which owns the insert-or-send decision.
 *  - [QuickPhrasesSheet] is the management sheet (add / edit / delete /
 *    reorder / restore), mounted both under the composer and in settings.
 *
 * Both read straight from prefs and write through [withQuickPhrases], so
 * the marker that keeps a deliberately emptied list empty is never lost.
 */

private const val NEW_PHRASE_ID = ""

// ---------------------------------------------------------------------------
// Picker
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuickPhrasePickerSheet(
    controller: AppController,
    palette: Palette,
    draft: String,
    fromSlash: Boolean,
    onPick: (QuickPhrase) -> Unit,
    onManage: () -> Unit,
    onDismiss: () -> Unit
) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    // Opened from the "/" panel the query is whatever the user typed after
    // the slash; opened from the menu it starts empty.
    var query by remember {
        mutableStateOf(if (fromSlash) draft.trim().removePrefix("/").trim() else "")
    }
    val shown = filterQuickPhrases(prefs.quickPhrases, query)

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "快捷短语",
                fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                modifier = Modifier.padding(start = 4.dp)
            )
            when {
                prefs.quickPhrases.isEmpty() -> Text(
                    text = "还没有短语。到「管理短语」加几条常用的，之后一句话都不用打。",
                    fontSize = 12.5.sp, color = palette.muted,
                    modifier = Modifier.padding(start = 4.dp)
                )
                else -> {
                    PaletteTextField(
                        value = query,
                        onValueChange = { query = it },
                        placeholder = "输入关键字过滤",
                        palette = palette
                    )
                    if (shown.isEmpty()) {
                        Text(
                            text = "没有匹配的短语",
                            fontSize = 12.5.sp, color = palette.muted,
                            modifier = Modifier.padding(start = 4.dp)
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            itemsIndexed(shown) { _, phrase ->
                                QuickPhraseRow(phrase, palette) {
                                    controller.haptic()
                                    onPick(phrase)
                                }
                            }
                        }
                    }
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PillButton(
                    label = "管理短语",
                    height = 40.dp,
                    bg = palette.subtle,
                    fg = palette.text,
                    modifier = Modifier.weight(1f)
                ) {
                    controller.haptic()
                    onManage()
                }
                PillButton(
                    label = "完成",
                    height = 40.dp,
                    bg = palette.accent,
                    fg = palette.accentFG,
                    modifier = Modifier.weight(1f)
                ) {
                    controller.haptic()
                    onDismiss()
                }
            }
        }
    }
}

@Composable
private fun QuickPhraseRow(phrase: QuickPhrase, palette: Palette, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = AppIcons.Tag, contentDescription = null,
            tint = palette.secondary, modifier = Modifier.size(16.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = quickPhraseLabel(phrase),
                    fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )
                if (phrase.autoSend) DirectSendBadge(palette)
            }
            Text(
                text = quickPhrasePreview(phrase),
                fontSize = 12.sp, color = palette.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/** The small "sends at once" tag next to a phrase's name. */
@Composable
private fun DirectSendBadge(palette: Palette) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.accentSoft)
            .padding(horizontal = 6.dp, vertical = 1.dp)
    ) {
        Text(text = "直发", fontSize = 10.5.sp, color = palette.secondary, maxLines = 1)
    }
}

// ---------------------------------------------------------------------------
// Management
// ---------------------------------------------------------------------------

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun QuickPhrasesSheet(
    controller: AppController,
    palette: Palette,
    onDismiss: () -> Unit
) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val phrases = prefs.quickPhrases
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    // null = nothing being edited; NEW_PHRASE_ID = the add form; otherwise
    // the id of the row whose form is open.
    var editingId by remember { mutableStateOf<String?>(null) }
    var labelDraft by remember { mutableStateOf("") }
    var contentDraft by remember { mutableStateOf("") }
    var autoSendDraft by remember { mutableStateOf(false) }
    var errorText by remember { mutableStateOf("") }

    fun beginNew() {
        editingId = NEW_PHRASE_ID
        labelDraft = ""
        contentDraft = ""
        autoSendDraft = false
        errorText = ""
    }

    fun beginEdit(phrase: QuickPhrase) {
        editingId = phrase.id
        labelDraft = phrase.label
        contentDraft = phrase.content
        autoSendDraft = phrase.autoSend
        errorText = ""
    }

    fun commit() {
        val target = editingId ?: return
        val result = if (target == NEW_PHRASE_ID) {
            addQuickPhrase(phrases, labelDraft, contentDraft, autoSendDraft)
        } else {
            updateQuickPhrase(phrases, target, labelDraft, contentDraft, autoSendDraft)
        }
        when (result) {
            is QuickPhrasesEdit.Ok -> {
                controller.updatePrefs { it.withQuickPhrases(result.phrases) }
                editingId = null
                errorText = ""
            }
            is QuickPhrasesEdit.Rejected -> errorText = result.reason
        }
    }

    fun apply(transform: (List<QuickPhrase>) -> List<QuickPhrase>) {
        controller.updatePrefs { it.withQuickPhrases(transform(it.quickPhrases)) }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(
                text = "快捷短语",
                fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                modifier = Modifier.padding(start = 4.dp)
            )
            Text(
                text = "输入框的「…」菜单和长按都能直接调用；点一下默认只是写进草稿，不发送。",
                fontSize = 12.5.sp, color = palette.muted,
                modifier = Modifier.padding(start = 4.dp)
            )

            if (editingId == NEW_PHRASE_ID) {
                PhraseEditor(
                    palette = palette,
                    title = "新增短语",
                    label = labelDraft,
                    onLabelChange = { labelDraft = it },
                    content = contentDraft,
                    onContentChange = { contentDraft = it },
                    autoSend = autoSendDraft,
                    onAutoSendChange = { autoSendDraft = it },
                    error = errorText,
                    onSave = { commit() },
                    onCancel = {
                        editingId = null
                        errorText = ""
                    }
                )
            }

            if (phrases.isEmpty()) {
                Text(
                    text = "列表是空的。点下面的「新增一条」开始，或者「恢复默认」拿回内置的 5 条。",
                    fontSize = 12.5.sp, color = palette.muted,
                    modifier = Modifier.padding(start = 4.dp, top = 4.dp, bottom = 4.dp)
                )
            }

            phrases.forEachIndexed { index, phrase ->
                if (editingId == phrase.id) {
                    PhraseEditor(
                        palette = palette,
                        title = "编辑短语",
                        label = labelDraft,
                        onLabelChange = { labelDraft = it },
                        content = contentDraft,
                        onContentChange = { contentDraft = it },
                        autoSend = autoSendDraft,
                        onAutoSendChange = { autoSendDraft = it },
                        error = errorText,
                        onSave = { commit() },
                        onCancel = {
                            editingId = null
                            errorText = ""
                        }
                    )
                } else {
                    PhraseManageRow(
                        phrase = phrase,
                        palette = palette,
                        index = index,
                        lastIndex = phrases.lastIndex,
                        onMoveUp = {
                            controller.haptic()
                            apply { moveQuickPhrase(it, index, index - 1) }
                        },
                        onMoveDown = {
                            controller.haptic()
                            apply { moveQuickPhrase(it, index, index + 1) }
                        },
                        onEdit = {
                            controller.haptic()
                            beginEdit(phrase)
                        },
                        onDelete = {
                            controller.haptic()
                            apply { deleteQuickPhrase(it, phrase.id) }
                            if (editingId == phrase.id) editingId = null
                            controller.showToast("已删除「${quickPhraseLabel(phrase)}」")
                        }
                    )
                    HorizontalDivider(color = palette.hairline, thickness = 0.5.dp)
                }
            }

            Text(
                text = "${phrases.size} / $QUICK_PHRASES_MAX",
                fontSize = 11.5.sp, color = palette.muted,
                modifier = Modifier.padding(start = 4.dp, top = 2.dp)
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                PillButton(
                    label = "新增一条",
                    height = 40.dp,
                    bg = palette.accent,
                    fg = palette.accentFG,
                    modifier = Modifier.weight(1f),
                    enabled = phrases.size < QUICK_PHRASES_MAX
                ) {
                    controller.haptic()
                    beginNew()
                }
                PillButton(
                    label = "恢复默认",
                    height = 40.dp,
                    bg = palette.subtle,
                    fg = palette.text,
                    modifier = Modifier.weight(1f)
                ) {
                    controller.haptic()
                    apply { restoreDefaultQuickPhrases(it) }
                    controller.showToast("已放回内置短语，自己写的保留在末尾")
                }
                PillButton(
                    label = "完成",
                    height = 40.dp,
                    bg = palette.subtle,
                    fg = palette.text,
                    modifier = Modifier.weight(1f)
                ) {
                    controller.haptic()
                    onDismiss()
                }
            }
        }
    }
}

@Composable
private fun PhraseManageRow(
    phrase: QuickPhrase,
    palette: Palette,
    index: Int,
    lastIndex: Int,
    onMoveUp: () -> Unit,
    onMoveDown: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Text(
                text = quickPhraseLabel(phrase),
                fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false)
            )
            if (phrase.autoSend) DirectSendBadge(palette)
        }
        Text(
            text = quickPhrasePreview(phrase),
            fontSize = 12.sp, color = palette.muted, maxLines = 2
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PillButton(
                label = "上移", height = 28.dp, bg = palette.subtle, fg = palette.secondary,
                enabled = index > 0
            ) { onMoveUp() }
            PillButton(
                label = "下移", height = 28.dp, bg = palette.subtle, fg = palette.secondary,
                enabled = index < lastIndex
            ) { onMoveDown() }
            PillButton(
                label = "编辑", height = 28.dp, bg = palette.subtle, fg = palette.text
            ) { onEdit() }
            PillButton(
                label = "删除", height = 28.dp, bg = palette.subtle, fg = palette.danger
            ) { onDelete() }
        }
    }
}

@Composable
private fun PhraseEditor(
    palette: Palette,
    title: String,
    label: String,
    onLabelChange: (String) -> Unit,
    content: String,
    onContentChange: (String) -> Unit,
    autoSend: Boolean,
    onAutoSendChange: (Boolean) -> Unit,
    error: String,
    onSave: () -> Unit,
    onCancel: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(palette.subtle)
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(text = title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.secondary)
        PaletteTextField(
            value = label,
            onValueChange = onLabelChange,
            placeholder = "标题（菜单里显示的名字）",
            palette = palette
        )
        // The body field is capped so a 1000-character prompt stays a
        // card, not a wall: the sheet itself scrolls.
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(palette.elevated)
                .padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            BasicTextField(
                value = content,
                onValueChange = onContentChange,
                textStyle = TextStyle(fontSize = 15.sp, color = palette.text),
                cursorBrush = SolidColor(palette.accent),
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 66.dp, max = 132.dp),
                decorationBox = { inner ->
                    Box {
                        if (content.isEmpty()) {
                            Text(text = "正文（点一下写进输入框）", fontSize = 15.sp, color = palette.muted)
                        }
                        inner()
                    }
                }
            )
        }
        Text(
            text = "${content.trim().length} / $QUICK_PHRASE_CONTENT_MAX",
            fontSize = 11.5.sp,
            color = if (content.trim().length > QUICK_PHRASE_CONTENT_MAX) palette.danger else palette.muted
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = "点一下直接发送", fontSize = 14.sp, color = palette.text)
                Text(
                    text = "关闭时只写进草稿，等你补一句再发",
                    fontSize = 11.5.sp, color = palette.muted
                )
            }
            PaletteSwitch(checked = autoSend, palette = palette, onCheckedChange = onAutoSendChange)
        }
        if (error.isNotEmpty()) {
            Text(text = error, fontSize = 12.5.sp, color = palette.danger)
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            PillButton(
                label = "保存", height = 38.dp, bg = palette.accent, fg = palette.accentFG,
                modifier = Modifier.weight(1f)
            ) { onSave() }
            PillButton(
                label = "取消", height = 38.dp, bg = palette.elevated, fg = palette.text,
                modifier = Modifier.weight(1f)
            ) { onCancel() }
        }
    }
}
