package com.example.agyandroid.compose.ui

import android.net.http.SslError
import android.webkit.SslErrorHandler
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items as lazyItems
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import coil3.request.crossfade
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.AppPrefs
import com.example.agyandroid.compose.data.Artifact
import com.example.agyandroid.compose.data.ArtifactKind
import com.example.agyandroid.compose.data.MonitorStatus
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.modeLabel
import java.io.ByteArrayInputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking

enum class DrawerPane { Console, Gallery, Appearance }

/**
 * The chat's extension drawer: 控制台 / 画廊 / 外观 segments over a near-full
 * sheet that drags away. The console paints its last snapshot at 0 ms and
 * refreshes behind the frame; the gallery streams 360px signed thumbnails
 * through Coil's disk cache; the lightbox zooms the original.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DrawerSheet(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    open: Boolean,
    onOpenChange: (Boolean) -> Unit,
    initialPane: DrawerPane = DrawerPane.Console
) {
    if (!open) return
    var pane by remember(initialPane) { mutableStateOf(initialPane) }
    var detail by remember(source, cid) { mutableStateOf<Artifact?>(null) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    ModalBottomSheet(
        onDismissRequest = { onOpenChange(false) },
        sheetState = sheetState,
        containerColor = palette.canvas
    ) {
        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val sheetHeight = maxHeight * 0.94f
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(sheetHeight)
            ) {
                // Segment row.
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                ) {
                    SegFull(
                        items = listOf(
                            SegItem("控制台", AppIcons.ConsoleBolt, 16.dp),
                            SegItem("画廊", AppIcons.Gallery, 16.dp),
                            SegItem("外观", AppIcons.Appearance, 16.dp)
                        ),
                        selected = pane.ordinal,
                        palette = palette
                    ) { picked ->
                        controller.haptic()
                        pane = DrawerPane.entries[picked]
                        if (pane != DrawerPane.Gallery) detail = null
                    }
                }
                Box(modifier = Modifier.weight(1f)) {
                    when (pane) {
                        DrawerPane.Console -> ConsolePane(controller, source, cid, palette)
                        DrawerPane.Gallery -> GalleryPane(
                            controller, source, cid, palette,
                            onOpenDetail = { detail = it }
                        )
                        DrawerPane.Appearance -> AppearancePane(controller, palette)
                    }
                    val currentDetail = detail
                    if (currentDetail != null && pane == DrawerPane.Gallery) {
                        ArtifactDetail(
                            controller = controller,
                            source = source,
                            cid = cid,
                            artifact = currentDetail,
                            palette = palette,
                            onClose = { detail = null }
                        )
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// 控制台
// ---------------------------------------------------------------------------

@Composable
private fun ConsolePane(controller: AppController, source: Source, cid: String, palette: Palette) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    var askedAt by remember(source, cid) { mutableStateOf(0L) }
    var refreshing by remember(source, cid) { mutableStateOf(false) }
    LaunchedEffect(source, cid) {
        val now = System.currentTimeMillis()
        if (now - askedAt > 10_000) {
            askedAt = now
            controller.loadMonitor(source, cid)
        }
    }
    val snapshot = remember(state.monitors, source, cid) {
        controller.cachedMonitor(source, cid)
    }
    // A manual refresh ends when a fresher snapshot lands; the timeout keeps a
    // failed one from leaving the button on 刷新中.
    LaunchedEffect(snapshot?.atMs) {
        if (refreshing) refreshing = false
    }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(6_000)
            refreshing = false
        }
    }

    if (cid.isEmpty()) {
        Column(
            modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 30.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = "先打开一个会话", fontWeight = FontWeight.SemiBold, color = palette.text)
            Text(
                text = "控制台显示当前会话的上下文、缓存和配额。",
                fontSize = 13.sp, color = palette.muted
            )
        }
        return
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            start = 16.dp, end = 16.dp, bottom = 16.dp
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Phase 10, step 10.4: the four cards are the shared ones from
        // [MonitorCards], so the drawer and the 监控 tab cannot drift apart.
        // There is no fallback conversation here, so the context card gets an
        // empty source tag: the numbers always belong to this chat.
        item(key = "ctx", contentType = "card") {
            MonitorContextCard(snapshot, sourceTag = "", palette)
        }
        item(key = "chart", contentType = "card") {
            MonitorTurnChartCard(snapshot, palette)
        }
        item(key = "quota", contentType = "card") {
            MonitorQuotaCard(
                snapshot = snapshot,
                palette = palette,
                refreshing = refreshing,
                onRefresh = {
                    controller.haptic()
                    refreshing = true
                    askedAt = System.currentTimeMillis()
                    controller.loadMonitor(source, cid)
                }
            )
        }
        // The swarm block lives inside the shared quota card (v1.3.0), so the
        // drawer no longer renders a second copy of the same member list.
    }
}

// ---------------------------------------------------------------------------
// 画廊 + 灯箱
// ---------------------------------------------------------------------------

private const val THUMB_SIDE = 360

@Composable
private fun GalleryPane(
    controller: AppController,
    source: Source,
    cid: String,
    palette: Palette,
    onOpenDetail: (Artifact) -> Unit
) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    val list = state.artifacts[com.example.agyandroid.compose.data.ConvKey(source, cid)] ?: emptyList()
    LaunchedEffect(source, cid) {
        if (cid.isNotEmpty()) controller.loadArtifacts(source, cid)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = "产物", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.subtle)
                    .padding(horizontal = 9.dp, vertical = 3.dp)
            ) {
                Text(text = list.size.toString(), fontSize = 12.sp, color = palette.secondary)
            }
            Spacer(modifier = Modifier.weight(1f))
            PillButton(label = "刷新", height = 30.dp, bg = palette.subtle, fg = palette.text) {
                controller.haptic()
                if (cid.isNotEmpty()) controller.loadArtifacts(source, cid)
            }
        }
        when {
            cid.isEmpty() -> CenterNote("先打开一个会话", "画廊显示这次会话写出的文件。", palette)
            list.isEmpty() -> CenterNote("还没有产物", "这次会话写出图片、HTML 或文档后，会出现在这里。", palette)
            else -> LazyVerticalGrid(
                columns = GridCells.Fixed(3),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(
                    start = 12.dp, end = 12.dp, top = 4.dp, bottom = 16.dp
                ),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(list, key = { it.relPath }) { artifact ->
                    GalleryCell(controller, source, cid, artifact, palette) { onOpenDetail(artifact) }
                }
            }
        }
    }
}

@Composable
private fun CenterNote(title: String, sub: String, palette: Palette) {
    Column(
        modifier = Modifier.fillMaxSize().padding(horizontal = 20.dp, vertical = 30.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(text = title, fontWeight = FontWeight.SemiBold, color = palette.text)
        Text(text = sub, fontSize = 13.sp, color = palette.muted)
    }
}

@Composable
private fun GalleryCell(
    controller: AppController,
    source: Source,
    cid: String,
    artifact: Artifact,
    palette: Palette,
    onOpen: () -> Unit
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(5.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(92.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(palette.elevated)
                .border(0.5.dp, palette.hairline, RoundedCornerShape(14.dp))
                .clickable { controller.haptic(); onOpen() }
        ) {
            val thumbUrl = remember(source, cid, artifact.relPath, controller.api.routeEpoch) {
                controller.api.artifactUrl(source, cid, artifact.relPath, THUMB_SIDE)
            }
            if (artifact.kind == ArtifactKind.Image && thumbUrl != null) {
                val context = LocalContext.current
                val request = remember(thumbUrl) {
                    ImageRequest.Builder(context)
                        .data(thumbUrl)
                        .size(THUMB_SIDE)
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = request,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            } else {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically)
                ) {
                    Icon(
                        imageVector = artifactGlyph(artifact),
                        contentDescription = null,
                        tint = palette.secondary,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        text = "${kindLabel(artifact)} · ${bytesLabel(artifact.bytes)}",
                        fontSize = 11.sp, color = palette.muted
                    )
                }
            }
        }
        Text(
            text = artifact.title.ifEmpty { artifact.name },
            fontSize = 11.5.sp,
            color = palette.secondary,
            maxLines = 1
        )
    }
}

private fun artifactGlyph(artifact: Artifact) = when {
    isHtmlArtifact(artifact) -> AppIcons.Code
    artifact.kind == ArtifactKind.Image -> AppIcons.Gallery
    else -> AppIcons.File
}

private fun isMermaidArtifact(f: Artifact): Boolean =
    f.name.lowercase().endsWith(".mmd") || f.name.lowercase().endsWith(".mermaid")

private fun isHtmlArtifact(f: Artifact): Boolean =
    f.kind == ArtifactKind.Html || isMermaidArtifact(f)

private fun isMarkdownArtifact(f: Artifact): Boolean =
    f.name.lowercase().endsWith(".md") || f.name.lowercase().endsWith(".markdown")

@Composable
private fun ArtifactDetail(
    controller: AppController,
    source: Source,
    cid: String,
    artifact: Artifact,
    palette: Palette,
    onClose: () -> Unit
) {
    val darkBg = Color(0xFF0C0B12)
    val onDark = Color(0xFFF4F1FA)
    val darkMuted = Color(0xFFA79FBC)
    val darkFaint = Color(0xFF8B8399)
    // A markdown artifact is prose, so it is drawn on the page's own
    // surface with the live palette (v1.3.0, 10.5.1). The fixed dark stage
    // used to sit under a light palette, which is black on black in every
    // day theme. Images and HTML previews keep the dark stage on purpose:
    // they are pages and photographs, not text this palette describes.
    val markdownDoc = isMarkdownArtifact(artifact)
    val pageBg = if (markdownDoc) palette.surface else darkBg
    val pageInk = if (markdownDoc) palette.text else onDark
    val pageMuted = if (markdownDoc) palette.secondary else darkMuted
    val pageFaint = if (markdownDoc) palette.muted else darkFaint
    val chipBg = if (markdownDoc) palette.elevated else Color(0xFFF4F1FA)
    val chipInk = if (markdownDoc) palette.text else Color(0xFF111114)
    val context = LocalContext.current
    var copiedHint by remember(artifact.relPath) { mutableStateOf(false) }
    LaunchedEffect(copiedHint) {
        if (copiedHint) {
            kotlinx.coroutines.delay(1400)
            copiedHint = false
        }
    }
    fun copyCode(code: String) {
        val clipboard = context.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
            as android.content.ClipboardManager
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("agy", code))
        controller.haptic()
        copiedHint = true
    }
    val state by controller.store.state.collectAsStateWithLifecycle()
    // Only the Store builds artifact keys (A10): a hand-rolled key here
    // used a different separator and the preview read a slot that was
    // never written. PDF bodies are never fetched for a preview (A14);
    // they save/share through the button above instead.
    val textKey = "${source.wire}|$cid|${artifact.relPath}"

    LaunchedEffect(source, cid, artifact.relPath, artifact.kind) {
        if (artifact.kind == ArtifactKind.Text || artifact.kind == ArtifactKind.Html) {
            controller.loadArtifactText(source, cid, artifact.relPath)
        }
    }
    val text = controller.store.artifactTextIn(state, source, cid, artifact.relPath)
    val textError = controller.store.artifactTextErrorIn(state, source, cid, artifact.relPath)

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(pageBg)
            .clickable { /* swallow taps meant for the grid */ }
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .height(36.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(chipBg)
                        .clickable { controller.haptic(); onClose() }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = AppIcons.Back, contentDescription = null,
                            tint = chipInk, modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.size(4.dp))
                        Text(text = "返回", fontSize = 14.sp, color = chipInk)
                    }
                }
                Text(
                    text = artifact.title.ifEmpty { artifact.name },
                    fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = pageInk,
                    maxLines = 1,
                    modifier = Modifier.weight(1f)
                )
                PillButton(label = "保存/分享", height = 36.dp, bg = chipBg, fg = chipInk) {
                    controller.shareArtifact(
                        source, cid, artifact.relPath,
                        artifact.title.ifEmpty { artifact.name }
                    )
                }
            }
            when {
                artifact.kind == ArtifactKind.Image -> ImageLightbox(controller, source, cid, artifact, pageFaint)
                isHtmlArtifact(artifact) -> {
                    when {
                        text == null && textError != null -> ArtifactErrorDark(
                            textError, darkMuted
                        ) { controller.loadArtifactText(source, cid, artifact.relPath) }
                        text == null -> CenterNoteDark("正在读取…", darkMuted)
                        text.isEmpty() -> CenterNoteDark("文件为空", darkMuted)
                        // A Mermaid wrapper is rendered against a null base:
                        // its renderer is fetched from a CDN, so it is not
                        // sandbox-hosted and relative resolution would be
                        // meaningless. Real HTML artifacts point at their own
                        // directory and load siblings through the bridge.
                        else -> HtmlPreview(
                            html = previewHtml(artifact, text),
                            baseUrl = if (isMermaidArtifact(artifact)) {
                                null
                            } else {
                                sandboxBaseUrl(artifact.relPath)
                            },
                            modifier = Modifier.weight(1f),
                            fetch = { rel -> fetchSandboxArtifact(controller, source, cid, rel) }
                        )
                    }
                }
                artifact.kind == ArtifactKind.Pdf -> {
                    Column(
                        modifier = Modifier.fillMaxSize(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(text = "PDF 不在手机上内嵌预览", fontSize = 12.sp, color = darkMuted)
                        Text(text = "点「保存/分享」用系统的阅读器打开。", fontSize = 12.sp, color = darkMuted)
                    }
                }
                else -> {
                    if (text == null && textError != null) {
                        ArtifactErrorDark(textError, pageMuted) {
                            controller.loadArtifactText(source, cid, artifact.relPath)
                        }
                    } else if (text == null) {
                        CenterNoteDark("正在读取…", pageMuted)
                    } else if (text.isEmpty()) {
                        CenterNoteDark("文件为空", pageMuted)
                    } else if (markdownDoc) {
                        // The reader's own page: themed surface, the live
                        // palette, 16dp gutters, and a working copy button
                        // on every fenced block.
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(palette.surface)
                        ) {
                            Column(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 8.dp)
                            ) {
                                MarkdownText(
                                    id = "artifact:$textKey",
                                    text = text,
                                    palette = palette,
                                    onCopyCode = { copyCode(it) }
                                )
                            }
                            if (copiedHint) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomCenter)
                                        .padding(bottom = 12.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(palette.elevated)
                                        .padding(horizontal = 14.dp, vertical = 7.dp)
                                ) {
                                    Text(text = "已复制", fontSize = 12.5.sp, color = palette.text)
                                }
                            }
                        }
                    } else {
                        Column(modifier = Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                            Text(
                                text = text,
                                fontSize = 12.5.sp,
                                lineHeight = 18.sp,
                                color = pageInk,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.fillMaxWidth().padding(4.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtifactErrorDark(error: String, color: Color, onRetry: () -> Unit) {
    Column(
        modifier = Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(text = error, fontSize = 12.sp, color = color)
        Spacer(modifier = Modifier.size(10.dp))
        PillButton(label = "重试", height = 36.dp, bg = Color(0xFFF4F1FA), fg = Color(0xFF111114)) {
            onRetry()
        }
    }
}

@Composable
private fun CenterNoteDark(text: String, color: Color) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Text(text = text, fontSize = 12.sp, color = color)
    }
}

@Composable
private fun ImageLightbox(
    controller: AppController,
    source: Source,
    cid: String,
    artifact: Artifact,
    hintColor: Color
) {
    val url = remember(source, cid, artifact.relPath, controller.api.routeEpoch) {
        controller.api.artifactUrl(source, cid, artifact.relPath, 0)
    }
    ZoomableImage(model = url, resetKey = artifact.relPath, hintColor = hintColor)
}

/**
 * The one pinch-zoom surface both lightboxes share: two-finger zoom and
 * drag, double-tap back to fit, the original resolved at up to 2048px.
 * A null model (no route picked yet) shows the hint instead of a broken
 * image.
 */
@Composable
internal fun ZoomableImage(model: Any?, resetKey: String, hintColor: Color) {
    var scale by remember(resetKey) { mutableFloatStateOf(1f) }
    var offsetX by remember(resetKey) { mutableFloatStateOf(0f) }
    var offsetY by remember(resetKey) { mutableFloatStateOf(0f) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .pointerInput(resetKey) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        scale = (scale * zoom).coerceIn(1f, 6f)
                        offsetX += pan.x
                        offsetY += pan.y
                    }
                }
                .pointerInput(resetKey) {
                    detectTapGestures(onDoubleTap = {
                        scale = 1f; offsetX = 0f; offsetY = 0f
                    })
                },
            contentAlignment = Alignment.Center
        ) {
            if (model != null) {
                val context = LocalContext.current
                val request = remember(model) {
                    ImageRequest.Builder(context)
                        .data(model)
                        .size(2048)
                        .crossfade(false)
                        .build()
                }
                AsyncImage(
                    model = request,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale; scaleY = scale
                            translationX = offsetX; translationY = offsetY
                        }
                )
            } else {
                Text(text = "图片只在真机上拉取", fontSize = 12.sp, color = hintColor)
            }
        }
        Text(
            text = "双指缩放 · 单指拖动 · 双击回位",
            fontSize = 10.sp, color = hintColor,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
            modifier = Modifier.fillMaxWidth()
        )
    }
}

