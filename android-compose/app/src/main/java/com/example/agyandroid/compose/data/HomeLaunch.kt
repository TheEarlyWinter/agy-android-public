package com.example.agyandroid.compose.data

// Phase 10, step 10.2.3: what the companion home's 对话 tab opens on, decided
// by one pure function so the three launch policies are testable without a
// device. Nothing here touches Android, the store or the network.

/** 专属常驻主对话: one standing home conversation, lazily created once. */
const val HOME_LAUNCH_DEDICATED = "dedicated"

/** 续聊上次会话: whatever was opened last, else the newest session. */
const val HOME_LAUNCH_RESUME = "resume"

/** 每次空白随手问: blank every cold start, created on the first send. */
const val HOME_LAUNCH_FRESH = "fresh"

/**
 * How long a just-created home session stays protected from the
 * "bound but missing from the list" stale verdict (v1.4.1): the list
 * refresh lags the first send by seconds, not minutes.
 */
const val HOME_CREATED_GRACE_MS = 30_000L

/** The launch modes in the order the settings picker lists them. */
val HOME_LAUNCH_MODES = listOf(HOME_LAUNCH_DEDICATED, HOME_LAUNCH_RESUME, HOME_LAUNCH_FRESH)

fun homeLaunchModeLabel(mode: String): String = when (mode) {
    HOME_LAUNCH_RESUME -> "续聊上次会话"
    HOME_LAUNCH_FRESH -> "每次空白随手问"
    else -> "专属常驻主对话"
}

/**
 * The header's one-tap 新话题 return is offered only on the home chat tab
 * while a conversation is actually showing — in the blank casual-ask
 * state there is nothing to leave behind.
 */
fun shouldOfferNewTopic(tabIsChat: Boolean, hasConversation: Boolean): Boolean =
    tabIsChat && hasConversation

/**
 * What a 新话题 tap must undo, per launch mode. Every mode drops back to
 * the blank casual-ask state locally (the old conversation stays in the
 * full list, untouched); only dedicated additionally unbinds the saved
 * home session so the next send binds a brand-new standing conversation.
 * Fresh has nothing bound to undo, resume re-derives on the next cold
 * start exactly as before.
 */
data class NewTopicPlan(val unbindHomeSession: Boolean)

fun newTopicPlan(mode: String): NewTopicPlan = NewTopicPlan(
    unbindHomeSession = mode == HOME_LAUNCH_DEDICATED
)

/**
 * What the home chat tab should show before the user sends anything.
 *
 * [source] is null when nothing is bound yet: the home screen shows its
 * clean empty state instead of a placeholder session. [createOnFirstSend]
 * says the real session is created lazily by the first message (never
 * earlier, so a launch never leaves an empty shell behind).
 * [staleCleared] reports that the saved home cid no longer exists on the
 * host: the caller clears the preference and shows a light hint, then the
 * next send creates a fresh one instead of erroring forever.
 */
data class HomeLaunchTarget(
    val source: Source?,
    val cid: String,
    val createOnFirstSend: Boolean,
    val staleCleared: Boolean
)

/**
 * Resolves the launch target for one mode.
 *
 * [sessions] is the per-source session list the store holds: null means it
 * has not been fetched yet, and a missing source key means that particular
 * source is still unknown. Neither may ever be read as "the session is
 * gone" — only a loaded list that actually lacks the id is.
 */
fun resolveHomeLaunch(
    mode: String,
    homeSource: String,
    homeCid: String,
    lastSource: String,
    lastCid: String,
    sessions: Map<Source, List<SessionSummary>>?,
    protectedCids: Set<String> = emptySet()
): HomeLaunchTarget = when (mode) {
    HOME_LAUNCH_FRESH -> HomeLaunchTarget(
        source = null, cid = "", createOnFirstSend = true, staleCleared = false
    )
    HOME_LAUNCH_RESUME -> resolveResume(lastSource, lastCid, sessions)
    // Unknown/legacy values read as dedicated (the pre-fresh default a
    // saved file may still carry implicitly); fresh installs save
    // HOME_LAUNCH_FRESH explicitly, see AppPrefs.
    else -> resolveDedicated(
        Source.fromWire(homeSource) ?: Source.Desktop, homeCid, sessions, protectedCids
    )
}

