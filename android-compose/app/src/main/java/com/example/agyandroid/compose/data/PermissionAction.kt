package com.example.agyandroid.compose.data

/**
 * In-place approval plumbing (v1.5.0 F6): everything here is pure — no
 * Android classes — so the rules that decide what the two notification
 * buttons do (which options they carry, how the extras are read back, how
 * their PendingIntent request codes stay apart) are pinned by a JVM test
 * instead of being re-derived at the notification and receiver sites.
 */

/** Intent action behind the "allow" button of an approval notification. */
const val ACTION_PERMISSION_ALLOW = "io.github.theearlywinter.agyandroid.action.PERMISSION_ALLOW"

/** Intent action behind the "deny" button of an approval notification. */
const val ACTION_PERMISSION_DENY = "io.github.theearlywinter.agyandroid.action.PERMISSION_DENY"

/** Extra: the card's request id (the permission id on the wire). */
const val EXTRA_REQUEST_ID = "agy.requestId"

/** Extra: the option id the tapped button answers with. */
const val EXTRA_OPTION_ID = "agy.optionId"

/** Extra: the notification id to cancel once the answer is delivered. */
const val EXTRA_NOTIF_ID = "agy.notifId"

/** Extra: the notification title, kept for the "not delivered" retry card. */
const val EXTRA_NOTIF_TITLE = "agy.notifTitle"

/** Body of the notification after a failed delivery. Tap opens the app. */
const val PERMISSION_UNDELIVERED = "操作未送达，点此打开 App 重试"

/** Default button labels; the card's own option names win when present. */
const val PERMISSION_ALLOW_LABEL = "允许"
const val PERMISSION_DENY_LABEL = "拒绝"

/**
 * The option ids the notification can offer. Either side may be absent: a
 * card that only carries a reject option gets only the deny button, and a
 * card with no recognisable option gets no buttons at all (it keeps its
 * tap-to-open behaviour).
 */
data class ApprovalButtons(
    val allowOptionId: String? = null,
    val denyOptionId: String? = null,
    val allowLabel: String = PERMISSION_ALLOW_LABEL,
    val denyLabel: String = PERMISSION_DENY_LABEL
) {
    val isEmpty: Boolean get() = allowOptionId == null && denyOptionId == null
}

/**
 * Picks the two option ids for a permission card. Question cards never get
 * buttons — answering them needs the whole form, so they stay tap-to-open.
 * Mirrors the home pane's rule exactly ([isAllowOption]: ACP kind first,
 * then the name) so the notification and the in-app buttons answer with the
 * same option.
 */
fun approvalButtons(permission: PermissionRequest): ApprovalButtons? {
    if (permission.id.isBlank() || permission.options.isEmpty()) return null
    val allow = permission.options.firstOrNull { isAllowOption(it) }
    val deny = permission.options.firstOrNull { !isAllowOption(it) }
    val buttons = ApprovalButtons(
        allowOptionId = allow?.optionId?.trim()?.takeIf { it.isNotEmpty() },
        denyOptionId = deny?.optionId?.trim()?.takeIf { it.isNotEmpty() },
        allowLabel = allow?.name?.trim()?.takeIf { it.isNotEmpty() } ?: PERMISSION_ALLOW_LABEL,
        denyLabel = deny?.name?.trim()?.takeIf { it.isNotEmpty() } ?: PERMISSION_DENY_LABEL
    )
    return if (buttons.isEmpty) null else buttons
}

/**
 * One tapped button, read back from the broadcast's explicit extras.
 *
 * The request code and the PendingIntent extras are the only inputs: the
 * receiver never trusts anything a third party could supply, and
 * `exported="false"` keeps third parties from reaching it at all.
 */
data class PermissionAction(
    val sourceWire: String,
    val cid: String,
    val requestId: String,
    val optionId: String,
    val notifId: Int,
    val allow: Boolean,
    val title: String = ""
)

/**
 * Reads a tapped approval broadcast. Returns null for an alien action or any
 * missing / malformed extra, so a malformed broadcast is a no-op instead of
 * a call to the bridge.
 *
 * [EXTRA_NOTIF_ID] is read through both channels on purpose: the sender
 * writes it as a decimal String (the shape [extra] models), but a
 * notification posted by an older build carries it as a real Int extra,
 * where `Bundle.getString` returns null. [intExtra] is the Int-typed read
 * for that legacy shape; either one alone would silently break the other.
 */
