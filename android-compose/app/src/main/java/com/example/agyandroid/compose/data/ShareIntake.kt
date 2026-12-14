package com.example.agyandroid.compose.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.OpenableColumns
import java.io.File
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID

/**
 * v1.5.0 system share intake ("share to AGY").
 *
 * The whole decision chain is plain Kotlin: what an ACTION_SEND /
 * ACTION_SEND_MULTIPLE intent carried, how the shared text merges into a
 * draft without overwriting it, which streams fit the nine-file cap, which
 * names survive the bridge's allowlist, and which conversations the target
 * sheet offers. The Android-only tail (extra reading, the copy into
 * cacheDir/share_intake/, the cache sweep) sits at the bottom, so every rule
 * above stays pinned by a bare-JVM test.
 *
 * One rule outranks everything here: a share only ever fills the draft and
 * the attachment queue. Nothing in this file sends a prompt.
 */

/** The two system actions a share can arrive on. */
const val SHARE_ACTION_SEND = "android.intent.action.SEND"
const val SHARE_ACTION_SEND_MULTIPLE = "android.intent.action.SEND_MULTIPLE"

/** One stream a share intent carried, reduced to plain strings. */
data class ShareStream(
    val uri: String = "",
    /** A name the sender already knew (rare); empty means "ask the provider". */
    val name: String = "",
    val mime: String = ""
)

/**
 * Everything one share offered. No Android types: an intent is unpacked into
 * this shape once, and everything after that is testable math.
 */
data class ShareRequest(
    val action: String = "",
    val text: String = "",
    val subject: String = "",
    val mime: String = "",
    val streams: List<ShareStream> = emptyList()
) {
    /** Nothing worth opening the target sheet for. */
    fun isEmpty(): Boolean = text.isBlank() && subject.isBlank() && streams.isEmpty()
}

/**
 * One attachment after the cache copy. [path] is our private copy (the only
 * thing that survives the sender's grant expiring), [source] is the original
 * uri, kept so the staged picture chip still has something to preview.
 */
data class ShareFile(
    val name: String = "",
    val path: String = "",
    val source: String = "",
    val mime: String = "",
    val bytes: Long = 0L
)

/** What one intake produced: merged text, the copies that survived, what was dropped. */
data class ShareIntakeResult(
    val text: String = "",
    val files: List<ShareFile> = emptyList(),
    /** Streams the nine-attachment cap left behind (never copied). */
    val truncated: Int = 0,
    /** Ready-to-show reasons, one per stream that could not be taken. */
    val rejected: List<String> = emptyList()
)

/** The share waiting for a target choice — exactly what the sheet shows. */
data class PendingShare(
    val text: String = "",
    val files: List<ShareFile> = emptyList()
)

/** True for the two actions the manifest registers. */
fun isShareAction(action: String?): Boolean =
    action == SHARE_ACTION_SEND || action == SHARE_ACTION_SEND_MULTIPLE

/** What an incoming share should do before a single file is touched. */
enum class ShareGate {
    /** Not a share, or nothing in it worth a sheet. */
    Ignore,

    /** Nowhere to put it yet: show the pairing page and take nothing. */
    NeedsPairing,

    /** Copy the streams and ask for a target conversation. */
    ShowTargets
}

/**
 * The first decision every share takes: an unpaired phone has no
 * conversation to aim at, so the pairing page is the only correct landing —
 * silently copying files for a host that is not there would just be litter.
 */
fun shareGate(paired: Boolean, request: ShareRequest): ShareGate = when {
    !isShareAction(request.action) || request.isEmpty() -> ShareGate.Ignore
    !paired -> ShareGate.NeedsPairing
    else -> ShareGate.ShowTargets
}

/**
 * A stable fingerprint of one delivery. The activity keeps the last one it
 * consumed so a restored intent (process death, activity rebuild) is not
 * appended to the draft a second time.
 */
fun shareSignature(request: ShareRequest): String =
    buildString {
        append(request.action)
        append('|').append(request.text)
        append('|').append(request.subject)
        for (stream in request.streams) append('|').append(stream.uri)
    }

/**
 * Whether this delivery still needs handling. A request whose action was
 * already cleared, that carries nothing, or whose fingerprint matches the
 * one already consumed is ignored.
 */
fun shouldConsumeShare(handledSignature: String, request: ShareRequest): Boolean =
    isShareAction(request.action) && !request.isEmpty() && shareSignature(request) != handledSignature

