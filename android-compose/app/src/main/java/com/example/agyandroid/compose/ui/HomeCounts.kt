package com.example.agyandroid.compose.ui

import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.RunningSessionItem
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.sourceMatches

/**
 * The one definition of "how many turns are running" and "how many cards
 * wait on you" (v1.5.0).
 *
 * Before this file the home screen had two answers. The header stopwatch
 * merged the host's `/activity` running list with the conversations whose
 * local send was still in flight ([HomeScreen]); the 今日 pane counted the
 * running list alone ([HomeTodayPane]). A message typed on the phone could
 * therefore light the stopwatch while the pane's subtitle still read "0
 * 个进行中" — the same screen disagreeing with itself for a few hundred
 * milliseconds, and the disagreement always landed exactly while the user
 * was looking at the number.
 *
 * Pure and Compose-free so the parity is a unit test, not a promise: the
 * header, the subtitle and every running row call the same functions.
 */
object HomeCounts {

    /**
     * Identity of one running turn. The host may omit the source on a
     * running row (older bridges do), so a source-less row is keyed by a
     * wildcard prefix and folded into the sourced row for the same
     * conversation when both exist.
     */
    private fun keyOf(source: String, cid: String): String =
        if (source.isEmpty()) "*|$cid" else "$source|$cid"

    /**
     * Every distinct running turn, host-reported plus locally-sending.
     *
     * A conversation that is both (the reader just hit send and the host
     * already reports the turn) counts once: that double-count was the
     * other half of the old mismatch.
     */
    fun runningKeys(
        running: List<RunningSessionItem>,
        locallySending: Set<ConvKey>
    ): Set<String> {
        val concrete = mutableSetOf<String>()
        val wildcard = mutableSetOf<String>()
        running.forEach { item ->
            val wire = Source.fromWire(item.source)?.wire
            if (wire == null) wildcard += "wild|${item.cid}" else concrete += keyOf(wire, item.cid)
        }
        locallySending.forEach { concrete += keyOf(it.source.wire, it.cid) }
        // A sourced row supersedes a source-less report of the same session.
        val sourcedCids = concrete.mapNotNullTo(mutableSetOf()) { it.substringAfter('|') }
        wildcard.removeAll { it.substringAfter('|') in sourcedCids }
        return concrete + wildcard
    }

    /** The header stopwatch and the 今日 subtitle both read this. */
    fun runningCount(
        running: List<RunningSessionItem>,
        locallySending: Set<ConvKey>
    ): Int = runningKeys(running, locallySending).size

    /**
     * Whether the host's running list already carries this conversation.
     * The comparison goes through [sourceMatches] (i.e. `Source.fromWire`),
     * never a bare `item.source == key.source.wire`: an older bridge that
     * spells the source differently must not make the same turn look like
     * two, and an empty source means "the host did not say", which matches.
     */
    fun hostReportsRunning(key: ConvKey, running: List<RunningSessionItem>): Boolean =
        running.any { item -> item.cid == key.cid && sourceMatches(item.source, key.source) }

    /** Whether one conversation row shows the breathing "工作中…" green dot. */
    fun isRunning(
        key: ConvKey,
        running: List<RunningSessionItem>,
        locallySending: Set<ConvKey>
    ): Boolean = key in locallySending || hostReportsRunning(key, running)

    /**
     * Cards waiting on the user. Identical arithmetic to
     * `Store.pendingFromActivity()`, named here so the pane cannot drift
     * from the badge: one activity frame, one number.
     */
    fun pendingCount(permissions: Int, questions: Int): Int =
        permissions.coerceAtLeast(0) + questions.coerceAtLeast(0)
}

/**
 * Geometry of the shared count badge (v1.5.0).
 *
 * The old badges were 16 dp and 18 dp boxes with a default-line-height
 * `Text` inside, so the ~20 sp line box overflowed the frame and pushed
 * the digit up; a single digit also carried horizontal padding and was
 * therefore an ellipse, not a circle. Both defects are locked here as
 * numbers a JVM test can assert.
 */
object CountBadgeSpec {

    /** Outer height of every count badge. */
    const val HEIGHT_DP: Int = 18

    /** A one-digit badge is a true circle: width == height. */
    const val MIN_WIDTH_DP: Int = 18

    /** Horizontal growth per extra digit (capsule, never a squashed circle). */
    const val MULTI_DIGIT_H_PADDING_DP: Int = 5

    /** True when [label] must render as a fixed square circle. */
    fun isCircle(label: String): Boolean = label.length <= 1

    /**
     * The horizontal padding the frame adds around the digits. Zero for a
     * single character — 4–5 dp of side padding on a square box is exactly
     * how the old badge became an ellipse — and [MULTI_DIGIT_H_PADDING_DP]
     * from two characters on, where the frame is a capsule anyway.
     *
     * (This used to be a `widthDp()` that returned the min width for every
     * label, i.e. the constant copied out again: it asserted nothing about
     * the capsule and was a regression lock that could not fail.)
     */
    fun horizontalPaddingDp(label: String): Int =
        if (isCircle(label)) 0 else MULTI_DIGIT_H_PADDING_DP

    /** Line height that keeps the glyph box inside the frame. */
    fun fontSizeSp(label: String): Int = 11
}
