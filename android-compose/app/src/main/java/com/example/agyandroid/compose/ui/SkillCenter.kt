package com.example.agyandroid.compose.ui

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ComputerSkill
import com.example.agyandroid.compose.data.Source
import kotlinx.coroutines.CancellationException

private const val SKILL_PREFS = "skill-picker"

/** Leading skill trigger parsed from a user message or restored draft. */
internal data class ParsedSkillPrompt(val name: String, val body: String)

// Anchored strictly to the start of the text (\A, never multiline (?m)) so
// ordinary prose mentioning the same phrase mid-message is never altered.
// Also matches a bare trigger without trailing newline (e.g. skill + image
// with empty text, where SendCircle's trim() stripped the newline).
private val leadingSkillTrigger = Regex("""\A请使用 ([a-zA-Z0-9_][a-zA-Z0-9_.-]{0,95}) 技能：(?:\r?\n([\s\S]*)|[ \t]*\z)""")

internal fun extractLeadingSkill(text: String): ParsedSkillPrompt? {
    val m = leadingSkillTrigger.matchEntire(text) ?: return null
    val name = m.groupValues[1]
    val body = m.groupValues[2]
    return ParsedSkillPrompt(name = name, body = body)
}

internal fun skillPrompt(name: String?, body: String): String {
    val cleanBody = extractLeadingSkill(body)?.body ?: body
    return if (name == null) cleanBody else "请使用 $name 技能：\n$cleanBody"
}

internal fun skillDisplay(text: String): String {
    val parsed = extractLeadingSkill(text) ?: return text
    return if (parsed.body.isEmpty()) "技能 · ${parsed.name}" else "技能 · ${parsed.name}\n${parsed.body}"
}

internal fun parseRecentSkills(raw: String?): List<String> =
    raw.orEmpty().split(",").map { it.trim() }.filter { it.isNotEmpty() }.distinct()

internal fun addRecentSkill(existing: List<String>, name: String, maxCount: Int = 12): List<String> =
    (listOf(name.trim()) + existing).filter { it.isNotEmpty() }.distinct().take(maxCount)

internal fun recordRecentSkill(ctx: Context, name: String) {
    val prefs: SharedPreferences = ctx.getSharedPreferences(SKILL_PREFS, Context.MODE_PRIVATE)
    val updated = addRecentSkill(parseRecentSkills(prefs.getString("recent", "")), name)
    prefs.edit().putString("recent", updated.joinToString(",")).apply()
}

/** Compact pill shown above the composer text field when a computer skill is armed. */
@Composable
internal fun SkillTagStrip(name: String, palette: Palette, onRemove: () -> Unit) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.subtle)
            .border(0.5.dp, palette.borderFloat, RoundedCornerShape(999.dp))
            .padding(start = 10.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Icon(
            imageVector = AppIcons.Spark,
            contentDescription = null,
            tint = palette.accent,
            modifier = Modifier.size(14.dp)
        )
        Text(
            text = "技能 · $name",
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Medium,
            color = palette.accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false)
        )
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .clickable { onRemove() },
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = AppIcons.Close,
                contentDescription = "移除技能",
                tint = palette.secondary,
                modifier = Modifier.size(12.dp)
            )
        }
    }
}

@Composable
internal fun SkillCenter(
    controller: AppController,
    source: Source,
    cid: String?,
    initial: String,
    p: Palette,
    close: () -> Unit,
    choose: (String) -> Unit
) {
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences(SKILL_PREFS, Context.MODE_PRIVATE) }
    var query by remember { mutableStateOf(initial) }
    var category by remember { mutableStateOf("全部") }
    var favorites by remember { mutableStateOf(prefs.getStringSet("favorites", emptySet()).orEmpty().toSet()) }
    val recent = remember { parseRecentSkills(prefs.getString("recent", "")) }
    var list by remember { mutableStateOf<List<ComputerSkill>?>(null) }
    var failure by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }
    var detail by remember { mutableStateOf("") }
    LaunchedEffect(reload) {
        failure = false
        list = null
        try {
            // Initial open uses the bridge's 15s cache for fast opening;
            // tapping 刷新 explicitly forces a fresh disk rescan.
            list = controller.api.skills(source, cid, refresh = reload > 0)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failure = true
        }
    }
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = p.canvas, contentColor = p.text, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().imePadding().padding(18.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("电脑技能", fontSize = 22.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = { controller.haptic(); reload++ }) { Text("刷新") }
                    TextButton(onClick = close) { Text("关闭") }
                }
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("搜索名称或描述") },
                    textStyle = TextStyle(color = p.text)
                )
                val tabs = if (cid.isNullOrBlank()) {
                    listOf("全部", "收藏", "最近", "个人", "Gemini", "内置")
                } else {
                    listOf("全部", "收藏", "最近", "项目", "个人", "Gemini", "内置")
                }
                Row(Modifier.horizontalScroll(rememberScrollState())) {
                    for (key in tabs) {
                        TextButton(onClick = { category = key }) {
                            Text(key, color = if (category == key) p.accent else p.secondary)
                        }
                    }
                }
                Text("点名称查看详情。选用后可继续编辑，执行取决于电脑端环境。", color = p.secondary, fontSize = 12.sp)
                val needle = query.trim()
                val hits = list.orEmpty().filter {
                    (needle.isEmpty() || (it.name + " " + it.description).contains(needle, ignoreCase = true)) && when (category) {
                        "全部" -> true
                        "收藏" -> it.name in favorites
                        "最近" -> it.name in recent
                        else -> it.origin == category
                    }
                }.let { if (category == "最近") it.sortedBy { v -> recent.indexOf(v.name) } else it }
                when {
                    failure -> Text("无法获取技能，请确认电脑已连接并运行 1.6.0 桥接。", color = p.danger)
                    list == null -> LinearProgressIndicator()
                    hits.isEmpty() -> Text("暂无匹配技能", color = p.secondary, modifier = Modifier.padding(top = 12.dp))
                }
                LazyColumn {
                    items(hits) { item ->
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clickable { detail = if (detail == item.name) "" else item.name }
                                .padding(vertical = 12.dp)
                        ) {
                            Text(item.name, fontSize = 17.sp, color = p.text)
                            Text(item.description, color = p.secondary, maxLines = if (detail == item.name) Int.MAX_VALUE else 2)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(item.origin, color = p.muted, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    controller.haptic()
                                    favorites = if (item.name in favorites) favorites - item.name else favorites + item.name
                                    prefs.edit().putStringSet("favorites", favorites).apply()
                                }) { Text(if (item.name in favorites) "取消收藏" else "收藏") }
                                Button(onClick = {
                                    controller.haptic()
                                    recordRecentSkill(ctx, item.name)
                                    choose(item.name)
                                }) { Text("选用") }
                            }
                        }
                        HorizontalDivider(color = p.hairline)
                    }
                }
            }
        }
    }
}