/**
 * The text a share contributes. Browser shares carry the page title as
 * EXTRA_SUBJECT and the URL as EXTRA_TEXT; the title is put above the body
 * unless the body already opens with it (many apps repeat it).
 */
fun composeSharedText(text: String, subject: String): String {
    val body = text.trim()
    val head = subject.trim()
    if (head.isEmpty()) return body
    if (body.isEmpty()) return head
    // Apps that already folded the title into the body ("示例页面 https://…")
    // must not get it twice; a title merely mentioned mid-sentence still
    // keeps its own line.
    if (body.startsWith(head)) return body
    return head + "\n" + body
}

/**
 * Draft merge: the share is appended below whatever the user already typed.
 * A lone newline joins them (never a blank line, never an overwrite), and an
 * empty draft simply becomes the shared text.
 */
fun appendSharedText(existing: String, incoming: String): String {
    val add = incoming.trim()
    if (add.isEmpty()) return existing
    if (existing.isEmpty()) return add
    return if (existing.endsWith("\n")) existing + add else existing + "\n" + add
}

/** Streams with blank uris dropped and repeats collapsed; original order kept. */
fun shareStreams(streams: List<ShareStream>): List<ShareStream> {
    val seen = mutableSetOf<String>()
    val out = mutableListOf<ShareStream>()
    for (stream in streams) {
        if (stream.uri.isBlank()) continue
        if (!seen.add(stream.uri)) continue
        out += stream
    }
    return out
}

/** The streams that fit, and how many were left over. */
data class ShareStreamWindow(val kept: List<ShareStream>, val dropped: Int)

/** The nine-per-message cap, applied before a single byte is copied. */
fun takeShareStreams(
    streams: List<ShareStream>,
    max: Int = AttachmentRules.MAX_PER_MESSAGE
): ShareStreamWindow {
    val cap = max.coerceAtLeast(0)
    if (streams.size <= cap) return ShareStreamWindow(streams, 0)
    return ShareStreamWindow(streams.take(cap), streams.size - cap)
}

/** The file extension a MIME type implies, or "" when it implies none. */
fun extensionForMime(mime: String): String =
    when (mime.substringBefore(';').trim().lowercase(Locale.US)) {
        "image/png" -> "png"
        "image/jpeg", "image/jpg" -> "jpg"
        "image/webp" -> "webp"
        "image/gif" -> "gif"
        "application/pdf" -> "pdf"
        "text/plain" -> "txt"
        "text/markdown" -> "md"
        "text/csv" -> "csv"
        "application/json" -> "json"
        "application/xml", "text/xml" -> "xml"
        "text/html" -> "html"
        "text/yaml", "application/yaml" -> "yaml"
        else -> ""
    }

/**
 * Whether one shared stream may be opened at all.
 *
 * MainActivity is exported and .json/.txt are attachment types, so an
 * unchecked scheme is a privilege leak: a third-party ACTION_SEND carrying
 * `file:///data/data/<pkg>/…` would otherwise be copied straight into a
 * draft. Only `content://` from another app's provider is share material —
 * our own FileProvider (the camera/share-out authority) is excluded too,
 * because handing our private files back to ourselves through a share
 * intent proves nothing about who sent it.
 */
fun isAllowedShareStreamUri(uri: String, ownFileProviderAuthority: String): Boolean {
    val schemeEnd = uri.indexOf(':')
    if (schemeEnd <= 0) return false
    if (!uri.substring(0, schemeEnd).equals("content", ignoreCase = true)) return false
    val authority = shareUriAuthority(uri, schemeEnd)
    if (authority.isEmpty()) return false
    // Android multi-user content URIs carry a `userId@` prefix in front of
    // the provider authority (content://0@<authority>/…): strip everything
    // up to the last '@' before comparing, or our own FileProvider would
    // slip past the exclusion wearing a user prefix.
    val providerAuthority = authority.substringAfterLast('@')
    if (providerAuthority.isEmpty()) return false
    return !providerAuthority.equals(ownFileProviderAuthority, ignoreCase = true)
}

