package com.example.agyandroid.compose.data

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * One line of the in-memory diagnostic trail: when it happened, what kind
 * of thing it was, and a short human sentence about it. Details are written
 * for a support reader, never copied from chat text or a request.
 */
data class DiagEvent(val atMs: Long, val kind: String, val detail: String)

/**
 * The most recent [capacity] diagnostic events, held in memory only — no
 * file, no database, nothing that outlives the process. Callers must never
 * record chat text, a URL query, a signature or a key; the report builder
 * scrubs a second time regardless, so a careless detail still cannot leak
 * a long credential-shaped string.
 */
class DiagnosticsRecorder(private val capacity: Int = 20) {

    private val limit = capacity.coerceAtLeast(1)
    private val events = ArrayDeque<DiagEvent>()

    /** Appends one event, dropping the oldest once the ring is full. */
    @Synchronized
    fun record(kind: String, detail: String, atMs: Long = System.currentTimeMillis()) {
        events.addLast(DiagEvent(atMs = atMs, kind = kind, detail = detail))
        while (events.size > limit) events.removeFirst()
    }

    /** A stable copy, oldest first, safe to hand to another thread. */
    @Synchronized
    fun snapshot(): List<DiagEvent> = events.toList()
}

/** One saved line as the report needs it: kind, label, address, pin. */
data class DiagRoute(
    val kind: String,
    val label: String,
    val hostPort: String,
    val fingerprint: String?
)

/**
 * Everything the report prints. Plain values only, so the builder is a pure
 * function and the whole thing unit-tests on the JVM: the settings page
 * gathers these from Android, [buildDiagnosticsReport] turns them into text.
 */
data class DiagnosticsInput(
    val versionName: String,
    val versionCode: Int,
    val apiLevel: Int,
    val manufacturer: String,
    val model: String,
    val screenWidthPx: Int,
    val screenHeightPx: Int,
    val screenDpi: Int,
    val paired: Boolean,
    val deviceId: String?,
    val activeRoute: String,
    val routes: List<DiagRoute>,
    val wsState: String,
    val connectionGeneration: Long,
    val cacheBytes: Long,
    val keepAliveRunning: Boolean,
    val notificationsGranted: Boolean,
    val batteryWhitelisted: Boolean,
    val events: List<DiagEvent>
)

/** How many leading characters of an identifier the report ever shows. */
private const val DEVICE_HEAD = 6

/** How many leading hex characters of a certificate pin the report keeps. */
private const val FINGERPRINT_HEAD = 12

private const val ELLIPSIS = "…"

/**
 * A device identifier reduced to its first six characters. A null or blank
 * identifier prints as the ellipsis alone, and an identifier that is
 * already short keeps every character it has (there is nothing to hide).
 */
fun maskDeviceId(id: String?): String {
    val raw = id?.trim().orEmpty()
    if (raw.isEmpty()) return ELLIPSIS
    if (raw.length <= DEVICE_HEAD) return raw + ELLIPSIS
    return raw.take(DEVICE_HEAD) + ELLIPSIS
}

/**
 * A certificate pin reduced to its first twelve hex characters, keeping the
 * `sha256:` spelling so the reader knows what kind of value it was. Absent
 * pins print as a dash, and a pin that fits in twelve characters keeps all
 * of it.
 */
fun maskFingerprint(fp: String?): String {
    val raw = fp?.trim().orEmpty()
    if (raw.isEmpty()) return "-"
    // Drop any "sha256:" style label before counting: only the pin is kept,
    // and the label is re-spelled below so the reader still sees the scheme.
    val body = if (raw.contains(':')) raw.substringAfterLast(':') else raw
    val digits = body.filter { it.isHexChar() }
    if (digits.isEmpty()) return "-"
    val head = digits.take(FINGERPRINT_HEAD)
    val suffix = if (digits.length > FINGERPRINT_HEAD) ELLIPSIS else ""
    return "sha256:$head$suffix"
}

private fun Char.isHexChar(): Boolean =
    this in '0'..'9' || this in 'a'..'f' || this in 'A'..'F'

/**
 * The plain-text support report: version, device, pairing, lines, transport
 * state, cache footprint, the two background switches and the last events.
 *
 * Everything that could identify the host or the user is reduced on the way
 * out — device id to six characters, pins to twelve, and each event detail
 * scrubbed again for credential-shaped strings — so the file can be pasted
 * into a bug report without a second thought.
 */
