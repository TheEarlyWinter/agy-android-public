package com.example.agyandroid.compose.ui

import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCompositionContext
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import com.example.agyandroid.compose.R
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.Source
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private const val MAX_SHARED_EXPORTS = 24
private val EXPORT_EXTS = setOf("png", "md", "txt", "html")

/**
 * Pure cache-pruning selector (JVM-tested): retains every file in [keep] plus
 * the newest [maxKeep] older export files, marking the rest for deletion so
 * repeated long-image and HTML exports never grow cacheDir/shared unboundedly.
 */
internal fun sharedFilesToPrune(
    entries: List<Pair<String, Long>>,
    keep: Set<String>,
    maxKeep: Int = MAX_SHARED_EXPORTS
): List<String> {
    val keptCount = keep.size
    val budget = (maxKeep - keptCount).coerceAtLeast(0)
    return entries
        .filter { (name, _) -> name !in keep }
        .sortedByDescending { (_, mtime) -> mtime }
        .drop(budget)
        .map { (name, _) -> name }
}

private fun pruneSharedExportDir(dir: File, keep: Collection<File>) {
    val keepNames = keep.map { it.name }.toSet()
    val entries = dir.listFiles()
        ?.filter { it.isFile && it.extension.lowercase() in EXPORT_EXTS }
        ?.map { it.name to it.lastModified() }
        ?: return
    for (name in sharedFilesToPrune(entries, keepNames)) {
        runCatching { File(dir, name).delete() }
    }
}

private fun shareFiles(ctx: Context, files: List<File>, mime: String) {
    val uris = ArrayList(files.map { FileProvider.getUriForFile(ctx, ctx.packageName + ".fileprovider", it) })
    val intent = Intent(if (uris.size == 1) Intent.ACTION_SEND else Intent.ACTION_SEND_MULTIPLE).apply {
        type = mime
        if (uris.size == 1) putExtra(Intent.EXTRA_STREAM, uris.first()) else putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
        clipData = ClipData.newUri(ctx.contentResolver, "AGY", uris.first()).also { data ->
            uris.drop(1).forEach { data.addItem(ClipData.Item(it)) }
        }
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = Intent.createChooser(intent, "分享对话").apply {
        if (ctx !is android.app.Activity) addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    ctx.startActivity(chooser)
}

private fun savePictures(ctx: Context, files: List<File>): Int {
    val cr = ctx.contentResolver
    var saved = 0
    for (file in files) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, file.name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/AGY")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)) { "相册创建文件失败" }
        try {
            checkNotNull(cr.openOutputStream(uri)) { "相册写入流打开失败" }.use { out ->
                file.inputStream().use { it.copyTo(out) }
            }
            values.clear()
            values.put(MediaStore.Images.Media.IS_PENDING, 0)
            check(cr.update(uri, values, null, null) > 0) { "相册提交失败" }
            saved++
        } catch (e: Exception) {
            runCatching { cr.delete(uri, null, null) }
            throw IllegalStateException(
                if (saved > 0) "已存入 $saved/${files.size} 张，后续写入失败：${e.message ?: "存储异常"}"
                else e.message ?: "保存相册失败",
                e
            )
        }
    }
    return saved
}

private suspend fun webFile(controller: AppController, source: Source, cid: String, title: String, notes: List<Note>): String {
    val images = mutableMapOf<String, String>()
    var remaining = 12L * 1024 * 1024
    for (ref in notes.flatMap { it.images }.distinct()) {
        if (remaining <= 0 || ref.contains("://")) continue
        try {
            val (bytes, _) = controller.api.fetchArtifact(source, cid, ref, 0, remaining)
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            val mime = opts.outMimeType ?: continue
            if (mime !in listOf("image/png", "image/jpeg", "image/gif", "image/webp")) continue
            remaining -= bytes.size
            images[ref] = "<img alt='会话图片' src='data:" + mime + ";base64," +
                android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP) + "'>"
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            /* explicit placeholder below */
        }
    }
    return notebook(title, notes) { images[it] ?: "<p>[未能嵌入图片，可能不可用或超过总计 12 MiB]</p>" }
}

