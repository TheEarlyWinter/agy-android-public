package com.example.agyandroid.compose.ui

import android.content.Context
import android.os.PowerManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ConnState
import com.example.agyandroid.compose.data.ContextStats
import com.example.agyandroid.compose.data.MonitorStatus
import com.example.agyandroid.compose.data.Quota
import com.example.agyandroid.compose.data.QuotaWindow

// Phase 10, step 10.4: the console's four cards, written once here so the
// monitor tab and the chat drawer can render the same snapshot. Every value
// comes from the existing MonitorStatus the bridge already sends; nothing
// in this file starts a request or keeps state of its own beyond the
// expanded bar pick, so the two hosts cannot drift apart.

/** The context window the bridge reports, with the 512K fallback. */
fun contextLimitOf(ctx: ContextStats): Int = if (ctx.limit > 0) ctx.limit else 512000

/** How full the window is, as a 0..1 fraction of [contextLimitOf]. */
fun contextUsageFraction(ctx: ContextStats): Float =
    clamp01(if (ctx.usagePct > 0) ctx.usagePct / 100.0 else ctx.lastCtx.toDouble() / contextLimitOf(ctx))
        .toFloat()

/** How much of that fill came from the cache, as a 0..1 fraction. */
fun cacheShareFraction(ctx: ContextStats): Float =
    clamp01(if (ctx.cacheSharePct > 0) ctx.cacheSharePct / 100.0 else 0.0).toFloat()

/** `164.1K / 512.0K 参考线` — the fill and the reference line it is read against. */
fun contextUsageLabel(ctx: ContextStats): String {
    val reference = if (contextLimitOf(ctx) >= 1_000_000) tokens(1_000_000) else tokens(512000)
    return "${tokens(ctx.lastCtx)} / $reference 参考线"
}

/** The right-hand edge of the bar: the window's own ceiling. */
fun contextCeilingLabel(ctx: ContextStats): String =
    if (contextLimitOf(ctx) >= 1_000_000) tokens(1_000_000) else tokens(512000)

/** The badge: 预热中 while warming up, else the last hop's hit rate. */
fun hitRateLabel(ctx: ContextStats): String =
    if (ctx.warmup) "预热中" else pct(ctx.lastHitRate)

/**
 * How long until one quota window resets, in the words a phone uses. The
 * absolute stamp wins; the host's own text is only the fallback for a
 * bridge that sends no stamp at all.
 */
fun quotaResetLabel(window: QuotaWindow?, nowMs: Long = System.currentTimeMillis()): String {
    if (window == null) return ""
    if (window.resetAtMs > 0) {
        val delta = window.resetAtMs - nowMs
        return if (delta <= 0) "即将重置" else "${shortDuration(delta)}后重置"
    }
    val raw = window.resetAt.trim()
    return when {
        raw.isEmpty() -> ""
        raw.endsWith("后") || raw == "即将" -> "${raw}重置"
        else -> "重置 $raw"
    }
}

/** The quota card's error/staleness footnote, empty when the data is fresh. */
fun quotaNoteLabel(quota: Quota?): String = when {
    quota == null -> ""
    quota.stale -> "（上一次的数据）"
    else -> ""
}

/**
 * Card 1: the host itself — who it is, whether it answers right now, over
 * which line, and whether the two things that keep it reachable in the
 * background are actually on. The whole card opens settings.
 */
@Composable
fun MonitorHostCard(
    controller: AppController,
    palette: Palette,
    onOpenSettings: () -> Unit
) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val online = state.conn == ConnState.Online
    val route = controller.api.activeRoute()?.label().orEmpty()
    val batteryExempt = remember(state.conn) { batteryExemptNow(context) }
    GroupCard(palette, modifier = Modifier.clickable { onOpenSettings() }) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 15.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "宿主机 · ${controller.hostDisplayName()}",
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                MonitorPill(
                    text = hostStateLabel(online, route),
                    color = if (online) palette.success else palette.muted,
                    palette = palette
                )
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(text = "HMAC · 证书锁定", fontSize = 12.5.sp, color = palette.muted)
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = keepAliveLabel(flags.keepAliveRunning, batteryExempt),
                    fontSize = 12.5.sp,
                    color = if (flags.keepAliveRunning && batteryExempt) palette.secondary else palette.warning
                )
            }
        }
    }
}

