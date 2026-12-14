package com.example.agyandroid.compose.ui

import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Surface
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.agyandroid.compose.data.TodoStep
import com.example.agyandroid.compose.data.todoStepStatus

/**
 * What the collapsed bar says, computed without any Compose so the rules
 * are JVM-testable.
 *
 * - [done] counts only `done` rows; it is the number the bar prints as
 *   "done/total", so it never flatters a skipped step.
 * - [finished] counts `done` + `skipped`: a plan whose remaining rows were
 *   skipped is over (the bar collapses and says so). A `failed` row is NOT
 *   finished — a broken step must stay visible.
 * - [headline] is the running step's title; with nothing running it says
 *   how many rows are left, and a fully finished plan says so outright.
 */
data class TodoSummary(
    val total: Int,
    val done: Int,
    val activeTitle: String,
    val headline: String,
    val finished: Boolean
)

fun summarizeTodoSteps(steps: List<TodoStep>): TodoSummary {
    val total = steps.size
    val statuses = steps.map { todoStepStatus(it) }
    val done = statuses.count { it == "done" }
    val finished = total > 0 && statuses.all { it == "done" || it == "skipped" }
    val activeTitle = steps.firstOrNull { todoStepStatus(it) == "in_progress" }
        ?.title?.trim().orEmpty()
    val headline = when {
        total == 0 -> ""
        finished -> "全部步骤已完成"
        activeTitle.isNotEmpty() -> activeTitle
        else -> "还剩 ${total - done} 步"
    }
    return TodoSummary(total, done, activeTitle, headline, finished)
}

/**
 * The header row's title for one bar state (v1.4.1, fix 1): the expanded
 * list already prints every step title, so repeating the running step in
 * the header directly above it reads as a duplicate. Expanded (and not
 * finished) the header becomes the neutral "执行步骤"; collapsed it is
 * the headline; finished always says so outright.
 */
fun todoBarHeaderTitle(summary: TodoSummary, expanded: Boolean): String = when {
    summary.finished -> "全部步骤已完成"
    expanded -> "执行步骤"
    else -> summary.headline
}

/**
 * Whether the todo bar occupies space above the composer at all.
 *
 * - No steps: nothing to say.
 * - Finished (every row done/skipped) and the turn is over: the bar has
 *   said its piece — hide it with zero placeholder, so a completed turn
 *   (or a reopened finished history) leaves the composer unobstructed.
 *   The next steps_update carrying unfinished rows brings it back.
 * - Anything else (work running, rows left, a failure to show, or the
 *   turn still active the moment it finished): keep showing.
 */
fun shouldShowTodoBar(steps: List<TodoStep>, turnActive: Boolean): Boolean {
    if (steps.isEmpty()) return false
    if (summarizeTodoSteps(steps).finished && !turnActive) return false
    return true
}

/**
 * The desktop turn's checklist, parked above the composer (问题 5).
 *
 * Collapsed it is one line — state icon, the running step's title (or
 * "全部步骤已完成"), the done/total counter and the expand chevron.
 * Expanded it lists every row, capped and scrollable so a long plan can
 * never push the composer off screen. An empty list draws nothing at all;
 * a plan that just finished collapses itself once, and the user can still
 * open it again.
 */
