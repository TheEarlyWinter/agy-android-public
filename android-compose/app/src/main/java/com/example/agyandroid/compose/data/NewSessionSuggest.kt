package com.example.agyandroid.compose.data

/**
 * The new-session sheet's shortcut row, as pure data so it can be tested on
 * the JVM (F2, v1.5.0).
 *
 * Two sources feed it and neither is trusted alone: the host reports the
 * folders it has worked in lately (`meta.recentCwds`), and the phone's own
 * session cache carries a `cwd` per conversation — which is the only thing a
 * 1.4.x bridge gives us. They are merged newest-first, normalised for
 * Windows' two separators, and deduplicated, because the same folder must
 * never show up twice as two chips.
 */

/** How many directory chips the row keeps (the host itself caps at 12). */
const val RECENT_CWD_LIMIT: Int = 12

/** One chip: the full path it fills in, plus the name it shows. */
data class CwdSuggestion(
    val path: String,
    val label: String,
    val isDefault: Boolean = false
)

/** One model chip: the id sent on create, plus the name it shows. */
data class ModelSuggestion(
    val id: String,
    val label: String
)

/**
 * The last path segment, for a chip's label: `C:\work\agy-android` and
 * `C:/work/agy-android` both answer `agy-android`, a trailing separator is
 * ignored, and a bare root (`C:\`, `/`) answers itself instead of an empty
 * string. Windows drive letters keep their colon so the chip still reads as
 * a place.
 */
fun cwdLeafName(path: String): String {
    val trimmed = path.trim().trimEnd('\\', '/')
    if (trimmed.isEmpty()) return path.trim()
    val cut = maxOf(trimmed.lastIndexOf('\\'), trimmed.lastIndexOf('/'))
    val leaf = if (cut >= 0) trimmed.substring(cut + 1) else trimmed
    return leaf.ifEmpty { trimmed }
}

/**
 * Strips the leading `/` or `\` that URI-style Windows paths carry when an
 * ACP host reports `/C:/Users/foo` (leaving POSIX `/home/foo` untouched), so
 * picking a cached chip never sends an invalid `\C:\...` path to CreateFile.
 */
fun normalizeHostCwd(path: String): String {
    val trimmed = path.trim()
    if (trimmed.length >= 3 &&
        (trimmed[0] == '/' || trimmed[0] == '\\') &&
        trimmed[1].isLetter() &&
        trimmed[2] == ':'
    ) {
        return trimmed.substring(1)
    }
    return trimmed
}

/**
 * The identity of a directory, for deduplication and for "is this chip lit":
 * trimmed, no trailing separator, one separator spelling (`/` folded into
 * `\`, because the host is a Windows box and the same folder comes back
 * either way), case-folded. Paths on a POSIX host would only collide here if
 * a directory name literally contained a backslash.
 */
internal fun cwdKey(path: String): String =
    normalizeHostCwd(path).trimEnd('\\', '/').replace('/', '\\').lowercase()

/**
 * Merges the host's recent folders with the session cache's directories
 * into the row the sheet renders: the "default" entry first (when the host
 * named one), then the host's list in its own order, then session folders
 * newest first. Blank entries, the default path itself, and repeats of a
 * folder already on the row are dropped, and the tail is capped at [limit].
 */
fun recentCwdSuggestions(
    recentFromMeta: List<String>,
    defaultCwd: String,
    sessions: List<SessionSummary>,
    limit: Int = RECENT_CWD_LIMIT
): List<CwdSuggestion> {
    val out = mutableListOf<CwdSuggestion>()
    val seen = mutableSetOf<String>()
    val wanted = limit.coerceAtLeast(0)

    val default = normalizeHostCwd(defaultCwd)
    if (default.isNotEmpty()) {
        out += CwdSuggestion(path = default, label = cwdLeafName(default), isDefault = true)
        seen += cwdKey(default)
    } else {
        // Still offer the escape hatch: an empty path means "let the host
        // pick", which is exactly what the old empty text field meant.
        out += CwdSuggestion(path = "", label = "", isDefault = true)
    }

    fun add(path: String): Boolean {
        // Full: stop before adding, so limit = 0 really means "default only".
        if (out.count { !it.isDefault } >= wanted) return true
        val clean = normalizeHostCwd(path)
        if (clean.isEmpty()) return false
        if (!seen.add(cwdKey(clean))) return false
        out += CwdSuggestion(path = clean, label = cwdLeafName(clean))
        return out.count { !it.isDefault } >= wanted
    }

    for (dir in recentFromMeta) {
        if (add(dir)) return out
    }
    val ordered = sessions.sortedByDescending { it.updatedMs }
    for (row in ordered) {
        if (add(row.cwd)) return out
    }
    return out
}

/**
 * The model row: "host default" first (empty id — the bridge then starts the
 * session with whatever it is configured for), then every model the host
 * advertises in its own order. Ids are deduplicated so a catalog that repeats
 * itself cannot draw the same chip twice; blank ids are dropped.
 */
fun modelSuggestions(models: List<ModelOption>): List<ModelSuggestion> {
    val out = mutableListOf(ModelSuggestion(id = "", label = "宿主机默认"))
    val seen = mutableSetOf("")
    for (model in models) {
        val id = model.id.trim()
        if (id.isEmpty() || !seen.add(id)) continue
        val name = model.name.trim()
        out += ModelSuggestion(id = id, label = name.ifEmpty { id })
    }
    return out
}

/**
 * Which chip is lit, as an index into [suggestions]: the one whose path the
 * field still holds, or -1 when the path is hand-typed (nobody's chip). A
 * blank field matches only the empty "host decides" chip, because a blank
 * field is not the same promise as a concrete folder. The comparison ignores
 * a trailing separator and case, so picking a chip and then deleting its
 * trailing slash does not dim it.
 */
fun cwdChipIndex(cwd: String, suggestions: List<CwdSuggestion>): Int {
    val target = cwdKey(cwd)
    return suggestions.indexOfFirst { chip -> cwdKey(chip.path) == target }
}