/** `已连接 · 公网` / `未连接`. */
fun hostStateLabel(online: Boolean, route: String): String =
    if (!online) "未连接" else if (route.isEmpty()) "已连接" else "已连接 · $route"

/** The background-survival line: both gates have to be open. */
fun keepAliveLabel(keepAliveRunning: Boolean, batteryExempt: Boolean): String = when {
    keepAliveRunning && batteryExempt -> "后台保活运行中"
    keepAliveRunning -> "保活运行中 · 电池未放行"
    batteryExempt -> "保活未运行 · 电池已放行"
    else -> "保活未运行 · 电池未放行"
}

/** Whether the system's battery optimiser currently leaves this app alone. */
private fun batteryExemptNow(context: Context): Boolean = runCatching {
    (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
        ?.isIgnoringBatteryOptimizations(context.packageName) == true
}.getOrDefault(false)

/** The small neutral capsule the cards use for a value. */
@Composable
fun MonitorPill(text: String, palette: Palette, color: Color) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(palette.subtle)
            .padding(horizontal = 9.dp, vertical = 3.dp)
    ) {
        Text(
            text = text,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = color,
            maxLines = 1
        )
    }
}

/**
 * Card 2: context and cache. [sourceTag] names which conversation the
 * numbers belong to (`desktop · 11111111`), because the monitor tab may be
 * showing the fallback conversation when the home one is still blank.
 */
@Composable
fun MonitorContextCard(snapshot: MonitorStatus?, sourceTag: String, palette: Palette) {
    GroupCard(palette) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val ctx = snapshot?.context
            if (snapshot == null || ctx == null) {
                Text(
                    text = "上下文与缓存",
                    fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text
                )
                Text(
                    text = snapshot?.error?.takeIf { it.isNotEmpty() } ?: "还没有快照，进入会话后会自动拉一次。",
                    fontSize = 12.sp, color = palette.muted, maxLines = 3
                )
                return@Column
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "上下文与缓存",
                    fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                    modifier = Modifier.weight(1f)
                )
                MonitorPill(text = hitRateLabel(ctx), color = palette.secondary, palette = palette)
            }
            ContextBar(ctx, palette)
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(text = "0", fontSize = 11.sp, color = palette.muted)
                Spacer(modifier = Modifier.weight(1f))
                Text(text = contextUsageLabel(ctx), fontSize = 11.sp, color = palette.muted)
                Spacer(modifier = Modifier.weight(1f))
                Text(text = contextCeilingLabel(ctx), fontSize = 11.sp, color = palette.muted)
            }
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                MonitorStatCell("本轮命中", hitRateLabel(ctx), palette, Modifier.weight(1f))
                MonitorStatCell("整场命中", pct(ctx.sessionHitRate), palette, Modifier.weight(1f))
                MonitorStatCell("压缩次数", ctx.compactions.toString(), palette, Modifier.weight(1f))
                MonitorStatCell("对话轮次", ctx.turns.toString(), palette, Modifier.weight(1f))
            }
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(7.dp).clip(RoundedCornerShape(999.dp))
                        .background(freshnessColor(snapshot, palette))
                )
                Spacer(modifier = Modifier.width(6.dp))
                Text(text = freshnessLabel(snapshot), fontSize = 11.5.sp, color = palette.muted)
                Spacer(modifier = Modifier.weight(1f))
                Text(text = sourceTag, fontSize = 11.5.sp, color = palette.muted, maxLines = 1)
            }
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(text = "缓存段", fontSize = 11.sp, color = palette.accent)
                Text(
                    text = "新输入段",
                    fontSize = 11.sp,
                    color = palette.accent.copy(alpha = 0.55f)
                )
                Spacer(modifier = Modifier.weight(1f))
                Text(
                    text = "${tokens(ctx.lastCtx)} / ${tokens(contextLimitOf(ctx))}",
                    fontSize = 11.sp, color = palette.muted
                )
            }
        }
    }
}

/** `缓存温热 · 30 秒前` — how fresh the window behind the numbers is. */
fun freshnessLabel(snapshot: MonitorStatus): String {
    val ctx = snapshot.context ?: return "还没有活动"
    if (ctx.lastActiveMs <= 0 || ctx.serverNowMs <= 0) return "还没有活动"
    val age = ctx.serverNowMs - ctx.lastActiveMs
    val word = when {
        age < 60_000 -> "缓存温热"
        age < 5 * 60_000 -> "缓存偏冷"
        else -> "缓存已冷"
    }
    return "$word · ${shortDuration(age)}前"
}

