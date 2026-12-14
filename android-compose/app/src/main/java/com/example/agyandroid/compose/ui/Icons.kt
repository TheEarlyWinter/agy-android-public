package com.example.agyandroid.compose.ui

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.unit.dp

// The app's single-color vector icons: the strokes of the visual reference
// (24x24, stroke-width 1.75, round caps and joins) plus the few the screens
// need beyond them. Each is drawn in the current text color through the
// tint at the call site, so a palette change recolors the whole app in the
// same frame — no per-density artwork, nothing drawn with symbols.
private fun fmt(v: Float): String =
    if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()

private fun circlePath(cx: Float, cy: Float, r: Float): String {
    val d = 2 * r
    return "M${fmt(cx - r)} ${fmt(cy)} a${fmt(r)} ${fmt(r)} 0 1 0 ${fmt(d)} 0 a${fmt(r)} ${fmt(r)} 0 1 0 ${fmt(-d)} 0"
}

private fun roundedRectPath(x: Float, y: Float, w: Float, h: Float, r: Float): String {
    val hw = w - 2 * r
    val hh = h - 2 * r
    return "M${fmt(x + r)} ${fmt(y)} h${fmt(hw)} a${fmt(r)} ${fmt(r)} 0 0 1 ${fmt(r)} ${fmt(r)} " +
        "v${fmt(hh)} a${fmt(r)} ${fmt(r)} 0 0 1 ${fmt(-r)} ${fmt(r)} h${fmt(-hw)} " +
        "a${fmt(r)} ${fmt(r)} 0 0 1 ${fmt(-r)} ${fmt(-r)} v${fmt(-hh)} a${fmt(r)} ${fmt(r)} 0 0 1 ${fmt(r)} ${fmt(-r)} Z"
}

private fun strokeIcon(name: String, vararg paths: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for (path in paths) {
            addPath(
                pathData = PathParser().parsePathString(path).toNodes(),
                pathFillType = PathFillType.NonZero,
                name = "",
                fill = null,
                stroke = SolidColor(Color.Black),
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                strokeLineMiter = 4f,
                strokeAlpha = 1f,
                fillAlpha = 1f
            )
        }
    }.build()

private fun filledIcon(name: String, vararg paths: String): ImageVector =
    ImageVector.Builder(name, 24.dp, 24.dp, 24f, 24f).apply {
        for (path in paths) {
            addPath(
                pathData = PathParser().parsePathString(path).toNodes(),
                pathFillType = PathFillType.NonZero,
                name = "",
                fill = SolidColor(Color.Black),
                stroke = null,
                strokeLineWidth = 1.75f,
                strokeLineCap = StrokeCap.Round,
                strokeLineJoin = StrokeJoin.Round,
                strokeLineMiter = 4f,
                strokeAlpha = 1f,
                fillAlpha = 1f
            )
        }
    }.build()