@Composable
fun TodoStepsBar(
    steps: List<TodoStep>,
    palette: Palette,
    turnActive: Boolean = false,
    modifier: Modifier = Modifier,
    // Keyed state: switching conversations must not carry one chat's
    // expand/collapse choice onto another's plan.
    conversationKey: Any = Unit
) {
    if (steps.isEmpty()) return
    if (!shouldShowTodoBar(steps, turnActive)) return
    val summary = summarizeTodoSteps(steps)
    // null = follow the plan (open while work is left, closed once it is
    // over); true/false = the user's explicit choice, which survives the
    // following steps_update until the plan finishes.
    var manual by remember(conversationKey) { mutableStateOf<Boolean?>(null) }
    val expanded = manual ?: !summary.finished
    // Finishing folds the bar once, even if it had been opened by hand.
    LaunchedEffect(summary.finished) {
        if (summary.finished) manual = null
    }

    Surface(
        shape = RoundedCornerShape(16.dp),
        color = palette.elevated,
        border = BorderStroke(0.5.dp, palette.borderFloat),
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { manual = !expanded },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Expanded: a static list glyph, not a second pulsing dot
                // stacked over the running row's own (v1.4.1).
                if (expanded && !summary.finished) {
                    StepGlyph(status = "pending", palette = palette)
                } else {
                    StepGlyph(status = headlineStatus(summary, steps), palette = palette)
                }
                Text(
                    text = todoBarHeaderTitle(summary, expanded),
                    fontSize = 12.5.sp,
                    fontWeight = if (summary.finished) FontWeight.Normal else FontWeight.Medium,
                    color = if (summary.finished) palette.muted else palette.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${summary.done}/${summary.total}",
                    fontSize = 11.5.sp,
                    color = palette.muted
                )
                Icon(
                    imageVector = if (expanded) AppIcons.ChevronUp else AppIcons.ChevronDown,
                    contentDescription = if (expanded) "收起步骤" else "展开步骤",
                    tint = palette.muted,
                    modifier = Modifier.size(14.dp)
                )
            }
            if (expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 200.dp)
                        .verticalScroll(rememberScrollState())
                        .padding(top = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    for (step in steps) {
                        TodoStepRow(step = step, palette = palette)
                    }
                }
            }
        }
    }
}

/** The glyph the collapsed row leads with: what the plan is doing now. */
private fun headlineStatus(summary: TodoSummary, steps: List<TodoStep>): String = when {
    summary.finished -> "done"
    summary.activeTitle.isNotEmpty() -> "in_progress"
    // Nothing running: a failed row is the most important thing to show.
    steps.any { todoStepStatus(it) == "failed" } -> "failed"
    else -> "pending"
}

@Composable
private fun TodoStepRow(step: TodoStep, palette: Palette) {
    val status = todoStepStatus(step)
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        StepGlyph(status = status, palette = palette)
        Text(
            text = step.title.ifBlank { "（未命名步骤）" },
            fontSize = 12.5.sp,
            color = when (status) {
                "in_progress" -> palette.text
                "failed" -> palette.danger
                "skipped" -> palette.muted
                "done" -> palette.secondary
                else -> palette.secondary
            },
            fontWeight = if (status == "in_progress") FontWeight.Medium else FontWeight.Normal,
            textDecoration = if (status == "done" || status == "skipped") {
                TextDecoration.LineThrough
            } else {
                null
            },
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )
    }
}

/**
 * One status mark. Shapes are drawn from primitives on purpose: they stay
 * crisp at 12dp and read without colour (hollow vs filled vs cross).
 *
 * The running step's pulse is a draw-phase alpha (read inside
 * [graphicsLayer], not in composition), so a live plan repaints one 9dp
 * circle instead of recomposing the bar 60 times a second.
 */
@Composable
private fun StepGlyph(status: String, palette: Palette) {
    Box(modifier = Modifier.size(14.dp), contentAlignment = Alignment.Center) {
        when (status) {
            "done" -> Icon(
                imageVector = AppIcons.Check, contentDescription = "已完成",
                tint = palette.success, modifier = Modifier.size(13.dp)
            )
            "in_progress" -> {
                val pulse = rememberInfiniteTransition(label = "todo-pulse")
                val alpha by pulse.animateFloat(
                    initialValue = 1f,
                    targetValue = 0.35f,
                    animationSpec = infiniteRepeatable(
                        tween(durationMillis = 900), RepeatMode.Reverse
                    ),
                    label = "todo-pulse-alpha"
                )
                Box(
                    modifier = Modifier
                        .size(9.dp)
                        .graphicsLayer { this.alpha = alpha }
                        .clip(CircleShape)
                        .background(palette.accent)
                )
            }
            "failed" -> Icon(
                imageVector = AppIcons.Close, contentDescription = "失败",
                tint = palette.danger, modifier = Modifier.size(12.dp)
            )
            "skipped" -> Box(
                modifier = Modifier
                    .width(10.dp)
                    .height(1.5.dp)
                    .background(palette.muted)
            )
            else -> Box(
                modifier = Modifier
                    .size(9.dp)
                    .border(1.2.dp, palette.muted, CircleShape)
            )
        }
    }
}