/**
 * Full-screen original viewer shared by the gallery detail and the chat:
 * dark stage, back pill, title, and system share for server images
 * ([relPath] under brain/<cid>/). A local content:// preview zooms the
 * same way; it has no server copy to share yet, so the share pill hides.
 */
@Composable
internal fun ImageLightboxDialog(
    controller: AppController,
    source: Source,
    cid: String,
    relPath: String,
    title: String,
    onDismiss: () -> Unit
) {
    val darkBg = Color(0xFF0C0B12)
    val onDark = Color(0xFFF4F1FA)
    val darkFaint = Color(0xFF8B8399)
    val isLocal = userImageIsLocal(relPath)
    val model: Any? = if (isLocal) {
        relPath
    } else {
        remember(source, cid, relPath, controller.api.routeEpoch) {
            controller.api.artifactUrl(source, cid, relPath, 0)
        }
    }
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismiss,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(darkBg)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(start = 12.dp, end = 12.dp, top = 10.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Color(0xFFF4F1FA))
                            .clickable { controller.haptic(); onDismiss() }
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = AppIcons.Back, contentDescription = null,
                                tint = Color(0xFF111114), modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.size(4.dp))
                            Text(text = "返回", fontSize = 14.sp, color = Color(0xFF111114))
                        }
                    }
                    Text(
                        text = title,
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = onDark,
                        maxLines = 1,
                        modifier = Modifier.weight(1f)
                    )
                    if (!isLocal) {
                        PillButton(
                            label = "保存/分享", height = 36.dp,
                            bg = Color(0xFFF4F1FA), fg = Color(0xFF111114)
                        ) {
                            controller.shareArtifact(source, cid, relPath, title)
                        }
                    }
                }
                ZoomableImage(model = model, resetKey = relPath, hintColor = darkFaint)
            }
        }
    }
}

