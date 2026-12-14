package com.example.agyandroid.compose.ui

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.PlatformTextStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

// Shared surface primitives, built from the palette: floating circle
// buttons, the full-width capsule segments, hairlines, the 20dp group
// cards and the 28dp fade strips. Flat elevated surface, diffuse shadow
// and at most a 0.5dp hairline — never a stock control's hard border.

/** What stands between the input island and the screen: when any of these is up, the island drops its cat ears. */
data class IslandChrome(
    val keyboard: Boolean = false,
    val approval: Boolean = false,
    val question: Boolean = false,
    val queued: Boolean = false,
    val offline: Boolean = false,
    val streaming: Boolean = false
) {
    fun collapsed(): Boolean = keyboard || approval || question || queued || offline

    /** Cat-ear height in dp: 0 when collapsed, streaming, or switched off. */
    fun earsHeight(on: Boolean): Float = if (!on || collapsed() || streaming) 0f else 14f
}

/** A floating circle button: elevated fill, hairline float border, soft shadow. */
@Composable
fun RoundIconButton(
    size: Dp,
    label: String,
    icon: ImageVector,
    iconSize: Dp,
    ink: Color,
    palette: Palette,
    showDot: Boolean = false,
    dotColor: Color = palette.accent,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .size(size)
            .shadow(2.dp, CircleShape)
            .clip(CircleShape)
            .background(palette.elevated)
            .border(0.5.dp, palette.borderFloat, CircleShape)
            .clickable { onClick() },
        contentAlignment = Alignment.Center
    ) {
        Icon(imageVector = icon, contentDescription = label, tint = ink, modifier = Modifier.size(iconSize))
        if (showDot) {
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = (size.value * 0.16f).dp, top = (size.value * 0.16f).dp)
                    .size(11.dp)
                    .clip(CircleShape)
                    .background(palette.elevated)
            )
            Box(
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(end = (size.value * 0.205f).dp, top = (size.value * 0.205f).dp)
                    .size(7.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
        }
    }
}

/**
 * The one count badge (v1.5.0): 今日 tab, 需要你处理 header, anywhere a
 * number stands for "things waiting".
 *
 * Both previous badges were a fixed 16 dp / 18 dp box with a default
 * `Text` inside. Material's default line height for 10.5–11 sp is about
 * 1.45 em comfortably more than the frame, and with font padding on, the
 * line box overflowed the box and the glyph sat high — the off-centre
 * digits in the screenshots. A single digit also carried 4–5 dp of
 * horizontal padding, so it was a lozenge while the frame was square.
 *
 * Here the line box is pinned to the font size, font padding is off, and
 * the text is centred inside a frame whose height is fixed and whose width
 * is exactly the height for one character (a true circle) and grows as a
 * capsule from two characters on. See [CountBadgeSpec].
 */
@Composable
fun CountBadge(
    count: Int,
    background: Color,
    modifier: Modifier = Modifier,
    contentColor: Color = Color.White,
    contentDescription: String? = null
) {
    val label = pendingBadgeLabel(count)
    if (label.isEmpty()) return
    val circle = CountBadgeSpec.isCircle(label)
    val sidePadding = CountBadgeSpec.horizontalPaddingDp(label)
    val fontSize = CountBadgeSpec.fontSizeSp(label).sp
    Box(
        modifier = modifier
            .height(CountBadgeSpec.HEIGHT_DP.dp)
            .then(
                if (circle) {
                    Modifier.width(CountBadgeSpec.HEIGHT_DP.dp)
                } else {
                    Modifier.widthIn(min = CountBadgeSpec.MIN_WIDTH_DP.dp)
                }
            )
            .clip(RoundedCornerShape(999.dp))
            .background(background)
            .then(
                if (sidePadding == 0) Modifier
                else Modifier.padding(horizontal = sidePadding.dp)
            )
            .then(
                if (contentDescription != null) {
                    Modifier.semantics { this.contentDescription = contentDescription }
                } else {
                    Modifier
                }
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = fontSize,
            lineHeight = fontSize,
            fontWeight = FontWeight.Bold,
            color = contentColor,
            maxLines = 1,
            textAlign = TextAlign.Center,
            style = TextStyle(
                platformStyle = PlatformTextStyle(includeFontPadding = false)
            )
        )
    }
}

