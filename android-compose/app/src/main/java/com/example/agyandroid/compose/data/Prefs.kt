package com.example.agyandroid.compose.data

import android.content.Context
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** One attachment inside a persisted queued send (A06 round 2). */
@Serializable
data class StoredAttachment(
    val id: String = "",
    val name: String = "",
    val localUri: String = "",
    // v1.5.0: documents ride the same queue. Defaults keep every record
    // written by an older build decoding exactly as before (empty mime = the
    // legacy picture, "image" kind = the legacy picture, 0 bytes = unknown).
    val mime: String = "",
    val kind: String = "image",
    val bytes: Long = 0L
)

/**
 * A queued-but-unconfirmed send persisted across process death (A06
 * round 2): [accepted] distinguishes host-accepted (ack seen) from
 * merely transport-queued. Text only, never credentials.
 */
@Serializable
data class StoredPendingSend(
    val clientMessageId: String = "",
    val text: String = "",
    val attachments: List<StoredAttachment> = emptyList(),
    val steer: Boolean = false,
    val accepted: Boolean = false,
    // When the send left the phone (ms since epoch). Records written
    // before this field existed decode to 0 = "unknown age", which the
    // stale-accepted retirement treats as old enough to retire at once
    // once the host provably moved past it. Never crashes.
    val createdAtMs: Long = 0L,
    // The conversation's highest known seq at send time. 0 on legacy
    // records (and when nothing was known) — the age check then carries
    // the decision alone.
    val baseSeq: Long = 0L
)

/**
 * One bridge-held queued message persisted across process death
 * (review fix 3): everything a restarted phone needs to show the card
 * again and cancel it. The queue_snapshot on reconnect is authoritative
 * for what the bridge still holds; these rows are only the local
 * recovery record. Text only, never credentials.
 */
@Serializable
data class StoredQueuedSend(
    val queueId: String = "",
    val clientMessageId: String = "",
    val text: String = "",
    val images: List<String> = emptyList(),
    val reason: String = "",
    val atMs: Long = 0,
    val withdrawing: Boolean = false,
    val forceAfterCancel: Boolean = false
)

/** One saved route beyond ADB, kept without importing the client layer. */
@Serializable
data class RoutePref(
    val kind: String = "",
    val name: String = "",
    val url: String = "",
    val tlsFingerprint: String = ""
)

/**
 * The personal settings, mirroring the old app's theme.Prefs one-to-one:
 * the palette mode, the assistant's name and picture, the cat ears (off by
 * default), the last source and conversation, the saved lines, the two
 * daily switches (both on), the host remark, and the per-conversation
 * unread cursors and drafts. JSON in private SharedPreferences; no
 * credential ever lives here (those are the vault's job).
 */