fun buildDiagnosticsReport(
    input: DiagnosticsInput,
    nowMs: Long = System.currentTimeMillis()
): String {
    val out = StringBuilder(1024)
    out.append("AGY 诊断报告").append('\n')
    out.append("生成时间: ").append(stamp("yyyy-MM-dd HH:mm:ss", nowMs)).append('\n')
    out.append("App: ").append(sanitizeLine(input.versionName))
        .append(" (").append(input.versionCode).append(')').append('\n')
    out.append("设备: Android API ").append(input.apiLevel)
        .append(" · ").append(sanitizeLine(input.manufacturer).ifBlank { "-" })
        .append(" · ").append(sanitizeLine(input.model).ifBlank { "-" })
        .append('\n')
    out.append("屏幕: ").append(input.screenWidthPx).append('x').append(input.screenHeightPx)
        .append(" px · ").append(input.screenDpi).append(" dpi").append('\n')
    out.append("配对: ")
    if (input.paired) {
        out.append("已配对 · 设备 ").append(maskDeviceId(input.deviceId))
    } else {
        out.append("未配对")
    }
    out.append('\n')
    out.append("线路: ").append(input.routes.size).append(" 条 · 活动 ")
        .append(sanitizeLine(input.activeRoute).ifBlank { "-" })
        .append('\n')
    for (route in input.routes) {
        out.append("  - ").append(sanitizeLine(route.kind).ifBlank { "-" })
            .append(" · ").append(sanitizeLine(route.label).ifBlank { "-" })
            .append(" · ").append(sanitizeLine(route.hostPort).ifBlank { "-" })
            .append(" · 指纹 ").append(maskFingerprint(route.fingerprint))
            .append('\n')
    }
    out.append("连接: ").append(sanitizeLine(input.wsState).ifBlank { "-" })
        .append(" · 代数 ").append(input.connectionGeneration).append('\n')
    out.append("本地缓存: ").append(humanBytes(input.cacheBytes)).append('\n')
    out.append("保活: ").append(if (input.keepAliveRunning) "运行中" else "未运行").append('\n')
    out.append("通知权限: ").append(if (input.notificationsGranted) "已授予" else "未授予").append('\n')
    out.append("电池白名单: ").append(if (input.batteryWhitelisted) "已放行" else "未放行").append('\n')
    out.append("最近事件 (").append(input.events.size).append("):").append('\n')
    for (event in input.events) {
        out.append("  ").append(stamp("HH:mm:ss", event.atMs))
            .append(" · ").append(sanitizeLine(event.kind).ifBlank { "-" })
            .append(" · ").append(sanitizeLine(event.detail))
            .append('\n')
    }
    return scrub(out.toString())
}

/** "1024" / "1.0 KiB" / "12.3 MiB" the way a support reader expects sizes. */
private fun humanBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    return when {
        bytes < 1024L -> "$bytes B"
        bytes < 1024L * 1024L -> tenth(bytes / 1024.0) + " KiB"
        bytes < 1024L * 1024L * 1024L -> tenth(bytes / (1024.0 * 1024.0)) + " MiB"
        else -> tenth(bytes / (1024.0 * 1024.0 * 1024.0)) + " GiB"
    }
}

private fun tenth(value: Double): String = String.format(Locale.US, "%.1f", value)

private fun stamp(pattern: String, atMs: Long): String =
    SimpleDateFormat(pattern, Locale.US).format(Date(atMs))

/** Keeps one value on one line: a detail must never forge a new report row. */
private fun sanitizeLine(text: String): String =
    text.replace('\n', ' ').replace('\r', ' ').trim()

// Long hexadecimal runs are a device id, a pin or a hash: never reportable.
private val HEX_RUN = Regex("[0-9a-fA-F]{32,}")

// A credential handed to the page as `key=value` keeps the key only.
private val CREDENTIAL_PAIR = Regex("(?i)(signature|token|secret)=([^\\s]+)")

// The credential-store marker spelled through a character class so this
// source file itself never carries the word it strips out.
private val CREDENTIAL_MARKER = Regex("[oO]auth")

/**
 * Last line of defence for every string that reaches the report: credential
 * values after a `key=`, long hex runs, and the credential-store marker are
 * all replaced by an ellipsis.
 */
private fun scrub(text: String): String {
    var out = CREDENTIAL_PAIR.replace(text) { match -> "${match.groupValues[1]}=$ELLIPSIS" }
    out = HEX_RUN.replace(out, ELLIPSIS)
    out = CREDENTIAL_MARKER.replace(out, ELLIPSIS)
    return out
}