object AppIcons {
    val Back: ImageVector = strokeIcon("back", "M15 18l-6-6 6-6")
    val ChevronRight: ImageVector = strokeIcon("chevron-right", "M9 18l6-6-6-6")
    val ChevronDown: ImageVector = strokeIcon("chevron-down", "M6 9l6 6 6-6")
    // Find-bar stepping and dismissal (v1.2.0): real vectors, so no text
    // arrow or multiplication-sign glyph is used as a fake icon.
    val ChevronUp: ImageVector = strokeIcon("chevron-up", "M18 15l-6-6-6 6")
    val Close: ImageVector = strokeIcon("close", "M6 6l12 12", "M18 6L6 18")
    val Search: ImageVector = strokeIcon("search", circlePath(11f, 11f, 7f), "M20 20l-3.5-3.5")
    val Desktop: ImageVector = strokeIcon(
        "desktop",
        roundedRectPath(3f, 4f, 18f, 12f, 2f), "M8 20h8", "M12 16v4"
    )
    val Terminal: ImageVector = strokeIcon("terminal", "M4 17l6-5-6-5", "M12 19h8")
    val Settings: ImageVector = strokeIcon(
        "settings",
        circlePath(12f, 12f, 3f),
        "M19.4 15a1.65 1.65 0 0 0 .33 1.82l.06.06a2 2 0 1 1-2.83 2.83l-.06-.06a1.65 1.65 0 0 0-1.82-.33 1.65 1.65 0 0 0-1 1.51V21a2 2 0 1 1-4 0v-.09A1.65 1.65 0 0 0 9 19.4a1.65 1.65 0 0 0-1.82.33l-.06.06a2 2 0 1 1-2.83-2.83l.06-.06a1.65 1.65 0 0 0 .33-1.82 1.65 1.65 0 0 0-1.51-1H3a2 2 0 1 1 0-4h.09A1.65 1.65 0 0 0 4.6 9a1.65 1.65 0 0 0-.33-1.82l-.06-.06a2 2 0 1 1 2.83-2.83l.06.06a1.65 1.65 0 0 0 1.82.33H9a1.65 1.65 0 0 0 1-1.51V3a2 2 0 1 1 4 0v.09a1.65 1.65 0 0 0 1 1.51 1.65 1.65 0 0 0 1.82-.33l.06-.06a2 2 0 1 1 2.83 2.83l-.06.06a1.65 1.65 0 0 0-.33 1.82V9c.26.6.85 1 1.51 1H21a2 2 0 1 1 0 4h-.09a1.65 1.65 0 0 0-1.51 1z"
    )
    val Clock: ImageVector = strokeIcon("clock", circlePath(12f, 12f, 9f), "M12 7v5l3 2")
    val Compose: ImageVector = strokeIcon("compose", "M12 20h9", "M16.5 3.5a2.12 2.12 0 1 1 3 3L7 19l-4 1 1-4Z")
    val Folder: ImageVector = strokeIcon(
        "folder",
        "M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7z"
    )
    val Plus: ImageVector = strokeIcon("plus", "M12 5v14", "M5 12h14")
    val Brain: ImageVector = strokeIcon(
        "brain",
        "M9.5 4a3.5 3.5 0 0 0-3.3 4.6A3.2 3.2 0 0 0 5 11.2a3.3 3.3 0 0 0 1.4 2.7A3.5 3.5 0 0 0 9.5 19H11V4H9.5z",
        "M14.5 4a3.5 3.5 0 0 1 3.3 4.6A3.2 3.2 0 0 1 19 11.2a3.3 3.3 0 0 1-1.4 2.7A3.5 3.5 0 0 1 14.5 19H13V4h1.5z"
    )
    val Spark: ImageVector = strokeIcon("spark", "M12 3l2.2 6.8L21 12l-6.8 2.2L12 21l-2.2-6.8L3 12l6.8-2.2Z")
    val SendUp: ImageVector = strokeIcon("send-up", "M12 19V5", "M5 12l7-7 7 7")
    val ScrollDown: ImageVector = strokeIcon("scroll-down", "M12 5v14", "M19 12l-7 7-7-7")
    val ConsoleBolt: ImageVector = strokeIcon("console-bolt", "M13 2L4 14h7l-1 8 9-12h-7l1-8z")
    val Gallery: ImageVector = strokeIcon(
        "gallery",
        roundedRectPath(3f, 3f, 18f, 18f, 3f),
        circlePath(8.5f, 8.5f, 1.5f),
        "M21 15l-5-5L5 21"
    )
    /** v1.5.0 camera capture entry: body, lens and the top shoe. */
    val Camera: ImageVector = strokeIcon(
        "camera",
        roundedRectPath(3f, 7f, 18f, 13f, 3f),
        circlePath(12f, 13.5f, 3.6f),
        "M8 7l1.4-2.6h5.2L16 7"
    )
    val QrScan: ImageVector = strokeIcon(
        "qr-scan",
        "M3 7V5a2 2 0 0 1 2-2h2",
        "M17 3h2a2 2 0 0 1 2 2v2",
        "M21 17v2a2 2 0 0 1-2 2h-2",
        "M7 21H5a2 2 0 0 1-2-2v-2",
        roundedRectPath(7f, 7f, 4f, 4f, 0.5f),
        roundedRectPath(13f, 7f, 4f, 4f, 0.5f),
        roundedRectPath(7f, 13f, 4f, 4f, 0.5f),
        "M13 13h4v4h-4z"
    )
    val Paw: ImageVector = strokeIcon(
        "paw",
        circlePath(8f, 8.5f, 1.6f),
        circlePath(12f, 6.5f, 1.6f),
        circlePath(16f, 8.5f, 1.6f),
        "M7.5 15.5c0-2.2 2-4 4.5-4s4.5 1.8 4.5 4c0 1.4-1.2 2.5-2.7 2.5-.8 0-1.3-.3-1.8-.3s-1 .3-1.8.3c-1.5 0-2.7-1.1-2.7-2.5z"
    )
    val Appearance: ImageVector = ImageVector.Builder("appearance", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = PathParser().parsePathString("M12 3a9 9 0 0 0 0 18V3z").toNodes(),
            pathFillType = PathFillType.NonZero,
            name = "",
            fill = SolidColor(Color.Black),
            stroke = null,
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            strokeLineMiter = 4f,
            strokeAlpha = 1f,
            fillAlpha = 0.16f
        )
        addPath(
            pathData = PathParser().parsePathString(circlePath(12f, 12f, 9f)).toNodes(),
            pathFillType = PathFillType.NonZero,
            name = "",
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            strokeLineMiter = 4f,
            strokeAlpha = 1f,
            fillAlpha = 1f
        )
        addPath(
            pathData = PathParser().parsePathString("M12 3v18").toNodes(),
            pathFillType = PathFillType.NonZero,
            name = "",
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            strokeLineMiter = 4f,
            strokeAlpha = 1f,
            fillAlpha = 1f
        )
    }.build()
    val Check: ImageVector = strokeIcon("check", "M20 6L9 17l-5-5")
    val File: ImageVector = strokeIcon(
        "file",
        "M14 2H6a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8z",
        "M14 2v6h6",
        "M8 13h8",
        "M8 17h5"
    )
    val Code: ImageVector = strokeIcon("code", "M16 18l6-6-6-6", "M8 6l-6 6 6 6")
    val Stop: ImageVector = filledIcon("stop", roundedRectPath(6f, 6f, 12f, 12f, 2.5f))
    val Dots: ImageVector = filledIcon(
        "dots",
        circlePath(6f, 12f, 1.4f),
        circlePath(12f, 12f, 1.4f),
        circlePath(18f, 12f, 1.4f)
    )
    val Wifi: ImageVector = ImageVector.Builder("wifi", 24.dp, 24.dp, 24f, 24f).apply {
        addPath(
            pathData = PathParser().parsePathString("M5 12.55a11 11 0 0 1 14.08 0").toNodes(),
            pathFillType = PathFillType.NonZero, name = "", fill = null,
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            strokeLineMiter = 4f, strokeAlpha = 1f, fillAlpha = 1f
        )
        addPath(
            pathData = PathParser().parsePathString("M8.53 16.11a6 6 0 0 1 6.95 0").toNodes(),
            pathFillType = PathFillType.NonZero, name = "", fill = null,
            stroke = SolidColor(Color.Black), strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            strokeLineMiter = 4f, strokeAlpha = 1f, fillAlpha = 1f
        )
        addPath(
            pathData = PathParser().parsePathString(circlePath(12f, 19.5f, 1f)).toNodes(),
            pathFillType = PathFillType.NonZero, name = "", fill = SolidColor(Color.Black),
            stroke = null, strokeLineWidth = 1.75f,
            strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round,
            strokeLineMiter = 4f, strokeAlpha = 1f, fillAlpha = 1f
        )
    }.build()
    val Copy: ImageVector = strokeIcon(
        "copy",
        roundedRectPath(9f, 9f, 11f, 11f, 2f),
        "M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1"
    )
    val Shrink: ImageVector = strokeIcon(
        "shrink",
        "M4 9h5V4", "M20 9h-5V4", "M4 15h5v5", "M20 15h-5v5"
    )

    // -- Companion home (phase 10, 10.2.2) ---------------------------------
    /** Left-hand circle: every conversation, as two overlapping bubbles. */
    val Bubbles: ImageVector = strokeIcon(
        "bubbles",
        "M20 14.5a3.5 3.5 0 0 1-3.5 3.5H10l-4 3v-3H6a3.5 3.5 0 0 1-3.5-3.5V7A3.5 3.5 0 0 1 6 3.5h10.5A3.5 3.5 0 0 1 20 7z",
        "M8 9h7",
        "M8 12.5h4"
    )
    /** Right-hand stopwatch behind the running-tasks sheet. */
    val Stopwatch: ImageVector = strokeIcon(
        "stopwatch",
        circlePath(12f, 13.5f, 7.5f),
        "M12 10v3.5l2.2 2.2",
        "M9 2.5h6",
        "M12 2.5v2"
    )
    /** Right-hand settings shortcut: a person outline, not a gear. */
    val Person: ImageVector = strokeIcon(
        "person",
        circlePath(12f, 8f, 3.8f),
        "M4.8 20.2a7.2 7.2 0 0 1 14.4 0"
    )
    /** "Nothing running": a circle with a tick inside it. */
    val CircleCheck: ImageVector = strokeIcon(
        "circle-check",
        circlePath(12f, 12f, 8.6f),
        "M8.2 12.2l2.6 2.6 5-5.2"
    )
    /** v1.5.0 (F5): a pushpin, for a session row pinned to the top. */
    val Pin: ImageVector = strokeIcon(
        "pin",
        "M12 17v5",
        "M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"
    )
    /** v1.5.0 (F5): an archive box, for the soft-hide action and its segment. */
    val Archive: ImageVector = strokeIcon(
        "archive",
        "M4 8v11a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8",
        "M2 3h20v5H2z",
        "M10 12h4"
    )
    /** "Start over": the arc-and-arrow of a refresh, for the launch binding. */
    val Refresh: ImageVector = strokeIcon(
        "refresh",
        "M20 5.5v5h-5",
        "M19.3 14a7.5 7.5 0 1 1-1.6-7.2l2.3 2.2"
    )
    /** Shortcuts (v1.5.0 F8): a paper tag, for the phrase lists. */
    val Tag: ImageVector = strokeIcon(
        "tag",
        "M20.6 13.4l-7.2 7.2a2 2 0 0 1-2.8 0L3 13V3h10l7.6 7.6a2 2 0 0 1 0 2.8z",
        circlePath(7.4f, 7.4f, 0.9f)
    )
}