fun permissionActionFor(
    action: String?,
    // [extra] stays last so trailing-lambda call sites keep binding to it.
    intExtra: (String) -> Int? = { null },
    extra: (String) -> String?
): PermissionAction? {
    val allow = when (action) {
        ACTION_PERMISSION_ALLOW -> true
        ACTION_PERMISSION_DENY -> false
        else -> return null
    }
    val cid = extra(AppController.EXTRA_CID)?.trim().orEmpty()
    val requestId = extra(EXTRA_REQUEST_ID)?.trim().orEmpty()
    val optionId = extra(EXTRA_OPTION_ID)?.trim().orEmpty()
    val notifId = extra(EXTRA_NOTIF_ID)?.trim()?.toIntOrNull() ?: intExtra(EXTRA_NOTIF_ID) ?: return null
    if (!isCidShape(cid) || requestId.isEmpty() || requestId.length > 200) return null
    if (optionId.isEmpty() || optionId.length > 200) return null
    val sourceWire = extra(AppController.EXTRA_SOURCE)?.trim().orEmpty()
        .ifEmpty { Source.Desktop.wire }
    if (!Source.isValid(sourceWire)) return null
    return PermissionAction(
        sourceWire = sourceWire,
        cid = cid,
        requestId = requestId,
        optionId = optionId,
        notifId = notifId,
        allow = allow,
        title = extra(EXTRA_NOTIF_TITLE)?.trim().orEmpty()
    )
}

/** 8-4-4-4-12 hex, the only shape a session id can have. */
fun isCidShape(value: String): Boolean {
    if (value.length != 36) return false
    for ((index, ch) in value.withIndex()) {
        val dash = index == 8 || index == 13 || index == 18 || index == 23
        if (dash) {
            if (ch != '-') return false
        } else if (!ch.isDigit() && ch.lowercaseChar() !in 'a'..'f') {
            return false
        }
    }
    return true
}

/**
 * A PendingIntent request code that is stable for one (session, card,
 * button) triple and different for every other combination.
 *
 * Two PendingIntents that differ only in extras are the SAME PendingIntent
 * (PendingIntent equality ignores extras), so "allow" and "deny" on one card
 * would collapse into whichever was built last. The tag byte and the card id
 * both go into the code to keep them apart.
 */
fun permissionActionRequestCode(cid: String, requestId: String, allow: Boolean): Int {
    var hash = if (allow) 0x2545F491 else 0x5BD1E995
    for (ch in "$cid|$requestId") {
        hash = hash * 31 + ch.code
    }
    return hash and 0x7FFFFFFF
}

/** What one tap achieved, from the bridge's status code. */
enum class PermissionActionOutcome {
    /** 2xx: the host took the answer. */
    Resolved,

    /** 409: the card was already answered, expired, or gone. */
    AlreadyResolved,

    /** Anything else: the answer did not land, the notification stays. */
    Failed;

    val shouldClearNotification: Boolean get() = this != Failed
}

/** Classifies the resolve response. Null is a transport failure. */
fun permissionActionOutcome(statusCode: Int?): PermissionActionOutcome = when {
    statusCode == null -> PermissionActionOutcome.Failed
    statusCode in 200..299 -> PermissionActionOutcome.Resolved
    statusCode == 409 -> PermissionActionOutcome.AlreadyResolved
    else -> PermissionActionOutcome.Failed
}

/** JSON string literal, escaped, for the hand-built resolve body. */
fun jsonStringLiteral(value: String): String {
    val out = StringBuilder(value.length + 2)
    out.append('"')
    for (ch in value) {
        when (ch) {
            '"' -> out.append("\\\"")
            '\\' -> out.append("\\\\")
            '\n' -> out.append("\\n")
            '\r' -> out.append("\\r")
            '\t' -> out.append("\\t")
            else -> if (ch < ' ') {
                out.append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            } else {
                out.append(ch)
            }
        }
    }
    out.append('"')
    return out.toString()
}

/**
 * The resolve body: exactly the two fields the route reads, so the phone
 * posts no new protocol type for a single call.
 */
fun permissionResolveBody(sourceWire: String, optionId: String): String =
    """{"source":${jsonStringLiteral(sourceWire)},"optionId":${jsonStringLiteral(optionId)}}"""

/**
 * Lets the notification receiver nudge a live AppController: when the process
 * is alive, the in-app card and the badge refresh right after an in-place
 * answer instead of waiting for the next poll. Null while no controller is
 * alive, which is the normal case for a killed app.
 */
object PermissionActionBridge {
    @Volatile
    var onResolved: ((sourceWire: String, cid: String) -> Unit)? = null
}