private fun freshnessColor(snapshot: MonitorStatus, palette: Palette): Color {
    val ctx = snapshot.context ?: return palette.muted
    if (ctx.lastActiveMs <= 0 || ctx.serverNowMs <= 0) return palette.muted
    val age = ctx.serverNowMs - ctx.lastActiveMs
    return when {
        age < 60_000 -> palette.success
        age < 5 * 60_000 -> palette.warning
        else -> palette.muted
    }
}

@Composable
private fun MonitorStatCell(
    label: String,
    value: String,
    palette: Palette,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(text = value, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = palette.text)
        Text(text = label, fontSize = 11.sp, color = palette.muted)
    }
}

/** The two-tone fill (cached then fresh) with the 512K reference hairline. */
@Composable
private fun ContextBar(ctx: ContextStats, palette: Palette) {
    val limit = contextLimitOf(ctx)
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(16.dp)
    ) {
        val trackY = 2.dp.toPx()
        val trackH = 8.dp.toPx()
        val radius = CornerRadius(4.dp.toPx(), 4.dp.toPx())
        drawRoundRect(
            color = palette.barTrack,
            topLeft = Offset(0f, trackY),
            size = Size(size.width, trackH),
            cornerRadius = radius
        )
        val usage = contextUsageFraction(ctx)
        if (usage > 0f) {
            val cachedWidth = size.width * minOf(cacheShareFraction(ctx), usage)
            val freshWidth = size.width * usage - cachedWidth
            drawRoundRect(
                color = palette.barPrimary,
                topLeft = Offset(0f, trackY),
                size = Size(cachedWidth, trackH),
                cornerRadius = radius
            )
            if (freshWidth > 0.5f) {
                drawRoundRect(
                    color = palette.barSecondary,
                    topLeft = Offset(cachedWidth, trackY),
                    size = Size(freshWidth, trackH),
                    cornerRadius = radius
                )
            }
        }
        val refFraction = (512000.0 / limit).toFloat()
        val refX = (size.width * refFraction).coerceAtMost(size.width - 1.5.dp.toPx())
        drawLine(
            color = palette.muted,
            start = Offset(refX, trackY - 3.dp.toPx()),
            end = Offset(refX, trackY + trackH + 3.dp.toPx()),
            strokeWidth = 1.dp.toPx()
        )
    }
}

/**
 * Card 3: the last ten turns' context, bars scaled between the window's own
 * minimum and maximum so a flat-but-large session still reads as a shape.
 * Tapping a bar opens its exact numbers underneath.
 */
@Composable
fun MonitorTurnChartCard(snapshot: MonitorStatus?, palette: Palette) {
    var picked by remember { mutableStateOf(-1) }
    val turns = snapshot?.context?.recent.orEmpty()
    GroupCard(palette) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "近 10 轮输入分布",
                    fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                    modifier = Modifier.weight(1f)
                )
                if (turns.isNotEmpty()) {
                    Text(
                        text = "峰值 ${tokens(turns.maxOf { it.ctx })}",
                        fontSize = 12.sp, color = palette.muted
                    )
                }
            }
            if (turns.isEmpty()) {
                Text(text = "还没有完成的轮次。", fontSize = 12.sp, color = palette.muted)
                return@Column
            }
            val low = turns.minOf { it.ctx }
            val high = turns.maxOf { it.ctx }
            val peakIndex = turns.indexOfFirst { it.ctx == high }
            Row(
                modifier = Modifier.fillMaxWidth().height(86.dp),
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                verticalAlignment = Alignment.Bottom
            ) {
                turns.forEachIndexed { index, turn ->
                    val fraction = if (high > low) (turn.ctx - low).toFloat() / (high - low).toFloat() else 1f
                    val barHeight = (14f + fraction * 50f).dp
                    val fill = if (index == peakIndex || index == picked) palette.barPrimary else palette.barSecondary
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .height(86.dp)
                            .clickable { picked = if (picked == index) -1 else index },
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Bottom
                    ) {
                        Text(
                            text = barLabel(turn.ctx),
                            fontSize = 9.5.sp, color = palette.muted, maxLines = 1
                        )
                        Spacer(modifier = Modifier.size(4.dp))
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(barHeight)
                                .clip(
                                    RoundedCornerShape(
                                        topStart = 6.dp, topEnd = 6.dp,
                                        bottomStart = 3.dp, bottomEnd = 3.dp
                                    )
                                )
                                .background(fill)
                        )
                    }
                }
            }
            if (picked in turns.indices) {
                val turn = turns[picked]
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.codeBlock)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    Text(
                        text = "第 ${turn.step} 轮 · 命中 ${pct(turn.hitRate)}",
                        fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = palette.text
                    )
                    Text(
                        text = "上下文 ${tokens(turn.ctx)} · 缓存 ${tokens(turn.cacheTok)} · " +
                            "新输入 ${tokens(turn.inTok)} · 输出 ${tokens(turn.outTok)}",
                        fontSize = 11.sp, color = palette.muted
                    )
                }
            }
        }
    }
}