/** The authority of a uri string: between `://` and the next `/`, `?` or `#`. */
private fun shareUriAuthority(uri: String, schemeEnd: Int): String {
    val slashes = schemeEnd + 1
    if (!uri.startsWith("//", slashes)) return ""
    val from = slashes + 2
    var end = uri.length
    for (index in from until uri.length) {
        when (uri[index]) {
            '/', '?', '#' -> {
                end = index
                break
            }
        }
    }
    return uri.substring(from, end)
}

/** The last path segment of a uri, percent-decoded, query and fragment cut off. */
private fun uriTail(uri: String): String {
    val cut = uri.indexOfFirst { it == '?' || it == '#' }
    val path = if (cut >= 0) uri.substring(0, cut) else uri
    val last = path.substringAfterLast('/')
    return runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
}

/**
 * The display name one shared stream should carry.
 *
 * Preference order: the provider's own name, then the uri's last segment,
 * then a neutral stem — with the extension recovered from the MIME type when
 * the name has none, because a content uri's tail ("image:1042") never
 * carries one and the bridge types every attachment by its extension.
 */
fun resolveShareName(hint: String, uri: String, mime: String): String {
    val fromHint = sanitizeAttachmentName(hint)
    if (fromHint.isNotEmpty() && attachmentExtension(fromHint).isNotEmpty()) return fromHint
    val fromUri = sanitizeAttachmentName(uriTail(uri))
    val base = when {
        fromHint.isNotEmpty() -> fromHint
        fromUri.isNotEmpty() -> fromUri
        else -> "shared"
    }
    if (attachmentExtension(base).isNotEmpty()) return base
    val ext = extensionForMime(mime)
    return if (ext.isEmpty()) base else sanitizeAttachmentName("$base.$ext")
}

/** One line for the sheet's preview: "文字 + 2 个附件". */
fun shareSummary(text: String, files: Int): String {
    val hasText = text.isNotBlank()
    return when {
        hasText && files > 0 -> "文字 + $files 个附件"
        hasText -> "文字"
        files > 0 -> "$files 个附件"
        else -> ""
    }
}

/** A short single-line preview of the shared text (newlines folded, tail cut). */
fun sharePreview(text: String, max: Int = 90): String {
    val flat = text.replace(Regex("\\s+"), " ").trim()
    if (max <= 0 || flat.isEmpty()) return flat
    val points = flat.codePointCount(0, flat.length)
    if (points <= max) return flat
    return flat.substring(0, flat.offsetByCodePoints(0, max)) + "\u2026"
}

/** Deletes the cache copies behind a share (cancel, over-cap, failed hand-over). */
fun deleteShareFiles(files: List<ShareFile>) {
    for (file in files) {
        if (file.path.isEmpty()) continue
        runCatching { File(file.path).delete() }
    }
}

/** What one conversation row means to the sheet. */
enum class ShareTargetKind { CurrentChat, HomeChat, NewChat, Session }

/** One conversation as the sheet knows it (plain fields, no protocol types). */
data class ShareSessionRef(
    val source: String = "",
    val cid: String = "",
    val title: String = "",
    val subtitle: String = "",
    val updatedMs: Long = 0L,
    /** The summary's archive flag (v1.5.0 F5); [shareTargets] drops these. */
    val archived: Boolean = false
)

/**
 * The store's session rows, flattened into what the target sheet reads.
 *
 * The archive flag is carried through from [SessionSummary] — a session the
 * user filed away must not show up as a share target.
 */
fun shareSessionRefs(sessions: Map<Source, List<SessionSummary>>): List<ShareSessionRef> =
    sessions.flatMap { (source, rows) ->
        rows.map { row ->
            ShareSessionRef(
                source = source.wire,
                cid = row.cid,
                title = sessionDisplayTitle(row),
                subtitle = row.cwd,
                updatedMs = row.updatedMs,
                archived = row.archived
            )
        }
    }

/** One row of the target sheet. */
data class ShareTarget(
    val kind: ShareTargetKind = ShareTargetKind.Session,
    val source: String = "",
    val cid: String = "",
    val title: String = "",
    val subtitle: String = "",
    val updatedMs: Long = 0L
)

/** How many recents the sheet lists below its three shortcuts. */
const val SHARE_RECENT_LIMIT = 8

/**
 * The sheet's rows, in order: the conversation on screen ("current", only
 * when one is open), the standing home conversation, "new conversation",
 * then the most recently active conversations.
 *
 * Archived conversations are excluded here — a share is aimed at something
 * the user still works with. The flag comes from [ShareSessionRef.archived],
 * which [shareSessionRefs] fills from the session summary.
 */