private fun decodeCardAvatar(ctx: Context, avatarPath: String): Bitmap? {
    if (avatarPath.isNotEmpty()) {
        val decoded = runCatching {
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(avatarPath, o)
            if (o.outWidth > 0 && o.outHeight > 0) {
                o.inSampleSize = (maxOf(o.outWidth, o.outHeight) / 96).coerceAtLeast(1)
                o.inJustDecodeBounds = false
                BitmapFactory.decodeFile(avatarPath, o)
            } else {
                null
            }
        }.getOrNull()
        if (decoded != null) return decoded
    }
    // Fall back to the built-in companion avatar so fancy cards always carry
    // the companion portrait even before the user picks a custom photo.
    return runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeResource(ctx.resources, R.drawable.avatar_companion_idle, o)
        o.inSampleSize = (maxOf(o.outWidth, o.outHeight) / 96).coerceAtLeast(1)
        o.inJustDecodeBounds = false
        BitmapFactory.decodeResource(ctx.resources, R.drawable.avatar_companion_idle, o)
    }.getOrNull()
}

@Composable
internal fun ExportStudio(
    controller: AppController,
    source: Source,
    cid: String,
    title: String,
    name: String,
    avatarPath: String,
    p: Palette,
    mode: String,
    seed: Message?,
    loaded: List<Message>,
    copy: (String) -> Unit,
    close: () -> Unit
) {
    val ctx = LocalContext.current
    val appCtx = ctx.applicationContext
    val root = LocalView.current.rootView as ViewGroup
    val composition = rememberCompositionContext()
    val uiScope = rememberCoroutineScope()
    var rows by remember { mutableStateOf(if (mode == "image") listOfNotNull(seed) else emptyList()) }
    var pick by remember { mutableStateOf(mode == "pick") }
    var selected by remember { mutableStateOf(emptySet<Int>()) }
    var only by remember { mutableStateOf(seed?.role !in listOf(Role.Thought, Role.Tool, Role.System)) }
    var showCard by remember { mutableStateOf(mode == "image") }
    var style by remember { mutableIntStateOf(0) }
    var split by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var snapshot by remember { mutableStateOf("") }
    var retry by remember { mutableIntStateOf(0) }
    val date = remember { java.text.SimpleDateFormat("yyyy.MM.dd", java.util.Locale.ROOT).format(java.util.Date()) }
    val avatar by produceState<Bitmap?>(null, avatarPath) {
        value = withContext(Dispatchers.IO) { decodeCardAvatar(appCtx, avatarPath) }
    }
    LaunchedEffect(retry) {
        if (mode != "image") {
            error = ""
            try {
                val history = withContext(Dispatchers.IO) {
                    exportHistory { controller.api.historyPage(source, cid, beforeSeq = it, limit = 80) }
                }
                check(history.isNotEmpty()) { "暂无可导出的记录" }
                rows = history
                snapshot = "电脑已同步历史 · " + rows.size + " 条，不含未完成的流式内容"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                error = e.message ?: "历史拉取失败"
            }
        }
        if (seed != null) {
            val i = rows.indexOfFirst { (seed.seq > 0 && it.seq == seed.seq) || (seed.id.isNotEmpty() && it.id == seed.id) }
            if (i >= 0) selected = setOf(i)
        }
    }
    val indexed = remember(rows, only) {
        rows.indices.filter { !only || rows[it].role == Role.User || rows[it].role == Role.Assistant }
    }
    val notes = remember(indexed, rows, selected, pick, only) {
        toNotes(indexed.filter { !pick || it in selected }.map { rows[it] }, name, only)
    }
    var pendingPaths by rememberSaveable { mutableStateOf<List<String>>(emptyList()) }
    var awaitingFolder by rememberSaveable { mutableStateOf(false) }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        awaitingFolder = false
        val paths = pendingPaths
        pendingPaths = emptyList()
        if (uri == null) {
            busy = false
            status = "已取消保存"
            return@rememberLauncherForActivityResult
        }
        val files = paths.map { File(it) }.filter { it.isFile }
        if (files.isEmpty()) {
            busy = false
            status = "临时文件已过期，请重新生成"
            return@rememberLauncherForActivityResult
        }
        busy = true
        status = "正在写入所选目录…"
        controller.viewModelScope.launch {
            try {
                withContext(Dispatchers.IO + NonCancellable) {
                    val tree = DocumentsContract.buildDocumentUriUsingTree(uri, DocumentsContract.getTreeDocumentId(uri))
                    for (f in files) {
                        val mime = when (f.extension.lowercase()) {
                            "html" -> "text/html"
                            "txt" -> "text/plain"
                            "md" -> "text/markdown"
                            else -> "image/png"
                        }
                        val dest = checkNotNull(DocumentsContract.createDocument(appCtx.contentResolver, tree, mime, f.name)) {
                            "目录无法创建 ${f.name}"
                        }
                        checkNotNull(appCtx.contentResolver.openOutputStream(dest)) { "无法写入 ${f.name}" }.use { out ->
                            f.inputStream().use { it.copyTo(out) }
                        }
                    }
                    files.forEach { runCatching { it.delete() } }
                }
                status = "已保存到所选目录 · " + files.size + " 份"
                controller.showToast("已保存到所选目录")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                status = e.message ?: "未能全部保存，请检查目录"
            } finally {
                busy = false
            }
        }
    }

    fun export(kind: String) {
        if (busy || awaitingFolder || notes.isEmpty()) return
        busy = true
        status = "正在生成…"
        val dir = File(appCtx.cacheDir, "shared").apply { mkdirs() }
        if (kind == "png" || kind == "save") {
            // Card rasterization requires the host window's ComposeView on the
            // main thread; once PNG files land on disk, album persistence runs
            // on viewModelScope so closing the dialog mid-write never truncates.
            uiScope.launch {
                var handedOffToFolder = false
                var handedOffToVm = false
                try {
                    val files = cardFiles(root, composition, notes, p, style, avatar, date, split, dir)
                    when {
                        kind == "png" -> {
                            withContext(Dispatchers.IO + NonCancellable) { pruneSharedExportDir(dir, files) }
                            shareFiles(ctx, files, "image/png")
                            status = "已生成 " + files.size + " 张"
                        }
                        Build.VERSION.SDK_INT >= 29 -> {
                            handedOffToVm = true
                            controller.viewModelScope.launch {
                                try {
                                    val saved = withContext(Dispatchers.IO + NonCancellable) {
                                        try {
                                            savePictures(appCtx, files)
                                        } finally {
                                            files.forEach { runCatching { it.delete() } }
                                            pruneSharedExportDir(dir, emptyList())
                                        }
                                    }
                                    status = "已存入相册 · $saved 张"
                                    controller.showToast("已存入相册 · $saved 张")
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    status = e.message ?: "保存相册失败"
                                    controller.showToast(status)
                                } finally {
                                    busy = false
                                }
                            }
                        }
                        else -> {
                            pendingPaths = files.map { it.absolutePath }
                            awaitingFolder = true
                            handedOffToFolder = true
                            runCatching { folder.launch(null) }.onFailure {
                                awaitingFolder = false
                                pendingPaths = emptyList()
                                handedOffToFolder = false
                                status = "未找到可用的文件夹选择器"
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: OutOfMemoryError) {
                    status = "内存不足，请减少选择或分页"
                } catch (e: Exception) {
                    status = e.message ?: "生成失败"
                } finally {
                    if (!handedOffToFolder && !handedOffToVm) busy = false
                }
            }
        } else {
            // Text / HTML export (including up to 12 MiB artifact fetches) runs
            // on viewModelScope so dismissing the dialog never leaves half files.
            controller.viewModelScope.launch {
                var handedOffToFolder = false
                try {
                    val files = withContext(Dispatchers.IO) {
                        val base = "AGY-" + System.currentTimeMillis() + "."
                        val generated = (if (kind == "all" || kind == "folder") listOf("md", "txt", "html") else listOf(kind)).map { ext ->
                            val data = if (ext == "html") {
                                webFile(controller, source, cid, title, notes)
                            } else {
                                (if (ext == "md") "# " else "") + title + "\n\n" + noteText(notes, ext == "md")
                            }
                            File(dir, base + ext).apply { writeText(data) }
                        }
                        pruneSharedExportDir(dir, generated)
                        generated
                    }
                    if (kind == "folder") {
                        pendingPaths = files.map { it.absolutePath }
                        awaitingFolder = true
                        handedOffToFolder = true
                        runCatching { folder.launch(null) }.onFailure {
                            awaitingFolder = false
                            pendingPaths = emptyList()
                            handedOffToFolder = false
                            status = "未找到可用的文件夹选择器"
                        }
                    } else {
                        shareFiles(
                            ctx,
                            files,
                            when (kind) {
                                "html" -> "text/html"
                                "md" -> "text/markdown"
                                "all" -> "*/*"
                                else -> "text/plain"
                            }
                        )
                        status = "已生成 " + files.size + " 份文件"
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: OutOfMemoryError) {
                    status = "内存不足，请减少选择"
                } catch (e: Exception) {
                    status = e.message ?: "生成失败"
                } finally {
                    if (!handedOffToFolder) busy = false
                }
            }
        }
    }

    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(color = p.canvas, contentColor = p.text, modifier = Modifier.fillMaxSize()) {
            Column(Modifier.safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(if (showCard) "长图预览" else "导出对话", fontSize = 21.sp, modifier = Modifier.weight(1f))
                    if (showCard && mode != "image") TextButton(onClick = { showCard = false }) { Text("返回选择") }
                    TextButton(onClick = close) { Text("关闭") }
                }
                if (rows.isEmpty()) {
                    if (error.isEmpty()) {
                        LinearProgressIndicator()
                        Text("正在逐页读取完整历史…")
                    } else {
                        Text(error, color = p.danger)
                        TextButton(onClick = { retry++ }) { Text("重试") }
                        if (loaded.isNotEmpty()) {
                            TextButton(onClick = {
                                rows = loaded
                                pick = true
                                snapshot = "仅本地已加载的部分记录"
                                error = ""
                            }) { Text("改为从已加载记录多选") }
                        }
                    }
                } else if (showCard) {
                    Row {
                        listOf("原生", "精美", "极简").forEachIndexed { i, s ->
                            FilterChip(selected = style == i, onClick = { style = i }, label = { Text(s) }, modifier = Modifier.padding(end = 6.dp))
                        }
                    }
                    Row {
                        FilterChip(selected = !split, onClick = { split = false }, label = { Text("单张 · 限高") })
                        Spacer(Modifier.width(8.dp))
                        FilterChip(selected = split, onClick = { split = true }, label = { Text("分页 · 带页码") })
                    }
                    Box(Modifier.weight(1f).verticalScroll(rememberScrollState())) { CardContent(notes, p, style, avatar, date) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                        Button(enabled = !busy && !awaitingFolder, onClick = { export("png") }) { Text("分享 PNG") }
                        Button(enabled = !busy && !awaitingFolder, onClick = { export("save") }) {
                            Text(if (Build.VERSION.SDK_INT >= 29) "保存相册" else "保存到文件夹")
                        }
                    }
                } else {
                    Text(snapshot, color = p.secondary, fontSize = 12.sp)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = only, onCheckedChange = { only = it })
                        Text(if (only) "仅导出对话正文" else "含思考、工具和系统记录", modifier = Modifier.weight(1f))
                        TextButton(onClick = { pick = !pick }) { Text(if (pick) "恢复整场" else "多选") }
                    }
                    LazyColumn(Modifier.weight(1f)) {
                        items(indexed) { i ->
                            val m = rows[i]
                            val previewText = (if (m.role == Role.User) skillDisplay(m.text) else m.text)
                                .ifBlank { m.tool?.title ?: m.thought.ifBlank { "图片" } }
                                .take(220)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        selected = if (!pick) setOf(i) else if (i in selected) selected - i else selected + i
                                        pick = true
                                    }
                                    .padding(vertical = 9.dp)
                            ) {
                                Checkbox(checked = !pick || i in selected, onCheckedChange = null)
                                Column(Modifier.padding(start = 10.dp)) {
                                    Text(
                                        when (m.role) {
                                            Role.User -> "我"
                                            Role.Assistant -> name
                                            Role.Tool -> "工具"
                                            Role.Thought -> "思考"
                                            else -> "系统"
                                        },
                                        color = p.accent
                                    )
                                    Text(previewText, maxLines = 3)
                                }
                            }
                            HorizontalDivider(color = p.hairline)
                        }
                    }
                    Text("已选 " + indexed.count { !pick || it in selected } + " 条 · 点格式直接分享", fontSize = 12.sp, color = p.secondary)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        for (ext in listOf("md", "txt", "html", "all")) {
                            TextButton(enabled = !busy && !awaitingFolder && notes.isNotEmpty(), onClick = { export(ext) }) {
                                Text(if (ext == "all") "三种全给" else ext.uppercase())
                            }
                        }
                    }
                    Row {
                        TextButton(enabled = notes.isNotEmpty(), onClick = { copy(noteText(notes, false)) }) { Text("合并复制") }
                        TextButton(enabled = !busy && !awaitingFolder && notes.isNotEmpty(), onClick = { export("folder") }) { Text("三份另存") }
                        TextButton(enabled = notes.isNotEmpty(), onClick = { showCard = true }) { Text("生成长图") }
                    }
                }
                if (status.isNotBlank()) Text(status, color = p.secondary, modifier = Modifier.padding(bottom = 10.dp))
            }
        }
    }
}