/**
 * The app's one untrusted web view: no JavaScript bridge is attached to the
 * page, file and content access are off, main-frame navigation away from
 * the loaded document is refused, and the view is destroyed the moment the
 * detail leaves composition.
 *
 * An HTML artifact is loaded against [sandboxBaseUrl] so its own sibling
 * resources (stylesheet, script, image) resolve to the virtual sandbox
 * origin instead of failing: those requests are answered by [fetch] from
 * the same session directory, and only when [resolveSandboxRelativePath]
 * accepts the path. A document rendered from a null base URL - the Mermaid
 * wrapper, whose renderer comes from a CDN - keeps the network free to
 * serve that script, since it never resolves to the sandbox origin.
 */
@Composable
private fun HtmlPreview(
    html: String,
    baseUrl: String?,
    modifier: Modifier = Modifier,
    fetch: ((String) -> ByteArray?)? = null
) {
    // The client outlives recomposition of this composable, so the latest
    // base URL and fetcher are read through state rather than captured once.
    val currentBase = rememberUpdatedState(baseUrl)
    val currentFetch = rememberUpdatedState(fetch)
    AndroidView(
        factory = { context ->
            WebView(context).apply {
                webViewClient = object : WebViewClient() {
                    // Only the loaded document itself may navigate; any
                    // link or redirect out to the web is refused here
                    // instead of opening an external page or intent.
                    @Suppress("OVERRIDE_DEPRECATION")
                    @Deprecated("deprecated in API level 24")
                    override fun shouldOverrideUrlLoading(view: WebView?, url: String?): Boolean =
                        !isAllowedMainFrameNavigation(url, currentBase.value ?: "")

                    override fun shouldOverrideUrlLoading(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): Boolean =
                        !isAllowedMainFrameNavigation(request?.url?.toString(), currentBase.value ?: "")

                    /**
                     * Relative resources of a sandboxed document are served
                     * from the session directory. Off-origin requests are
                     * left to the platform, an unacceptable path is refused
                     * outright (403) rather than folded into the document's
                     * own directory, and a failed fetch is reported as a
                     * missing resource (404) instead of throwing into the
                     * renderer.
                     */
                    override fun shouldInterceptRequest(
                        view: WebView?,
                        request: WebResourceRequest?
                    ): WebResourceResponse? {
                        val req = request ?: return null
                        val host = req.url?.host ?: return null
                        if (!SANDBOX_HOST.equals(host, ignoreCase = true)) return null
                        if (req.method != "GET") return sandboxEmptyResponse(403, "Forbidden")
                        val rel = resolveSandboxRelativePath(req.url.toString())
                            ?: return sandboxEmptyResponse(403, "Forbidden")
                        val loader = currentFetch.value
                            ?: return sandboxEmptyResponse(404, "Not Found")
                        val bytes = loader(rel) ?: return sandboxEmptyResponse(404, "Not Found")
                        val (mime, encoding) = guessSandboxMime(rel)
                        return WebResourceResponse(
                            mime,
                            encoding,
                            200,
                            "OK",
                            emptyMap(),
                            ByteArrayInputStream(bytes)
                        )
                    }

                    override fun onReceivedSslError(
                        view: WebView?,
                        handler: SslErrorHandler?,
                        error: SslError?
                    ) {
                        handler?.cancel()
                    }
                }
                settings.apply {
                    javaScriptEnabled = true
                    javaScriptCanOpenWindowsAutomatically = false
                    allowFileAccess = false
                    allowContentAccess = false
                    domStorageEnabled = false
                    mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                    setSupportZoom(true)
                    builtInZoomControls = true
                    displayZoomControls = false
                }
                loadDataWithBaseURL(currentBase.value, html, "text/html", "UTF-8", null)
            }
        },
        onRelease = { webView -> webView.destroy() },
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
    )
}

