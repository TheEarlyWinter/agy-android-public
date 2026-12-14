package com.example.agyandroid.compose.data

import java.util.Locale

/**
 * v1.5.0 prompt attachments.
 *
 * One picture or one document rides the same attachment-id channel to the
 * bridge. These are the pure rules the composer and the upload queue share:
 * what counts as a supported file, how a name is made safe, how big is too
 * big and how the size is shown. No Android types here on purpose, so every
 * rule is pinned by a plain JVM test.
 */

/** What one attachment is; [wire] is the string the bridge reports. */
enum class AttachmentKind(val wire: String) {
    Image("image"),
    File("file");

    companion object {
        /** Unknown / empty wire values fall back to the name-derived kind. */
        fun fromWire(wire: String, name: String): AttachmentKind = when (wire) {
            File.wire -> File
            Image.wire -> Image
            else -> if (isImageName(name)) Image else File
        }
    }
}

/** Limits the composer and the upload queue enforce before any network call. */
object AttachmentRules {
    /** One message carries at most nine attachments (pictures + documents). */
    const val MAX_PER_MESSAGE = 9

    /** Mirrors the bridge's 15 MiB per-upload cap. */
    const val MAX_BYTES = 15L * 1024 * 1024

    /** Mirrors the bridge's name cap; the extension always survives. */
    const val MAX_NAME_CHARS = 120

    /** The bridge inlines text files up to this size into the prompt. */
    const val INLINE_TEXT_BYTES = 64L * 1024
}

/** One uploaded attachment's details, kept beside the store's id/name/uri. */
data class AttachmentInfo(
    val id: String = "",
    val name: String = "",
    val kind: AttachmentKind = AttachmentKind.Image,
    val mime: String = "",
    val bytes: Long = 0L
)

/** One attachment still on its way to the bridge. */
data class AttachmentUpload(
    val key: String = "",
    /** The owning conversation, as the store's "source|cid" compound key. */
    val conv: String = "",
    val name: String = "",
    val kind: AttachmentKind = AttachmentKind.File,
    val bytes: Long = 0L
)

private val imageExtensions = setOf("png", "jpg", "jpeg", "webp", "gif")

/**
 * The extension allowlist for documents; the image set above is accepted too.
 * Executable containers (.exe .bat .ps1 .sh .cmd .dll .msi …) are absent by
 * design — the bridge enforces the same list again on its side.
 */
private val documentExtensions = setOf(
    "pdf",
    "log", "txt", "md", "csv",
    "json", "xml", "html", "htm", "yaml", "yml",
    "toml", "py", "go", "kt", "kts", "java", "js", "ts", "tsx", "jsx",
    "c", "cpp", "h", "rs", "sql", "gradle", "ini", "conf", "diff", "patch"
)

/** Lower-case extension without the dot, or "" when there is none. */
fun attachmentExtension(name: String): String {
    val cut = name.lastIndexOf('.')
    if (cut <= 0 || cut == name.length - 1) return ""
    return name.substring(cut + 1).lowercase(Locale.US)
}

/** True when the name (not the MIME, which a picker often does not know) says picture. */
fun isImageName(name: String): Boolean = attachmentExtension(name) in imageExtensions

/** True when the name is one of the supported document / text / code types. */
fun isSupportedAttachmentName(name: String): Boolean {
    val ext = attachmentExtension(name)
    return ext in imageExtensions || ext in documentExtensions
}

private val codeExtensions = setOf(
    "py", "go", "kt", "kts", "java", "js", "ts", "tsx", "jsx",
    "c", "cpp", "h", "rs", "sql", "gradle", "ini", "conf", "diff", "patch", "toml"
)

/** True for source-code names, so the pill can show the code icon. */
fun isCodeAttachmentName(name: String): Boolean = attachmentExtension(name) in codeExtensions

/** The kind the composer should render this attachment as. */
fun attachmentKindOf(name: String, wire: String = ""): AttachmentKind =
    AttachmentKind.fromWire(wire, name)

/**
 * The Content-Type sent with the upload. It is a hint only — the bridge
 * re-derives the type from the extension and the bytes — but a correct value
 * keeps the multipart part honest for anything that logs it.
 */
fun attachmentMimeFor(name: String): String = when (attachmentExtension(name)) {
    "png" -> "image/png"
    "jpg", "jpeg" -> "image/jpeg"
    "webp" -> "image/webp"
    "gif" -> "image/gif"
    "pdf" -> "application/pdf"
    "md" -> "text/markdown"
    "csv" -> "text/csv"
    "json" -> "application/json"
    "xml" -> "application/xml"
    "html", "htm" -> "text/html"
    "yaml", "yml" -> "text/yaml"
    else -> if (attachmentExtension(name).isEmpty()) "application/octet-stream" else "text/plain"
}

/**
 * Strips everything that could make a name dangerous to append to an
 * attachment id on disk: directory parts (both separators), control bytes,
 * Windows-illegal runes and every ".." run. Returns "" when nothing is left.
 */
fun sanitizeAttachmentName(raw: String): String {
    var s = raw.trim()
    if (s.isEmpty()) return ""
    val cut = s.indexOfLast { it == '/' || it == '\\' }
    if (cut >= 0) s = s.substring(cut + 1)
    val kept = StringBuilder(s.length)
    for (ch in s) {
        when {
            ch.code == 0 || ch.code < 0x20 || ch.code == 0x7f -> continue
            ch in "/\\:*?\"<>|" -> continue
            else -> kept.append(ch)
        }
    }
    var out = kept.toString().trim()
    out = out.trimStart('.')
    while (out.contains("..")) out = out.replace("..", ".")
    if (out.isEmpty() || out == ".") return ""
    if (out.codePointCount(0, out.length) > AttachmentRules.MAX_NAME_CHARS) {
        val dot = out.lastIndexOf('.')
        val ext = if (dot > 0) out.substring(dot) else ""
        val base = if (ext.isEmpty()) out else out.substring(0, dot)
        val keep = (AttachmentRules.MAX_NAME_CHARS - ext.length).coerceAtLeast(1)
        out = takeCodePoints(base, keep) + ext
    }
    return out
}

private fun takeCodePoints(s: String, max: Int): String {
    if (max <= 0) return ""
    if (s.codePointCount(0, s.length) <= max) return s
    return s.substring(0, s.offsetByCodePoints(0, max))
}

/** "512 B" / "2.0 KB" / "15.0 MB", the same shape the bridge's prompt hint uses. */
fun formatAttachmentBytes(bytes: Long): String {
    if (bytes < 1024) return "$bytes B"
    val units = arrayOf("KB", "MB", "GB")
    var value = bytes.toDouble() / 1024.0
    var unit = 0
    while (value >= 1024.0 && unit < units.size - 1) {
        value /= 1024.0
        unit++
    }
    return String.format(Locale.US, "%.1f %s", value, units[unit])
}

/** How many more attachments one message can take. */
fun remainingAttachmentSlots(current: Int): Int =
    (AttachmentRules.MAX_PER_MESSAGE - current).coerceAtLeast(0)

/** Whether [adding] more attachments fit next to [current] (staged + uploading). */
fun canAddAttachments(current: Int, adding: Int = 1): Boolean =
    current >= 0 && adding > 0 && current + adding <= AttachmentRules.MAX_PER_MESSAGE