/** A full pill button (approval answers, sheet actions). */
@Composable
fun PillButton(
    label: String,
    height: Dp,
    bg: Color,
    fg: Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    Box(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .clickable(enabled = enabled) { onClick() }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (enabled) fg else fg.copy(alpha = 0.5f),
            maxLines = 1
        )
    }
}

/** A plain round status dot. */
@Composable
fun Dot(size: Dp, color: Color, modifier: Modifier = Modifier) {
    Box(modifier = modifier.size(size).clip(CircleShape).background(color))
}

/** The 0.5dp divider lists and cards part their rows with. */
@Composable
fun Hairline(palette: Palette, modifier: Modifier = Modifier, startIndent: Dp = 0.dp) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = startIndent)
            .height(0.5.dp)
            .background(palette.hairline)
    )
}

/** One stop of the full-width capsule segment. */
data class SegItem(val label: String, val icon: ImageVector? = null, val iconSize: Dp = 16.dp)

/**
 * The full-width equal segment: a subtle track with 3dp room and the white
 * pill sliding under the chosen stop. Returns clicks through [onPick].
 */
@Composable
fun SegFull(
    items: List<SegItem>,
    selected: Int,
    palette: Palette,
    onPick: (Int) -> Unit
) {
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(999.dp))
            .background(palette.subtle)
            .padding(3.dp)
    ) {
        val count = items.size.coerceAtLeast(1)
        val segmentWidth = (maxWidth - 6.dp) / count
        val indicatorOffset by animateDpAsState(
            targetValue = segmentWidth * selected.coerceIn(0, count - 1),
            animationSpec = tween(durationMillis = 180),
            label = "seg-indicator"
        )
        Box(
            modifier = Modifier
                .offset(x = indicatorOffset)
                .size(width = segmentWidth, height = 36.dp)
                .shadow(1.dp, RoundedCornerShape(999.dp))
                .clip(RoundedCornerShape(999.dp))
                .background(palette.elevated)
        )
        Row(modifier = Modifier.fillMaxWidth()) {
            items.forEachIndexed { index, item ->
                val chosen = index == selected
                val ink = if (chosen) palette.text else palette.secondary
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .height(36.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .clickable { onPick(index) },
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (item.icon != null) {
                            Icon(
                                imageVector = item.icon,
                                contentDescription = null,
                                tint = ink,
                                modifier = Modifier.size(item.iconSize)
                            )
                            Box(modifier = Modifier.size(6.dp))
                        }
                        Text(
                            text = item.label,
                            fontSize = 13.5.sp,
                            fontWeight = if (chosen) FontWeight.SemiBold else FontWeight.Medium,
                            color = ink,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

/** A settings/drawer card: 20dp corners, elevated surface, soft shadow, clipped rows. */
@Composable
fun GroupCard(palette: Palette, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .shadow(1.dp, RoundedCornerShape(20.dp))
            .clip(RoundedCornerShape(20.dp))
            .background(palette.elevated)
    ) {
        content()
    }
}

/** One left-right settings row: min-height 52dp, 16dp side room. */
@Composable
fun KvRow(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        content()
    }
}

@Composable
fun SectionLabel(text: String, palette: Palette) {
    Text(
        text = text,
        fontSize = 13.sp,
        fontWeight = FontWeight.Medium,
        color = palette.secondary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = 6.dp, end = 6.dp, bottom = 8.dp)
    )
}

/** A labelled setting switch in palette colors. */
@Composable
fun PaletteSwitch(checked: Boolean, palette: Palette, onCheckedChange: (Boolean) -> Unit) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        colors = SwitchDefaults.colors(
            checkedThumbColor = Color.White,
            checkedTrackColor = palette.accent,
            uncheckedThumbColor = Color.White,
            uncheckedTrackColor = palette.subtle,
            uncheckedBorderColor = Color.Transparent,
            checkedBorderColor = Color.Transparent
        )
    )
}

