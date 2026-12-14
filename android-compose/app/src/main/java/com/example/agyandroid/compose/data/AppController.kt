package com.example.agyandroid.compose.data

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.snapshots.SnapshotStateMap
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.network.CacheStrategy
import coil3.network.ConnectivityChecker
import coil3.network.NetworkClient
import coil3.network.NetworkFetcher
import coil3.network.NetworkHeaders
import coil3.network.NetworkRequest
import coil3.network.NetworkResponse
import coil3.network.NetworkResponseBody
import okio.Buffer
import okio.BufferedSink
import okio.FileSystem
import okio.Path
import com.example.agyandroid.compose.KeepAliveService
import com.example.agyandroid.compose.MainActivity
import com.example.agyandroid.compose.PermissionActionReceiver
import com.example.agyandroid.compose.ui.chatAvatarMutex
import com.example.agyandroid.compose.ui.clearChatAvatarFiles
import com.example.agyandroid.compose.ui.clearCompanionAvatarFiles
import com.example.agyandroid.compose.ui.homeAvatarMutex
import com.example.agyandroid.compose.ui.saveChatAvatar
import com.example.agyandroid.compose.ui.saveCompanionAvatar
import com.example.agyandroid.compose.ui.warmMarkdownCache
import coil3.disk.DiskCache
import coil3.memory.MemoryCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.Path.Companion.toOkioPath
import java.io.File

/** One pushed screen; the list is the whole router (list at the root). */
sealed interface Screen {
    /**
     * The companion home (phase 10, 10.2.1): the first-level page a paired
     * phone lands on, owning the 对话 / 今日 / 监控 tabs. 全部会话 and each
     * work conversation are second-level pages pushed on top of it.
     */
    data object Home : Screen
    data object Sessions : Screen
    data class Chat(val source: Source, val cid: String) : Screen
    data object Settings : Screen
    data object Scan : Screen
}

/**
 * The companion home's three zero-rebuild tabs (phase 10, 10.2.1). The
 * chat tab is the default; the value lives in [AppController] so switching
 * away and back never resets it and never touches the home binding.
 */
enum class HomeTab { Chat, Today, Monitor }

/** The tabs in the order the floating pill lays them out. */
val HOME_TABS = listOf(HomeTab.Chat, HomeTab.Today, HomeTab.Monitor)

fun homeTabLabel(tab: HomeTab): String = when (tab) {
    HomeTab.Today -> "今日"
    HomeTab.Monitor -> "监控"
    else -> "对话"
}

/**
 * The router's root for the current pairing state (phase 10, 10.2.1): a
 * phone that is already paired starts in the companion home, an unpaired
 * one starts on the settings/pairing guide. Pure, so the rule is pinned by
 * a JVM test instead of being re-derived at each call site.
 */
fun initialScreen(paired: Boolean): Screen = if (paired) Screen.Home else Screen.Settings

/** UI-side mirrors of the old views' transient state that lives off-store. */
data class UiFlags(
    val pairing: Boolean = false,
    val pairErr: String = "",
    val routeErr: String = "",
    val hostName: String = "",
    val lockedLabel: String = "",
    val activeRouteLabel: String = "",
    val cacheBytes: Long = 0,
    val sendFailedFor: ConvKey? = null,
    val toast: String = "",
    val toastSeq: Long = 0,
    // Actual keep-alive service state (A09), separate from the preference.
    val keepAliveRunning: Boolean = false,
    val keepAliveNote: String = "",
    // Phase 10: the home conversation the first message is creating. The
    // composer may show a quiet "creating" state, never a dead send button.
    val homeCreating: Boolean = false,
    // v1.5.0 (F2): the last /meta the host answered, kept whole so the
    // new-session sheet can offer its folders and models without a second
    // round trip. Empty until the first refresh lands.
    val meta: Meta = Meta()
)

/**
 * The app object: owns the signer, the API and WebSocket clients, the
 * offline cache, the store and every action the pages invoke — the same
 * wiring the old mygo runtime did in main.go, here as one ViewModel.
 * The host bridge, the public line and the saved routes stay exactly as
 * the user configured them; nothing here reaches past this process.
 */
class AppController(app: Application) : AndroidViewModel(app) {
    private val queueTimeoutRecovery = QueueTimeoutRecovery()

    private val appContext: Context = app.applicationContext

    val store = ChatStore()
    val signer = Signer()
    val api = BridgeApi(signer)
    val ws = BridgeWs(api, signer, viewModelScope)
    val localCache = LocalCache(appContext)
    private val vault = CredentialVault(appContext)
    private val prefsStore = PrefsStore(appContext)

    private val _prefs = MutableStateFlow(AppPrefs())
    val prefs: StateFlow<AppPrefs> = _prefs.asStateFlow()

    private val _flags = MutableStateFlow(UiFlags())
    val flags: StateFlow<UiFlags> = _flags.asStateFlow()

    // The root is decided once the saved credentials are known (see init):
    // a paired phone roots at the companion home, an unpaired one at the
    // pairing guide.
    private val _screens = MutableStateFlow<List<Screen>>(listOf(initialScreen(paired = false)))
    val screens: StateFlow<List<Screen>> = _screens.asStateFlow()

    /**
     * The companion home's selected tab (phase 10, 10.2.1). It lives here,
     * not in the composable, so leaving the home screen (settings, a work
     * conversation) and coming back lands on the same tab; switching it
     * touches no conversation binding at all.
     */
    private val _homeTab = MutableStateFlow(HomeTab.Chat)
    val homeTab: StateFlow<HomeTab> = _homeTab.asStateFlow()

    /** Switches the home tab. Writes nothing but the tab itself. */
    fun setHomeTab(tab: HomeTab) {
        if (_homeTab.value != tab) _homeTab.value = tab
    }

    /** Per-conversation composer text, bound straight into the text fields. */
    val drafts: SnapshotStateMap<ConvKey, String> = mutableStateMapOf()

    /**
     * Per-conversation staged quote (v1.5.0 F7). Session-scoped on
     * purpose: a quote is a one-shot edit affordance, not saved state, and
     * keying it by [ConvKey] is what stops a chat switch from carrying one
     * conversation's quote into another's composer.
     */
    val quotes: SnapshotStateMap<ConvKey, QuotedReply> = mutableStateMapOf()

    private val openedOnce = mutableSetOf<ConvKey>()
    // Phase 8: attachments given to the last optimistic send, kept until the
    // bridge accepts the turn, so an external_busy rollback can restore
    // them exactly instead of losing the user's picks.
    private val busyStash = java.util.concurrent.ConcurrentHashMap<ConvKey, List<Attachment>>()

    /**
     * One queued-but-unconfirmed send (A06): the original text and picks,
     * kept until the host accepts it (prompt_ack), replaces its echo, or
     * rejects it (error/external_busy rollback). The composer's live
     * draft is cleared on queue; this snapshot is what a rejection
     * restores — never over a newer draft the user typed meanwhile.
     */
    private data class PendingSend(
        val clientMessageId: String,
        val text: String,
        val attachments: List<Attachment>,
        val steer: Boolean,
        @Volatile var accepted: Boolean = false,
        // When the send left the phone, and the highest seq the
        // conversation already knew at that moment: together they let a
        // restarted app tell "the host moved past this send" from "this
        // send may still be the newest thing the host has" (review B).
        val createdAtMs: Long = 0L,
        val baseSeq: Long = 0L
    )

    private val pendingSends =
        java.util.concurrent.ConcurrentHashMap<ConvKey, java.util.concurrent.ConcurrentHashMap<String, PendingSend>>()

    private fun pendingFor(key: ConvKey): java.util.concurrent.ConcurrentHashMap<String, PendingSend> =
        pendingSends.computeIfAbsent(key) { java.util.concurrent.ConcurrentHashMap() }

    /**
     * One staged attachment as the persistent queue stores it. The kind/MIME/
     * byte fields are v1.5.0: without them a restored queued send could no
     * longer tell a document from a picture once its name lost the extension,
     * and the store's Attachment is deliberately id/name/uri only.
     */
    private fun storedAttachment(a: Attachment): StoredAttachment {
        val info = _attachmentInfo.value[a.id]
        return StoredAttachment(
            id = a.id,
            name = a.name,
            localUri = a.localUri,
            mime = info?.mime ?: "",
            kind = (info?.kind ?: stagedAttachmentKind(a)).wire,
            bytes = info?.bytes ?: 0L
        )
    }

    /** Persists every pending snapshot so a queued send survives process death (A06). */
    private fun persistPendingSends() {
        val snapshot: Map<String, List<StoredPendingSend>> = pendingSends.entries.mapNotNull { (key, inner) ->
            if (inner.isEmpty()) {
                null
            } else {
                convKey(key.source.wire, key.cid) to inner.values.map { p ->
                    StoredPendingSend(
                        clientMessageId = p.clientMessageId,
                        text = p.text,
                        attachments = p.attachments.map { storedAttachment(it) },
                        steer = p.steer,
                        accepted = p.accepted,
                        createdAtMs = p.createdAtMs,
                        baseSeq = p.baseSeq
                    )
                }
            }
        }.toMap()
        updatePrefs { it.withPendingSendsStored(snapshot) }
    }

    private fun restorePersistedPendingSends() {
        for ((compound, list) in _prefs.value.pendingSends) {
            val parts = compound.split("|", limit = 2)
            if (parts.size != 2) continue
            val src = Source.fromWire(parts[0]) ?: continue
            val key = ConvKey(src, parts[1])
            for (stored in list) {
                pendingFor(key)[stored.clientMessageId] = PendingSend(
                    clientMessageId = stored.clientMessageId,
                    text = stored.text,
                    attachments = stored.attachments.map { Attachment(it.id, it.name, it.localUri) },
                    steer = stored.steer,
                    accepted = stored.accepted,
                    createdAtMs = stored.createdAtMs,
                    baseSeq = stored.baseSeq
                )
            }
            // The echo itself is rebuilt from the snapshot at reconcile
            // time (its bubble is seq-0 local state, not persisted).
            for (stored in list) {
                if (store.conversation(src, parts[1]).messages.none { it.id == "local:${stored.clientMessageId}" }) {
                    val previews = if (stored.steer) {
                        emptyList()
                    } else {
                        stored.attachments.mapNotNull { it.localUri.ifEmpty { null } }
                    }
                    store.appendLocalUser(src, parts[1], stored.text, previews, stored.clientMessageId)
                }
            }
        }
    }

    /**
     * Reconnect/foreground reconciliation (A06 round 2): pendings whose
     * echo the authoritative history replaced are complete; host-accepted
     * ones stay until consumed; merely-queued ones (no ack, host not
     * running) are unknown — their text and picks return to the composer
     * (never over a newer draft) and are NEVER resent automatically.
     */
    private fun persistRecoveredSends() {
        val snapshot: Map<String, List<StoredPendingSend>> =
            store.current().convs.entries.mapNotNull { (key, conv) ->
                if (conv.recoveredSends.isEmpty()) {
                    null
                } else {
                    convKey(key.source.wire, key.cid) to conv.recoveredSends.map { r ->
                        StoredPendingSend(
                            clientMessageId = r.clientMessageId,
                            text = r.text,
                            attachments = r.attachments.map { storedAttachment(it) },
                            steer = r.steer,
                            accepted = false
                        )
                    }
                }
            }.toMap()
        updatePrefs { it.withRecoveredSendsStored(snapshot) }
    }

    private fun restorePersistedRecoveredSends() {
        for ((compound, list) in _prefs.value.recoveredSends) {
            val parts = compound.split("|", limit = 2)
            if (parts.size != 2) continue
            val src = Source.fromWire(parts[0]) ?: continue
            store.addRecoveredSends(
                src, parts[1],
                list.map { stored ->
                    RecoveredSend(
                        clientMessageId = stored.clientMessageId,
                        text = stored.text,
                        attachments = stored.attachments.map { Attachment(it.id, it.name, it.localUri) },
                        steer = stored.steer
                    )
                }
            )
        }
    }

    /**
     * Persists one conversation's bridge-held queue (review fix 3),
     * driven by the store's queuedSends-change callback: whatever the
     * phone held when the process died is rebuilt on the next start and
     * re-aligned against the bridge's queue_snapshot. Text only.
     */
    private fun persistQueuedSendsFor(key: ConvKey, items: List<QueuedSend>) {
        val compound = convKey(key.source.wire, key.cid)
        val next = _prefs.value.queuedSends.toMutableMap()
        if (items.isEmpty()) {
            next.remove(compound)
        } else {
            next[compound] = items.map { item ->
                StoredQueuedSend(
                    queueId = item.queueId,
                    clientMessageId = item.clientMessageId,
                    text = item.text,
                    images = item.images,
                    reason = item.reason,
                    atMs = item.atMs,
                    withdrawing = item.withdrawing,
                    forceAfterCancel = item.forceAfterCancel
                )
            }
        }
        updatePrefs { it.withQueuedSendsStored(next) }
    }

    private fun restorePersistedQueuedSends() {
        for ((compound, list) in _prefs.value.queuedSends) {
            val parts = compound.split("|", limit = 2)
            if (parts.size != 2) continue
            val src = Source.fromWire(parts[0]) ?: continue
            for (stored in list) {
                if (stored.queueId.isEmpty()) continue
                store.enqueueQueuedSend(
                    src, parts[1],
                    QueuedSend(
                        queueId = stored.queueId,
                        clientMessageId = stored.clientMessageId,
                        text = stored.text,
                        images = stored.images,
                        reason = stored.reason,
                        atMs = stored.atMs,
                        withdrawing = stored.withdrawing,
                        forceAfterCancel = stored.forceAfterCancel,
                        restored = true
                    )
                )
            }
        }
    }

    /** Parks one displaced send in the independent recovery tray (A06 round 3). */
    private fun parkRecovered(key: ConvKey, clientMessageId: String, text: String, attachments: List<Attachment>, steer: Boolean) {
        if (clientMessageId.isEmpty() || (text.isBlank() && attachments.isEmpty())) return
        store.addRecoveredSends(
            key.source, key.cid,
            listOf(RecoveredSend(clientMessageId, text, attachments.toList(), steer))
        )
        persistRecoveredSends()
    }

    /**
     * Manual restore entry for one parked send: the item moves into the
     * composer (text + picks). Whatever currently occupies the composer
     * is parked back into the tray first, so nothing is ever overwritten
     * or dropped by the swap.
     */
    fun restoreRecoveredSend(source: Source, cid: String, clientMessageId: String) {
        val item = store.takeRecoveredSend(source, cid, clientMessageId) ?: return
        val currentDraft = draftText(source, cid)
        val currentAttachments = store.conversation(source, cid).attachments
        if (currentDraft.isNotBlank() || currentAttachments.isNotEmpty()) {
            store.addRecoveredSends(
                source, cid,
                listOf(
                    RecoveredSend(
                        clientMessageId = "parked-" + java.util.UUID.randomUUID(),
                        text = currentDraft,
                        attachments = currentAttachments,
                        steer = false
                    )
                )
            )
        }
        onDraftChanged(source, cid, item.text)
        store.setAttachments(source, cid, item.attachments)
        persistRecoveredSends()
        if (item.text.isNotBlank() || item.attachments.isNotEmpty()) {
            store.setConvErr(source, cid, "")
        }
    }

    /** User explicitly discards one parked send. */
    fun discardRecoveredSend(source: Source, cid: String, clientMessageId: String) {
        store.takeRecoveredSend(source, cid, clientMessageId) ?: return
        persistRecoveredSends()
    }

    private fun reconcilePendings(
        key: ConvKey,
        hostRunning: Boolean?,
        snapshotValid: Boolean,
        history: List<Message>,
        nowMs: Long = System.currentTimeMillis(),
        // v1.4.0 ghost bubble: per-cmid delivery evidence. Neither the tail
        // page ([history], newest ~80 rows) nor the local cache can speak
        // about an old row: on a long session the stale echo sat far below the
        // cache's own window (398 cached rows, seq 1945..2342). So [evidence]
        // is backed by the bridge's authoritative history — see [echoEvidence].
        evidence: EchoEvidence = EchoEvidence()
    ) {
        val confirmedIds = history.asSequence()
            .filter { it.role == Role.User && it.seq > 0 }
            .map { it.clientMessageId }.filter { it.isNotEmpty() }.toSet()
        val historyMaxSeq = history.maxOfOrNull { it.seq } ?: 0L
        val lastAssistantAt = store.current().sessions[key.source].orEmpty()
            .firstOrNull { it.cid == key.cid }?.lastAssistantAt ?: 0L
        val pendings = pendingSends[key] ?: return
        if (pendings.isEmpty()) return
        var changed = false
        var parkedAny = false
        for ((cmid, pending) in pendings.entries.toList()) {
            val convNow = store.conversation(key.source, key.cid)
            // Review B: two legal completions the plain decision table
            // cannot see — the echo was consumed while no history row
            // carried its cmid, or the host provably moved past an
            // accepted send whose history copy never arrived. Both are
            // gated on a valid snapshot; an unaccepted send is never
            // retired here (A06: its text goes to the tray, never lost).
            // Does the page show THIS send's own text above the baseline,
            // followed by a newer step? Then the host demonstrably
            // consumed it even though its cmid stamp is gone.
            // Either evidence is enough; [evidence] is the only one that can
            // see below the page window (v1.4.0 ghost, both rounds).
            val textProof = pending.accepted && (
                cmid in evidence.proven ||
                    historyTextFollowedByStep(history, pending.text, sinceSeq = pending.baseSeq)
                )
            val retire = pendingRetireAction(
                accepted = pending.accepted,
                snapshotValid = snapshotValid,
                echoStillLocal = convNow.messages.any { it.id == "local:$cmid" },
                cmidInQueue = convNow.queuedSends.any { it.clientMessageId == cmid },
                hostRunning = hostRunning,
                createdAtMs = pending.createdAtMs,
                baseSeq = pending.baseSeq,
                historyMaxSeq = historyMaxSeq,
                lastAssistantAt = lastAssistantAt,
                textFollowedByStep = textProof,
                textAbsentLegacy = cmid in evidence.absent,
                nowMs = nowMs
            )
            if (retire != PendingRetire.None) {
                if (retire == PendingRetire.StaleAccepted) {
                    if (retiredSendNeedsTray(textProof)) {
                        // Pure "timeline moved on" retirement: the words
                        // may really be lost, so the recovery tray gets
                        // them BEFORE the echo goes — the user can re-send
                        // or discard, never silently dropped.
                        parkRecovered(key, cmid, pending.text, pending.attachments, pending.steer)
                    }
                    // With text proof the send is visibly in history, so it
                    // just goes quietly (the zombie bubble must vanish, not
                    // turn into a recovery card). Otherwise clear the seq-0
                    // bubble after parking — it would sit at the bottom of
                    // the chat forever.
                    store.rollbackLocalEcho(key.source, key.cid, cmid, clearSending = false)
                }
                // The durable copy of this echo (if an older build ever
                // wrote one) goes with the record — otherwise the next
                // cold start would seed the bubble back and the whole
                // retirement would be undone. seq>0 rows are untouched.
                localCache.deleteLocalEcho(key.source, key.cid, cmid)
                pendings.remove(cmid)
                changed = true
                continue
            }
            when (pendingReconcileAction(pending.accepted, cmid in confirmedIds, hostRunning, snapshotValid)) {
                PendingReconcile.Complete -> {
                    // Retiring the RECORD is not enough (v1.4.0 ghost): the
                    // echo it owned may still sit in the store (when the
                    // page row was already known, [setHistory] never
                    // consumed it) or in LocalCache. Clear both by cmid.
                    store.rollbackLocalEcho(key.source, key.cid, cmid, clearSending = false)
                    localCache.deleteLocalEcho(key.source, key.cid, cmid)
                    pendings.remove(cmid)
                    changed = true
                }
                PendingReconcile.Keep -> Unit
                PendingReconcile.RestoreUnknown -> {
                    // Move to the independent recovery tray FIRST (A06
                    // round 3): every displaced send keeps its own entry
                    // however many there are and whatever the composer
                    // currently holds. Never auto-resent.
                    pendings.remove(cmid)
                    changed = true
                    parkRecovered(key, cmid, pending.text, pending.attachments, pending.steer)
                    parkedAny = true
                    store.rollbackLocalEcho(key.source, key.cid, cmid, clearSending = false)
                }
            }
        }
        if (pendings.isEmpty()) {
            pendingSends.remove(key)
            busyStash.remove(key)
        }
        if (changed) persistPendingSends()
        if (parkedAny) {
            store.setConvErr(key.source, key.cid, "有消息未确认送达，已放入待恢复区，请核对后手动恢复重发")
        }
        pruneUnownedEchoes(key)
    }

    /** The clientMessageIds the pending-send map still owns for [key]. */
    private fun ownedEchoCmids(key: ConvKey): Set<String> =
        pendingSends[key]?.keys?.toSet().orEmpty()