fun shareTargets(
    sessions: List<ShareSessionRef>,
    current: ShareSessionRef? = null,
    home: ShareSessionRef? = null,
    recentLimit: Int = SHARE_RECENT_LIMIT
): List<ShareTarget> {
    val targets = mutableListOf<ShareTarget>()
    val used = mutableSetOf<String>()

    if (current != null && current.cid.isNotEmpty()) {
        targets += ShareTarget(
            kind = ShareTargetKind.CurrentChat,
            source = current.source,
            cid = current.cid,
            title = "当前对话",
            subtitle = current.title
        )
        used += current.cid
    }
    if (home != null && home.cid.isNotEmpty() && used.add(home.cid)) {
        targets += ShareTarget(
            kind = ShareTargetKind.HomeChat,
            source = home.source,
            cid = home.cid,
            title = "当前主对话",
            subtitle = home.title
        )
    }
    targets += ShareTarget(
        kind = ShareTargetKind.NewChat,
        source = current?.source?.ifEmpty { null } ?: home?.source.orEmpty(),
        cid = "",
        title = "新建对话",
        subtitle = "在宿主机上新建一个对话再放进去"
    )
    val recent = sessions
        .asSequence()
        .filter { it.cid.isNotEmpty() && !it.archived && it.cid !in used }
        .sortedByDescending { it.updatedMs }
        .take(recentLimit.coerceAtLeast(0))
        .toList()
    for (row in recent) {
        targets += ShareTarget(
            kind = ShareTargetKind.Session,
            source = row.source,
            cid = row.cid,
            title = row.title.ifEmpty { row.cid.take(8) },
            subtitle = row.subtitle,
            updatedMs = row.updatedMs
        )
    }
    return targets
}

// -- Android side: reading the intent, copying the streams ------------------

/**
 * The only Android-touching part: unpack an intent, copy every accepted
 * stream into cacheDir/share_intake/ (the grant a sender hands us dies with
 * the activity switch, so the bytes must be ours before anything else
 * happens), and sweep copies older than a day.
 */
object ShareIntakeIo {

    /** Where the private copies live, under cacheDir. */
    const val CACHE_DIR = "share_intake"

    /** Copies older than this are leftovers from a crash and get swept. */
    const val CACHE_TTL_MS = 24L * 60 * 60 * 1000

    /** An intent reduced to [ShareRequest]; never throws on a hostile extra. */
    fun read(intent: Intent): ShareRequest {
        val action = intent.action.orEmpty()
        if (!isShareAction(action)) return ShareRequest()
        val text = runCatching {
            intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString().orEmpty()
        }.getOrDefault("")
        val subject = runCatching {
            intent.getCharSequenceExtra(Intent.EXTRA_SUBJECT)?.toString().orEmpty()
        }.getOrDefault("")
        val mime = intent.type.orEmpty()
        val streams = streamUris(intent).map { (uri, type) ->
            ShareStream(uri = uri.toString(), mime = type.ifEmpty { mime })
        }
        return ShareRequest(action = action, text = text, subject = subject, mime = mime, streams = streams)
    }