/** Empty response for a sandbox request the app will not answer. */
private fun sandboxEmptyResponse(status: Int, reason: String): WebResourceResponse =
    WebResourceResponse(
        "text/plain",
        "UTF-8",
        status,
        reason,
        emptyMap(),
        ByteArrayInputStream(ByteArray(0))
    )

/**
 * Synchronous bridge from the web view's request thread into the signed
 * artifact endpoint (same HMAC signature, TLS pinning and per-resource cap
 * as every other artifact read). Subresource callbacks arrive on a
 * background thread, so blocking here stalls one resource, never the UI;
 * any failure becomes null so the client answers 404 instead of crashing.
 */
private fun fetchSandboxArtifact(
    controller: AppController,
    source: Source,
    cid: String,
    rel: String
): ByteArray? = try {
    runBlocking(Dispatchers.IO) {
        val (bytes, _) = controller.api.fetchArtifact(
            source = source,
            cid = cid,
            relPath = rel,
            thumb = 0,
            maxBytes = controller.api.maxArtifactTextBytes
        )
        bytes
    }
} catch (_: Exception) {
    null
}

private fun escapeHtmlText(s: String): String =
    s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

/** Mermaid sources become the page that draws them; HTML stays as written. */
private fun previewHtml(artifact: Artifact, text: String): String {
    if (!isMermaidArtifact(artifact)) return text
    return """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<style>body{margin:16px;font:14px/1.5 system-ui,sans-serif;background:#fff;color:#222}
pre{white-space:pre-wrap;word-break:break-word;color:#555}</style></head>
<body><pre class="mermaid">${escapeHtmlText(text)}</pre>
<script src="https://cdn.jsdelivr.net/npm/mermaid@11/dist/mermaid.min.js"></script>
<script>if(window.mermaid){mermaid.initialize({startOnLoad:true,theme:"default"});}</script>
</body></html>"""
}