    /**
     * Deletes the seq-0 echoes of [key] that no pending record owns, from
     * the store AND the durable cache (v1.4.0 ghost bubble). Both sides use
     * the same predicate on purpose: removing only the store row would let
     * the next cold-start seed paint it back, and removing only the cache row
     * would leave it on screen until the process dies.
     *
     * Called after every point that can drop a pending record (retire,
     * complete, restore-to-tray) and after every seeding/merge, because those
     * are the moments an echo can lose its owner.
     */
    private fun pruneUnownedEchoes(key: ConvKey) {
        val owned = ownedEchoCmids(key)
        store.dropUnownedLocalEchoes(key.source, key.cid, owned)
        localCache.deleteLocalEchoes(key.source, key.cid, owned)
    }

    /**
     * What the phone can prove about one conversation's accepted pendings.
     * [proven] — the send's own words sit in delivered history, followed by a
     * newer non-user row; [absent] — a COMPLETE walk of the authoritative
     * history found no such row at all, so the send never landed.
     */
    data class EchoEvidence(
        val proven: Set<String> = emptySet(),
        val absent: Set<String> = emptySet()
    )

    /** The verdict of one deep scan; memoised once final. */
    private enum class LegacyScan { Proven, Absent, Unknown }

    /**
     * Collects the delivery evidence for every accepted pending of [key]
     * (see [reconcilePendings]).
     *
     * Two sources, cheapest first:
     *  1. the local cache — one indexed query per record (fast, tiny);
     *  2. for LEGACY records (`createdAtMs <= 0`, written before the stamps
     *     existed) a bounded walk of the bridge's authoritative history.
     *
     * (2) is the round-2 fix. On a long session the cache held only 398 rows
     * (seq 1945..2342) while the zombie's real copy sat far below, so the
     * cache-only proof could never fire there — the earlier fix was green in
     * unit tests (they seeded the row) and dead on the device. The bridge's
     * history is the only source that covers the whole conversation, and its
     * pages are already how this app reads everything else.
     *
     * Non-legacy records are deliberately NOT scanned: they carry a clock and
     * a baseline, and their page/age route stays exactly as reviewed — a
     * broad "search the whole history" for a fresh send would weaken the
     * duplicate-send protection the baseline exists for.
     */
    private suspend fun echoEvidence(key: ConvKey): EchoEvidence {
        val pendings = pendingSends[key]?.values?.toList().orEmpty()
        if (pendings.isEmpty()) return EchoEvidence()
        val proven = mutableSetOf<String>()
        val absent = mutableSetOf<String>()
        for (pending in pendings) {
            if (!pending.accepted || pending.text.isBlank()) continue
            val rawProof = runCatching {
                localCache.cachedTextProof(key.source, key.cid, pending.text, sinceSeq = pending.baseSeq)
            }.getOrNull()
            val cached = runCatching {
                cachedTextProvesDelivery(rawProof, sinceSeq = pending.baseSeq)
            }.getOrDefault(false)
            if (cached) {
                proven += pending.clientMessageId
                continue
            }
            if (pending.createdAtMs > 0L) continue
            when (scanLegacyHistory(key, pending)) {
                LegacyScan.Proven -> proven += pending.clientMessageId
                LegacyScan.Absent -> absent += pending.clientMessageId
                LegacyScan.Unknown -> Unit
            }
        }
        return EchoEvidence(proven = proven, absent = absent)
    }

    /** Final deep-scan verdicts (a proven/absent answer never changes). */
    private val legacyScanMemo = java.util.concurrent.ConcurrentHashMap<String, LegacyScan>()

    /** One lock per conversation, so two syncs cannot walk the history twice. */
    private val legacyScanLocks =
        java.util.concurrent.ConcurrentHashMap<ConvKey, kotlinx.coroutines.sync.Mutex>()

    /**
     * The deep scan for one legacy record, with its result remembered.
     *
     * Only a FINAL verdict is memoised: a walk that stopped on the page cap,
     * the time budget or a transport error leaves the record exactly as it
     * was and is retried on the next sync instead of being declared absent.
     */
    private suspend fun scanLegacyHistory(key: ConvKey, pending: PendingSend): LegacyScan {
        val memoKey = key.source.wire + "|" + key.cid + "|" + pending.clientMessageId
        legacyScanMemo[memoKey]?.let { return it }
        if (!signer.ready()) return LegacyScan.Unknown
        val mutex = legacyScanLocks.computeIfAbsent(key) { kotlinx.coroutines.sync.Mutex() }
        mutex.lock()
        try {
            legacyScanMemo[memoKey]?.let { return it }
            // A failed walk is "no evidence", never "absent": the record stays
            // exactly as it was and the next sync tries again. Cancellation
            // must escape (it is the coroutine being torn down, not an answer).
            val walk = try {
                walkHistoryForText(key, pending.text, pending.baseSeq)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                return LegacyScan.Unknown
            }
            val verdict = when {
                walk.proof != null -> LegacyScan.Proven
                walk.complete -> LegacyScan.Absent
                else -> LegacyScan.Unknown
            }
            if (verdict != LegacyScan.Unknown) legacyScanMemo[memoKey] = verdict
            return verdict
        } finally {
            mutex.unlock()
        }
    }

    private class HistoryWalk(val proof: CachedTextProof?, val complete: Boolean)

    /**
     * Walks the conversation's authoritative history newest page first until
     * the text is proved delivered, the first row is reached, or a bound
     * stops it (see [historyScanNext]).
     *
     * Rows are accumulated across pages on purpose: the proof needs a
     * non-user row ABOVE the match, and that row belongs to an earlier (newer)
     * page whenever the match sits at a page's top.
     */
    private suspend fun walkHistoryForText(
        key: ConvKey,
        text: String,
        baseSeq: Long
    ): HistoryWalk {
        val rows = ArrayList<Message>(HISTORY_SCAN_PAGE * 4)
        var pages = 0
        var before = 0L
        val deadline = System.currentTimeMillis() + HISTORY_SCAN_BUDGET_MS
        while (true) {
            val page = api.historyPage(
                key.source, key.cid, beforeSeq = before, limit = HISTORY_SCAN_PAGE
            )
            pages++
            rows += page.messages
            historyTextProof(rows, text, baseSeq)?.let { return HistoryWalk(it, complete = false) }
            val next = historyScanNext(page.messages, pages)
            if (next.complete) return HistoryWalk(null, complete = true)
            if (next.nextBefore <= 0L) return HistoryWalk(null, complete = false)
            if (System.currentTimeMillis() > deadline) return HistoryWalk(null, complete = false)
            before = next.nextBefore
        }
    }

    /**
     * Highest seq this process has seen for a conversation, from the store
     * AND from what the cache holds (review: the two can differ for a moment —
     * a durable commit lands before the store merge). Used as the send-time
     * baseline, so it is only ever a MAX: a high value makes the durable proof
     * stricter, never looser.
     *
     * Monotone on purpose. Eviction or a timeline reset may lower the cache's
     * real MAX; keeping the larger number only means a later duplicate send
     * records a higher baseline and its zombie needs stronger evidence.
     */
    private val knownMaxSeq = java.util.concurrent.ConcurrentHashMap<ConvKey, Long>()

    private fun noteMaxSeq(key: ConvKey, seq: Long) {
        if (seq <= 0L) return
        knownMaxSeq.merge(key, seq) { known, seen -> maxOf(known, seen) }
    }

    private fun noteMaxSeq(key: ConvKey, messages: List<Message>) {
        noteMaxSeq(key, messages.maxOfOrNull { it.seq } ?: 0L)
    }
    // A04: bumped whenever a turn_done frame lands or a submit is queued,
    // so a history response fetched before that moment cannot resurrect
    // the state it describes after the fact.
    private val turnEpochs = java.util.concurrent.ConcurrentHashMap<ConvKey, Long>()
    // A13: only the newest tail fetch per conversation may apply its page.
    private val tailFetchTokens = java.util.concurrent.ConcurrentHashMap<ConvKey, Long>()
    private val tailFetchCounter = java.util.concurrent.atomic.AtomicLong(0)
    /**
     * Phase 11 (v1.3.1): rate limit for the silent whole-conversation
     * rebuild a timeline_version change forces. One rebuild per host
     * renumbering, backoff instead of a request loop when it fails.
     */
    private val timelineRebuilds = TimelineRebuildGuard()
    val identityGuard = IdentityGuard()

    /**
     * Ring buffer behind the settings "diagnostics" card (v1.2.0 P2.1):
     * timestamps, connection transitions, route labels and redacted error
     * summaries only. Chat text, URL query strings, signatures and keys
     * are never recorded here.
     */
    val diagnostics = DiagnosticsRecorder()

    /**
     * Serializes identity rotation against frame/store application
     * (A16 round 3): frames and merges check-and-apply under this lock,
     * the wipe rotates + resets under the same lock, so an old-identity
     * frame can never land after the reset.
     */
    private val identityLock = Any()

    private fun applyIfCurrent(captured: Pair<Long, String>, block: () -> Unit): Boolean =
        synchronized(identityLock) {
            if (identityGuard.isCurrent(captured)) {
                block()
                true
            } else {
                false
            }
        }
    private val resumeGate = ResumeSyncGate()
    private val dirtyGate = DirtyRefreshGate()
    private val draftSaveJobs = mutableMapOf<ConvKey, Job>()
    private var lastDraftSaveAt = 0L

    val imageLoader: ImageLoader by lazy { buildImageLoader() }