/**
 * Card 4: the Gemini quota windows, with a manual refresh, plus the swarm
 * members when one is actually running.
 */
@Composable
fun MonitorQuotaCard(
    snapshot: MonitorStatus?,
    palette: Palette,
    refreshing: Boolean = false,
    onRefresh: () -> Unit
) {
    val quota = snapshot?.quota
    GroupCard(palette) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Gemini 配额",
                    fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                    modifier = Modifier.weight(1f)
                )
                PillButton(
                    label = if (refreshing) "刷新中" else "刷新",
                    height = 28.dp,
                    bg = palette.subtle,
                    fg = palette.secondary,
                    enabled = !refreshing,
                    onClick = onRefresh
                )
            }
            if (quota == null) {
                Text(text = "还没有拉到 agy usage。", fontSize = 12.sp, color = palette.muted)
            } else {
                if (quota.error.isNotEmpty()) {
                    Text(text = quota.error, fontSize = 11.sp, color = palette.warning, maxLines = 2)
                }
                QuotaWindowRow("5 小时窗口", quota.fiveHour, palette)
                QuotaWindowRow("每周额度", quota.weekly, palette)
                val note = quotaNoteLabel(quota)
                if (note.isNotEmpty()) {
                    Text(text = note, fontSize = 11.sp, color = palette.muted)
                }
            }
            if (snapshot != null && snapshot.swarmActive) {
                Hairline(palette)
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "活跃蜂群",
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                        modifier = Modifier.weight(1f)
                    )
                    MonitorPill(
                        text = snapshot.swarmMembers.size.toString(),
                        color = palette.secondary,
                        palette = palette
                    )
                }
                if (snapshot.swarmMembers.isEmpty()) {
                    Text(text = "有成员在跑，但没报上名字。", fontSize = 12.sp, color = palette.muted)
                } else {
                    for (member in snapshot.swarmMembers) {
                        Text(text = member, fontSize = 12.sp, color = palette.muted, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun QuotaWindowRow(label: String, window: QuotaWindow?, palette: Palette) {
    if (window == null) return
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(text = label, fontSize = 13.sp, color = palette.text, modifier = Modifier.weight(1f))
            Text(
                text = pct(window.remainingPct),
                fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.text
            )
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(7.dp)
                .clip(RoundedCornerShape(999.dp))
                .background(palette.barTrack)
        ) {
            val fraction = clamp01(window.remainingPct / 100.0).toFloat()
            if (fraction > 0f) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(fraction)
                        .clip(RoundedCornerShape(999.dp))
                        .background(palette.barPrimary)
                )
            }
        }
        val left = quotaResetLabel(window)
        if (left.isNotEmpty()) {
            Text(text = left, fontSize = 11.5.sp, color = palette.muted)
        }
    }
}

/**
 * The `source · cid前8位` tag both the card and the tab header use, so the
 * reader always knows which conversation the numbers belong to.
 */
fun monitorTargetTag(sourceWire: String, cid: String): String {
    if (sourceWire.isEmpty() && cid.isEmpty()) return ""
    val short = if (cid.length > 8) cid.substring(0, 8) else cid
    return listOf(sourceWire, short).filter { it.isNotEmpty() }.joinToString(" · ")
}

fun monitorSourceTag(snapshot: MonitorStatus): String =
    monitorTargetTag(snapshot.source, snapshot.cid)