private fun resolveDedicated(
    homeSrc: Source,
    homeCid: String,
    sessions: Map<Source, List<SessionSummary>>?,
    protectedCids: Set<String> = emptySet()
): HomeLaunchTarget {
    if (homeCid.isEmpty()) {
        // Never pre-create an empty shell: the first message creates it.
        return HomeLaunchTarget(null, "", createOnFirstSend = true, staleCleared = false)
    }
    if (homeCid in protectedCids) {
        // Just created on this device (or still holding local messages):
        // the session list may not include it yet, and that lag must
        // never read as "deleted on the host" (v1.4.1, fix 1/5).
        return HomeLaunchTarget(homeSrc, homeCid, createOnFirstSend = false, staleCleared = false)
    }
    if (sessions == null) {
        // Nothing to check against yet: bind and let the chat page's own
        // load report a problem. Judging here would clear a live binding
        // every cold start, before the list ever arrived.
        return HomeLaunchTarget(homeSrc, homeCid, createOnFirstSend = false, staleCleared = false)
    }
    val anywhere = sessions.values.any { rows -> rows.any { it.cid == homeCid } }
    if (anywhere) {
        return HomeLaunchTarget(homeSrc, homeCid, createOnFirstSend = false, staleCleared = false)
    }
    // "Missing" is only true for a list that was actually loaded for the
    // bound source. An absent key (that source not fetched yet, or fetched
    // and lost) stays unknown and keeps the binding.
    if (sessions[homeSrc] == null) {
        return HomeLaunchTarget(homeSrc, homeCid, createOnFirstSend = false, staleCleared = false)
    }
    return HomeLaunchTarget(null, "", createOnFirstSend = true, staleCleared = true)
}

private fun resolveResume(
    lastSource: String,
    lastCid: String,
    sessions: Map<Source, List<SessionSummary>>?
): HomeLaunchTarget {
    val lastSrc = Source.fromWire(lastSource)
    if (lastCid.isNotEmpty() && lastSrc != null) {
        // A resume record wins even when the list has not arrived yet: it
        // is what the user actually had open last.
        return HomeLaunchTarget(lastSrc, lastCid, createOnFirstSend = false, staleCleared = false)
    }
    return latestSessionTarget(sessions)
}

/**
 * The newest session across both sources, used when resume has no record.
 * Ties fall to the default source first, so the choice is deterministic.
 * With no list yet there is nothing to resume: the home screen stays
 * unbound and the first send creates a session, exactly as dedicated does
 * before its first binding.
 */
private fun latestSessionTarget(
    sessions: Map<Source, List<SessionSummary>>?
): HomeLaunchTarget {
    val candidates = sessions.orEmpty().entries
        .flatMap { (src, rows) -> rows.map { row -> src to row } }
        .filter { it.second.cid.isNotEmpty() }
    if (candidates.isEmpty()) {
        return HomeLaunchTarget(null, "", createOnFirstSend = true, staleCleared = false)
    }
    val best = candidates.sortedWith(
        compareByDescending<Pair<Source, SessionSummary>> { it.second.updatedMs }
            .thenBy { it.first.ordinal }
    ).first()
    return HomeLaunchTarget(best.first, best.second.cid, createOnFirstSend = false, staleCleared = false)
}

/** Resolves the launch target straight from the saved preferences. */
fun AppPrefs.homeLaunchTarget(
    sessions: Map<Source, List<SessionSummary>>?,
    protectedCids: Set<String> = emptySet()
): HomeLaunchTarget = resolveHomeLaunch(
    mode = homeLaunchMode,
    homeSource = homeSessionSource,
    homeCid = homeSessionCid,
    lastSource = lastSource,
    lastCid = lastCid,
    sessions = sessions,
    protectedCids = protectedCids
)

/**
 * Records the conversation the user just opened. It moves lastSource and
 * lastCid only — the dedicated home binding lives in its own fields and
 * must survive browsing any number of work sessions.
 */
fun AppPrefs.withLastConversation(sourceWire: String, cid: String): AppPrefs =
    copy(lastSource = sourceWire, lastCid = cid)