    /** True while the activity is resumed; set from MainActivity's lifecycle. */
    @Volatile
    var appForeground: Boolean = true

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            onNetworkChanged()
        }

        override fun onLost(network: Network) {
            onNetworkChanged()
        }
    }

    init {
        // One signed, pinned loader for every AsyncImage in the app.
        runCatching { SingletonImageLoader.setSafe { imageLoader } }
        // Desktop is the only source this build speaks; the saved source is
        // no longer consulted (it could only ever be a stale "cli").
        val (loaded, cliPrefsPurged) = prefsStore.load().purgedLegacyCli()
        if (cliPrefsPurged) prefsStore.save(loaded)
        _prefs.value = loaded
        api.replaceRoutes(effectiveRoutes(loaded))
        store.setSource(Source.Desktop)
        vault.load()?.let { credentials ->
            signer.deviceId = credentials.deviceId
            signer.setKeyBytes(credentials.keyBytes())
        }
        identityGuard.rotate(signer.deviceId)
        // The saved credentials are known now, so the real root can be set:
        // paired -> companion home, unpaired -> settings/pairing guide.
        _screens.value = listOf(initialScreen(signer.ready()))
        if (signer.ready()) {
            localCache.bindOwner(signer.deviceId)
        }
        // One-shot cleanup of the retired CLI source's cached rows. Runs off
        // the main thread and only on the launch that flipped the prefs
        // marker, so a steady-state start pays nothing.
        if (cliPrefsPurged) {
            viewModelScope.launch {
                runCatching { localCache.purgeLegacyCli() }
            }
        }
        // Persistence callback first (also when unpaired at boot: pairing
        // later in this process must not silently lose queue persistence).
        store.onQueuedSendsChanged = { key, items -> persistQueuedSendsFor(key, items) }
        // Restore queued-send snapshots from the previous run (A06 round 2).
        if (signer.ready()) {
            restorePersistedPendingSends()
            restorePersistedRecoveredSends()
            restorePersistedQueuedSends()
        }
        createNotificationChannel()
        // v1.5.0 F6: an answer tapped in the notification shade reaches the
        // bridge from the receiver; when this process is alive the in-app
        // card and the badge follow at once instead of on the next poll.
        PermissionActionBridge.onResolved = { _, _ ->
            viewModelScope.launch { runCatching { refreshActivity() } }
        }
        ws.onFrame = { gen, frame -> onServerFrame(gen, frame) }
        viewModelScope.launch {
            com.example.agyandroid.compose.KeepAliveService.state.collect { ka ->
                _flags.value = _flags.value.copy(
                    keepAliveRunning = ka == com.example.agyandroid.compose.KeepAliveState.Running,
                    keepAliveNote = when (ka) {
                        com.example.agyandroid.compose.KeepAliveState.Running -> "运行中"
                        com.example.agyandroid.compose.KeepAliveState.TimedOut ->
                            "已达系统后台上限，已暂停（回前台后重试）"
                        com.example.agyandroid.compose.KeepAliveState.StartRefused ->
                            "保活未生效，回到前台后重试"
                        com.example.agyandroid.compose.KeepAliveState.Stopped -> ""
                    }
                )
            }
        }
        viewModelScope.launch {
            ws.state.collect { state ->
                store.setConn(state, if (state == ConnState.Offline) ws.lastError else null)
                diagnostics.record(
                    "conn",
                    state.name + api.activeRoute()?.label()?.let { " · $it" }.orEmpty()
                )
                if (state == ConnState.Online) {
                    _flags.value = _flags.value.copy(
                        activeRouteLabel = api.activeRoute()?.label().orEmpty()
                    )
                    // Review C: the line is back, so every "未连接"-class
                    // red line is obsolete. Anything the user must still
                    // act on (待恢复区, 撤回失败, 超时) does not match.
                    store.clearTransientConvErrs(::isTransientConnError)
                    onBecameOnline()
                }
            }
        }
        viewModelScope.launch {
            store.state.collect { state ->
                if (state.conn == ConnState.Online) {
                    _flags.value = _flags.value.copy(
                        activeRouteLabel = api.activeRoute()?.label().orEmpty()
                    )
                }
            }
        }
        registerNetworkCallback()
        refreshCacheBytes()
        if (signer.ready()) {
            startNetworking()
        }
    }

    override fun onCleared() {
        runCatching {
            val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            cm.unregisterNetworkCallback(networkCallback)
        }
        // The bridge lambda captures this ViewModel; leaving it installed
        // would let a dead controller keep answering notification taps.
        PermissionActionBridge.onResolved = null
        ws.stop()
        super.onCleared()
    }

    // -- Preferences -------------------------------------------------------

    private fun savePrefs(next: AppPrefs) {
        _prefs.value = next
        prefsStore.save(next)
    }

    fun updatePrefs(transform: (AppPrefs) -> AppPrefs) {
        savePrefs(transform(_prefs.value))
    }

    fun paired(): Boolean = signer.ready()

    fun hostDisplayName(): String {
        val p = _prefs.value
        val remark = p.hostRemark.trim()
        if (remark.isNotEmpty()) return remark
        val host = _flags.value.hostName.trim()
        return host.ifEmpty { "宿主机" }
    }

    // -- Routing / screens ---------------------------------------------------

    fun currentScreen(): Screen = _screens.value.lastOrNull() ?: Screen.Sessions

    fun showingChat(): ConvKey? = (_screens.value.lastOrNull() as? Screen.Chat)
        ?.let { ConvKey(it.source, it.cid) }

    fun push(screen: Screen) {
        _screens.value = _screens.value + screen
    }

    /**
     * Re-roots the stack for the current pairing state (phase 10, 10.2.1).
     * Called when pairing or unpairing changes which page may be a root at
     * all: a freshly paired phone must land in the companion home instead
     * of being stranded on the pairing guide, and a forgotten host must go
     * back to that guide rather than to a list of a stranger's sessions.
     */
    fun resetToRoot() {
        _screens.value = listOf(initialScreen(signer.ready()))
    }

    fun pop() {
        val leaving = _screens.value.lastOrNull() as? Screen.Chat
        if (_screens.value.size > 1) {
            _screens.value = _screens.value.dropLast(1)
        }
        if (leaving != null) {
            val top = _screens.value.lastOrNull() as? Screen.Chat
            val stillHere = top != null && top.source == leaving.source && top.cid == leaving.cid
            if (!stillHere) {
                runCatching { ws.unsubscribe(leaving.source, leaving.cid) }
            }
        }
    }

    fun goSessions() {
        val leaving = _screens.value.lastOrNull() as? Screen.Chat
        _screens.value = listOf(Screen.Sessions)
        if (leaving != null) {
            runCatching { ws.unsubscribe(leaving.source, leaving.cid) }
        }
    }

    fun openChat(source: Source, cid: String) {
        val now = System.currentTimeMillis()
        // Opening a work session moves lastSource/lastCid only. The standing
        // home conversation keeps its own fields (phase 10, 10.2.3), so
        // browsing the list can never rebind the home screen.
        updatePrefs {
            it.withLastConversation(source.wire, cid)
                .withReadMarked(source.wire, cid, now)
        }
        seedDraft(source, cid)
        // v1.2.0 (bug 1): the load is NOT started here. ChatScreen's
        // LaunchedEffect(key) is the single first-load trigger, so an open
        // can no longer run two loads in one frame — the second used to go
        // down the incremental path, write the sync cursor before the
        // first page returned, and make the first page's fresh-baseline
        // compare-and-swap fail ("保存历史失败，请重试", tail dropped).
        push(Screen.Chat(source, cid))
    }

    /**
     * One-shot "open this conversation and jump to this message" requests
     * (v1.2.0 P1.1): the session list's body-search hits land here, and
     * ChatScreen consumes the target once the rows are loaded.
     */
    private val pendingJumps: SnapshotStateMap<ConvKey, Long> = mutableStateMapOf()

    fun openChatAtSeq(source: Source, cid: String, seq: Long) {
        if (seq > 0) pendingJumps[ConvKey(source, cid)] = seq
        openChat(source, cid)
    }

    /** Consumes (and clears) the pending jump target for one conversation. */
    fun takeJumpTarget(source: Source, cid: String): Long? =
        pendingJumps.remove(ConvKey(source, cid))

    /** A jump is queued but the rows are not loaded yet. */
    fun peekJumpTarget(source: Source, cid: String): Long? =
        pendingJumps[ConvKey(source, cid)]

    fun openSettings() {
        push(Screen.Settings)
        refreshCacheBytes()
    }

    fun openScan() {
        push(Screen.Scan)
    }

    fun leaveScan() {
        // The camera is bound to the scan screen's lifecycle; popping the
        // route releases it (and the page unbinds on dispose either way).
        pop()
    }

    fun setSource(source: Source) {
        store.setSource(source)
        updatePrefs { it.copy(lastSource = source.wire, lastCid = "") }
        if (signer.ready()) {
            viewModelScope.launch { refreshSessions(source) }
        }
    }

    // -- Companion home (phase 10, step 10.2.3) ------------------------------

    /** Guards the lazy home-session creation against a double first send. */
    private var homeCreateInFlight = false

    /**
     * Just-created home sessions and when (v1.4.1, fix 5): a session the
     * host created for the first send may not appear in session/list for
     * a beat, and the home launch resolution must not read that lag as
     * "the bound conversation was deleted" and bounce the user back to
     * the empty state. The grace window is 30 s; local messages extend
     * the protection (see [homeTarget]).
     */
    private val recentHomeCreatedAtMs =
        java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun protectedHomeCids(): Set<String> {
        val now = System.currentTimeMillis()
        val recent = recentHomeCreatedAtMs.entries
            .filter { it.value + HOME_CREATED_GRACE_MS >= now }
            .map { it.key }.toSet()
        val live = store.current().convs.values
            .filter { it.sending || it.stream != null || it.messages.isNotEmpty() }
            .map { it.cid }
            .toSet()
        return recent + live
    }

    /** True while the first message's home session is being created. */
    fun homeCreating(): Boolean = _flags.value.homeCreating

    /**
     * What the home chat tab opens, resolved from the saved launch mode and
     * whichever session lists the store already holds. A dedicated binding
     * that the host genuinely no longer has is cleared here, once, with a
     * light hint: the next send then creates a fresh home conversation
     * instead of hitting a 404 loop. Calls are idempotent, because the home
     * screen re-asks on every recomposition.
     */
    fun homeTarget(): HomeLaunchTarget {
        val prefs = _prefs.value
        val target = prefs.homeLaunchTarget(store.current().sessions, protectedHomeCids())
        if (target.staleCleared && prefs.homeSessionCid.isNotEmpty()) {
            updatePrefs { it.withHomeSessionCleared() }
            showToast("原主对话在电脑端已不存在，下次发送会自动新建")
        }
        return target
    }

    /**
     * Dedicated mode's lazy creation: with nothing bound, the first message
     * creates the real session (never an empty shell at launch), persists
     * the binding and hands back the pair to send into.
     */
    fun ensureHomeSession(onReady: (Source, String) -> Unit) {
        val prefs = _prefs.value
        val source = Source.fromWire(prefs.homeSessionSource) ?: Source.Desktop
        // The launch policy decides whether the new session becomes the
        // standing one: "fresh" starts blank every launch and therefore
        // never binds, while "dedicated" binds on the first send. Asking
        // homeTarget first keeps "resume" honest too (it sends into the
        // conversation the user had open, not into a new shell).
        val target = homeTarget()
        if (target.source != null && target.cid.isNotEmpty()) {
            onReady(target.source, target.cid)
            return
        }
        if (homeCreateInFlight) return
        homeCreateInFlight = true
        _flags.value = _flags.value.copy(homeCreating = true)
        viewModelScope.launch {
            try {
                val created = api.createSession(
                    CreateSessionRequest(source = source.wire, cwd = "", model = "")
                )
                if (created.cid.isEmpty()) throw IllegalStateException("宿主机没有返回会话 id")
                // Optimistic row + grace registration BEFORE the binding is
                // written (v1.4.1, fix 5): the home resolution re-runs on
                // every recomposition, and the session/list refresh below
                // may land seconds later — without this the freshly bound
                // cid reads as stale and the screen falls back to empty.
                recentHomeCreatedAtMs[created.cid] = System.currentTimeMillis()
                store.upsertSession(
                    source,
                    SessionSummary(
                        cid = created.cid, source = source.wire,
                        updatedMs = System.currentTimeMillis()
                    )
                )
                if (prefs.homeLaunchMode == HOME_LAUNCH_DEDICATED) {
                    updatePrefs { it.withHomeSessionBound(source.wire, created.cid) }
                }
                // The list refresh must never delay the first message: the
                // row appears when it lands, the send goes now.
                refreshSessionsAsync(source)
                onReady(source, created.cid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showToast(e.message ?: "创建主对话失败")
            } finally {
                homeCreateInFlight = false
                _flags.value = _flags.value.copy(homeCreating = false)
            }
        }
    }

    /**
     * Settings' "change to a new home conversation": the binding goes, the
     * host's own session data stays untouched, and the home screen returns
     * to its clean ready-to-send state.
     */
    fun resetHomeSession() {
        updatePrefs { it.withHomeSessionCleared() }
    }

    /** Home badge: every card waiting on the user, across both sources. */
    fun pendingCount(): Int = store.pendingFromActivity()

    /**
     * Pulls the all-source inbox behind the home's 今日 tab (10.3). Returns
     * the answer, or null after recording the failure; a failed refresh
     * keeps the previous answer so the list does not blank mid-session.
     */
    suspend fun refreshActivity(): ActivityResponse? {
        if (!signer.ready()) {
            store.setActivityErr("还没有配对宿主机")
            return null
        }
        return try {
            val res = api.activity()
            store.setActivity(res)
            res
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            store.setActivityErr(e.message ?: "读取待办失败")
            null
        }
    }

    // -- Drafts --------------------------------------------------------------

    private fun seedDraft(source: Source, cid: String) {
        val key = ConvKey(source, cid)
        if (!drafts.containsKey(key)) {
            drafts[key] = _prefs.value.draftOf(source.wire, cid)
        }
    }

    fun draftText(source: Source, cid: String): String {
        seedDraft(source, cid)
        return drafts[ConvKey(source, cid)] ?: ""
    }

    fun onDraftChanged(source: Source, cid: String, text: String) {
        val key = ConvKey(source, cid)
        drafts[key] = text
        draftSaveJobs[key]?.cancel()
        draftSaveJobs[key] = viewModelScope.launch {
            val elapsed = System.currentTimeMillis() - lastDraftSaveAt
            if (elapsed < 1000) delay(1000 - elapsed)
            lastDraftSaveAt = System.currentTimeMillis()
            updatePrefs { it.withDraftPersisted(source.wire, cid, text) }
        }
    }

    fun setDraft(source: Source, cid: String, text: String) {
        onDraftChanged(source, cid, text)
    }

    fun clearPersistedDraft(source: Source, cid: String) {
        draftSaveJobs[ConvKey(source, cid)]?.cancel()
        lastDraftSaveAt = System.currentTimeMillis()
        updatePrefs { it.withDraftPersisted(source.wire, cid, "") }
    }

    // -- Quoted reply (v1.5.0 F7) --------------------------------------------

    /** The quote staged for this conversation's next send, if any. */
    fun quotedReply(source: Source, cid: String): QuotedReply? = quotes[ConvKey(source, cid)]

    /**
     * Stages a message for a quoted reply. Textless bubbles (tool rows,
     * pure attachments) are not quotable, so nothing is staged for them.
     */
    fun quoteMessage(source: Source, cid: String, roleLabel: String, text: String) {
        val quote = QuoteExport.quotedFrom(roleLabel, text) ?: return
        quotes[ConvKey(source, cid)] = quote
        haptic()
    }

    fun clearQuote(source: Source, cid: String) {
        quotes.remove(ConvKey(source, cid))
    }

    // -- Share / export a message (v1.5.0 F7) --------------------------------

    /** Plain-text share of one message body through the system sheet. */
    fun shareMessageText(text: String) {
        val body = text.trim()
        if (body.isEmpty()) return
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, body)
        }
        val chooser = Intent.createChooser(intent, "分享文本")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { appContext.startActivity(chooser) }
            .onFailure { showToast(it.message ?: "分享失败") }
    }

    /**
     * Writes one message to cacheDir/shared/<safe-prefix>-<timestamp>.md
     * (UTF-8, no BOM) and hands it to the share sheet through the existing
     * FileProvider. The grant flag plus a ClipData entry are both set: some
     * targets (file managers, drives) read the clip and ignore the extra.
     */
    fun exportMessageMarkdown(text: String, prefix: String) {
        viewModelScope.launch {
            val body = QuoteExport.normalizeMarkdown(text)
            if (body.isEmpty()) {
                showToast("这条消息没有可导出的正文")
                return@launch
            }
            try {
                val dir = File(appContext.cacheDir, "shared").apply { mkdirs() }
                val name = QuoteExport.exportFileName(prefix, System.currentTimeMillis())
                val file = File(dir, name)
                val bytes = QuoteExport.markdownBytes(body)
                withContext(Dispatchers.IO) {
                    file.writeBytes(bytes)
                    pruneShareExports(dir, keepName = name)
                }
                val uri = FileProvider.getUriForFile(
                    appContext, "${appContext.packageName}.fileprovider", file
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/markdown"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(Intent.EXTRA_SUBJECT, name)
                    clipData = ClipData.newRawUri(name, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                appContext.startActivity(
                    Intent.createChooser(intent, "导出 Markdown")
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showToast(e.message ?: "导出失败")
            }
        }
    }

    /**
     * Bounded share cache: older .md exports go, so repeated exports of a
     * long conversation cannot fill the cache partition.
     */
    private fun pruneShareExports(dir: File, keepName: String) {
        val exports = dir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".md") && it.name != keepName }
            ?.map { it.name to it.lastModified() }
            ?: return
        for (name in QuoteExport.exportsToPrune(exports)) {
            runCatching { File(dir, name).delete() }
        }
    }

    // -- Networking lifecycle ------------------------------------------------

    private fun registerNetworkCallback() {
        val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        runCatching { cm.registerDefaultNetworkCallback(networkCallback) }
    }

    private fun onNetworkChanged() {
        if (!signer.ready()) return
        api.invalidate()
        PinnedClients.evictAll()
        ws.disconnect()
        viewModelScope.launch { runCatching { api.select() } }
    }

    private fun startNetworking() {
        ws.start()
        viewModelScope.launch {
            runCatching { refreshMeta() }
            runCatching { refreshSessions(store.current().source) }
        }
        applyKeepAlive()
    }

    private suspend fun onBecameOnline() {
        runCatching { refreshMeta() }
        runCatching { refreshSessions(store.current().source) }
        // Resync the open conversation incrementally and recalibrate.
        val showing = showingChat() ?: return
        runCatching { syncChatIncremental(showing.source, showing.cid) }
    }

    private fun turnEpochOf(key: ConvKey): Long = turnEpochs[key] ?: 0L

    private fun bumpTurnEpoch(key: ConvKey) {
        turnEpochs.merge(key, 1L) { a, b -> a + b }
    }

    /**
     * Applies a host-sent running flag unless a newer turn_done/submit or
     * a newer connection generation already superseded the fetch that
     * carried it (A04). A terminal (not-running) calibration is only
     * allowed from a fully verified sync interval.
     */
    private fun applyRunningCalibration(
        source: Source,
        cid: String,
        running: Boolean?,
        pageMessages: List<Message>,
        epochAtStart: Long,
        connGenAtStart: Long,
        terminalAllowed: Boolean
    ) {
        if (running == null) return
        val key = ConvKey(source, cid)
        if (turnEpochOf(key) != epochAtStart) return
        if (ws.connectionGeneration() != connGenAtStart) return
        if (!running && !terminalAllowed) return
        store.calibrateRunning(source, cid, running, pageMessages)
    }

    /** One silent since_seq pull for a conversation, config included. */
    private suspend fun syncChatIncremental(source: Source, cid: String) =
        fillIncremental(source, cid, pinnedBoundary = null)

    /**
     * Phase 11 (v1.3.1): the one silent rebuild a timeline_version change
     * buys. Rate limited per conversation by [timelineRebuilds], so a host
     * that flaps between numberings (or a rebuild that keeps failing on a
     * dead line) backs off instead of hammering the bridge. Everything the
     * user sees stays as it was: no spinner, no error banner, no scroll
     * jump — the replacement lands through the ordinary rebuild path.
     */
    private suspend fun startTimelineRebuild(source: Source, cid: String) {
        val key = ConvKey(source, cid)
        // Claim the attempt and record it under one lock, so two frames
        // racing on the same conversation cannot both start a rebuild.
        val claimed = synchronized(identityLock) {
            if (!timelineRebuilds.allows(key)) {
                false
            } else {
                timelineRebuilds.onStarted(key)
                true
            }
        }
        if (!claimed) return
        fetchHistoryTail(source, cid, rebuild = true)
    }

    /**
     * Fetches and merges everything after the verified coverage cursor,
     * backfilling the middle when the host's tail page jumped over it
     * (A03). The cursor advances only over a provably complete interval;
     * [pinnedBoundary] lets the history_sync path freeze the boundary it
     * captured before applying a truncated frame.
     */
    private suspend fun fillIncremental(source: Source, cid: String, pinnedBoundary: Long?) {
        val key = ConvKey(source, cid)
        val identityAtStart = identityGuard.capture()
        val writeFence = localCache.captureWriteFence()
        val stored = localCache.syncCursor(source, cid)
        val legacy = localCache.lastSeq(source, cid)
            .coerceAtLeast(store.conversation(source, cid).messages.maxOfOrNull { it.seq } ?: 0L)
        val boundary = pinnedBoundary ?: stored ?: legacy
        if (boundary <= 0 && stored == null && pinnedBoundary == null) {
            fetchHistoryTail(source, cid)
            return
        }
        if (stored == null) {
            // Pin the legacy baseline before fetching: from here on the
            // persisted cursor — never MAX(seq) — is the boundary, so a
            // half-filled interval cannot be skipped by rows that land
            // early (realtime frames, a truncated history_sync tail).
            localCache.setSyncCursor(source, cid, boundary, writeFence.first, writeFence.second, onlyIfAbsent = true)
            if (localCache.syncCursor(source, cid) != boundary) return
        } else if (stored != boundary) {
            // A concurrent commit superseded a previously pinned boundary.
            return
        }
        if (!identityGuard.isCurrent(identityAtStart)) return
        val epochAtStart = turnEpochOf(key)
        val connGenAtStart = ws.connectionGeneration()
        val result = fetchIncrementalInterval(boundary) { sinceSeq, beforeSeq ->
            api.historyPage(source, cid, sinceSeq = sinceSeq, beforeSeq = beforeSeq, limit = 80)
        }
        // Durable before the store sees them (the commit below is what makes
        // them authoritative), so the send baseline must already know them.
        noteMaxSeq(key, result.messages)
        noteMaxSeq(key, result.lockedUpper)
        // Phase 11 (v1.3.1): the host read this interval with a Seq
        // numbering the cache does not hold. Merging it would interleave
        // two numbering systems — duplicated bubbles for the rows that
        // collide, silently missing rows for the ones that do not — so the
        // only honest move is to replace the whole conversation once,
        // silently, and record the new numbering with it.
        // A conversation with no cached coverage has nothing to renumber:
        // its first sync below simply records the numbering it saw.
        val resultVersion = result.timelineVersion.takeIf { it > 0 }
        if (boundary > 0 && resultVersion != null &&
            timelineVersionAction(resultVersion, localCache.timelineVersion(source, cid)) ==
            TimelineAction.Rebuild
        ) {
            startTimelineRebuild(source, cid)
            return
        }
        if (result.staleBaseline) {
            // Host timeline restarted below our boundary: independent
            // rebuild path (A03 round 2) — never the normal tail merge,
            // which shelters old high-seq rows.
            if (identityGuard.isCurrent(identityAtStart)) {
                fetchHistoryTail(source, cid, rebuild = true)
            }
            return
        }
        if (result.messages.isNotEmpty()) {
            withContext(Dispatchers.Default) {
                for (msg in result.messages) {
                    if (msg.role == Role.Assistant && msg.text.isNotEmpty()) {
                        warmMarkdownCache(msg.id, msg.text)
                    }
                }
            }
            if (result.complete) {
                // Data + coverage cursor commit together (A03): the
                // store merges only after the durable commit succeeds.
                val committed = localCache.saveMessagesAndCursor(
                    source, cid, result.messages, result.lockedUpper,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second,
                    expectedCursor = LocalCache.CursorExpectation(boundary),
                    // Only reached when this interval's numbering matches
                    // what the cache already holds (a mismatch rebuilt
                    // above), so stamping it here is always consistent.
                    timelineVersion = resultVersion
                )
                if (!committed || !identityGuard.isCurrent(identityAtStart)) return
                if (!applyIfCurrent(identityAtStart) { store.mergeIncremental(source, cid, result.messages) }) return
            } else {
                if (!identityGuard.isCurrent(identityAtStart)) return
                applyIfCurrent(identityAtStart) { store.mergeIncremental(source, cid, result.messages) }
                localCache.saveMessages(
                    source, cid, result.messages,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second
                )
            }
        }
        if (!identityGuard.isCurrent(identityAtStart)) return
        // The host answered this pull (possibly with zero new rows): a
        // transient red line left by the cold-start probe is stale now,
        // even on the pass where the Online sweep already ran. Business
        // errors survive — clearTransientConvErr checks the flavour.
        clearTransientConvErr(source, cid)
        result.config?.let { store.setConfig(source, cid, it) }
        applyRunningCalibration(
            source, cid, result.running, result.messages,
            epochAtStart, connGenAtStart, terminalAllowed = result.complete
        )
        // Reconnect/foreground reconciliation of queued sends (A06 round
        // 4): only a still-valid, complete snapshot may decide — same
        // epoch/connection/identity gates as calibration above.
        val snapshotValid = result.complete &&
            turnEpochOf(key) == epochAtStart &&
            ws.connectionGeneration() == connGenAtStart &&
            identityGuard.isCurrent(identityAtStart)
        val evidence = echoEvidence(key)
        applyIfCurrent(identityAtStart) {
            reconcilePendings(key, result.running, snapshotValid = snapshotValid &&
                turnEpochOf(key) == epochAtStart && ws.connectionGeneration() == connGenAtStart,
                history = result.messages, evidence = evidence)
            // The merge above may have consumed an echo whose record then
            // completed; sweep whatever lost its owner in this pass.
            pruneUnownedEchoes(key)
        }
    }

    /**
     * Phase 8 foreground calibration (MainActivity.onResume), debounced 2s
     * so permission dialogs and notification-shade flickers don't re-run
     * it. In a chat: re-subscribe (keeps the bridge watcher alive) plus one
     * silent incremental pull. On the list: one quiet refresh. Neither
     * flashes a skeleton nor moves the scroll position.
     */
    fun onForegroundResumed(nowMs: Long = System.currentTimeMillis()) {
        if (!resumeGate.shouldRun(nowMs)) return
        appForeground = true
        if (!signer.ready()) return
        // Foregrounding resets the dataSync quota window (A09): re-apply
        // keep-alive if the system previously stopped/refused it.
        if (_prefs.value.keepAlive &&
            com.example.agyandroid.compose.KeepAliveService.state.value !=
            com.example.agyandroid.compose.KeepAliveState.Running
        ) {
            applyKeepAlive()
        }
        when (val top = currentScreen()) {
            is Screen.Chat -> {
                ws.subscribe(top.source, top.cid)
                viewModelScope.launch { runCatching { syncChatIncremental(top.source, top.cid) } }
            }
            Screen.Sessions -> refreshSessionsAsync(store.current().source)
            else -> Unit
        }
    }

    suspend fun refreshMeta() {
        if (!signer.ready()) return
        val meta = api.meta()
        store.setSources(meta.sources)
        _flags.value = _flags.value.copy(meta = meta)
        if (meta.hostname.isNotBlank()) {
            _flags.value = _flags.value.copy(hostName = meta.hostname)
        }
    }

    suspend fun refreshSessions(source: Source) {
        if (!signer.ready()) return
        val identityAtStart = identityGuard.capture()
        val writeFence = localCache.captureWriteFence()
        try {
            val rows = api.sessions(source)
            if (!identityGuard.isCurrent(identityAtStart)) return
            if (!applyIfCurrent(identityAtStart) { store.setSessions(source, rows) }) return
            localCache.saveSessions(
                source, rows,
                ownerAtCall = writeFence.first, epochAtCall = writeFence.second
            )
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (identityGuard.isCurrent(identityAtStart)) {
                store.setSessions(source, store.current().sessions[source].orEmpty(), e.message ?: "刷新失败")
            }
        }
    }

    fun refreshSessionsAsync(source: Source) {
        viewModelScope.launch { refreshSessions(source) }
    }

    /**
     * v1.5.0 (F5): pin / rename / archive one conversation.
     *
     * Optimistic: the row is patched locally first (the list re-sorts through
     * [sortSessionsWithMeta] on the next recomposition), then the bridge's
     * answer replaces it. On failure the original row is restored and a toast
     * explains why — the phone and the host never disagree silently.
     *
     * Archiving the standing home conversation unbinds it here, in the
     * prefs only: nothing on the host is deleted, the conversation simply
     * moves behind the 「已归档」 segment and can be restored with one tap.
     */
    fun setSessionMeta(source: Source, cid: String, patch: SessionMetaPatch) {
        if (cid.isEmpty()) return
        val row = store.current().sessions[source].orEmpty().firstOrNull { it.cid == cid } ?: return
        val optimistic = row.copy(
            pinned = patch.pinned ?: row.pinned,
            customTitle = patch.customTitle?.let { trimSessionAlias(it) } ?: row.customTitle,
            archived = patch.archived ?: row.archived
        )
        store.upsertSession(source, optimistic)
        // F5b: the cache learns it too, so a cold start offline still shows
        // the alias and keeps the archived row out of 全部.
        localCache.saveSessionMeta(source, cid, optimistic.pinned, optimistic.customTitle, optimistic.archived)
        val unboundHome = archiveUnbindsHome(optimistic.archived, _prefs.value.homeSessionCid, cid)
        if (unboundHome) {
            updatePrefs { it.withHomeSessionCleared() }
            showToast("主对话已归档，已解除绑定；会话数据没有删除，随时可恢复")
        }
        viewModelScope.launch {
            try {
                val meta = api.patchSessionMeta(source, cid, patch)
                val current = store.current().sessions[source].orEmpty()
                    .firstOrNull { it.cid == cid } ?: return@launch
                store.upsertSession(
                    source,
                    current.copy(
                        pinned = meta.pinned,
                        customTitle = meta.customTitle,
                        archived = meta.archived
                    )
                )
                localCache.saveSessionMeta(
                    source, cid, meta.pinned, meta.customTitle, meta.archived
                )
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                store.upsertSession(source, row)
                localCache.saveSessionMeta(source, cid, row.pinned, row.customTitle, row.archived)
                if (unboundHome) {
                    updatePrefs { it.withHomeSessionBound(source.wire, cid) }
                }
                showToast(e.message ?: "会话设置失败")
            }
        }
    }

    /** Cold-start seeding: cached rows paint before the network answers. */
    fun seedFromCache() {
        // Unpaired launches paint nothing (A16): the previous host's
        // cache must not look like a live/false-online session list.
        if (!signer.ready()) return
        viewModelScope.launch {
            val owner = try { localCache.ownerDeviceId() } catch (e: CancellationException) { throw e } catch (_: Exception) { return@launch }
            if (owner == null) {
                // Legacy cache from before owner stamps: the vault
                // identity loaded at init is its owner.
                runCatching { localCache.setOwnerDeviceId(signer.deviceId) }
            } else if (owner != signer.deviceId) {
                // Stale identity (e.g. vault restored differently):
                // wipe rather than paint another host's rows.
                localCache.wipeIdentity()
                return@launch
            }
            runCatching {
                val rows = localCache.loadSessions(Source.Desktop)
                if (rows.isNotEmpty()) store.seedSessions(Source.Desktop, rows)
            }
        }
    }

    // -- Conversation loading --------------------------------------------------

    fun loadConversation(source: Source, cid: String) {
        val key = ConvKey(source, cid)
        store.open(source, cid)
        ws.subscribe(source, cid)
        val wasOpened = key in openedOnce
        openedOnce += key
        // Seed first, network second, in ONE coroutine (A01): racing the
        // cache read against the sync pull let the pull land on an empty
        // store and the seed guard then threw the cached prefix away.
        val identityAtStart = identityGuard.capture()
        viewModelScope.launch {
            runCatching {
                val (cached, total) = localCache.loadMessages(source, cid, beforeSeq = 0, limit = 160)
                // The page is only the newest 160 rows; for the send baseline
                // what matters is the conversation's highest durable seq, so
                // read that directly instead of inferring it from the page.
                noteMaxSeq(key, localCache.maxSeqForConversation(source, cid))
                if (cached.isNotEmpty() && identityGuard.isCurrent(identityAtStart)) {
                    val firstSeq = cached.firstOrNull()?.seq ?: 0L
                    applyIfCurrent(identityAtStart) {
                        store.seedConversation(
                            source, cid, cached,
                            partial = total > cached.size || firstSeq > 1
                        )
                    }
                }
                // Cold start: the echoes restored from prefs are seq-0 rows
                // with no durable copy. Anything the pending map does not
                // own at this instant is a leftover (v1.4.0 ghost bubble) —
                // drop it from the store and from the cache file, so this
                // launch is the last one that could ever paint it.
                if (identityGuard.isCurrent(identityAtStart)) pruneUnownedEchoes(key)
            }
            if (wasOpened) {
                // Re-entering a previously opened chat (or after a bridge
                // restart): silent incremental pull so external desktop
                // replies surface immediately.
                runCatching { syncChatIncremental(source, cid) }
            } else {
                fetchHistoryTail(source, cid)
            }
        }
    }

    suspend fun fetchHistoryTail(source: Source, cid: String, rebuild: Boolean = false) {
        if (!signer.ready()) return
        val key = ConvKey(source, cid)
        val identityAtStart = identityGuard.capture()
        val token = tailFetchCounter.incrementAndGet()
        tailFetchTokens[key] = token
        // Boundary at request start (A13): rows already present then are
        // seed/cache; anything present at apply time but absent here
        // arrived during the flight and is real-time, never stale seed.
        val startSeqs = store.conversation(source, cid).messages
            .mapNotNull { if (it.seq > 0) it.seq else null }.toSet()
        val epochAtStart = turnEpochOf(key)
        val connGenAtStart = ws.connectionGeneration()
        val writeFence = localCache.captureWriteFence()
        val existingCursor = localCache.syncCursor(source, cid)
        try {
            val page = api.historyPage(source, cid, limit = 80)
            if (tailFetchTokens[key] != token) return // superseded by a newer tail fetch
            if (!identityGuard.isCurrent(identityAtStart)) return // identity rotated mid-flight
            // These rows are about to become durable, and a send may fire
            // before the store merge lands: keep the baseline honest.
            noteMaxSeq(key, page.messages)
            noteMaxSeq(key, page.totalSeq ?: 0L)
            // Cursor policy (A03 round 3) + Phase 11 timeline-version check:
            // a confirmed-empty page against an existing cursor is a rebuild;
            // a tail page carrying a different timeline numbering (such as the
            // first open after upgrading v1.3.0 -> v1.3.1 where stored version
            // is null) promotes this already-fetched tail directly into an
            // atomic whole-conversation replace so the two numberings never
            // mix even when page.totalSeq == existingCursor.
            val storedTimelineVersion = localCache.timelineVersion(source, cid)
            val timelineMismatch = !rebuild && tailPageRequiresTimelineRebuild(
                existingCursor = existingCursor,
                pageTotalSeq = page.totalSeq,
                incomingTimelineVersion = page.timelineVersion,
                storedTimelineVersion = storedTimelineVersion
            )
            val effectiveRebuild = rebuild || timelineMismatch
            val cursorAction = tailCursorAction(existingCursor, page.totalSeq, page.messages.size)
            if (!effectiveRebuild && cursorAction == TailCursorAction.Rebuild) {
                fetchHistoryTail(source, cid, rebuild = true)
                return
            }
            val keepAndFill = !effectiveRebuild && cursorAction == TailCursorAction.KeepAndFill
            // Durable commit BEFORE the store applies (A03 round 2):
            // normal path writes messages+cursor atomically; the rebuild
            // path replaces the whole conversation+cursor atomically, so
            // a failure keeps the original data and cursor intact.
            // A fresh-baseline CAS that lost to a concurrent writer is not
            // an error (bug 1, v1.2.0): the cursor that arrived belongs to
            // this conversation, so the page lands through the same
            // KeepAndFill path below instead of being thrown away and
            // reported as "保存历史失败，请重试".
            // Phase 11: the numbering this page's rows belong to, recorded
            // in the same transaction that establishes them. Only a page
            // that actually names a version is stamped — an absent field
            // leaves the conversation "never verified" instead of pretending
            // it matches.
            val pageTimelineVersion = page.timelineVersion.takeIf { it > 0 }
            var degradedCursor: Long? = null
            val committed = if (effectiveRebuild) {
                val confirmedTotal = page.totalSeq ?: return
                localCache.replaceConversation(
                    source, cid, page.messages, confirmedTotal,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second,
                    expectedCursor = LocalCache.CursorExpectation(existingCursor),
                    timelineVersion = pageTimelineVersion
                )
            } else if (keepAndFill) {
                // Ordinary tail NEVER writes the cursor (A03 round 4):
                // messages only, fenced by the operation-start owner/epoch.
                // Writing the captured old cursor here could regress a
                // cursor a concurrent fill already advanced.
                localCache.saveMessages(
                    source, cid, page.messages,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second
                )
                true
            } else if (page.totalSeq != null && page.totalSeq > 0 &&
                existingCursor == null &&
                page.messages.maxOfOrNull { it.seq } == page.totalSeq
            ) {
                // Fresh baseline only: no prior cursor, and the page
                // verifiably tiles to the locked end.
                val casOk = localCache.saveMessagesAndCursor(
                    source, cid, page.messages, page.totalSeq,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second,
                    expectedCursor = LocalCache.CursorExpectation(null),
                    // A fresh baseline IS this conversation's only timeline,
                    // so its numbering can be stamped with it.
                    timelineVersion = pageTimelineVersion
                )
                if (casOk) {
                    true
                } else {
                    val fallback = if (identityGuard.isCurrent(identityAtStart)) {
                        tailCasFallbackCursor(
                            rebuild = effectiveRebuild,
                            existingCursor = existingCursor,
                            casCommitted = casOk,
                            cursorAfterFailure = localCache.syncCursor(source, cid)
                        )
                    } else null
                    if (fallback == null) {
                        false
                    } else {
                        localCache.saveMessages(
                            source, cid, page.messages,
                            ownerAtCall = writeFence.first, epochAtCall = writeFence.second
                        )
                        degradedCursor = fallback
                        true
                    }
                }
            } else {
                localCache.saveMessages(
                    source, cid, page.messages,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second
                )
                true
            }
            if (!committed) {
                if (tailFetchTokens[key] == token && identityGuard.isCurrent(identityAtStart)) {
                    store.setConvErr(
                        source, cid,
                        if (effectiveRebuild) "历史重置失败，已保留原数据，请重试" else "保存历史失败，请重试"
                    )
                }
                return
            }
            if (!identityGuard.isCurrent(identityAtStart)) return
            val applied = applyIfCurrent(identityAtStart) {
                store.setHistory(
                    source, cid, page.messages,
                    requestStartSeqs = startSeqs, rebuild = effectiveRebuild
                )
                val firstSeq = store.conversation(source, cid).messages.firstOrNull()?.seq ?: 0L
                store.setPartial(source, cid, firstSeq > 1)
                // The page may carry the desktop turn's checklist. Absent
                // (null) and an empty array both mean the bridge had nothing
                // to say about steps — keep whatever the bar already shows
                // (the wire has no clear event; setSteps also guards it).
                page.steps?.let { store.setSteps(source, cid, it) }
            }
            if (!applied) return
            // v1.4.0 ghost bubble: an authoritative page is the moment the
            // conversation's real history is on screen, so any seq-0 echo
            // whose pending record is gone is provably an orphan now.
            pruneUnownedEchoes(key)
            if (pageTimelineVersion != null) {
                // A page that named its numbering has just been committed:
                // this conversation's rows and its recorded timeline agree
                // again, so any rebuild backoff it carried is spent.
                synchronized(identityLock) { timelineRebuilds.onSuccess(key) }
            }
            page.config?.let { store.setConfig(source, cid, it) }
            if (page.title.isNotBlank()) store.open(source, cid, page.title)
            // A keep-and-fill tail is a complete snapshot for reconcile
            // purposes only when it tiles from the existing cursor.
            val tilesFromCursor = page.totalSeq?.let { total ->
                if (total == 0L) page.messages.isEmpty()
                else {
                    // A degraded fresh baseline fills from the cursor the
                    // concurrent writer left behind, not from the null we
                    // read at request start.
                    val boundary = if (effectiveRebuild) 0L else (degradedCursor ?: existingCursor) ?: 0L
                    val seqs = page.messages.asSequence().map { it.seq }
                        .filter { it > boundary && it <= total }.distinct().count().toLong()
                    total >= boundary && seqs == total - boundary
                }
            } ?: false
            applyRunningCalibration(
                source, cid, page.running, page.messages,
                epochAtStart, connGenAtStart, terminalAllowed = tilesFromCursor
            )
            // Same validity gates as calibration (A06 round 4): epoch,
            // connection generation and identity must all still match
            // what this fetch started with, else the snapshot is stale
            // for reconciliation and every pending record is retained.
            val snapshotValid = tilesFromCursor &&
                turnEpochOf(key) == epochAtStart &&
                ws.connectionGeneration() == connGenAtStart &&
                identityGuard.isCurrent(identityAtStart)
            val evidence = echoEvidence(key)
            applyIfCurrent(identityAtStart) {
                reconcilePendings(key, page.running, snapshotValid = snapshotValid &&
                    turnEpochOf(key) == epochAtStart && ws.connectionGeneration() == connGenAtStart,
                    history = page.messages, evidence = evidence)
                pruneUnownedEchoes(key)
            }
            val fillBoundary = degradedCursor ?: existingCursor
            val fillAfter = !effectiveRebuild && fillBoundary != null && page.totalSeq != null &&
                page.totalSeq > fillBoundary
            if (fillAfter) {
                // Backfill the interval and advance the cursor atomically there.
                fillIncremental(source, cid, pinnedBoundary = fillBoundary)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (tailFetchTokens[key] == token && identityGuard.isCurrent(identityAtStart)) {
                store.setConvErr(source, cid, e.message ?: "读取失败")
            }
        }
    }

    fun retryLoad(source: Source, cid: String) {
        openedOnce -= ConvKey(source, cid)
        loadConversation(source, cid)
    }

    // Phase 10 (10.5.3): the oldest seq each conversation's last upward page
    // was requested for. While it still equals the current oldest seq,
    // nothing new can come from asking again — a scroll jitter at the top of
    // the list would otherwise spam the host with identical requests. A tap
    // on the retry pill ([retryOlder]) is what re-arms it.
    private val olderRequests = java.util.concurrent.ConcurrentHashMap<ConvKey, Long>()
    private val olderLock = Any()

    /**
     * Silent upward pagination (10.5.3). Called from the chat's top-buffer
     * watcher and from the retry pill; it never shows a loading skeleton,
     * never moves the viewport and never fires twice for one boundary.
     */
    fun loadOlder(source: Source, cid: String) {
        val conv = store.conversation(source, cid)
        val firstSeq = conv.messages.firstOrNull()?.seq ?: 0L
        if (firstSeq <= 1) {
            store.setLoadingOlder(source, cid, false)
            return
        }
        if (conv.loadingOlder) return
        val key = ConvKey(source, cid)
        val start = synchronized(olderLock) {
            if (olderRequests[key] == firstSeq) {
                false
            } else {
                olderRequests[key] = firstSeq
                true
            }
        }
        if (!start) return
        val identityAtStart = identityGuard.capture()
        val writeFence = localCache.captureWriteFence()
        store.setLoadingOlder(source, cid, true)
        viewModelScope.launch {
            try {
                val page = api.historyPage(source, cid, beforeSeq = firstSeq, limit = 80)
                if (!identityGuard.isCurrent(identityAtStart)) {
                    // A pairing change wiped this state already; never leave
                    // the pager flagged as running.
                    store.setLoadingOlder(source, cid, false)
                    return@launch
                }
                applyIfCurrent(identityAtStart) { store.prependOlder(source, cid, page.messages) }
                store.setLoadingOlder(source, cid, false)
                localCache.saveMessages(
                    source, cid, page.messages,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // One quiet pill at the oldest slot, never an error banner
                // over the conversation: the retry stays under the user's
                // finger instead of retrying by itself on a dead line.
                store.setLoadOlderError(source, cid, e.message ?: "加载更早的消息失败")
            }
        }
    }

    /** The retry pill at the oldest slot: re-arms one boundary and asks again. */
    fun retryOlder(source: Source, cid: String) {
        synchronized(olderLock) { olderRequests.remove(ConvKey(source, cid)) }
        store.clearLoadOlderError(source, cid)
        store.setLoadingOlder(source, cid, false)
        loadOlder(source, cid)
    }

    // -- Sending ---------------------------------------------------------------

    fun submit(source: Source, cid: String, rawText: String, force: Boolean = false): Boolean {
        val text = rawText.trim()
        if (text.isEmpty()) return false
        val key = ConvKey(source, cid)
        // v1.5.0 F7: the staged quote is part of the outgoing text, so the
        // echo, the pending snapshot and the host transcript all carry the
        // same bytes. A blank input above already rules out a bare quote.
        val quote = quotes[key]
        val wireText = QuoteExport.composedMessage(quote, text)
        val conv = store.conversation(source, cid)
        // v1.5.0: a message never leaves while one of its attachments is still
        // uploading — the id list would silently miss it.
        if (attachmentUploadsFor(source, cid).isNotEmpty()) {
            showToast("附件还在上传，请稍等")
            return false
        }
        // Snapshot the picks before the optimistic clear: a rejection
        // rollback puts exactly these back.
        val stashedAttachments = conv.attachments
        val isSteer = conv.sending
        val clientMessageId = java.util.UUID.randomUUID().toString()
        // Echo FIRST (A06): a fast external_busy/error frame can now find
        // and roll back this exact echo instead of racing its creation.
        // A steer carries no images on the wire, so its echo is text-only
        // and the picks stay staged for the next prompt. Only pictures get
        // a local preview: a document has no thumbnail to draw.
        val localPreviews = if (isSteer) {
            emptyList()
        } else {
            stashedAttachments
                .filter { stagedAttachmentKind(it) == AttachmentKind.Image }
                .mapNotNull { it.localUri.ifEmpty { null } }
        }
        // CONTRACT (do not insert a suspension point here): from this echo to
        // the `pendingFor(key)[clientMessageId] = …` registration below the
        // code runs synchronously on the caller's (main) thread. pruneUnownedEchoes
        // deletes every seq-0 echo the pending map does not own, so a window
        // where the echo exists but its record does not would let a concurrent
        // sync delete a live send's bubble (and a restart would drop it).
        // Everything between is plain store mutation — keep it that way.
        store.appendLocalUser(source, cid, wireText, localPreviews, clientMessageId)
        if (!isSteer) {
            store.setSending(source, cid, true)
        }
        return try {
            if (isSteer) {
                ws.sendSteer(source, cid, wireText, force, clientMessageId)
                store.addQueued(source, cid, 1)
            } else {
                val images = store.attachmentIds(source, cid).ifEmpty { null }
                ws.sendPrompt(source, cid, wireText, images, force, clientMessageId)
                clearAttachments(source, cid)
            }
            // Queued by the transport, not yet host-confirmed: keep the
            // snapshot until ack/replacement/rejection decides (A06).
            pendingFor(key)[clientMessageId] = PendingSend(
                clientMessageId, wireText, stashedAttachments, isSteer,
                createdAtMs = System.currentTimeMillis(),
                // The highest seq this phone already knows: anything above it
                // later is proof the host moved past this send. The store can
                // lag a durable sync that already landed (cache commit then
                // store merge), so take the MAX of both — a low baseline would
                // let an older identical line pass as "above the baseline" and
                // quietly retire a duplicate send that never arrived.
                baseSeq = echoBaseSeq(
                    storeMaxSeq = conv.messages.maxOfOrNull { it.seq } ?: 0L,
                    cacheMaxSeq = knownMaxSeq[key] ?: 0L
                )
            )
            persistPendingSends()
            busyStash[key] = stashedAttachments
            bumpTurnEpoch(key)
            store.clearExternalBusy(source, cid)
            // Review C: the send went out, so a leftover "未连接" red line
            // from the previous failed attempt is stale — clear it here,
            // or ChatScreen keeps rendering it above the new bubble. Only
            // the transient flavour goes: the recovery-tray hint, the
            // desktop-wait timeout and the withdraw failures are business
            // state that a successful send must not erase.
            clearTransientConvErr(source, cid)
            onDraftChanged(source, cid, "")
            clearPersistedDraft(source, cid)
            // The quote was consumed by this send; a failed queue (below)
            // leaves it staged so the retry still quotes.
            if (quote != null) quotes.remove(key)
            _flags.value = _flags.value.copy(sendFailedFor = null)
            true
        } catch (e: Exception) {
            // Never queued: the text was NOT sent. Roll the echo back and
            // keep the draft/attachments exactly as they were.
            store.rollbackLocalEcho(source, cid, clientMessageId, clearSending = !isSteer)
            store.setConvErr(source, cid, e.message ?: "发送失败")
            _flags.value = _flags.value.copy(sendFailedFor = key)
            false
        }
    }

    /**
     * Review C: clears one conversation's error only when it is the stale
     * "no connection" flavour. A business message on the same slot (a
     * recovery hint, a withdrawal failure) survives untouched.
     */
    private fun clearTransientConvErr(source: Source, cid: String) {
        val current = store.conversation(source, cid).err
        if (current.isNotEmpty() && isTransientConnError(current)) {
            store.setConvErr(source, cid, "")
        }
    }

    /**
     * Host rejected one queued send (error/external_busy by cmid):
     * remove its pending snapshot, restore draft+picks from it when the
     * composer is still untouched, and never clobber a newer draft.
     */
    private fun rollbackPendingSend(key: ConvKey, clientMessageId: String, fallbackText: String = "") {
        val pending = pendingSends[key]?.remove(clientMessageId)
        val text = pending?.text?.ifEmpty { fallbackText } ?: fallbackText
        store.rollbackLocalEcho(
            key.source, key.cid, clientMessageId,
            clearSending = pending?.steer == false
        )
        if (pending != null) {
            // Text and picks stay paired (A06 round 4): direct restore
            // only when BOTH fit the composer right now; otherwise the
            // whole send parks in the tray as one item.
            val directRestore = draftText(key.source, key.cid).isBlank() &&
                store.conversation(key.source, key.cid).attachments.isEmpty()
            if (directRestore) {
                if (text.isNotBlank()) onDraftChanged(key.source, key.cid, text)
                if (pending.attachments.isNotEmpty()) {
                    store.setAttachments(key.source, key.cid, pending.attachments)
                }
            } else {
                parkRecovered(key, clientMessageId, text, pending.attachments, pending.steer)
            }
        }
        if (pendingSends[key]?.isEmpty() == true) pendingSends.remove(key)
        persistPendingSends()
    }

    /**
     * Phase 8 "仍要发送": the held-back draft goes out with force=true. The
     * draft, attachments and local echo were already restored at rollback,
     * so this is just the ordinary submit wearing the flag.
     */
    fun resendBusyForce(source: Source, cid: String): Boolean {
        val conv = store.conversation(source, cid)
        val text = conv.externalBusyText.trim().ifEmpty { draftText(source, cid).trim() }
        if (text.isEmpty()) {
            dismissExternalBusy(source, cid)
            return false
        }
        return submit(source, cid, text, force = true)
    }

    /** Phase 8 "取消": the card folds away; draft and picks stay for editing. */
    fun dismissExternalBusy(source: Source, cid: String) {
        val key = ConvKey(source, cid)
        val conv = store.conversation(source, cid)
        // Dismissing the busy card must not drop its text when the
        // composer is occupied (A06 round 3): park it in the tray.
        if (conv.externalBusyText.isNotBlank() &&
            (draftText(source, cid).isNotBlank() || conv.attachments.isNotEmpty())
        ) {
            parkRecovered(
                key,
                "busy-" + java.util.UUID.randomUUID(),
                conv.externalBusyText,
                busyStash[key].orEmpty(),
                steer = false
            )
        }
        store.clearExternalBusy(source, cid)
        busyStash.remove(key)
    }

    fun cancelTurn(source: Source, cid: String) {
        runCatching { ws.cancel(source, cid) }
            .onFailure { store.setConvErr(source, cid, it.message ?: "停止失败") }
    }

    // -- Desktop-busy queue (phase 10, step 10.5.2) --------------------------

    /**
     * "取消" on the queued bar (review fix 2): mark the card 撤回中 and
     * send cancel_queued — nothing is removed locally yet. Only the
     * bridge's confirmation (queue_cancel_result or the canceled
     * cleared broadcast) retires the card and hands the text and
     * pictures back to the composer. A failed write keeps the card
     * fully actionable so the user can retry; a transport-level send
     * success alone never counts as withdrawn.
     */
    fun cancelQueuedSend(source: Source, cid: String, queueId: String) {
        if (queueId.isEmpty()) return
        val item = store.queuedSendOf(source, cid, queueId) ?: return
        if (item.withdrawing || item.dispatching) return
        store.markQueuedWithdrawing(source, cid, queueId, forceAfterCancel = false)
        if (!trySendCancelQueued(source, cid, queueId, item.clientMessageId)) {
            store.clearQueuedWithdrawing(source, cid, queueId)
            store.setConvErr(source, cid, "撤回请求发送失败，排队消息还在，可重试")
        }
    }

    /**
     * "仍要另起一轮" (review fix 2): ask the bridge to withdraw the held
     * copy FIRST and wait for its confirmation — only then is the
     * replacement sent with force = true, so the same words can never
     * execute twice through the withdraw/dispatch race. If the bridge
     * already started the held copy, nothing is resent. A needs-confirm
     * item (bridge provably holds nothing) goes straight out manually.
     */
    fun forceQueuedSend(source: Source, cid: String, queueId: String) {
        val item = store.queuedSendOf(source, cid, queueId)
        if (item == null) {
            showToast("这条消息已经不在队列里了")
            return
        }
        if (item.needsConfirm) {
            submitForceReplacement(source, cid, item)
            return
        }
        if (item.withdrawing || item.dispatching) return
        store.markQueuedWithdrawing(source, cid, queueId, forceAfterCancel = true)
        if (!trySendCancelQueued(source, cid, queueId, item.clientMessageId)) {
            store.clearQueuedWithdrawing(source, cid, queueId)
            store.setConvErr(source, cid, "撤回请求发送失败，消息还在排队，可重试")
        }
    }

    /**
     * Sends the replacement prompt for a queue entry whose withdrawal the
     * bridge has confirmed (or that it provably no longer holds). The
     * entry is retired locally first; if the replacement write itself
     * fails, the exact text+pictures are handed back to the composer or
     * the recovery tray — the user's words are never dropped.
     */
    private fun submitForceReplacement(source: Source, cid: String, item: QueuedSend) {
        store.takeQueuedSend(source, cid, item.queueId)
        if (item.text.isBlank()) {
            // An attachment-only draft has no prompt text to force; hand it
            // back so the user can finish it.
            restoreQueuedToComposer(source, cid, item)
            return
        }
        // Whatever occupies the composer now is newer than the held message:
        // park it instead of sending it along or erasing it.
        val key = ConvKey(source, cid)
        val currentDraft = draftText(source, cid)
        val currentAttachments = store.conversation(source, cid).attachments
        if (currentDraft.isNotBlank() || currentAttachments.isNotEmpty()) {
            parkRecovered(
                key, "parked-" + java.util.UUID.randomUUID(),
                currentDraft, currentAttachments, steer = false
            )
            store.clearAttachments(source, cid)
        }
        if (item.images.isNotEmpty()) {
            store.setAttachments(
                source, cid,
                item.images.map { Attachment(id = it, name = it.substringAfterLast('/')) }
            )
        }
        if (!submit(source, cid, item.text, force = true)) {
            restoreQueuedToComposer(source, cid, item)
        }
    }

    /** Needs-confirm card: put the held-back words back into the composer. */
    fun restoreQueuedSend(source: Source, cid: String, queueId: String) {
        val item = store.takeQueuedSend(source, cid, queueId) ?: return
        restoreQueuedToComposer(source, cid, item)
    }

    /** Needs-confirm card: the user explicitly drops the held-back words. */
    fun discardQueuedSend(source: Source, cid: String, queueId: String) {
        store.takeQueuedSend(source, cid, queueId) ?: return
        showToast("已丢弃该排队消息")
    }

    /**
     * One cancel_queued write. True only means the transport queued the
     * frame — the business confirmation is the queue_cancel_result /
     * cleared frame the bridge answers with (review fix 2).
     */
    private fun trySendCancelQueued(
        source: Source, cid: String, queueId: String, clientMessageId: String = ""
    ): Boolean = runCatching {
        ws.sendFrame(
            ClientFrame(
                type = CLIENT_CANCEL_QUEUED,
                source = source.wire,
                cid = cid,
                queueId = queueId,
                clientMessageId = clientMessageId
            )
        )
    }.isSuccess

    /**
     * Puts a withdrawn queue entry back into the composer, text and pictures
     * together. When the composer already holds something newer, the whole
     * entry is parked in the recovery tray instead of overwriting it.
     */
    private fun recoverQueueTimeout(source: Source, frame: ServerFrame, before: QueuedSend?) {
        if (queueTimeoutRecovery.recover(source, frame, before) {
                restoreQueuedToComposer(source, frame.cid, it)
            }) {
            store.setConvErr(source, frame.cid, "电脑端等待超时，消息已恢复到草稿或待恢复区")
        }
    }

    private fun restoreQueuedToComposer(source: Source, cid: String, item: QueuedSend) {
        if (item.text.isBlank() && item.images.isEmpty()) return
        val attachments = item.images.map {
            Attachment(id = it, name = it.substringAfterLast('/'))
        }
        val composerFree = draftText(source, cid).isBlank() &&
            store.conversation(source, cid).attachments.isEmpty()
        if (composerFree) {
            if (item.text.isNotBlank()) onDraftChanged(source, cid, item.text)
            if (attachments.isNotEmpty()) store.setAttachments(source, cid, attachments)
            return
        }
        parkRecovered(
            ConvKey(source, cid),
            "queued-" + java.util.UUID.randomUUID(),
            item.text,
            attachments,
            steer = false
        )
        showToast("这条消息已放进待恢复区")
    }

    fun replyPermission(source: Source, cid: String, req: PermissionRequest, opt: PermissionOption): Boolean =
        try {
            ws.sendPermission(source, cid, req.id, opt.optionId, isAllowOption(opt))
            // Queued only: the card stays (as 提交中) until the host's
            // resolved frame retires it (A07). A failed write throws
            // above and leaves the card fully actionable.
            store.markPendingSubmitting(req.id)
            true
        } catch (e: Exception) {
            store.clearPendingSubmitting(req.id)
            store.setConvErr(source, cid, e.message ?: "审批发送失败")
            false
        }

    fun replyQuestion(
        source: Source, cid: String, question: Question,
        answers: List<String>, itemAnswers: Map<String, List<String>>? = null
    ): Boolean =
        try {
            ws.sendQuestion(source, cid, question.id, answers, itemAnswers)
            store.markPendingSubmitting(question.id)
            true
        } catch (e: Exception) {
            store.clearPendingSubmitting(question.id)
            store.setConvErr(source, cid, e.message ?: "回答发送失败")
            false
        }

    fun applyConfig(source: Source, cid: String, req: SessionConfigRequest) {
        viewModelScope.launch {
            try {
                val config = api.setSessionConfig(source, cid, req)
                store.setConfig(source, cid, config)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                store.setConvErr(source, cid, e.message ?: "切换失败")
            }
        }
    }

    fun createSession(source: Source, cwd: String, model: String) {
        viewModelScope.launch {
            try {
                val created = api.createSession(
                    CreateSessionRequest(source = source.wire, cwd = cwd.trim(), model = model.trim())
                )
                refreshSessions(source)
                updatePrefs { it.copy(lastSource = source.wire) }
                openChat(source, created.cid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showToast(e.message ?: "创建会话失败")
                store.setSessions(source, store.current().sessions[source].orEmpty(), e.message ?: "创建会话失败")
            }
        }
    }

    // -- Pairing / routes --------------------------------------------------------

    fun pairWithTarget(target: PairTarget) {
        _flags.value = _flags.value.copy(pairing = true, pairErr = "")
        viewModelScope.launch {
            try {
                if (target.url.isNotEmpty()) {
                    upsertPairedRoute(target)
                }
                val hintRoute = target.url.takeIf { it.isNotEmpty() }?.let {
                    Route(
                        kind = if (it.startsWith("https")) RouteKind.Public else RouteKind.Lan,
                        baseUrl = it,
                        tlsFingerprint = target.fingerprint
                    )
                }
                val response = api.pair(target.code, pairDeviceName(), hintRoute)
                // Pairing to a DIFFERENT host wipes the previous host's
                // local data first (A16): shared cids must never inherit
                // the old host's history, drafts or pictures.
                val previousOwner = localCache.ownerDeviceId()
                if (previousOwner != null && previousOwner != response.deviceId) {
                    val wiped = wipeIdentityDataSuspend()
                    if (!wiped) {
                        throw IllegalStateException("清理旧宿主数据失败，已取消换绑，请重试")
                    }
                }
                // Derive key and persist credentials to the vault BEFORE
                // stamping the DB owner or rotating in-memory identity: a
                // failed derivation or vault write must never stamp the new
                // host id into SQLite while the vault still holds the old
                // host's credentials.
                val derivedKey = deviceKey(decodeSecret(response.deviceSecret))
                if (derivedKey.isEmpty()) throw IllegalStateException("配对凭据派生失败")
                // The derived key bytes ARE the lowercase hex text; store
                // that text (its bytes are the HMAC key), never an encoding
                // of it.
                vault.save(Credentials(response.deviceId, derivedKey.decodeToString()))
                localCache.setOwnerDeviceId(response.deviceId)
                // End the old-identity connection BEFORE the identity
                // rotates (A16 round 3): startNetworking()'s ws.start()
                // then launches a genuinely fresh socket instead of
                // no-op-ing against the stale loop.
                ws.stop()
                identityGuard.rotate(response.deviceId)
                localCache.bindOwner(response.deviceId)
                signer.setFromPair(response.deviceId, response.deviceSecret)
                if (signer.key == null) throw IllegalStateException("配对凭据派生失败")
                api.invalidate()
                refreshCacheBytes()
                showToast("配对成功")
                // The credentials exist from here on, so the root is now
                // the companion home: 完成/back never leaves the user
                // stranded on the pairing guide after a first pairing.
                resetToRoot()
                startNetworking()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _flags.value = _flags.value.copy(pairErr = e.message ?: "配对失败")
            } finally {
                _flags.value = _flags.value.copy(pairing = false)
            }
        }
    }

    private fun pairDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val maker = Build.MANUFACTURER?.trim().orEmpty()
        return listOf(maker, model).filter { it.isNotEmpty() }.joinToString(" ").ifEmpty { "Android 设备" }
    }

    /** Saves the scanned line (public when it carries a pin) into prefs. */
    private fun upsertPairedRoute(target: PairTarget) {
        val kind = if (target.url.startsWith("https")) RouteKind.Public.wire else RouteKind.Lan.wire
        updatePrefs { prefs ->
            val existing = prefs.routes.filterNot { it.url == target.url }
            prefs.copy(
                routes = existing + RoutePref(kind, "", target.url, target.fingerprint)
            )
        }
        api.replaceRoutes(effectiveRoutes(_prefs.value))
    }

    /**
     * Wipes every trace of the previous host's identity (A16): store,
     * drafts (memory + persisted + unread cursors), SQLite cache, Coil
     * caches, monitor snapshots and all in-flight bookkeeping. Late
     * callbacks from the old host land on a bumped ws generation and a
     * reset store, so nothing writes back.
     */
    /**
     * Identity wipe with a success result (A16 round 2): the identity
     * fences rotate FIRST (synchronously, before any await), so every
     * in-flight capture and queued cache write from the old identity is
     * stale from this instant. Returns false when a critical clear
     * fails; callers must not claim success then.
     */
    private suspend fun wipeIdentityDataSuspend(): Boolean {
        // Fence rotation + store reset atomically against frame writes
        // (A16 round 3), before any await: after this block, no capture
        // from the old identity can apply, and no queued cache write
        // (epoch bumped) can land.
        synchronized(identityLock) {
            identityGuard.rotate("")
            localCache.bumpWriteEpoch()
            localCache.bindOwner(null)
            ws.clearSubscribeTarget()
            store.resetForUnpair()
        }
        draftSaveJobs.values.forEach { it.cancel() }
        draftSaveJobs.clear()
        drafts.clear()
        quotes.clear()
        openedOnce.clear()
        busyStash.clear()
        pendingSends.clear()
        turnEpochs.clear()
        tailFetchTokens.clear()
        // Phase 11: timeline-rebuild state belongs to the host that was
        // just forgotten, never to the next one.
        timelineRebuilds.reset()
        queueTimeoutRecovery.reset()
        artifactTextTokens.clear()
        updatePrefs { it.withIdentityCleared() }
        // An unpaired phone has no home to go back to: the root becomes the
        // pairing guide again (the credentials were cleared just before).
        resetToRoot()
        var ok = true
        if (!identityWipeSucceeded { localCache.wipeIdentity() }) ok = false
        if (runCatching { imageLoader.memoryCache?.clear() }.isFailure) ok = false
        if (runCatching { imageLoader.diskCache?.clear() }.isFailure) ok = false
        val monitorCleared = runCatching {
            appContext.getSharedPreferences("agy-monitor-cache", Context.MODE_PRIVATE)
                .edit().clear().commit()
        }.getOrDefault(false)
        if (!monitorCleared) ok = false
        refreshCacheBytes()
        return ok
    }

    private fun wipeIdentityData() {
        viewModelScope.launch { wipeIdentityDataSuspend() }
    }

    fun unpair() {
        if (!vault.clear()) {
            // Never claim a successful unpair over live credentials.
            showToast("清除配对凭据失败，已保留当前配对，请重试")
            return
        }
        signer.clear()
        ws.stop()
        api.invalidate()
        PinnedClients.evictAll()
        stopKeepAlive()
        // Success is only shown after the wipe actually completed (A16):
        // a failed clear reports failure instead of 已忘记此设备.
        viewModelScope.launch {
            val wiped = wipeIdentityDataSuspend()
            showToast(if (wiped) "已忘记此设备" else "清除旧宿主数据失败，请重试")
        }
    }

    fun lockRoute(label: String) {
        api.lockedLabel = label
        _flags.value = _flags.value.copy(lockedLabel = label)
        api.invalidate()
        ws.disconnect()
        viewModelScope.launch { runCatching { api.select() } }
    }

    fun addRoute(kind: RouteKind, name: String, url: String, fingerprint: String) {
        runCatching { canonicalFingerprint(fingerprint) }.onFailure {
            _flags.value = _flags.value.copy(routeErr = it.message ?: "指纹不对")
            return
        }
        val normalized = Route(kind, name.trim(), url, fingerprint).normalize()
        if (!normalized.isValid()) {
            _flags.value = _flags.value.copy(routeErr = "地址要像 192.168.1.5:18766 或 https://agy.example.com")
            return
        }
        updatePrefs { prefs ->
            val existing = prefs.routes.filterNot { normalizeLoose(it.url) == normalizeLoose(normalized.baseUrl) }
            prefs.copy(
                routes = existing + RoutePref(
                    normalized.kind.wire, normalized.name, normalized.baseUrl, normalized.tlsFingerprint
                )
            )
        }
        api.replaceRoutes(effectiveRoutes(_prefs.value))
        _flags.value = _flags.value.copy(routeErr = "")
        api.invalidate()
        ws.disconnect()
    }

    fun removeRoute(url: String) {
        updatePrefs { prefs ->
            prefs.copy(routes = prefs.routes.filterNot { normalizeLoose(it.url) == normalizeLoose(url) })
        }
        api.replaceRoutes(effectiveRoutes(_prefs.value))
        api.invalidate()
        ws.disconnect()
    }

    fun setAdbAddress(raw: String) {
        val normalized = normalizeAdbInput(raw)
        val probe = Route(RouteKind.Adb, baseUrl = normalized).normalize()
        if (!probe.isValid()) {
            _flags.value = _flags.value.copy(routeErr = "ADB 地址要像 127.0.0.1:18766")
            return
        }
        updatePrefs { it.copy(adbUrl = probe.baseUrl, adbPortMigrated = true) }
        api.replaceRoutes(effectiveRoutes(_prefs.value))
        _flags.value = _flags.value.copy(routeErr = "")
        api.invalidate()
        ws.disconnect()
    }

    private fun normalizeLoose(url: String): String =
        Route(RouteKind.Lan, baseUrl = url).normalize().baseUrl

    private fun normalizeAdbInput(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return DEFAULT_ADB
        val asPort = trimmed.toIntOrNull()
        return if (asPort != null && !trimmed.contains(".")) "127.0.0.1:$trimmed" else trimmed
    }

    // -- Monitor / gallery -------------------------------------------------------

    fun loadMonitor(source: Source, cid: String) {
        viewModelScope.launch {
            try {
                val snapshot = api.monitorStatus(source, cid)
                store.setMonitorFor(source, cid, snapshot)
                persistMonitorSnapshot(source, cid, snapshot)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The drawer keeps the last snapshot on screen; the next
                // tick or reopen refreshes it.
            }
        }
    }

    private fun persistMonitorSnapshot(source: Source, cid: String, snapshot: MonitorStatus) {
        appContext.getSharedPreferences("agy-monitor-cache", Context.MODE_PRIVATE)
            .edit()
            .putString(
                "agy-android/monitor/${source.wire}/$cid",
                BridgeJson.encodeToString(MonitorStatus.serializer(), snapshot)
            )
            .apply()
    }

    fun cachedMonitor(source: Source, cid: String): MonitorStatus? {
        store.current().monitors[ConvKey(source, cid)]?.let { return it }
        val text = appContext.getSharedPreferences("agy-monitor-cache", Context.MODE_PRIVATE)
            .getString("agy-android/monitor/${source.wire}/$cid", null) ?: return null
        return runCatching { BridgeJson.decodeFromString<MonitorStatus>(text) }.getOrNull()
    }

    fun loadArtifacts(source: Source, cid: String) {
        viewModelScope.launch {
            try {
                val list = api.artifacts(source, cid)
                store.setArtifactsFor(source, cid, list.artifacts)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // The gallery keeps its last list; 刷新 pill retries.
            }
        }
    }

    private val artifactTextTokens = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val artifactTextCounter = java.util.concurrent.atomic.AtomicLong(0)

    fun loadArtifactText(source: Source, cid: String, rel: String) {
        // Token per artifact key (A10): a superseded load (detail closed
        // and reopened, retry tapped) may not overwrite the newer result
        // or resurrect an error over a success.
        val tokenKey = "${source.wire}|$cid|$rel"
        val token = artifactTextCounter.incrementAndGet()
        artifactTextTokens[tokenKey] = token
        store.clearArtifactTextError(source, cid, rel)
        viewModelScope.launch {
            try {
                // Preview budget (A14): refused early past the cap, and the
                // text decode runs off the main thread.
                val (bytes, _) = api.fetchArtifact(source, cid, rel, thumb = 0, maxBytes = api.maxArtifactTextBytes)
                val decoded = withContext(Dispatchers.Default) { bytes.decodeToString() }
                if (artifactTextTokens[tokenKey] == token) {
                    store.setArtifactText(source, cid, rel, decoded)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (artifactTextTokens[tokenKey] == token) {
                    store.setArtifactTextError(source, cid, rel, e.message ?: "读取产物失败")
                }
                showToast(e.message ?: "读取产物失败")
            }
        }
    }

    fun shareArtifact(source: Source, cid: String, rel: String, name: String) {
        viewModelScope.launch {
            var tempFile: File? = null
            try {
                val safeName = name.substringAfterLast('/').ifBlank { "artifact" }
                    .replace(Regex("[\\\\/:*?\"<>|]"), "_")
                val dir = File(appContext.cacheDir, "shared").apply { mkdirs() }
                // Bounded stream into a unique temp file (A14); only a
                // complete download is promoted to the shareable name.
                tempFile = File(dir, ".$safeName.tmp-${java.util.UUID.randomUUID()}")
                val written = api.fetchArtifactToFile(source, cid, rel, thumb = 0, target = tempFile)
                val file = File(dir, safeName)
                withContext(Dispatchers.IO) {
                    if (file.exists()) file.delete()
                    check(tempFile!!.renameTo(file)) { "保存分享文件失败" }
                    check(file.length() == written) { "分享文件不完整" }
                }
                tempFile = null
                val uri = FileProvider.getUriForFile(
                    appContext, "${appContext.packageName}.fileprovider", file
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = mimeFromName(safeName)
                    putExtra(Intent.EXTRA_STREAM, uri)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                appContext.startActivity(
                    Intent.createChooser(intent, "分享").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                tempFile?.let { runCatching { it.delete() } }
                showToast(e.message ?: "分享失败")
            }
        }
    }

    private fun mimeFromName(name: String): String {
        val lower = name.lowercase()
        return when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".pdf") -> "application/pdf"
            lower.endsWith(".md") -> "text/markdown"
            lower.endsWith(".html") -> "text/html"
            else -> "application/octet-stream"
        }
    }

    // -- Attachments / avatar ------------------------------------------------------

    // v1.5.0: the store's Attachment carries id/name/uri only, so the kind,
    // MIME and byte count live here, keyed by the bridge attachment id, for
    // the composer's file pills. Uploads still in flight are their own list.
    private val _attachmentInfo = MutableStateFlow<Map<String, AttachmentInfo>>(emptyMap())
    val attachmentInfo: StateFlow<Map<String, AttachmentInfo>> = _attachmentInfo.asStateFlow()

    private val _attachmentUploads = MutableStateFlow<List<AttachmentUpload>>(emptyList())
    val attachmentUploads: StateFlow<List<AttachmentUpload>> = _attachmentUploads.asStateFlow()

    /** Guards the check-and-reserve that keeps rapid picks under the cap. */
    private val attachmentUploadsLock = Any()

    private fun removeAttachmentUpload(key: String) {
        synchronized(attachmentUploadsLock) {
            _attachmentUploads.value = _attachmentUploads.value.filterNot { it.key == key }
        }
    }

    /** Uploads still in flight for one conversation. */
    fun attachmentUploadsFor(source: Source, cid: String): List<AttachmentUpload> {
        val compound = convKey(source.wire, cid)
        return _attachmentUploads.value.filter { it.conv == compound }
    }

    /** Staged + uploading attachments: what the nine-per-message cap counts. */
    private fun stagedAttachmentCount(source: Source, cid: String): Int =
        store.conversation(source, cid).attachments.size + attachmentUploadsFor(source, cid).size

    /** Gallery multi-select: every picked picture uploads on its own. */
    fun uploadAttachments(source: Source, cid: String, uris: List<Uri>) {
        // Slots are reserved synchronously (here for the batch size, and in
        // uploadAttachment per item, before any byte is read): a burst of
        // picks must not race past the cap.
        val room = remainingAttachmentSlots(stagedAttachmentCount(source, cid))
        if (uris.size > room) {
            showToast("单条消息最多 ${AttachmentRules.MAX_PER_MESSAGE} 个附件，已取前 ${room} 个")
        }
        for (uri in uris.take(room.coerceAtLeast(0))) uploadAttachment(source, cid, uri)
    }

    /**
     * Uploads one picked picture or document and stages it on the next send.
     * [hintName] is the photo the camera app wrote to our own cache — a
     * FileProvider URI has no DISPLAY_NAME to query.
     *
     * [previewUri] overrides what the staged chip previews (a share hands us
     * a private copy to upload but the original uri is the useful thumbnail),
     * and [tempFile] is a copy this call owns: its bytes are read into memory
     * before the upload starts, so the file is deleted as soon as the upload
     * has run, on success, failure and cancel alike.
     */
    fun uploadAttachment(
        source: Source,
        cid: String,
        uri: Uri,
        hintName: String? = null,
        previewUri: String? = null,
        tempFile: File? = null
    ) {
        val pendingKey = java.util.UUID.randomUUID().toString()
        val compound = convKey(source.wire, cid)
        // Reserve the slot SYNCHRONOUSLY, before any byte is read: the old
        // code only joined _attachmentUploads after the read finished, so a
        // burst of picks each saw the same count and walked past the
        // nine-per-message cap. The placeholder carries the best name known
        // right now; the resolved name replaces it in place below.
        val placeholderName = sanitizeAttachmentName(
            hintName?.takeIf { it.isNotBlank() }
                ?: uri.lastPathSegment?.takeIf { it.isNotBlank() }
                ?: "file"
        ).ifEmpty { "file" }
        val reserved = synchronized(attachmentUploadsLock) {
            if (!canAddAttachments(stagedAttachmentCount(source, cid), 1)) {
                false
            } else {
                _attachmentUploads.value = _attachmentUploads.value + AttachmentUpload(
                    key = pendingKey, conv = compound, name = placeholderName,
                    kind = attachmentKindOf(placeholderName), bytes = 0L
                )
                true
            }
        }
        if (!reserved) {
            showToast("单条消息最多 ${AttachmentRules.MAX_PER_MESSAGE} 个附件")
            tempFile?.let { runCatching { it.delete() } }
            return
        }
        viewModelScope.launch {
            try {
                val displayName = withContext(Dispatchers.IO) {
                    // A provider with no (or extensionless) DISPLAY_NAME must
                    // not condemn a normal picture/document: borrow the
                    // extension from the resolver's own type for this uri,
                    // exactly like the share intake does.
                    val hint = hintName?.takeIf { it.isNotBlank() }
                        ?: displayNameOf(uri).orEmpty()
                    val resolverMime = runCatching {
                        appContext.contentResolver.getType(uri)
                    }.getOrNull().orEmpty()
                    resolveShareName(hint, uri.toString(), resolverMime)
                }
                if (displayName.isEmpty() || !isSupportedAttachmentName(displayName)) {
                    showToast("不支持的文件类型：${displayName.ifEmpty { "未知文件" }}")
                    return@launch
                }
                val bytes = withContext(Dispatchers.IO) {
                    val input = appContext.contentResolver.openInputStream(uri)
                        ?: throw IllegalStateException("打不开这个文件")
                    // Bounded (A14): the bridge uploads cap is 15 MiB; a
                    // lying stream aborts at the cap instead of OOMing.
                    input.use { readLimited(it, AttachmentRules.MAX_BYTES, "文件") }
                }
                synchronized(attachmentUploadsLock) {
                    _attachmentUploads.value = _attachmentUploads.value.map { row ->
                        if (row.key == pendingKey) {
                            row.copy(
                                name = displayName,
                                kind = attachmentKindOf(displayName),
                                bytes = bytes.size.toLong()
                            )
                        } else {
                            row
                        }
                    }
                }
                val uploaded = api.upload(source, cid, displayName, bytes)
                val name = uploaded.name.ifBlank { displayName }
                val kind = attachmentKindOf(name, uploaded.kind)
                store.addAttachment(
                    source, cid, uploaded.attachmentId, name,
                    previewUri ?: uri.toString()
                )
                _attachmentInfo.value = _attachmentInfo.value + mapOf(
                    uploaded.attachmentId to AttachmentInfo(
                        id = uploaded.attachmentId,
                        name = name,
                        kind = kind,
                        mime = uploaded.mime.ifBlank { attachmentMimeFor(name) },
                        bytes = if (uploaded.bytes > 0) uploaded.bytes else bytes.size.toLong()
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                showToast(e.message ?: "上传失败")
            } finally {
                // Success moved the row into the store's attachments; every
                // other ending simply drops the reservation.
                removeAttachmentUpload(pendingKey)
                // The bytes live in memory by now: the share copy is done
                // with, however this upload ended.
                tempFile?.let { runCatching { it.delete() } }
            }
        }
    }

    /** Clears every staged attachment (the composer's 清空 button). */
    fun clearAttachments(source: Source, cid: String) {
        val ids = store.conversation(source, cid).attachments.map { it.id }.toSet()
        store.clearAttachments(source, cid)
        if (ids.isNotEmpty()) _attachmentInfo.value = _attachmentInfo.value - ids
    }

    /** Removes one staged attachment (files and pictures alike). */
    fun removeAttachment(source: Source, cid: String, id: String) {
        val conv = store.conversation(source, cid)
        if (conv.attachments.none { it.id == id }) return
        store.setAttachments(source, cid, conv.attachments.filterNot { it.id == id })
        if (id.isNotEmpty()) _attachmentInfo.value = _attachmentInfo.value - id
    }

    /** The picker's DISPLAY_NAME, or null when the provider does not offer one. */
    private fun displayNameOf(uri: Uri): String? = runCatching {
        appContext.contentResolver.query(
            uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null
        )?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0)?.takeIf { it.isNotBlank() } else null
        }
    }.getOrNull()

    /**
     * The attachment kind to render for one staged item: the upload record's
     * kind when we have it, else the name's extension.
     */
    fun stagedAttachmentKind(attachment: Attachment): AttachmentKind {
        val info = _attachmentInfo.value[attachment.id]
        return info?.kind ?: attachmentKindOf(attachment.name)
    }

    // -- System share intake (v1.5.0) ----------------------------------------

    private val _pendingShare = MutableStateFlow<PendingShare?>(null)

    /** The share waiting for a target choice; null while the sheet is closed. */
    val pendingShare: StateFlow<PendingShare?> = _pendingShare.asStateFlow()

    /**
     * Entry point for ACTION_SEND / ACTION_SEND_MULTIPLE.
     *
     * The streams are copied into our own cache at once — the read grant a
     * sharing app hands us dies with the activity switch — and nothing is
     * written into any conversation until the user picks a target in the
     * sheet. An unpaired phone gets the pairing page instead of a dead end.
     */
    fun beginShare(request: ShareRequest) {
        when (shareGate(signer.ready(), request)) {
            ShareGate.Ignore -> return
            ShareGate.NeedsPairing -> {
                showToast("请先配对宿主机后再分享")
                resetToRoot()
                return
            }
            ShareGate.ShowTargets -> Unit
        }
        // A second share arriving while the sheet is open replaces the first
        // one: its copies are litter now and go right away.
        val previous = _pendingShare.value
        _pendingShare.value = null
        if (previous != null) {
            viewModelScope.launch(Dispatchers.IO) { deleteShareFiles(previous.files) }
        }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) { ShareIntakeIo.intake(appContext, request) }
            if (result.truncated > 0) {
                showToast("单次最多 ${AttachmentRules.MAX_PER_MESSAGE} 个附件，已取前 ${AttachmentRules.MAX_PER_MESSAGE} 个")
            }
            if (result.rejected.isNotEmpty()) showToast(result.rejected.first())
            if (result.text.isBlank() && result.files.isEmpty()) {
                if (result.rejected.isEmpty()) showToast("没有可分享的内容")
                return@launch
            }
            _pendingShare.value = PendingShare(text = result.text, files = result.files)
        }
    }

    /** The sheet was dismissed: its cache copies go with it, nothing was staged. */
    fun cancelShare() {
        val pending = _pendingShare.value ?: return
        _pendingShare.value = null
        viewModelScope.launch(Dispatchers.IO) { deleteShareFiles(pending.files) }
    }

    /**
     * The sheet's rows: the chat on screen, the standing home conversation,
     * "new conversation", then the most recently active ones.
     */
    fun shareTargetList(): List<ShareTarget> {
        val state = store.current()
        val refs = shareSessionRefs(state.sessions)
        val current = showingChat()?.let { key ->
            refs.firstOrNull { it.cid == key.cid } ?: ShareSessionRef(
                source = key.source.wire,
                cid = key.cid,
                title = sessionTitleFor(key.source, key.cid)
            )
        }
        val prefs = _prefs.value
        val home = resolveHomeLaunch(
            mode = prefs.homeLaunchMode,
            homeSource = prefs.homeSessionSource,
            homeCid = prefs.homeSessionCid,
            lastSource = prefs.lastSource,
            lastCid = prefs.lastCid,
            sessions = state.sessions
        )
        val homeRef = home.source
            ?.takeIf { home.cid.isNotEmpty() }
            ?.let { src ->
                refs.firstOrNull { it.cid == home.cid } ?: ShareSessionRef(
                    source = src.wire,
                    cid = home.cid,
                    title = sessionTitleFor(src, home.cid)
                )
            }
        return shareTargets(refs, current = current, home = homeRef)
    }

    /**
     * Puts the share where the user pointed it: text appended to the draft
     * (never over it) and every file into the ordinary upload queue. Nothing
     * is sent — the user still writes the message and taps send.
     */
    fun acceptShare(target: ShareTarget) {
        val pending = _pendingShare.value ?: return
        _pendingShare.value = null
        viewModelScope.launch {
            var handedOver = 0
            try {
                val source = Source.fromWire(target.source) ?: store.current().source
                val cid = if (target.kind == ShareTargetKind.NewChat) {
                    val created = api.createSession(
                        CreateSessionRequest(source = source.wire, cwd = "", model = "")
                    )
                    if (created.cid.isEmpty()) throw IllegalStateException("宿主机没有返回会话 id")
                    store.upsertSession(
                        source,
                        SessionSummary(
                            cid = created.cid,
                            source = source.wire,
                            updatedMs = System.currentTimeMillis()
                        )
                    )
                    refreshSessionsAsync(source)
                    created.cid
                } else {
                    target.cid
                }
                if (cid.isEmpty()) throw IllegalStateException("没有选中对话")
                if (pending.text.isNotBlank()) {
                    seedDraft(source, cid)
                    setDraft(source, cid, appendSharedText(draftText(source, cid), pending.text))
                }
                val here = showingChat()
                if (here == null || here.cid != cid || here.source != source) openChat(source, cid)
                val room = remainingAttachmentSlots(stagedAttachmentCount(source, cid))
                val taking = pending.files.take(room)
                if (pending.files.size > taking.size) {
                    showToast("单条消息最多 ${AttachmentRules.MAX_PER_MESSAGE} 个附件，已取前 ${taking.size} 个")
                    deleteShareFiles(pending.files.drop(taking.size))
                }
                for (file in taking) {
                    handedOver++
                    uploadAttachment(
                        source, cid,
                        Uri.fromFile(File(file.path)),
                        file.name,
                        previewUri = file.source,
                        tempFile = File(file.path)
                    )
                }
            } catch (e: CancellationException) {
                deleteShareFiles(pending.files.drop(handedOver))
                throw e
            } catch (e: Exception) {
                deleteShareFiles(pending.files.drop(handedOver))
                showToast(e.message ?: "分享内容没能放进草稿")
            }
        }
    }

    /**
     * Picks and persists the home picture (`companion_avatar.<stamp>.<ext>`)
     * inside [viewModelScope] so leaving Settings/Drawer mid-copy never
     * cancels the save or leaves stale files behind. Each successful pick
     * gets a unique versioned path so same-extension replacements always
     * emit a fresh [AppPrefs] and reload immediately.
     */
    fun pickAvatar(uri: Uri) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            homeAvatarMutex.withLock {
                try {
                    val path = saveCompanionAvatar(appContext, uri)
                    if (path == null) {
                        showToast("这张图读不出来或太大，换一张试试")
                        return@withLock
                    }
                    updatePrefs { it.copy(avatarPath = path) }
                    withContext(Dispatchers.IO) {
                        clearCompanionAvatarFiles(appContext, keep = File(path).name)
                        runCatching { File(appContext.filesDir, "avatar.img").takeIf { it.exists() }?.delete() }
                    }
                    invalidateImageMemoryCache()
                    showToast("头像已更新")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showToast(e.message ?: "头像读取失败")
                }
            }
        }
    }

    /**
     * Drops Coil's in-memory image cache after an avatar file change so
     * memory pressure from retired bitmaps clears promptly.
     */
    fun invalidateImageMemoryCache() {
        try {
            imageLoader.memoryCache?.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // Cache housekeeping must never break the save that preceded it.
        }
    }

    /** Clears the home picture and its private files without touching chat_avatar.*. */
    fun clearAvatar() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            homeAvatarMutex.withLock {
                updatePrefs { it.copy(avatarPath = "") }
                withContext(Dispatchers.IO) {
                    clearCompanionAvatarFiles(appContext)
                    runCatching { File(appContext.filesDir, "avatar.img").takeIf { it.exists() }?.delete() }
                }
            }
        }
    }

    /**
     * Picks and persists the chat-row avatar (`chat_avatar.<stamp>.<ext>`)
     * inside [viewModelScope], fully isolated from the home picture's slot.
     */
    fun pickChatAvatar(uri: Uri) {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            chatAvatarMutex.withLock {
                try {
                    val path = saveChatAvatar(appContext, uri)
                    if (path == null) {
                        showToast("这张图读不出来或太大，换一张试试")
                        return@withLock
                    }
                    setChatAvatar(path)
                    withContext(Dispatchers.IO) {
                        clearChatAvatarFiles(appContext, keep = File(path).name)
                    }
                    invalidateImageMemoryCache()
                    showToast("对话头像已更新")
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    showToast(e.message ?: "对话头像读取失败")
                }
            }
        }
    }

    /**
     * The chat-row avatar's own slot, symmetric with [clearAvatar] but
     * fully independent: its file lives under `chat_avatar.*` (see
     * saveChatAvatar in CompanionAvatarView.kt), so setting or clearing
     * it here never touches the home picture's pref or file. Clearing
     * the pref makes the chat rows follow the home picture again.
     */
    fun setChatAvatar(path: String) {
        updatePrefs { it.copy(chatAvatarPath = path) }
    }

    fun clearChatAvatar() {
        viewModelScope.launch(start = CoroutineStart.UNDISPATCHED) {
            chatAvatarMutex.withLock {
                updatePrefs { it.copy(chatAvatarPath = "") }
                withContext(Dispatchers.IO) {
                    clearChatAvatarFiles(appContext)
                }
            }
        }
    }

    // -- Cache -----------------------------------------------------------------------

    fun refreshCacheBytes() {
        viewModelScope.launch {
            val sqlite = runCatching { localCache.sizeBytes() }.getOrDefault(0L)
            val coil = runCatching { imageLoader.diskCache?.size?.toLong() ?: 0L }.getOrDefault(0L)
            _flags.value = _flags.value.copy(cacheBytes = sqlite + coil)
        }
    }

    fun clearLocalCache() {
        viewModelScope.launch {
            val dbResult = localCache.clear()
            val memOk = clearImageCache { imageLoader.memoryCache?.clear() }
            val diskOk = clearImageCache { imageLoader.diskCache?.clear() }
            if (dbResult == CacheClearResult.Failure) {
                // The durable cache survived: runtime state stays
                // exactly as it was, and the toast says it failed
                // (audit A11) — never a fake unpair, never fake success.
                refreshCacheBytes()
                showToast(cacheClearMessage(dbResult, memOk, diskOk))
                return@launch
            }
            // Selective history reset (audit A04): connection, drafts,
            // queued/needsConfirm sends, pending cards and running turns
            // survive; pull fresh rows for what was cleared.
            store.clearCachedHistory()
            if (signer.ready()) {
                val showing = showingChat()
                if (showing != null) {
                    fetchHistoryTail(showing.source, showing.cid)
                }
                refreshSessions(store.current().source)
            }
            refreshCacheBytes()
            showToast(cacheClearMessage(dbResult, memOk, diskOk))
        }
    }

    /** One image-cache clear with honest reporting: cancellation always propagates (audit A11). */
    private inline fun clearImageCache(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        false
    }

    // -- Keep-alive ---------------------------------------------------------------------

    fun applyKeepAlive() {
        val shouldRun = _prefs.value.keepAlive && signer.ready()
        if (shouldRun) {
            try {
                ContextCompat.startForegroundService(
                    appContext,
                    Intent(appContext, KeepAliveService::class.java)
                )
            } catch (e: Exception) {
                // Quota exhausted / background-start restriction (A09):
                // degrade to the honest "未生效" state, never crash and
                // never loop-retry from here (foreground resume retries).
                com.example.agyandroid.compose.KeepAliveService.reportStartRefused()
            }
        } else {
            stopKeepAlive()
        }
    }

    fun setKeepAlive(on: Boolean) {
        updatePrefs { it.copy(keepAlive = on) }
        applyKeepAlive()
    }

    private fun stopKeepAlive() {
        runCatching { appContext.stopService(Intent(appContext, KeepAliveService::class.java)) }
    }

    // -- Notifications ---------------------------------------------------------------------

    private fun createNotificationChannel() {
        val manager = appContext.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            NOTIF_CHANNEL, "回复与审批", NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "待审批与回复完成时的提醒"
            enableVibration(true)
        }
        manager.createNotificationChannel(channel)
    }

    private fun isForeground(): Boolean = appForeground

    /** Stamps this conversation read at now (history_sync while watching). */
    private fun markReadNow(source: Source, cid: String) {
        updatePrefs { it.withReadMarked(source.wire, cid, System.currentTimeMillis()) }
    }

    /**
     * Phase 8 history_sync: pre-parse the increment's Markdown off the main
     * thread first, then merge, persist, pull any truncated remainder, and
     * sort out the read stamp / notification. Nothing here shows loading or
     * moves the reader.
     */
    private fun onHistorySyncFrame(connGen: Long, frame: ServerFrame) {
        if (!signer.ready()) return
        if (connGen != ws.connectionGeneration()) return
        val source = Source.fromWire(frame.source) ?: return
        if (frame.cid.isEmpty()) return
        val showing = showingChat()
        val key = ConvKey(source, frame.cid)
        val identityAtFrame = identityGuard.capture()
        val writeFence = localCache.captureWriteFence()
        viewModelScope.launch {
            // Freeze the verified boundary BEFORE applying the frame
            // (A03): the frame may carry a truncated tail whose rows
            // must not move the cursor over the gap they skip.
            val cursorAtFrame = localCache.syncCursor(source, frame.cid)
            val boundaryAtFrame = cursorAtFrame
                ?: store.conversation(source, frame.cid).messages.maxOfOrNull { it.seq } ?: 0L
            // Phase 11: decide numbering/baseline compatibility BEFORE touching
            // the in-memory store or SQLite cache. A stale_baseline or
            // renumbered frame must never be merged into rows from the old
            // timeline — even when the rebuild backoff gate defers replacement.
            val storedTimelineVersion = localCache.timelineVersion(source, frame.cid)
            val rebuildAllowed = synchronized(identityLock) { timelineRebuilds.allows(key) }
            val incompatible = historySyncIncompatibleWithCache(
                totalSeq = frame.totalSeq,
                boundary = boundaryAtFrame,
                incomingTimelineVersion = frame.timelineVersion,
                storedTimelineVersion = storedTimelineVersion,
                staleBaseline = frame.staleBaseline
            )
            val plan = planHistorySync(
                totalSeq = frame.totalSeq,
                minSeq = frame.messages.minOfOrNull { it.seq },
                maxSeq = frame.messages.maxOfOrNull { it.seq },
                truncated = frame.truncated,
                boundary = boundaryAtFrame,
                incomingTimelineVersion = frame.timelineVersion,
                storedTimelineVersion = storedTimelineVersion,
                rebuildAllowed = rebuildAllowed,
                staleBaseline = frame.staleBaseline
            )
            if (incompatible) {
                if (!identityGuard.isCurrent(identityAtFrame)) return@launch
                if (connGen != ws.connectionGeneration()) return@launch
                if (plan == HistorySyncAction.QuietRebuild) {
                    runCatching { startTimelineRebuild(source, frame.cid) }
                }
                return@launch
            }
            withContext(Dispatchers.Default) {
                for (msg in frame.messages) {
                    if (msg.role == Role.Assistant && msg.text.isNotEmpty()) {
                        warmMarkdownCache(msg.id, msg.text)
                    }
                }
            }
            if (!identityGuard.isCurrent(identityAtFrame)) return@launch
            if (connGen != ws.connectionGeneration()) return@launch
            val applied = synchronized(identityLock) {
                if (identityGuard.isCurrent(identityAtFrame) && connGen == ws.connectionGeneration()) {
                    store.applyFrame(frame)
                    true
                } else {
                    false
                }
            }
            if (!applied) return@launch
            if (frame.messages.isNotEmpty()) {
                localCache.saveMessages(
                    source, frame.cid, frame.messages,
                    ownerAtCall = writeFence.first, epochAtCall = writeFence.second
                )
            }
            val foregroundHere = isForeground() && showing == key
            if (foregroundHere) {
                markReadNow(source, frame.cid)
            }
            when (plan) {
                // The host renumbered the timeline: one silent replacement,
                // never a merge of the two numberings.
                HistorySyncAction.QuietRebuild ->
                    runCatching { startTimelineRebuild(source, frame.cid) }
                // The frame carried (at most) the tail, or skipped past our
                // boundary: fill the whole interval from the frozen
                // boundary. The cursor only advances if that verifies.
                HistorySyncAction.FillIncremental ->
                    runCatching { fillIncremental(source, frame.cid, pinnedBoundary = boundaryAtFrame) }
                // Untruncated frame tiling from the boundary to its own
                // total: messages + cursor commit atomically (A03), so the
                // cursor never passes durable data.
                HistorySyncAction.CommitCursor -> if (identityGuard.isCurrent(identityAtFrame)) {
                    localCache.saveMessagesAndCursor(
                        source, frame.cid, frame.messages, frame.totalSeq,
                        ownerAtCall = writeFence.first, epochAtCall = writeFence.second,
                        expectedCursor = LocalCache.CursorExpectation(cursorAtFrame),
                        // A frame only reaches this branch on the same
                        // numbering the cache holds, so recording it (when
                        // the host names one) is safe — and it is how a
                        // brand-new conversation gets stamped.
                        timelineVersion = frame.timelineVersion.takeIf { it > 0 }
                    )
                }
                HistorySyncAction.Nothing -> Unit
            }
            // Phase 11: only genuinely new content alerts. An in-place update
            // of a row we already hold (a tool finishing, a reply's text
            // settling) is not a new reply, and paging the user for it would
            // be a false "you have something new".
            val newAssistantContent = frame.messages.any { msg ->
                msg.role == Role.Assistant && (msg.seq == 0L || msg.seq > boundaryAtFrame)
            }
            if (!foregroundHere && _prefs.value.notifyReplies && newAssistantContent) {
                val title = sessionTitleFor(source, frame.cid)
                notifyPending(key, "回复完成", title.ifEmpty { "这次回复已经完成" })
            }
        }
    }

    /** A frame landed: fold it in, then notify when it needs the user. */
    private fun onServerFrame(connGen: Long, frame: ServerFrame) = synchronized(identityLock) {
        applyServerFrame(connGen, frame)
    }

    private fun applyServerFrame(connGen: Long, frame: ServerFrame) {
        if (!signer.ready()) return
        // Stale-connection fence (A16 round 3): a frame received under a
        // previous connection generation (flushed by the dying socket
        // during an identity switch) is dropped, never applied.
        if (connGen != ws.connectionGeneration()) return
        val writeFence = localCache.captureWriteFence()
        if (frame.type == SERVER_HISTORY_SYNC) {
            onHistorySyncFrame(connGen, frame)
            return
        }
        val source = Source.fromWire(frame.source)
        val showing = showingChat()
        // (A dirty nudge pulls the real rows below, known or not.)
        var busyPending: PendingSend? = null
        var busyEchoWasLocal = false
        // A queue entry about to be retired by a cleared/result frame,
        // captured before applyFrame removes it: confirmed-withdraw
        // handling (draft restore / force replacement) acts on this
        // snapshot's intent exactly once — whichever of the result frame
        // or the cleared broadcast arrives first.
        var droppedQueueItem: QueuedSend? = null
        // Version-gap detection inputs (review fix 3 follow-up): the
        // conv's queue version/epoch before this frame applied.
        var queuePreVersion = -1L
        var queuePreEpoch = ""
        if (source != null && frame.cid.isNotEmpty()) {
            val key = ConvKey(source, frame.cid)
            when (frame.type) {
                SERVER_PROMPT_ACK -> {
                    // Host accepted this exact send (A06): QUEUED -> ACCEPTED.
                    // The snapshot stays until the echo is replaced by its
                    // history copy or explicitly rejected.
                    val pending = pendingSends[key]?.get(frame.clientMessageId)
                    if (pending != null && !pending.accepted) {
                        pending.accepted = true
                        persistPendingSends()
                    }
                    store.confirmEcho(source, frame.cid, frame.clientMessageId)
                    // Review C: the host demonstrably heard this turn, so a
                    // transient connection error from an earlier attempt is
                    // no longer true. Business messages stay untouched.
                    clearTransientConvErr(source, frame.cid)
                    return
                }
                SERVER_ERROR -> {
                    if (frame.clientMessageId.isNotEmpty() &&
                        pendingSends[key]?.containsKey(frame.clientMessageId) == true
                    ) {
                        rollbackPendingSend(key, frame.clientMessageId)
                        store.setConvErr(source, frame.cid, frame.error)
                        return
                    }
                }
                SERVER_EXTERNAL_BUSY -> {
                    // Snapshot the pending send BEFORE applyFrame rolls
                    // its echo back, so the restore below can be gated on
                    // the echo having been local and the draft untouched.
                    busyPending = frame.clientMessageId.takeIf { it.isNotEmpty() }
                        ?.let { pendingSends[key]?.remove(it) }
                    if (busyPending != null) persistPendingSends()
                    busyEchoWasLocal = frame.clientMessageId.isNotEmpty() &&
                        store.conversation(source, frame.cid).messages.any {
                            it.id == "local:${frame.clientMessageId}"
                        }
                }
                SERVER_DESKTOP_BUSY_QUEUED -> {
                    // 2A: the message is held, not rejected. Its pending
                    // snapshot is retired (the queue entry owns the text
                    // now), so a later reconcile cannot park a duplicate.
                    if (frame.clientMessageId.isNotEmpty()) {
                        val dropped = pendingSends[key]?.remove(frame.clientMessageId)
                        if (dropped != null) {
                            if (pendingSends[key]?.isEmpty() == true) pendingSends.remove(key)
                            persistPendingSends()
                        }
                    }
                    // Version-gap detection (review fix 3 follow-up): the
                    // pre-frame queue version/epoch must be captured in the
                    // SAME branch that does the cleanup. Two duplicate
                    // `when` arms used to exist here and the second was
                    // unreachable, so this capture never ran.
                    val convBefore = store.conversation(source, frame.cid)
                    queuePreVersion = convBefore.queueVersion
                    queuePreEpoch = convBefore.queueEpoch
                }
                SERVER_DESKTOP_QUEUE_CLEARED, SERVER_QUEUE_CANCEL_RESULT -> {
                    // Snapshot the entry BEFORE applyFrame retires (or
                    // demotes) it: timeout/canceled confirmations act on
                    // its intent below.
                    droppedQueueItem = store.queuedSendOf(source, frame.cid, frame.queueId)
                    val convBefore = store.conversation(source, frame.cid)
                    queuePreVersion = convBefore.queueVersion
                    queuePreEpoch = convBefore.queueEpoch
                }
            }
        }
        // Serialized against identity rotation (A16 round 3): either this
        // frame applies fully before a wipe's reset, or it is dropped.
        val applied = synchronized(identityLock) {
            if (signer.ready()) {
                store.applyFrame(frame)
                true
            } else {
                false
            }
        }
        if (!applied) return
        if (source == null || frame.cid.isEmpty()) return
        val key = ConvKey(source, frame.cid)
        // No pending pruning here (A06 round 4): an echo missing from the
        // local list is not proof of delivery — only a valid snapshot
        // reconcile (Complete) retires a pending record.
        val foregroundHere = isForeground() && showing == key
        when (frame.type) {
            SERVER_PERMISSION_REQUEST -> {
                val permission = frame.permission ?: return
                // No activity snapshot yet (v1.4.1): pull one so the home
                // badges/title can count this card right away.
                if (store.current().activity == null) {
                    viewModelScope.launch { runCatching { refreshActivity() } }
                }
                if (!foregroundHere) {
                    notifyPending(
                        key, "待审批 · ${permission.toolName.ifEmpty { "工具" }}",
                        permission.title.ifEmpty { permission.command }.take(90),
                        permission
                    )
                }
            }
            SERVER_QUESTION -> {
                val question = frame.question ?: return
                if (store.current().activity == null) {
                    viewModelScope.launch { runCatching { refreshActivity() } }
                }
                if (!foregroundHere) {
                    notifyPending(
                        key, "待回答",
                        question.question.take(90)
                    )
                }
            }
            SERVER_PERMISSION_RESOLVED -> {
                viewModelScope.launch {
                    runCatching { refreshActivity() }
                    // v1.5.0 F6: a card answered in the shade (or on the
                    // desktop) must not leave its notification offering
                    // buttons for a card that is gone.
                    if (!hasPendingCard(key)) dismissNotification(key)
                }
            }
            SERVER_QUESTION_RESOLVED, SERVER_TURN_DONE -> {
                viewModelScope.launch { runCatching { refreshActivity() } }
            }
            SERVER_SESSIONS_DIRTY -> {
                // Refresh the authoritative list for known rows too (A17):
                // the dirty frame no longer fabricates an assistant stamp,
                // so the real one arrives only via the sessions endpoint.
                // Unknown rows (created on the desktop) need it as well.
                if (dirtyGate.shouldRun(source.wire, System.currentTimeMillis())) {
                    refreshSessionsAsync(source)
                }
                if (foregroundHere) {
                    markReadNow(source, frame.cid)
                }
            }
            SERVER_EXTERNAL_BUSY -> {
                // The store already rolled the optimistic send back; restore the
                // draft and attachments on the main dispatcher to stay serialized
                // with submit() and onDraftChanged(). Restore only from the
                // rejected send's own snapshot, only when its echo was still
                // local, and never over a draft typed since (A06).
                viewModelScope.launch {
                    if (busyEchoWasLocal && busyPending != null) {
                        if (draftText(source, frame.cid).isBlank()) {
                            onDraftChanged(source, frame.cid, busyPending.text)
                        }
                        if (store.conversation(source, frame.cid).attachments.isEmpty()) {
                            store.setAttachments(source, frame.cid, busyPending.attachments)
                        }
                    } else {
                        if (frame.text.isNotEmpty() && draftText(source, frame.cid).isBlank()) {
                            onDraftChanged(source, frame.cid, frame.text)
                        }
                        busyStash[key]?.let { store.setAttachments(source, frame.cid, it) }
                    }
                }
            }
            SERVER_DESKTOP_QUEUE_CLEARED -> {
                val item = droppedQueueItem
                when (frame.reason) {
                    "timeout" -> recoverQueueTimeout(source, frame, item)
                    "canceled" -> {
                        // Older bridges confirm a withdraw only with this
                        // broadcast; new ones also send queue_cancel_result.
                        // Whichever lands first owns the intent (the pre-
                        // frame snapshot exists only for that first one).
                        if (item != null && item.withdrawing) {
                            if (item.forceAfterCancel) {
                                submitForceReplacement(source, frame.cid, item)
                            } else {
                                restoreQueuedToComposer(source, frame.cid, item)
                            }
                        }
                    }
                    "dispatched" -> {
                        if (item != null && item.withdrawing) {
                            store.setConvErr(
                                source, frame.cid,
                                "这条消息已开始投递，无法撤回"
                            )
                        }
                    }
                    "dispatch_failed" -> {
                        // The claimed turn never went out. Prefer the
                        // pre-frame card snapshot (reconnected phone); a
                        // phone that stayed connected already retired its
                        // card at claim time, so fall back to the words
                        // the completion frame itself carries.
                        val failed = item ?: QueuedSend(
                            queueId = frame.queueId,
                            clientMessageId = frame.clientMessageId,
                            text = frame.text,
                            images = frame.images
                        )
                        if (failed.text.isNotBlank() || failed.images.isNotEmpty()) {
                            restoreQueuedToComposer(source, frame.cid, failed)
                            store.setConvErr(source, frame.cid, "这条消息发送失败，已放回输入框")
                        }
                    }
                }
            }
            SERVER_QUEUE_CANCEL_RESULT -> {
                // The targeted verdict for our withdraw request. The store
                // already retired/demoted the card; act on the intent
                // captured before applyFrame (exactly once — a following
                // canceled broadcast finds no snapshot item anymore).
                val item = droppedQueueItem
                when (frame.reason) {
                    "canceled" -> {
                        if (item != null && item.withdrawing) {
                            if (item.forceAfterCancel) {
                                submitForceReplacement(source, frame.cid, item)
                            } else {
                                restoreQueuedToComposer(source, frame.cid, item)
                            }
                        }
                    }
                    "already_started" -> {
                        if (item != null && item.withdrawing) {
                            store.setConvErr(
                                source, frame.cid,
                                "这条消息已开始投递，无法撤回"
                            )
                        }
                    }
                    "not_found" -> {
                        if (item != null) {
                            store.setConvErr(
                                source, frame.cid,
                                "服务端已找不到这条排队消息，请在卡片上确认如何处理"
                            )
                        }
                    }
                    "timeout" -> recoverQueueTimeout(source, frame, item)
                    else -> Unit
                }
            }
            SERVER_QUEUE_SNAPSHOT -> {
                // Review fix 3 retry: items still marked withdrawing after
                // a (re)subscribe get their cancel re-sent once — the
                // first attempt may have died with the old socket, and
                // the bridge answers idempotently (tombstone verdict).
                // The snapshot itself already aligned the card set.
                store.conversation(source, frame.cid).queuedSends
                    .filter { it.withdrawing && !it.dispatching }
                    .forEach { pending ->
                        if (!trySendCancelQueued(source, frame.cid, pending.queueId, pending.clientMessageId)) {
                            store.clearQueuedWithdrawing(source, frame.cid, pending.queueId)
                            store.setConvErr(
                                source, frame.cid,
                                "撤回请求发送失败，排队消息还在，可重试"
                            )
                        }
                    }
            }
            SERVER_TURN_DONE -> {
                bumpTurnEpoch(key)
                // A turn ending retires nothing by itself (A06 round 4):
                // pendings retire only via a valid snapshot reconcile.
                // A steer queued behind this turn keeps snapshot+echo.
                if (!foregroundHere && _prefs.value.notifyReplies) {
                    val title = store.conversation(source, frame.cid).title
                        .ifEmpty { sessionTitleFor(source, frame.cid) }
                    notifyPending(key, "回复完成", title.ifEmpty { "这次回复已经完成" })
                }
                // Persist the finished tail so a cold start replays it offline.
                val finished = store.conversation(source, frame.cid).messages
                    .filter { it.seq > 0 }
                    .takeLast(20)
                if (finished.isNotEmpty()) {
                    localCache.saveMessages(
                        source, frame.cid, finished,
                        ownerAtCall = writeFence.first, epochAtCall = writeFence.second
                    )
                }
            }
        }
        // Version gap (same incarnation): this event applied (per-item
        // gates kept other items safe), but intermediate mutations never
        // arrived — pull the authoritative snapshot by re-subscribing
        // instead of trusting the hole. The snapshot lands with the
        // then-current version and closes the gap in one step.
        if (queuePreVersion >= 0 && frame.queueEpoch.isNotEmpty() &&
            frame.queueEpoch == queuePreEpoch &&
            frame.queueVersion > queuePreVersion + 1
        ) {
            runCatching { ws.subscribe(source, frame.cid) }
        }
        if (foregroundHere && frame.type == SERVER_TURN_DONE) {
            dismissNotification(key)
        }
    }

    private fun sessionTitleFor(source: Source, cid: String): String {
        val row = store.current().sessions[source].orEmpty().firstOrNull { it.cid == cid }
        return row?.let { sessionTitle(it) } ?: ""
    }

    /**
     * System-side notification allowance (A18): runtime permission on
     * API 33+, the app-level toggle, and the channel not being muted.
     */
    fun notificationsAllowedBySystem(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            androidx.core.content.ContextCompat.checkSelfPermission(
                appContext, android.Manifest.permission.POST_NOTIFICATIONS
            ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            return false
        }
        val compat = NotificationManagerCompat.from(appContext)
        if (!compat.areNotificationsEnabled()) return false
        val manager = appContext.getSystemService(NotificationManager::class.java)
        val channel = manager?.getNotificationChannel(NOTIF_CHANNEL)
        if (channel != null && channel.importance == NotificationManager.IMPORTANCE_NONE) return false
        return true
    }

    private fun notifyPending(
        key: ConvKey,
        title: String,
        body: String,
        permission: PermissionRequest? = null
    ) {
        if (!notificationsEffective(_prefs.value.notifyReplies, notificationsAllowedBySystem())) return
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_SOURCE, key.source.wire)
            putExtra(EXTRA_CID, key.cid)
        }
        val pending = PendingIntent.getActivity(
            appContext, notificationId(key), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = NotificationCompat.Builder(appContext, NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
        // v1.5.0 F6: an approval card answers in place. Question cards and
        // cards whose options this build cannot classify keep tap-to-open.
        if (permission != null) {
            for (action in PermissionActionReceiver.actionsFor(
                appContext, key.source, key.cid, notificationId(key), permission, title
            )) {
                builder.addAction(action)
            }
        }
        runCatching {
            NotificationManagerCompat.from(appContext).notify(notificationId(key), builder.build())
        }
    }

    private fun dismissNotification(key: ConvKey) {
        runCatching {
            NotificationManagerCompat.from(appContext).cancel(notificationId(key))
        }
    }

    /**
     * Whether this conversation still has a card waiting on the user. The
     * activity snapshot is authoritative when it exists; before the first
     * fetch the live streams' own card maps are the next best answer, so a
     * resolved frame never hides a notification that still has company.
     */
    private fun hasPendingCard(key: ConvKey): Boolean {
        val state = store.current()
        val activity = state.activity
        if (activity != null) {
            return activity.permissions.any { it.cid == key.cid } ||
                activity.questions.any { it.cid == key.cid }
        }
        return state.perms.values.any { it.sessionId == key.cid } ||
            state.quests.values.any { it.sessionId == key.cid }
    }

    private fun notificationId(key: ConvKey): Int =
        ("agy:${key.source.wire}:${key.cid}").hashCode() and 0x7FFFFFFF

    // -- Misc ------------------------------------------------------------------------------

    fun showToast(text: String) {
        _flags.value = _flags.value.copy(toast = text, toastSeq = _flags.value.toastSeq + 1)
    }

    fun haptic() {
        val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (appContext.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            appContext.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
        }
        runCatching {
            vibrator?.vibrate(VibrationEffect.createOneShot(18, VibrationEffect.DEFAULT_AMPLITUDE))
        }
    }

    fun openChatFromNotification(sourceWire: String, cid: String) {
        val source = Source.fromWire(sourceWire) ?: store.current().source
        if (cid.isEmpty()) return
        dismissNotification(ConvKey(source, cid))
        goSessions()
        openChat(source, cid)
    }

    private fun buildImageLoader(): ImageLoader {
        // Coil fetches through the same signed, fingerprint-pinned clients
        // as REST and the WebSocket (one factory, three paths). DiskCache
        // and its ETag revalidation stay Coil's, over the 64 MB budget set
        // below.
        val networkClient = SignedOkHttpNetworkClient { url ->
            val route = api.routeForUrl(url)
                ?: api.activeRoute()
                ?: throw IllegalStateException("没有可用线路")
            api.clientFor(route)
        }
        return ImageLoader.Builder(appContext)
            .components {
                add(coil3.gif.AnimatedImageDecoder.Factory())
                add(
                    NetworkFetcher.Factory(
                        networkClient = { networkClient },
                        cacheStrategy = { CacheStrategy.DEFAULT },
                        connectivityChecker = { ConnectivityChecker.ONLINE }
                    )
                )
            }
            .memoryCache {
                MemoryCache.Builder()
                    .maxSizePercent(appContext, 0.18)
                    .build()
            }
            .diskCache {
                DiskCache.Builder()
                    .directory((appContext.cacheDir.absolutePath + "/coil-images").let { java.io.File(it).toOkioPath() })
                    .maxSizeBytes(64L shl 20)
                    .build()
            }
            .build()
    }

    companion object {
        const val EXTRA_SOURCE = "agy.source"
        const val EXTRA_CID = "agy.cid"
        const val NOTIF_CHANNEL = "agy-alerts"

        /** The explicit route tag used in notification ids: agy:<source>:<cid>. */
        fun notificationTag(source: Source, cid: String): String = "agy:${source.wire}:$cid"
    }
}