@Serializable
data class AppPrefs(
    val mode: String = MODE_MINIMAL_AUTO,
    val aiName: String = DEFAULT_AI_NAME,
    val avatarPath: String = "",
    // The chat-row avatar's own picture (filesDir/chat_avatar.*). Empty
    // means "follow the home picture" — see effectiveChatAvatarPath().
    // The default keeps legacy saved files (no field) decoding fine.
    val chatAvatarPath: String = "",
    val catEars: Boolean = false,
    val pawIcon: Boolean = true,
    val lastSource: String = "",
    val adbUrl: String = "",
    val adbPortMigrated: Boolean = false,
    // Phase (cli removal): one-shot flag for dropping every trace of the
    // retired CLI data source from this device's prefs. Follows the same
    // "migrate once, then never again" shape as adbPortMigrated.
    val cliDataPurged: Boolean = false,
    val lastCid: String = "",
    val routes: List<RoutePref> = emptyList(),
    val notifyReplies: Boolean = true,
    val keepAlive: Boolean = true,
    val hostRemark: String = "",
    val lastReadAt: Map<String, Long> = emptyMap(),
    val drafts: Map<String, String> = emptyMap(),
    // Queued sends awaiting host/history confirmation, keyed by convKey.
    val pendingSends: Map<String, List<StoredPendingSend>> = emptyMap(),
    // Displaced sends parked for manual recovery (A06 round 3), by convKey.
    val recoveredSends: Map<String, List<StoredPendingSend>> = emptyMap(),
    // Bridge-held queued messages (review fix 3), by convKey: the local
    // recovery record a restarted phone re-aligns against queue_snapshot.
    val queuedSends: Map<String, List<StoredQueuedSend>> = emptyMap(),
    // Phase 10 (10.2.3): which conversation the companion home opens on
    // launch. "fresh" (default) starts blank every time and creates the
    // session on the first send; "dedicated" keeps one standing home
    // conversation, "resume" follows lastSource/lastCid.
    val homeLaunchMode: String = HOME_LAUNCH_FRESH,
    // The dedicated home conversation's source and id. Deliberately
    // separate from lastSource/lastCid: opening a work session from the
    // list must never rebind the home conversation.
    val homeSessionSource: String = "desktop",
    val homeSessionCid: String = "",
    // v1.5.0 F8: the composer's custom shortcuts. The list starts as the
    // five built-ins (see QuickPhrases.kt) and quickPhrasesInitialized
    // records that the one-time default fill has happened — without it a
    // legacy file (no field at all) and a user who cleared every phrase
    // (empty list, flag true) would look identical and the defaults would
    // keep coming back.
    val quickPhrases: List<QuickPhrase> = DEFAULT_QUICK_PHRASES,
    val quickPhrasesInitialized: Boolean = false
) {
    fun name(): String = aiName.trim().ifEmpty { DEFAULT_AI_NAME }

    /**
     * The picture the chat rows wear: the chat avatar's own file when one
     * was picked, otherwise the home picture (follow). Both empty stays
     * empty, which the avatar views read as the built-in art.
     */
    fun effectiveChatAvatarPath(): String = chatAvatarPath.ifEmpty { avatarPath }

    /** The ADB route's base URL: the saved one, schemed if bare, or the default. */
    fun adb(): String {
        val saved = adbUrl.trim()
        if (saved.isEmpty()) return DEFAULT_ADB
        val withScheme = if (saved.contains("://")) saved else "http://$saved"
        return withScheme.trimEnd('/')
    }

    fun readAt(source: String, cid: String): Long = lastReadAt[convKey(source, cid)] ?: 0L

    fun draftOf(source: String, cid: String): String = drafts[convKey(source, cid)] ?: ""

    fun withReadMarked(source: String, cid: String, ms: Long): AppPrefs =
        copy(lastReadAt = lastReadAt + (convKey(source, cid) to ms))

    /**
     * Binds the standing home conversation (phase 10, 10.2.3). Only the
     * home-session fields move: lastSource/lastCid keep following whatever
     * the user actually opened.
     */
    fun withHomeSessionBound(source: String, cid: String): AppPrefs =
        copy(homeSessionSource = source, homeSessionCid = cid)

    /**
     * "Change to a new home conversation": the old one is archived on the
     * host (nothing is deleted there), the home screen returns to its clean
     * ready-to-send state and lazily creates a new session on the first send.
     */
    fun withHomeSessionCleared(): AppPrefs = copy(homeSessionCid = "")

    fun withDraftPersisted(source: String, cid: String, text: String): AppPrefs {
        val key = convKey(source, cid)
        val next = if (text.isEmpty()) drafts - key else drafts + (key to text)
        return copy(drafts = next)
    }

    /**
     * Identity wipe for unpair / pair-to-a-different-host (A16): drafts,
     * unread cursors and the last conversation belong to the old host
     * and must never resurface under a new one. Routes and personal
     * settings (theme, name, switches) deliberately survive.
     */
    fun withIdentityCleared(): AppPrefs = copy(
        drafts = emptyMap(),
        lastReadAt = emptyMap(),
        lastCid = "",
        lastSource = "",
        pendingSends = emptyMap(),
        recoveredSends = emptyMap(),
        queuedSends = emptyMap(),
        // The home conversation belongs to the old host too: under a new
        // one its cid would point at a stranger's session or a dead id.
        homeSessionCid = ""
    )

    fun withPendingSendsStored(stored: Map<String, List<StoredPendingSend>>): AppPrefs =
        copy(pendingSends = stored)

    fun withRecoveredSendsStored(stored: Map<String, List<StoredPendingSend>>): AppPrefs =
        copy(recoveredSends = stored)

    fun withQueuedSendsStored(stored: Map<String, List<StoredQueuedSend>>): AppPrefs =
        copy(queuedSends = stored)

    /**
     * Moves a saved legacy default (the first release's port, since taken
     * by a host service that must keep running) onto the current default,
     * once. A port typed by hand is left alone — the flag is what makes
     * "that port on purpose" survive the next launch.
     */
    fun migratedLegacyAdb(): Pair<AppPrefs, Boolean> {
        if (adbPortMigrated) return this to false
        val flagged = copy(adbPortMigrated = true)
        val saved = adbUrl.trim()
        if (saved.isEmpty()) return flagged to true
        val normalized = (if (saved.contains("://")) saved else "http://$saved").trimEnd('/')
        if (normalized != LEGACY_ADB) return flagged to true
        return flagged.copy(adbUrl = "") to true
    }

    /**
     * One-shot removal of the retired CLI data source (desktop-only build).
     *
     * The old build could leave `cli|`-keyed conversation state behind:
     * lastSource/lastCid (and the home session) might point at a CLI
     * conversation, and the read/edit state maps may hold `cli|<cid>`
     * entries. The desktop source has no such conversation, so those rows
     * would either dangle or — worse — silently attach to a desktop
     * conversation that happens to reuse the id. They are dropped.
     *
     * `desktop|<cid>` entries are never touched: they are the user's real
     * data and must survive byte-for-byte.
     *
     * Returns the new prefs plus whether the flag flipped — mirroring
     * [migratedLegacyAdb], so the caller re-saves only when something
     * actually changed.
     *
     * Ordering, on purpose (do not "fix" this into a two-phase commit): the
     * caller persists this marker at boot and only then fires the cached-row
     * purge on an IO coroutine (LocalCache.purgeLegacyCli). A process death
     * in that window leaves `cli` rows in the cache file with the marker
     * already set, so their removal is never retried. That is accepted: every
     * read is scoped to `desktop` and Source.fromWire("cli") is null, so the
     * leftovers are unreachable, just a few KB — cheaper than re-reading prefs
     * inside the coroutine and racing every other prefs writer.
     */
    fun purgedLegacyCli(): Pair<AppPrefs, Boolean> {
        if (cliDataPurged) return this to false
        val dropCli = isLegacyCliSource(lastSource)
        val dropHome = isLegacyCliSource(homeSessionSource)
        val next = copy(
            cliDataPurged = true,
            lastSource = if (dropCli) "desktop" else lastSource,
            lastCid = if (dropCli) "" else lastCid,
            homeSessionSource = if (dropHome) "desktop" else homeSessionSource,
            homeSessionCid = if (dropHome) "" else homeSessionCid,
            lastReadAt = lastReadAt.withoutLegacyCliKeys(),
            drafts = drafts.withoutLegacyCliKeys(),
            pendingSends = pendingSends.withoutLegacyCliKeys(),
            recoveredSends = recoveredSends.withoutLegacyCliKeys(),
            queuedSends = queuedSends.withoutLegacyCliKeys()
        )
        return next to true
    }

    companion object {
        const val MODE_MINIMAL_AUTO = "minimal-auto"
        const val MODE_MINIMAL_LIGHT = "minimal-light"
        const val MODE_MINIMAL_DARK = "minimal-dark"
        const val MODE_CREAM_DAY = "cream-day"
        const val MODE_CREAM_NIGHT = "cream-night"
        const val DEFAULT_AI_NAME = "AGY"
    }
}