/** One option row of a picker sheet; ticked when it is the one in use. */
@Composable
fun ChoiceRow(label: String, selected: Boolean, palette: Palette, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(12.dp))
            .then(if (selected) Modifier.background(palette.subtle) else Modifier)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selected) {
            Icon(
                imageVector = AppIcons.Check,
                contentDescription = null,
                tint = palette.accent,
                modifier = Modifier.size(18.dp)
            )
        } else {
            Box(modifier = Modifier.size(18.dp))
        }
        Box(modifier = Modifier.size(10.dp))
        Text(text = label, fontSize = 15.sp, color = palette.text, modifier = Modifier.weight(1f))
    }
}

/**
 * The soft edge a scrolling list dissolves into: a gradient bar laid
 * over the list's top or bottom edge, in the page's own color, fading to
 * clear inside the list. Two thin bars cost two gradient fills and read
 * the same as masking the whole list; an unhandled Box never intercepts
 * touches, so scrolls pass straight through to the list beneath. The
 * default height is 28dp; the chat page's bottom strip thins to 12dp so
 * the newest line stays fully sharp above the fade.
 */
@Composable
fun FadeStrip(color: Color, bottom: Boolean, modifier: Modifier = Modifier, height: Dp = 28.dp) {
    val brush = if (bottom) {
        Brush.verticalGradient(listOf(Color.Transparent, color))
    } else {
        Brush.verticalGradient(listOf(color, Color.Transparent))
    }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(height)
            .background(brush)
    )
}

/** A bordered text field in palette colors (sheet inputs, settings drafts). */
@Composable
fun PaletteTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    palette: Palette,
    modifier: Modifier = Modifier,
    singleLine: Boolean = true,
    minLines: Int = 1
) {
    Box(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(palette.elevated)
            .border(0.5.dp, palette.hairline, RoundedCornerShape(12.dp))
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        androidx.compose.foundation.text.BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = singleLine,
            minLines = minLines,
            textStyle = androidx.compose.ui.text.TextStyle(
                fontSize = 15.sp,
                color = palette.text
            ),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(palette.accent),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { inner ->
                Box {
                    if (value.isEmpty()) {
                        Text(text = placeholder, fontSize = 15.sp, color = palette.muted)
                    }
                    inner()
                }
            }
        )
    }
}

/**
 * The cat-ear decoration grown seamlessly out of the island's top edge:
 * two soft triangles in the island's own fill, hairline top curve, soft
 * inner triangle — one piece with the island rather than stuck on.
 */
@Composable
fun CatEars(palette: Palette, modifier: Modifier = Modifier) {
    Canvas(
        modifier = modifier
            .fillMaxWidth()
            .height(14.dp)
    ) {
        val base = size.height
        fun ear(cx: Float) {
            val half = 15.dp.toPx()
            val path = Path().apply {
                moveTo(cx - half, base)
                quadraticBezierTo(cx - 8.dp.toPx(), 2.dp.toPx(), cx, 1.dp.toPx())
                quadraticBezierTo(cx + 8.dp.toPx(), 2.dp.toPx(), cx + half, base)
                close()
            }
            drawPath(path, palette.elevated)
            val curve = Path().apply {
                moveTo(cx - 14.5.dp.toPx(), base - 0.5.dp.toPx())
                quadraticBezierTo(cx - 8.dp.toPx(), 2.dp.toPx(), cx, 1.dp.toPx())
                quadraticBezierTo(cx + 8.dp.toPx(), 2.dp.toPx(), cx + 14.5.dp.toPx(), base - 0.5.dp.toPx())
            }
            drawPath(curve, palette.borderFloat, style = Stroke(width = 0.8.dp.toPx()))
            val inner = Path().apply {
                moveTo(cx - 8.dp.toPx(), base)
                quadraticBezierTo(cx - 3.dp.toPx(), 6.dp.toPx(), cx, 5.5.dp.toPx())
                quadraticBezierTo(cx + 3.dp.toPx(), 6.dp.toPx(), cx + 8.dp.toPx(), base)
                close()
            }
            drawPath(inner, palette.accentSoft)
            drawLine(palette.borderFloat, Offset(cx - half, base), Offset(cx + half, base), strokeWidth = 1.dp.toPx())
        }
        ear(size.width * 0.30f)
        ear(size.width * 0.70f)
    }
}