/**
 * Coil's network client over our own clients: every gallery byte crosses
 * the same route selection, request signing and certificate pinning as the
 * chat beside it, while Coil keeps its disk cache and ETag revalidation.
 */
class SignedOkHttpNetworkClient(
    private val callFactoryFor: (okhttp3.HttpUrl) -> Call.Factory
) : NetworkClient {

    override suspend fun <T> executeRequest(
        request: NetworkRequest,
        block: suspend (NetworkResponse) -> T
    ): T {
        val url = request.url.parseHttpUrl()
            ?: throw IllegalStateException("图片地址不对：${request.url}")
        val builder = okhttp3.Request.Builder().url(url)
        for ((name, values) in request.headers.asMap()) {
            for (value in values) builder.header(name, value)
        }
        val bodyBytes: ByteArray? = request.body?.let { body ->
            val sink = Buffer()
            body.writeTo(sink)
            sink.readByteArray()
        }
        builder.method(
            request.method,
            bodyBytes?.toRequestBodyCompat()
        )
        val callFactory = callFactoryFor(url)
        return withContext(Dispatchers.IO) {
            val startedAt = System.currentTimeMillis()
            callFactory.newCall(builder.build()).execute().use { response ->
                val headersBuilder = NetworkHeaders.Builder()
                for ((name, values) in response.headers.toMultimap()) {
                    for (value in values) headersBuilder.add(name, value)
                }
                val sentAt = response.sentRequestAtMillis
                val receivedAt = response.receivedResponseAtMillis
                val networkResponse = NetworkResponse(
                    code = response.code,
                    requestMillis = (sentAt - startedAt).coerceAtLeast(0),
                    responseMillis = (receivedAt - sentAt).coerceAtLeast(0),
                    headers = headersBuilder.build(),
                    body = OkHttpResponseBody(response.body?.source() ?: EmptySource),
                    delegate = response
                )
                block(networkResponse)
            }
        }
    }

    private fun String.parseHttpUrl(): okhttp3.HttpUrl? =
        runCatching { this.toHttpUrlOrNull() }.getOrNull()

    private fun ByteArray.toRequestBodyCompat(): okhttp3.RequestBody =
        okhttp3.RequestBody.Companion.create(null, this)
}