fun convKey(source: String, cid: String): String = "$source|$cid"

/** The retired data source's wire name, kept only so its leftovers can be found and dropped. */
const val LEGACY_CLI_SOURCE = "cli"

/** What every `cli|`-keyed [convKey] map entry starts with. */
const val LEGACY_CLI_KEY_PREFIX = "$LEGACY_CLI_SOURCE|"

/** True when a stored source string names the retired CLI source. */
fun isLegacyCliSource(source: String): Boolean = source == LEGACY_CLI_SOURCE

/**
 * Drops every key belonging to the retired CLI source. Returns the same
 * instance when there is nothing to drop, so an untouched map does not
 * get needlessly rebuilt on every launch.
 */
fun <V> Map<String, V>.withoutLegacyCliKeys(): Map<String, V> =
    if (keys.none { it.startsWith(LEGACY_CLI_KEY_PREFIX) }) this
    else filterKeys { !it.startsWith(LEGACY_CLI_KEY_PREFIX) }

/**
 * Whether a notification may actually post (A18): the user's switch AND
 * the system permission must both allow it. Kept pure so the settings
 * row and the notify gate share one definition of "effective".
 */
fun notificationsEffective(prefOn: Boolean, permissionGranted: Boolean): Boolean =
    prefOn && permissionGranted