    /** Every stream uri the intent carries, single, multiple or only in clipData. */
    private fun streamUris(intent: Intent): List<Pair<Uri, String>> {
        val out = mutableListOf<Pair<Uri, String>>()
        val type = intent.type.orEmpty()
        val single = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM)
            }
        }.getOrNull()
        if (single != null) out += single to type
        val many = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
            }
        }.getOrNull()
        many?.forEach { if (it != null) out += it to type }
        val clip = intent.clipData
        if (clip != null) {
            val description = clip.description
            // The description's mime list is NOT indexed by clip item: asking
            // for mime type `index` reads past the list on multi-image shares
            // and silently falls back to "". The description carries one
            // shared type for every item; intake() still falls back to the
            // resolver's per-uri type when that type gives no extension.
            val descriptionMime = if (description != null && description.mimeTypeCount > 0) {
                runCatching { description.getMimeType(0) }.getOrDefault("")
            } else {
                ""
            }
            for (index in 0 until clip.itemCount) {
                val item = clip.getItemAt(index)
                val uri = item.uri ?: continue
                out += uri to descriptionMime.ifEmpty { type }
            }
        }
        return out
    }

    /**
     * Copies the share into our cache and reports what it became. Runs off
     * the main thread: up to nine files, 15 MiB each.
     */
    fun intake(context: Context, request: ShareRequest): ShareIntakeResult {
        val text = composeSharedText(request.text, request.subject)
        val window = takeShareStreams(shareStreams(request.streams))
        val dir = File(context.cacheDir, CACHE_DIR)
        runCatching { if (!dir.isDirectory) dir.mkdirs() }
        runCatching {
            dir.listFiles()?.forEach { file ->
                if (file.isFile && file.lastModified() < System.currentTimeMillis() - CACHE_TTL_MS) file.delete()
            }
        }
        val files = mutableListOf<ShareFile>()
        val rejected = mutableListOf<String>()
        for (stream in window.kept) {
            // Hard scheme gate BEFORE any resolver call: only content://
            // from a foreign provider may be opened (see
            // isAllowedShareStreamUri). file:// and our own FileProvider
            // are refused here, never copied.
            val ownAuthority = "${context.packageName}.fileprovider"
            if (!isAllowedShareStreamUri(stream.uri, ownAuthority)) {
                rejected += "打不开分享来的文件"
                continue
            }
            val uri = runCatching { Uri.parse(stream.uri) }.getOrNull()
            if (uri == null || uri.scheme.isNullOrEmpty()) {
                rejected += "打不开分享来的文件"
                continue
            }
            // A stream whose name carries no extension borrows one from the
            // MIME type — and when the sender's mime is a wildcard or wrong,
            // the provider's own type (resolver getType) is the last word.
            val resolverMime = runCatching { context.contentResolver.getType(uri) }
                .getOrNull().orEmpty()
            val effectiveMime = when {
                extensionForMime(stream.mime).isNotEmpty() -> stream.mime
                extensionForMime(resolverMime).isNotEmpty() -> resolverMime
                resolverMime.isNotEmpty() -> resolverMime
                else -> stream.mime
            }
            val name = resolveShareName(
                hint = runCatching { displayName(context, uri) }.getOrDefault(""),
                uri = stream.uri,
                mime = effectiveMime
            )
            if (!isSupportedAttachmentName(name)) {
                rejected += "不支持的文件类型：$name"
                continue
            }
            // The on-disk name is ours alone (the display name travels in
            // hintName): a uuid keeps long or non-ASCII names from ever
            // hitting a path-length limit, while the extension still lets a
            // human recognise the file in a crash sweep.
            val ext = attachmentExtension(name)
            val disk = UUID.randomUUID().toString() + if (ext.isEmpty()) "" else "." + ext
            val target = File(dir, disk)
            val copy = runCatching { copyStream(context, uri, target) }
            val failure = copy.exceptionOrNull()
            if (failure != null) {
                runCatching { target.delete() }
                rejected += if (failure is ShareFileTooLarge) "文件超过 15 MB：$name" else "打不开文件：$name"
                continue
            }
            val bytes = copy.getOrDefault(0L)
            if (bytes <= 0L) {
                runCatching { target.delete() }
                rejected += "读不到文件内容：$name"
                continue
            }
            files += ShareFile(
                name = name,
                path = target.absolutePath,
                source = stream.uri,
                mime = attachmentMimeFor(name),
                bytes = bytes
            )
        }
        return ShareIntakeResult(
            text = text,
            files = files,
            truncated = window.dropped,
            rejected = rejected
        )
    }

    /** The provider's display name for one uri, or "" when it has none. */
    private fun displayName(context: Context, uri: Uri): String = runCatching {
        context.contentResolver.query(
            uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0).orEmpty() else ""
        }.orEmpty()
    }.getOrDefault("")

    /**
     * Copies one stream under the 15 MiB cap. Throws [ShareFileTooLarge] when
     * the source is bigger, and any read error otherwise — the caller turns
     * both into a light hint instead of a crash.
     */
    private fun copyStream(context: Context, uri: Uri, target: File): Long {
        val input = context.contentResolver.openInputStream(uri)
            ?: throw IllegalStateException("openInputStream returned null")
        input.use { stream ->
            target.outputStream().use { out ->
                val buffer = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val read = stream.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > AttachmentRules.MAX_BYTES) throw ShareFileTooLarge()
                    out.write(buffer, 0, read)
                }
                return total
            }
        }
    }

    private class ShareFileTooLarge : Exception()
}
