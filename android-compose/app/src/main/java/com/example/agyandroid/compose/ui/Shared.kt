package com.example.agyandroid.compose.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import coil3.compose.AsyncImage
import com.example.agyandroid.compose.R
import com.example.agyandroid.compose.data.Artifact
import com.example.agyandroid.compose.data.ArtifactKind
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.SessionSummary
import java.io.File
import java.util.Calendar

/** How long until a quota window resets, in the words a phone uses. */
fun shortDuration(ms: Long): String = when {
    ms < 60_000 -> "${ms / 1000} 秒"
    ms < 3_600_000 -> "${ms / 60_000} 分钟"
    ms < 48 * 3_600_000L -> "${ms / 3_600_000} 小时"
    else -> "${ms / (24 * 3_600_000L)} 天"
}

/** A timestamp the way a chat app writes it. */
fun ago(ms: Long, nowMs: Long = System.currentTimeMillis()): String {
    if (ms <= 0) return ""
    val d = nowMs - ms
    return when {
        d < 60_000 -> "刚刚"
        d < 3_600_000 -> "${d / 60_000} 分钟前"
        d < 24 * 3_600_000L -> "${d / 3_600_000} 小时前"
        d < 48 * 3_600_000L -> "昨天"
        d < 7 * 24 * 3_600_000L -> "${d / (24 * 3_600_000L)} 天前"
        else -> {
            val cal = Calendar.getInstance().apply { timeInMillis = ms }
            "%02d-%02d".format(cal.get(Calendar.MONTH) + 1, cal.get(Calendar.DAY_OF_MONTH))
        }
    }
}

fun sameDay(ms: Long, nowMs: Long = System.currentTimeMillis()): Boolean {
    if (ms <= 0) return false
    val a = Calendar.getInstance().apply { timeInMillis = ms }
    val b = Calendar.getInstance().apply { timeInMillis = nowMs }
    return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
        a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
}

/** Token counts the way a person reads them: 294K, 1.20M. */
fun tokens(n: Int): String = when {
    n >= 1_000_000 -> "%.2fM".format(n / 1_000_000.0)
    n >= 1000 -> "%.1fK".format(n / 1000.0)
    else -> n.toString()
}

fun pct(v: Double): String = "%.1f%%".format(v)

fun clamp01(v: Double): Double = v.coerceIn(0.0, 1.0)

fun barLabel(n: Int): String = if (n >= 1000) ((n + 500) / 1000).toString() else n.toString()

/** The file's kind in three letters, which every font on the phone has. */
fun kindLabel(f: Artifact): String {
    val name = f.name.lowercase()
    val dot = name.lastIndexOf('.')
    if (dot >= 0 && dot + 1 < name.length) {
        val ext = name.substring(dot + 1)
        return ext.take(4).uppercase()
    }
    return when (f.kind) {
        ArtifactKind.Image -> "IMG"
        ArtifactKind.Html -> "HTML"
        ArtifactKind.Pdf -> "PDF"
        ArtifactKind.Text -> "FILE"
    }
}

fun bytesLabel(n: Long): String = when {
    n >= (1L shl 20) -> "%.1f MB".format(n / (1L shl 20).toDouble())
    n >= (1L shl 10) -> "${((n + 512) shr 10)} KB"
    else -> "$n B"
}

/** ACP modes in the two words a phone shows. */
fun modeLabelText(mode: String): String = when (mode) {
    "default" -> "默认"
    "accept-edits" -> "接受改动"
    "plan" -> "规划"
    else -> mode
}

/** Thought levels in one word. */
fun thoughtLabel(level: String): String = when (level) {
    "low" -> "低"
    "medium" -> "中"
    "high" -> "高"
    "xhigh" -> "极高"
    else -> level
}

fun statusLabel(status: String): String = when (status) {
    "pending" -> "等待"
    "in_progress" -> "进行中"
    "completed" -> "完成"
    "failed" -> "失败"
    else -> status
}

/**
 * The assistant's round badge.
 *
 * With a readable custom picture it draws that picture (round-cropped);
 * without one it draws the built-in companion art instead of the old
 * accent disc with an initial — [thinking] picks the thinking frame while
 * a turn is being produced. Both paths share the same [CircleShape] and a
 * theme-coloured backdrop, so the badge has no white edge in the dark
 * cream theme nor a hard ring in the day one.
 *
 * [aiName] is kept for callers and only used as the accessibility label;
 * an empty name falls back to "伴侣".
 */
@Composable
fun AvatarView(
    palette: Palette,
    aiName: String,
    avatarPath: String,
    size: androidx.compose.ui.unit.Dp,
    thinking: Boolean = false
) {
    val file = remember(avatarPath) {
        avatarPath.takeIf { it.isNotBlank() }?.let { File(it) }?.takeIf { it.isFile }
    }
    val label = aiName.trim().ifEmpty { "伴侣" }
    Box(
        modifier = Modifier
            .size(size)
            .clip(CircleShape)
            // Theme backdrop under the art: transparent edges of the
            // built-in frames (and a picture with alpha) sit on the app's
            // own surface instead of on white.
            .background(palette.subtle)
    ) {
        if (file != null) {
            AsyncImage(
                model = file,
                contentDescription = label,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
            )
        } else {
            Image(
                painter = painterResource(
                    if (thinking) R.drawable.avatar_companion_thinking else R.drawable.avatar_companion_idle
                ),
                contentDescription = label,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .size(size)
                    .clip(CircleShape)
            )
        }
    }
}

/** The best name a session row has. */
fun sessionRowTitle(row: SessionSummary): String {
    val title = row.title.trim()
    if (title.isNotEmpty()) return title
    if (row.cwd.isNotEmpty()) {
        val trimmed = row.cwd.trimEnd('/', '\\')
        val cut = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
        return if (cut >= 0 && cut + 1 < trimmed.length) trimmed.substring(cut + 1) else trimmed
    }
    return if (row.cid.length > 8) row.cid.substring(0, 8) else row.cid
}

/** The thinking strip's label: folded count in characters. */
fun thoughtCharCount(text: String): Int = text.length
