package com.example.agyandroid.compose.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionContext
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.agyandroid.compose.data.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.io.File

@Composable
internal fun CardContent(notes: List<Note>, theme: Palette, style: Int, avatar: Bitmap?, date: String) {
    val p = if (style == 2) paletteFor(AppPrefs.MODE_MINIMAL_LIGHT, false) else theme
    val fancy = style == 1
    CompositionLocalProvider(LocalPalette provides p) {
        Column(
            Modifier
                .fillMaxWidth()
                .background(if (style == 2) Color.White else p.canvas)
                .padding(if (fancy) 12.dp else 0.dp)
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(
                        if (fancy) p.elevated else Color.Transparent,
                        RoundedCornerShape(20.dp)
                    )
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (fancy) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (avatar != null) {
                            Image(
                                bitmap = avatar.asImageBitmap(),
                                contentDescription = null,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(32.dp)
                                    .clip(CircleShape)
                            )
                        } else {
                            Text("AGY", color = p.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Spacer(Modifier.width(10.dp))
                        Text(date, color = p.secondary, fontSize = 12.sp)
                    }
                }
                notes.forEach { note ->
                    if (fancy || notes.size > 1) {
                        Text(note.label, color = p.accent, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    val blocks = remember(note.body) { MarkdownParser.parse(note.body) }
                    blocks.forEach { block ->
                        when (block) {
                            is MarkdownBlock.MathBlock -> {
                                val formula = remember(block.latex) { MathParser.parse(block.latex) }
                                if (formula.truncated) {
                                    Text(block.latex, color = p.text, fontFamily = FontFamily.Monospace, fontSize = 13.sp)
                                } else {
                                    Layout(
                                        content = { Box { MathNodeRow(formula.nodes, 20f, 0, p) } },
                                        modifier = Modifier.fillMaxWidth()
                                    ) { list, constraints ->
                                        val item = list.single().measure(Constraints())
                                        val factor = minOf(1f, constraints.maxWidth.toFloat() / item.width.coerceAtLeast(1))
                                        layout(constraints.maxWidth, kotlin.math.ceil(item.height * factor).toInt()) {
                                            if (factor >= 0.999f) {
                                                item.place((constraints.maxWidth - item.width) / 2, 0)
                                            } else {
                                                item.placeWithLayer(
                                                    (constraints.maxWidth - item.width) / 2,
                                                    (item.height * (factor - 1f) / 2).toInt()
                                                ) {
                                                    scaleX = factor
                                                    scaleY = factor
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            is MarkdownBlock.CodeBlock -> Column(
                                Modifier
                                    .fillMaxWidth()
                                    .background(p.codeBlock, RoundedCornerShape(10.dp))
                                    .padding(12.dp)
                            ) {
                                if (block.language.isNotEmpty()) {
                                    Text(block.language, color = p.muted, fontSize = 11.sp)
                                }
                                Text(
                                    block.code,
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 13.sp,
                                    lineHeight = 19.sp,
                                    color = p.text
                                )
                            }
                            is MarkdownBlock.Table -> {
                                val cols = maxOf(block.headers.size, block.rows.maxOfOrNull { it.size } ?: 0)
                                if (cols > 0) {
                                    (listOf(block.headers) + block.rows).forEachIndexed { rIdx, cells ->
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .background(if (rIdx == 0) p.subtle else Color.Transparent)
                                        ) {
                                            for (cIdx in 0 until cols) {
                                                val cell = cells.getOrNull(cIdx).orEmpty()
                                                Text(
                                                    text = annotated(
                                                        cell, p,
                                                        baseSizeSp = 12f,
                                                        forceBold = rIdx == 0,
                                                        onLink = {}
                                                    ),
                                                    color = p.text,
                                                    fontSize = 12.sp,
                                                    modifier = Modifier
                                                        .weight(1f)
                                                        .border(0.5.dp, p.hairline)
                                                        .padding(4.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                            else -> MarkdownBody(listOf(block), p, {})
                        }
                    }
                    if (note.images.isNotEmpty()) {
                        Text("附图 " + note.images.size + " 张，原图请使用 HTML 导出", color = p.secondary, fontSize = 12.sp)
                    }
                }
                if (fancy) {
                    HorizontalDivider(color = p.hairline)
                    Text("AGY     /     对话摘录", color = p.secondary, fontSize = 11.sp)
                }
            }
        }
    }
}

// Keeps the host FrameLayout 0x0 (invisible and non-intrusive inside the
// DecorView) while protecting its child ComposeView from being shrunk back to
// 0x0 when ViewRootImpl.performTraversals() runs during a suspension (such as
// Dispatchers.IO PNG encoding between pages). Without this override, page 1
// renders before VSync and pages 2..N render blank.
private class OffscreenCardHost(
    context: android.content.Context,
    private val targetWidthPx: Int
) : FrameLayout(context) {
    init {
        clipChildren = true
        clipToPadding = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        for (i in 0 until childCount) {
            getChildAt(i).measure(
                View.MeasureSpec.makeMeasureSpec(targetWidthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
        }
        setMeasuredDimension(0, 0)
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            child.layout(0, 0, targetWidthPx, child.measuredHeight)
        }
    }
}

// Only allocate a single raster at once. The off-screen view stays attached to the
// same window for its lifecycle owners, with a zero-sized, clipped parent.
internal suspend fun cardFiles(
    parent: ViewGroup,
    composition: CompositionContext,
    notes: List<Note>,
    p: Palette,
    style: Int,
    avatar: Bitmap?,
    date: String,
    split: Boolean,
    dir: File
): List<File> {
    val w = 900
    val holder = OffscreenCardHost(parent.context, w)
    val view = ComposeView(parent.context)
    view.setParentCompositionContext(composition)
    view.setContent {
        CompositionLocalProvider(LocalDensity provides Density(2.5f, 1f)) {
            CardContent(notes, p, style, avatar, date)
        }
    }
    holder.addView(view)
    parent.addView(holder, 0, 0)
    val bgArgb = if (style == 2) android.graphics.Color.WHITE else p.canvas.toArgb()
    fun ensureLaidOut(expectedHeight: Int) {
        if (view.width != w || view.height != expectedHeight) {
            view.measure(
                View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            view.layout(0, 0, w, view.measuredHeight)
        }
    }
    try {
        view.measure(
            View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        )
        val h = view.measuredHeight
        check(h in 1..250000) { "内容过长，请分段多选导出" }
        view.layout(0, 0, w, h)
        val maxHeight = if (split) 3600 else 9600
        val scale = if (split) 1f else minOf(1f, maxHeight.toFloat() / h)
        check(w * scale >= 220) { "单张会不可读，请选择分页" }
        // Probe only the bottom strip of each prospective page. Prefer a gap
        // through the text column, preserving every pixel if no gap exists.
        val cuts = mutableListOf(0)
        if (split && h > maxHeight) {
            val stripe = Bitmap.createBitmap(w, 160, Bitmap.Config.ARGB_8888)
            try {
                val pixels = IntArray(w)
                while (h - cuts.last() > maxHeight) {
                    yield()
                    ensureLaidOut(h)
                    val end = cuts.last() + maxHeight
                    stripe.eraseColor(bgArgb)
                    val c = Canvas(stripe)
                    c.translate(0f, (160 - end).toFloat())
                    view.draw(c)
                    var cut = end
                    var gap = 0
                    for (y in 159 downTo 0) {
                        stripe.getPixels(pixels, 0, w, 0, y, w, 1)
                        val ink = (84 until w - 84).any { pixels[it] != pixels[84] }
                        gap = if (ink) 0 else gap + 1
                        if (gap >= 4) {
                            cut = end - 160 + y + 2
                            break
                        }
                    }
                    cuts.add(cut)
                }
            } finally {
                stripe.recycle()
            }
        }
        cuts.add(h)
        val total = cuts.size - 1
        val files = mutableListOf<File>()
        val id = System.currentTimeMillis()
        for (i in 0 until total) {
            yield()
            ensureLaidOut(h)
            val start = cuts[i]
            val pageH = if (split) cuts[i + 1] - start else kotlin.math.ceil(h * scale).toInt()
            val bm = Bitmap.createBitmap(
                kotlin.math.ceil(w * scale).toInt(),
                pageH + if (total > 1) 64 else 0,
                Bitmap.Config.ARGB_8888
            )
            try {
                val canvas = Canvas(bm)
                canvas.drawColor(bgArgb)
                canvas.save()
                canvas.clipRect(0, 0, bm.width, pageH)
                canvas.scale(scale, scale)
                canvas.translate(0f, -start.toFloat())
                view.draw(canvas)
                canvas.restore()
                if (total > 1) {
                    canvas.drawText(
                        "AGY    /    " + (i + 1) + "    /    " + total,
                        38f,
                        pageH + 41f,
                        android.graphics.Paint(1).apply {
                            textSize = 25f
                            color = if (style == 2) android.graphics.Color.GRAY else p.secondary.toArgb()
                        }
                    )
                }
                val file = File(dir, "AGY-" + id + "-" + (i + 1).toString().padStart(3, '0') + ".png")
                withContext(Dispatchers.IO) {
                    file.outputStream().buffered().use { check(bm.compress(Bitmap.CompressFormat.PNG, 100, it)) }
                }
                files.add(file)
            } finally {
                bm.recycle()
            }
        }
        return files
    } finally {
        view.disposeComposition()
        parent.removeView(holder)
    }
}