/** The appearance modes in the order the pickers list them. */
val APP_MODES = listOf(
    AppPrefs.MODE_MINIMAL_AUTO,
    AppPrefs.MODE_MINIMAL_LIGHT,
    AppPrefs.MODE_MINIMAL_DARK,
    AppPrefs.MODE_CREAM_DAY,
    AppPrefs.MODE_CREAM_NIGHT
)

fun modeLabel(mode: String): String = when (mode) {
    AppPrefs.MODE_MINIMAL_LIGHT -> "极简白"
    AppPrefs.MODE_MINIMAL_DARK -> "极简黑"
    AppPrefs.MODE_CREAM_DAY -> "奶霜日间"
    AppPrefs.MODE_CREAM_NIGHT -> "奶霜夜间"
    else -> "极简（跟随系统）"
}

/**
 * The lines the app actually probes: the ADB skeleton entry with the saved
 * address, then the user's saved lines folded over the LAN / Tailscale /
 * public slots (appended when a slot is taken), exactly as the old app's
 * Defaults plus user routes behaved.
 */
fun effectiveRoutes(prefs: AppPrefs): List<Route> {
    val result = defaultRoutes().toMutableList()
    result[0] = result[0].copy(baseUrl = prefs.adb())
    for (saved in prefs.routes) {
        val kind = RouteKind.fromWire(saved.kind)
        if (kind == RouteKind.Adb) continue
        val route = Route(kind, saved.name, saved.url, saved.tlsFingerprint).normalize()
        val slot = result.indexOfFirst { it.kind == kind && it.baseUrl.isEmpty() }
        if (slot >= 0) result[slot] = route else result += route
    }
    return result
}

/** Reads and writes [AppPrefs] as JSON in private SharedPreferences. */
class PrefsStore(context: Context) {
    private val prefs = context.applicationContext
        .getSharedPreferences("agy-compose-prefs", Context.MODE_PRIVATE)

    fun load(): AppPrefs {
        val text = prefs.getString(PREFS_KEY, null)
        val decoded = if (text == null) AppPrefs() else runCatching {
            BridgeJson.decodeFromString<AppPrefs>(text)
        }.getOrElse { AppPrefs() }
        val (migrated, changed) = decoded.migratedLegacyAdb()
        val normalized = normalizedMode(migrated)
        // v1.5.0 F8: the first launch after the upgrade (or after any
        // prefs file that predates the field) gets the five built-in
        // shortcuts and the marker written in the same save. Afterwards
        // the marker is true and this is a no-op, so an emptied list stays
        // empty instead of resurrecting the defaults on every launch.
        if (!normalized.quickPhrasesInitialized) {
            val seeded = normalized.withQuickPhrasesSeeded()
            save(seeded)
            return seeded
        }
        if (changed) save(normalized)
        return normalized
    }

    fun save(prefsValue: AppPrefs) {
        prefs.edit()
            .putString(PREFS_KEY, BridgeJson.encodeToString(prefsValue))
            .apply()
    }

    private fun normalizedMode(prefsValue: AppPrefs): AppPrefs =
        if (prefsValue.mode in APP_MODES) prefsValue else prefsValue.copy(mode = AppPrefs.MODE_MINIMAL_AUTO)

    private companion object {
        const val PREFS_KEY = "agy-compose/prefs"
    }
}