// ---------------------------------------------------------------------------
// 外观
// ---------------------------------------------------------------------------

@Composable
private fun AppearancePane(controller: AppController, palette: Palette) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    var lookOpen by remember { mutableStateOf(false) }
    var nameOpen by remember { mutableStateOf(false) }
    var nameDraft by remember(prefs.aiName) { mutableStateOf(prefs.aiName) }
    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri -> uri?.let { controller.pickAvatar(it) } }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        GroupCard(palette) {
            Column {
                NavRow("界面风格", modeLabel(prefs.mode), palette) {
                    controller.haptic()
                    lookOpen = !lookOpen
                }
                if (lookOpen) {
                    Column(
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        for (mode in com.example.agyandroid.compose.data.APP_MODES) {
                            ChoiceRow(modeLabel(mode), prefs.mode == mode, palette) {
                                controller.haptic()
                                controller.updatePrefs { it.copy(mode = mode) }
                                lookOpen = false
                            }
                        }
                    }
                }
                Hairline(palette, startIndent = 16.dp)
                NavRow("助手称呼", prefs.name(), palette) {
                    controller.haptic()
                    nameDraft = prefs.name()
                    nameOpen = !nameOpen
                }
                if (nameOpen) {
                    Column(
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        PaletteTextField(
                            value = nameDraft,
                            onValueChange = { nameDraft = it },
                            placeholder = AppPrefs.DEFAULT_AI_NAME,
                            palette = palette
                        )
                        PillButton(label = "保存称呼", height = 40.dp, bg = palette.accent, fg = palette.accentFG) {
                            controller.haptic()
                            val name = nameDraft.trim().ifEmpty { AppPrefs.DEFAULT_AI_NAME }
                            controller.updatePrefs { it.copy(aiName = name) }
                            nameDraft = name
                            nameOpen = false
                        }
                    }
                }
                Hairline(palette, startIndent = 16.dp)
                NavRow(
                    // The home picture only: the chat-row avatar has its
                    // own slot in Settings and is never touched from here.
                    "首页大头照",
                    if (prefs.avatarPath.isNotEmpty()) "自定义图片" else "内置头像",
                    palette
                ) {
                    controller.haptic()
                    avatarPicker.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                    )
                }
                if (prefs.avatarPath.isNotEmpty()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                    ) {
                        PillButton(label = "用回内置头像", height = 32.dp, bg = palette.subtle, fg = palette.text) {
                            controller.haptic()
                            controller.clearAvatar()
                        }
                    }
                }
            }
        }

        GroupCard(palette) {
            Column {
                SwitchKvRow(
                    title = "输入岛猫耳",
                    sub = "仅空闲态无缝贴合浮岛顶部",
                    checked = prefs.catEars,
                    palette = palette
                ) { on ->
                    controller.haptic()
                    controller.updatePrefs { it.copy(catEars = on) }
                }
                Hairline(palette, startIndent = 16.dp)
                SwitchKvRow(
                    title = "思考条猫爪图标",
                    sub = "折叠思考摘要前显示单色图标",
                    checked = prefs.pawIcon,
                    palette = palette
                ) { on ->
                    controller.haptic()
                    controller.updatePrefs { it.copy(pawIcon = on) }
                }
            }
        }
    }
}

/** Left label + right value + chevron, tappable as one row. */
@Composable
fun NavRow(label: String, value: String, palette: Palette, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(text = label, fontSize = 15.sp, color = palette.text, modifier = Modifier.weight(1f))
        Text(text = value, fontSize = 14.5.sp, color = palette.muted, maxLines = 1)
        Icon(
            imageVector = AppIcons.ChevronRight,
            contentDescription = null,
            tint = palette.muted,
            modifier = Modifier.size(14.dp)
        )
    }
}

@Composable
fun SwitchKvRow(title: String, sub: String, checked: Boolean, palette: Palette, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, fontSize = 15.sp, color = palette.text)
            Text(text = sub, fontSize = 12.5.sp, color = palette.muted)
        }
        PaletteSwitch(checked = checked, palette = palette, onCheckedChange = onCheckedChange)
    }
}