private object EmptySource : okio.Source {
    override fun read(sink: Buffer, byteCount: Long): Long = -1L
    override fun timeout(): okio.Timeout = okio.Timeout.NONE
    override fun close() {}
}

/** A response body Coil can stream into its disk cache or memory. */
private class OkHttpResponseBody(private val source: okio.Source) : NetworkResponseBody {
    override fun close() {
        runCatching { source.close() }
    }
    override suspend fun writeTo(sink: BufferedSink) {
        withContext(Dispatchers.IO) {
            val buffer = Buffer()
            while (true) {
                val read = source.read(buffer, 8192)
                if (read == -1L) break
                sink.write(buffer, buffer.size)
            }
        }
    }

    override suspend fun writeTo(fileSystem: FileSystem, path: Path) {
        withContext(Dispatchers.IO) {
            fileSystem.write(path) {
                val chunk = Buffer()
                while (true) {
                    val read = source.read(chunk, 8192)
                    if (read == -1L) break
                    write(chunk, chunk.size)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------
// v1.5.0 (F5): session pin / alias / archive, as pure functions.
//
// They live here (not next to sortSessions/filterSessions) so the existing
// list helpers stay byte-identical for everything that already calls them.
// ---------------------------------------------------------------------------

/** The name a row shows: the user's alias when set, else the host title. */
fun sessionDisplayTitle(row: SessionSummary): String {
    val alias = row.customTitle.trim()
    if (alias.isNotEmpty()) return alias
    return sessionTitle(row)
}

/** Pinned first (top of the list), then whatever needs the user, then newest. */
fun sortSessionsWithMeta(rows: List<SessionSummary>): List<SessionSummary> =
    rows.sortedWith(
        compareByDescending<SessionSummary> { it.pinned }
            .thenByDescending { it.pending }
            .thenByDescending { it.updatedMs }
    )

/**
 * Search matches the alias AND the host title AND the cwd: renaming a
 * conversation must never make it unfindable under its old name.
 */
fun filterSessionsWithMeta(rows: List<SessionSummary>, query: String): List<SessionSummary> {
    val q = query.trim().lowercase()
    if (q.isEmpty()) return rows
    return rows.filter { row ->
        row.title.lowercase().contains(q) ||
            row.customTitle.lowercase().contains(q) ||
            row.cwd.lowercase().contains(q)
    }
}

/**
 * The segment the list shows. The active side hides archived rows — except
 * ones that are waiting for the user: a pending approval or question is
 * NEVER silently swallowed behind the archive flag.
 */
fun visibleSessions(rows: List<SessionSummary>, showArchived: Boolean): List<SessionSummary> =
    if (showArchived) rows.filter { it.archived }
    else rows.filter { !it.archived || it.pending }

/** How many rows the 「已归档」 segment holds (badge text). */
fun archivedCount(rows: List<SessionSummary>): Int = rows.count { it.archived }

/**
 * Whether the list is actually showing the 「已归档」 segment. When the last
 * archived row is restored (count drops to 0), the segment toggle hides, so
 * the view must snap back to the active list instead of stranding the user
 * on an empty archive screen with no way back.
 */
fun effectiveShowArchived(showArchived: Boolean, archivedTotal: Int): Boolean =
    showArchived && archivedTotal > 0

/**
 * Whether archiving this row must unbind the standing home conversation.
 * Archived means "hidden from the list", never "deleted" — only the phone's
 * local binding is dropped, and restoring the row rebinds nothing.
 */
fun archiveUnbindsHome(archived: Boolean, homeCid: String, cid: String): Boolean =
    archived && homeCid.isNotEmpty() && homeCid == cid

/**
 * Normalizes an alias the same way the bridge does: trim, flatten line
 * breaks, cap at 80 code points. Empty means "restore the host title".
 */
fun trimSessionAlias(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val flat = trimmed.replace(Regex("[\\r\\n\\t]+"), " ").trim()
    if (flat.isEmpty()) return ""
    val points = flat.codePoints().toArray()
    return if (points.size <= 80) flat else String(points, 0, 80)
}

/** The best name a session row has: title, else cwd tail, else short id. */
fun sessionTitle(row: SessionSummary): String {
    val title = row.title.trim()
    if (title.isNotEmpty()) return title
    if (row.cwd.isNotEmpty()) return lastPathPart(row.cwd)
    return if (row.cid.length > 8) row.cid.substring(0, 8) else row.cid
}

fun lastPathPart(path: String): String {
    val trimmed = path.trimEnd('/', '\\')
    val cut = maxOf(trimmed.lastIndexOf('/'), trimmed.lastIndexOf('\\'))
    return if (cut >= 0 && cut + 1 < trimmed.length) trimmed.substring(cut + 1) else trimmed
}

/** Whether an approval option lets the tool run (ACP kind, else its name). */
fun isAllowOption(option: PermissionOption): Boolean {
    val kind = option.kind.lowercase()
    if (kind.contains("reject") || kind.contains("deny")) return false
    if (kind.contains("allow") || kind.contains("accept")) return true
    val name = option.name.lowercase()
    return name.contains("允许") || name.contains("allow") || name.contains("accept")
}

/** A bare port becomes loopback host:port; anything with a host stays typed. */
fun normalizeAdbAddressInput(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return DEFAULT_ADB
    return if (trimmed.all { it.isDigit() }) "127.0.0.1:$trimmed" else trimmed
}

/**
 * Phase 8: the 2s debounce behind foreground calibration. Pure and
 * clock-injected so the unit tests can pin the window without Android.
 */
/**
 * Pairing-identity fence (A16 round 2): captures taken under one pairing
 * identity go stale the moment the identity rotates (unpair, or pair to
 * a different device). Async work checks its capture before writing to
 * the store or the cache, so in-flight work from the old host can never
 * land under the new one. Pure and JVM-testable.
 */
class IdentityGuard {
    @Volatile
    private var generation: Long = 0

    @Volatile
    private var deviceId: String = ""

    @Synchronized
    fun rotate(newDeviceId: String) {
        generation++
        deviceId = newDeviceId
    }

    fun capture(): Pair<Long, String> = generation to deviceId

    fun isCurrent(captured: Pair<Long, String>): Boolean =
        captured.first == generation && captured.second == deviceId

    fun currentDeviceId(): String = deviceId
}

/** What a reconnect sync decides about one pending send (A06 round 2). */
enum class PendingReconcile { Keep, Complete, RestoreUnknown }

/**
 * Pure reconcile decision: an echo the authoritative history already
 * replaced is complete; a host-accepted send stays until consumed; a
 * merely-queued send with the host idle is unknown and its snapshot is
 * restored to the composer (never auto-resent). While the host reports
 * a turn running, nothing is declared unknown — the turn may be ours.
 */
fun pendingReconcileAction(
    accepted: Boolean,
    confirmedInHistory: Boolean,
    hostRunning: Boolean?,
    snapshotValid: Boolean = true
): PendingReconcile =
    when {
        // Only a still-valid, complete host snapshot may decide anything
        // (A06 round 4): late, failed or partial snapshots retain every
        // pending record — even when the echo locally vanished, and even
        // for accepted sends. Nothing is finalized, restored or resent.
        !snapshotValid -> PendingReconcile.Keep
        confirmedInHistory -> PendingReconcile.Complete
        accepted -> PendingReconcile.Keep
        // Unknown running (running=null, old bridge) is NOT idle: only an
        // explicit host-idle snapshot may park an unknown send.
        hostRunning != false -> PendingReconcile.Keep
        else -> PendingReconcile.RestoreUnknown
    }

/**
 * Review B: why an accepted pending is legally finished even though no
 * history row carries its cmid. A bridge restart drops the cmid stamp
 * from history, so the old table (which only ever completes on a cmid
 * match) kept such a record — and its seq-0 echo — at the bottom of the
 * chat forever.
 */
enum class PendingRetire { None, Consumed, StaleAccepted }

/** How long an accepted send must be pending before "the host moved on" counts (B). */
const val STALE_PENDING_MS = 90_000L

/**
 * Pure retirement decision for one pending send (review B):
 *  - [Consumed]: the send was host-accepted, its local echo is gone and
 *    the bridge queue does not hold it, AND the page proves the timeline
 *    moved past [baseSeq] (or shows the text above it) — so it was
 *    replaced by its authoritative copy. The evidence matters: a store
 *    wipe (identity rotation) also removes echoes, and that alone must
 *    never retire a record. Only accepted sends qualify — an unaccepted
 *    echo that vanished may still hold undelivered text (A06), which
 *    must reach the recovery tray, never be dropped.
 *  - [StaleAccepted]: an accepted send, explicit host-idle, older than
 *    [STALE_PENDING_MS], and either the same text sits ABOVE [baseSeq] in
 *    history followed by a newer step, or history advanced past
 *    [baseSeq] (or a newer assistant reply exists). A match below
 *    [baseSeq] is an OLD identical line ("继续" sent before), never
 *    proof for this send. A legacy record with no clock
 *    ([createdAtMs] == 0) retires only on the text evidence — with
 *    baseSeq 0 "history advanced" is true for any chat and would kill
 *    every pre-upgrade record on the first idle reconcile.
 *    A legacy record whose text a COMPLETE history walk ([textAbsentLegacy])
 *    could not find anywhere also retires: it never reached the host, and
 *    the tray keeps the words.
 *  - [None]: keep exactly what the A06 table would decide.
 * Everything is gated on [snapshotValid]; retirement on hostRunning == false,
 * except the two legacy-text arms above, which speak for a record that cannot
 * be this run's own turn.
 */
fun pendingRetireAction(
    accepted: Boolean,
    snapshotValid: Boolean,
    echoStillLocal: Boolean,
    cmidInQueue: Boolean,
    hostRunning: Boolean?,
    createdAtMs: Long,
    baseSeq: Long,
    historyMaxSeq: Long,
    lastAssistantAt: Long,
    textFollowedByStep: Boolean,
    nowMs: Long,
    // Round 2: a COMPLETE walk of the authoritative history found no row with
    // this record's text at all. Only meaningful for a legacy record (one
    // with no clock); a fresh send's text legitimately may not be in history
    // yet, so the flag is ignored for it (see the arm below).
    textAbsentLegacy: Boolean = false
): PendingRetire {
    if (!snapshotValid) return PendingRetire.None
    // Untouched A06 protection for not-yet-acked sends.
    if (!accepted) return PendingRetire.None
    // The desktop-busy queue holds this text: its card owns the message,
    // so the pending record is not a zombie bubble — leave it to the queue.
    if (cmidInQueue) return PendingRetire.None
    if (!echoStillLocal) {
        // Evidence or nothing: an echo is also removed by an identity
        // wipe, and a wiped store is not a delivered message.
        return if (historyMaxSeq > baseSeq || textFollowedByStep) {
            PendingRetire.Consumed
        } else {
            PendingRetire.None
        }
    }
    // A record with no clock was written by a previous run of a build that
    // predates the stamps: it cannot be the turn this host is running NOW,
    // so the idle gate says nothing about it. Its only legal proof is the
    // text evidence (with baseSeq 0 "history advanced" is trivially true),
    // and when that proof exists the words are visibly in history — retiring
    // cannot lose them. Without this arm such a record could only ever be
    // cleared by an explicit host-idle page, which is exactly the window
    // the stale echo survived for weeks (running was never observed
    // explicitly false for that session).
    if (createdAtMs <= 0L && textFollowedByStep) return PendingRetire.StaleAccepted
    // Round 2, the other side of the same coin: the whole authoritative
    // history was walked and this record's words appear NOWHERE in it. A
    // legacy record cannot be a turn the host is running now, and if its text
    // is not in the conversation's own transcript the host never received it.
    // Retiring keeps the words (the tray gets them, because there is no text
    // proof — see [retiredSendNeedsTray]), and it cannot touch a fresh send:
    // only `createdAtMs <= 0` records reach this arm.
    if (createdAtMs <= 0L && textAbsentLegacy) return PendingRetire.StaleAccepted
    // Running or unknown: the turn may still be ours. Never retire.
    if (hostRunning != false) return PendingRetire.None
    // Age gate applies to every retirement path: a fresh send whose ack
    // just landed may still be waiting for its history row, and the old
    // identical line in history must not stand in for it. Legacy records
    // carry no clock and are by definition from a previous run.
    val aged = createdAtMs <= 0L || nowMs - createdAtMs > STALE_PENDING_MS
    if (!aged) return PendingRetire.None
    if (textFollowedByStep) return PendingRetire.StaleAccepted
    // No clock, no seq baseline: only the text evidence above may decide.
    if (createdAtMs <= 0L) return PendingRetire.None
    if (historyMaxSeq > baseSeq || lastAssistantAt > createdAtMs) return PendingRetire.StaleAccepted
    return PendingRetire.None
}

/**
 * Whether a stale retirement must park the words in the recovery tray
 * before its echo is cleared. Text proof means the same words are visibly
 * in history above the send's baseline — the message reached the host, so
 * the zombie bubble just disappears. A retirement that only saw the
 * timeline move on has no such proof, and that is the branch that can
 * really lose words: park it.
 */
fun retiredSendNeedsTray(textFollowedByStep: Boolean): Boolean = !textFollowedByStep

/**
 * Whether a history page shows [text] as a user line above [sinceSeq]
 * (the send's own baseline) with anything newer after it — the visible
 * proof that the host consumed THIS send even though its cmid stamp is
 * gone (review B). A matching row at or below [sinceSeq] predates the
 * send and proves nothing.
 */
fun historyTextFollowedByStep(history: List<Message>, text: String, sinceSeq: Long = 0L): Boolean {
    val needle = text.trim()
    if (needle.isEmpty()) return false
    val idx = history.indexOfLast { it.role == Role.User && it.text.trim() == needle && it.seq > sinceSeq }
    if (idx < 0) return false
    return history.drop(idx + 1).any { it.role != Role.User && it.seq > 0L }
}

/**
 * Review C: errors that describe nothing but a dead/short transport.
 * Once the next send leaves the phone or the socket is back online they
 * are stale and must not keep sitting under the composer. Everything
 * the user must still act on (recovery tray, withdraw failure, timeouts,
 * host errors) is deliberately NOT in here.
 */
fun isTransientConnError(message: String): Boolean {
    val text = message.trim()
    if (text.isEmpty()) return false
    return text == "未连接" ||
        text.startsWith("连接尚未完成握手") ||
        text.startsWith("发送队列已满或连接正在关闭") ||
        text.startsWith("连接已关闭") ||
        // Cold-start route probing (Route.kt / ApiClient): no line had
        // answered yet — a dead transport by another name, stale the
        // moment any line answers. The locked-line refusal is the same.
        text.startsWith("没有线路应答") ||
        text.startsWith("探测超时") ||
        text.startsWith("锁定的线路")
    // WsClient.sendFrame and the route prober are the only sources a
    // submit/history fetch can surface here; business errors (recovery
    // tray, withdraw failure, send timeout, host refusal) deliberately
    // do not match.
}

class ResumeSyncGate(private val windowMs: Long = 2_000) {
    private var lastRunAt = 0L

    @Synchronized
    fun shouldRun(nowMs: Long): Boolean {
        if (lastRunAt > 0 && nowMs - lastRunAt < windowMs) return false
        lastRunAt = nowMs
        return true
    }
}

/** Phase 8: the 1.5s throttle behind unknown-cid sessions_dirty refreshes. */
class DirtyRefreshGate(private val windowMs: Long = 1_500) {
    private val lastBySource = mutableMapOf<String, Long>()

    @Synchronized
    fun shouldRun(sourceWire: String, nowMs: Long): Boolean {
        val last = lastBySource[sourceWire] ?: 0L
        if (last > 0 && nowMs - last < windowMs) return false
        lastBySource[sourceWire] = nowMs
        return true
    }
}

/** "1995 B" / "12 KB" / "3 MB" the way the settings row shows it. */
fun formatBytes(n: Long): String = when {
    n < 1024 -> "$n B"
    n < 1024 * 1024 -> "${n / 1024} KB"
    n < 1024 * 1024 * 1024 -> "${n / (1024 * 1024)} MB"
    else -> "${n / (1024 * 1024 * 1024)} GB"
}
