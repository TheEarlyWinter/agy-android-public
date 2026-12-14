package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.RunningSessionItem
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.sourceMatches
import com.example.agyandroid.compose.ui.ChatFollowTracker
import com.example.agyandroid.compose.ui.ChatScrollFollowPolicy
import com.example.agyandroid.compose.ui.ChatScrollFollowPolicy.Action
import com.example.agyandroid.compose.ui.ChatScrollFollowPolicy.GestureSource
import com.example.agyandroid.compose.ui.ChatScrollFollowPolicy.Signal
import com.example.agyandroid.compose.ui.CountBadgeSpec
import com.example.agyandroid.compose.ui.HomeCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.5.0 locks for "the stream steals the screen" and "the reply's end
 * drags the reader to the bottom".
 *
 * Both were races, not wrong branches: the policy's `decide()` already said
 * "ShowNewBelow when the reader is not pinned", but the pinned state never
 * cleared because (a) a <48 px drag still read as at-end and (b) an
 * in-flight `scrollToItem(0)` made every position sample return early.
 * These tests pin the two things that fixed it: a threshold-free
 * `onUserScrollAway()` fed from the first pixel of a drag, and a single
 * follow job that re-checks the world before it moves the viewport.
 */
class ChatScrollFollowTest {

    private fun tracker() = ChatFollowTracker(initiallyAtEnd = true)

    // ---- 1. 流式中用户微滑 10px 立刻解除贴底 -------------------------------

    @Test
    fun tenPixelDragMidStreamUnpinsImmediately() {
        val t = tracker()
        // The 48 px tolerance really does still call 10 px "at the end" —
        // this is the exact blind spot, asserted so nobody "fixes" it by
        // shrinking the constant and re-introducing the reverse-list
        // insertion false positive.
        assertTrue(ChatScrollFollowPolicy.isAtEnd(0, 10))
        assertTrue(t.stickyAtEnd)

        // Gate 1: the pre-scroll hook fires on the first pixel.
        t.onUserScrollAway()

        assertFalse("a 10 px drag must unpin at once", t.stickyAtEnd)
        // And the next 24 ms stream frame must not steal the screen.
        val d = ChatScrollFollowPolicy.decide(
            Signal.StreamGrew,
            t.stickyAtEnd,
            isScrollInProgress = true,
            hasNewBelow = false
        )
        assertEquals(Action.ShowNewBelow, d.action)
        assertTrue(d.hasNewBelow)
    }

    @Test
    fun tenPixelDragWinsEvenBeforeTheListReportsScrolling() {
        // The gesture can arrive in the same frame as the stream growth,
        // i.e. before `isScrollInProgress` flips. onUserScrollAway is
        // unconditional for exactly this ordering.
        val t = tracker()
        t.onUserScrollAway()
        val d = ChatScrollFollowPolicy.decide(
            Signal.StreamGrew,
            t.stickyAtEnd,
            isScrollInProgress = false,
            hasNewBelow = false
        )
        assertEquals(Action.ShowNewBelow, d.action)
    }

    // ---- 2. 在飞 programmaticScroll 期间用户介入不被吞掉 -------------------

    @Test
    fun userInterventionIsNotSwallowedByAnInFlightProgrammaticScroll() {
        val t = tracker()
        // Baseline: while our own glide is in flight the sample path returns
        // early — that was the swallow. Keep it (it is right when nobody
        // touched the glass) ...
        t.onPositionSample(atEnd = false, isScrollInProgress = true, programmaticScroll = true)
        assertTrue("an untouched programmatic scroll keeps the pin", t.stickyAtEnd)

        // ... and prove the fix: the first pixel of a real drag clears it
        // regardless, and no later programmatic sample re-pins it.
        t.onUserScrollAway()
        assertFalse(t.stickyAtEnd)
        t.onPositionSample(atEnd = false, isScrollInProgress = true, programmaticScroll = true)
        assertFalse("a dying glide must not re-pin the reader", t.stickyAtEnd)
    }

    @Test
    fun followGateRefusesWhileAFingerIsDown() {
        assertTrue(ChatScrollFollowPolicy.canTakeOverFollow(true, false, false))
        assertFalse("finger down vetoes the follow", ChatScrollFollowPolicy.canTakeOverFollow(true, true, false))
        assertFalse("foreign scroll vetoes the follow", ChatScrollFollowPolicy.canTakeOverFollow(true, false, true))
        assertFalse("unpinned reader is never followed", ChatScrollFollowPolicy.canTakeOverFollow(false, false, false))
    }

    @Test
    fun onlyAUserInputDragTowardHistoryUnpins() {
        // Full truth table over (source x sign). The sign matters: in a
        // reverse-laid-out list a finger drag toward older messages arrives
        // as a POSITIVE pre-scroll y, so an inverted comparison here would
        // make "drag up" unpin and "drag down" grab the screen.
        val cases = listOf(
            Triple(GestureSource.UserInput, 12f, true),
            Triple(GestureSource.UserInput, 0.5f, true),
            Triple(GestureSource.UserInput, 0f, false),
            Triple(GestureSource.UserInput, -0.5f, false),
            Triple(GestureSource.UserInput, -12f, false),
            Triple(GestureSource.SideEffect, 40f, false),
            Triple(GestureSource.SideEffect, 0f, false),
            Triple(GestureSource.SideEffect, -40f, false)
        )
        cases.forEach { (source, y, expected) ->
            assertEquals(
                "isDragTowardHistory($source, $y)",
                expected,
                ChatScrollFollowPolicy.isDragTowardHistory(source, y)
            )
        }
    }

    @Test
    fun rubberBandAtTheEndNeverFlashesThePill() {
        // Pinned, and the live sample still says "at the end" while a scroll
        // is nominally in progress: that is the reverse list's own rubber
        // band, so neither follow nor pill — the reader is already looking
        // at the newest row.
        listOf(Signal.StreamGrew, Signal.TailUpdated, Signal.MaxSeqAdvanced).forEach { signal ->
            val d = ChatScrollFollowPolicy.decide(
                signal,
                stickyAtEnd = true,
                isScrollInProgress = true,
                hasNewBelow = false,
                atEnd = true
            )
            assertEquals("$signal at the end must be a no-op", Action.None, d.action)
            assertFalse(d.hasNewBelow)
        }
        // The genuine read-up mid-drag keeps the pill.
        val away = ChatScrollFollowPolicy.decide(
            Signal.StreamGrew,
            stickyAtEnd = true,
            isScrollInProgress = true,
            hasNewBelow = false,
            atEnd = false
        )
        assertEquals(Action.ShowNewBelow, away.action)
        // And a settled pinned reader at the end still follows.
        assertEquals(
            Action.FollowToBottom,
            ChatScrollFollowPolicy.decide(Signal.StreamGrew, true, false, false, atEnd = true).action
        )
    }

    // ---- 3. 流式结束后 MaxSeqAdvanced 绝不拉回已脱底读者 -------------------

    @Test
    fun detachedReaderIsNeverPulledBackOnAnySignal() {
        val t = tracker()
        t.onUserScrollAway()
        listOf(Signal.StreamGrew, Signal.TailUpdated, Signal.MaxSeqAdvanced).forEach { signal ->
            val d = ChatScrollFollowPolicy.decide(signal, t.stickyAtEnd, false, hasNewBelow = false)
            assertEquals("$signal must only light the pill", Action.ShowNewBelow, d.action)
            assertTrue(d.hasNewBelow)
        }
        assertFalse(t.stickyAtEnd)
    }

    @Test
    fun detachedReaderStaysDetachedAfterASettledAwaySample() {
        val t = tracker()
        t.onUserScrollAway()
        // Settled 300 px up, no tail insertion: stays unpinned, frame after
        // frame, so the server's turn-done frame cannot yank the viewport.
        repeat(5) {
            t.onPositionSample(atEnd = false, isScrollInProgress = false, programmaticScroll = false)
            assertFalse(t.stickyAtEnd)
            assertEquals(
                Action.ShowNewBelow,
                ChatScrollFollowPolicy.decide(Signal.MaxSeqAdvanced, t.stickyAtEnd, false, true).action
            )
        }
    }

    @Test
    fun returningToTheEndRepinsAndClearsThePill() {
        // v1.4.1 contracts the return: a passive settled sample at the end
        // no longer re-pins a gesture-detached reader (that silent re-pin
        // was defect 6.2). The reader's OWN scroll reaching the end is
        // the deliberate return — it re-pins, and the next settled frame
        // clears the pill.
        val t = tracker()
        t.onUserScrollAway()
        t.onPositionSample(atEnd = true, isScrollInProgress = false, programmaticScroll = false)
        assertFalse("a passive at-end frame must not re-pin a detached reader", t.stickyAtEnd)
        assertTrue(t.detachedByUser)
        t.onPositionSample(atEnd = true, isScrollInProgress = true, programmaticScroll = false)
        assertTrue("the reader's own scroll back to the end re-pins", t.stickyAtEnd)
        assertFalse(t.detachedByUser)
        assertFalse(ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(true, hasNewBelow = true))
        assertEquals(
            Action.FollowToBottom,
            ChatScrollFollowPolicy.decide(Signal.StreamGrew, t.stickyAtEnd, false, false).action
        )
    }

    // ---- v1.4.1 (fix 6.2): detach discipline + turn-end pill -------------

    @Test
    fun passiveAtEndFrameDoesNotRepinOrClearThePillWhileDetached() {
        val t = tracker()
        t.onUserScrollAway()
        assertTrue(t.detachedByUser)
        // Layout churn (row resize / stream-key swap at flush) samples a
        // settled "at end" frame: sticky stays false, detach survives.
        repeat(3) {
            t.onPositionSample(atEnd = true, isScrollInProgress = false, programmaticScroll = false)
            assertFalse(t.stickyAtEnd)
            assertTrue(t.detachedByUser)
        }
        val d = ChatScrollFollowPolicy.decide(Signal.MaxSeqAdvanced, t.stickyAtEnd, false, hasNewBelow = true)
        assertEquals(Action.ShowNewBelow, d.action)
        assertTrue("the pill stays lit through the churn", d.hasNewBelow)
    }

    @Test
    fun userScrollBackToTheEndClearsDetachAndRepins() {
        val t = tracker()
        t.onUserScrollAway()
        // Mid-return drag still away: stays detached.
        t.onPositionSample(atEnd = false, isScrollInProgress = true, programmaticScroll = false)
        assertTrue(t.detachedByUser)
        assertFalse(t.stickyAtEnd)
        // Arriving at the end under the reader's own scroll: deliberate
        // return (programmatic samples never reach this branch).
        t.onPositionSample(atEnd = true, isScrollInProgress = true, programmaticScroll = false)
        assertFalse(t.detachedByUser)
        assertTrue(t.stickyAtEnd)
        // Settled frames keep the pin and the pill is clearable again.
        t.onPositionSample(atEnd = true, isScrollInProgress = false, programmaticScroll = false)
        assertTrue(t.stickyAtEnd)
        assertFalse(ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(true, hasNewBelow = true))
    }

    @Test
    fun turnFinishingWhileDetachedLightsThePillAndNeverFollows() {
        // The exact defect sequence: reader parked up-history, the turn
        // ends (stream -> null, flushStream, history_sync maxSeq jump).
        // Every signal that frame can produce must land on ShowNewBelow.
        val t = tracker()
        t.onUserScrollAway()
        // flushStream churn samples, both settled-away and settled-at-end.
        t.onPositionSample(atEnd = false, isScrollInProgress = false, programmaticScroll = false)
        t.onPositionSample(atEnd = true, isScrollInProgress = false, programmaticScroll = false)
        for (signal in listOf(Signal.TailUpdated, Signal.MaxSeqAdvanced, Signal.StreamGrew)) {
            val d = ChatScrollFollowPolicy.decide(signal, t.stickyAtEnd, isScrollInProgress = false, hasNewBelow = false)
            assertEquals("$signal at turn end must not follow a detached reader", Action.ShowNewBelow, d.action)
            assertTrue(d.hasNewBelow)
        }
        assertFalse(t.stickyAtEnd)
    }

    @Test
    fun newConversationFirstTurnCanLightThePill() {
        // The wiring half is locked by source gate below (the old
        // `lastMaxSeq > 0` gate could never pass at lastMaxSeq == 0);
        // the policy half: a detached reader on a brand-new conversation
        // whose first history_sync lands at seq 2 gets the pill.
        val t = tracker()
        t.onUserScrollAway()
        val d = ChatScrollFollowPolicy.decide(Signal.MaxSeqAdvanced, t.stickyAtEnd, false, hasNewBelow = false)
        assertEquals(Action.ShowNewBelow, d.action)
        assertTrue(d.hasNewBelow)
    }

    @Test
    fun chatScreenWiresTheV141ScrollFixes() {
        val src = sourceOf("ui/ChatScreen.kt")
        // 1) The streaming row keeps the stream id as its key (no
        // "stream-<id>" prefix), and a landed row with the same id is
        // filtered out before it can duplicate the key.
        assertTrue("streaming key is the bare stream id", src.contains("streaming?.id?.takeIf { it.isNotEmpty() }"))
        assertTrue("the thinking placeholder keeps its synthetic key", src.contains("\"stream-thinking\""))
        assertTrue("defensive de-dup of the flushed row", src.contains("row.messages.none { it.id == streamId }"))
        // 2) Detached readers keep their pill through passive frames.
        assertTrue("pill clear is gated on the detach state", src.contains("!followTracker.detachedByUser"))
        // 3) The turn-finished transition is an explicit TailUpdated.
        assertTrue("turn-finished signal wired", src.contains("turnJustFinished"))
        assertTrue("prev turn activity tracked", src.contains("prevTurnActive"))
        // 4) The first-load baseline replaces the lastMaxSeq > 0 gate.
        assertTrue("baseline gate present", src.contains("baselineSettled"))
        assertTrue("settled baseline admits seq 0 -> N", src.contains("settledNow && maxSeq > lastMaxSeq"))
        assertFalse("initial load must not bypass baselineSettled via conv.loaded", src.contains("baselineSettled || conv.loaded"))
        assertFalse("the old never-true gate must be gone", src.contains("lastMaxSeq > 0L && maxSeq > lastMaxSeq"))
        // 5) Post-fling return to end clears user-detach even if offset=0
        // and isScrollInProgress=false settle in the same frame.
        assertTrue("post-fling return wired", src.contains("followTracker.onUserReachedEnd()"))
    }

    @Test
    fun fastFlingReturnToEndClearsDetachAndRepins() {
        val t = tracker()
        t.onUserScrollAway()
        // Fling started away from the end, then settled at the end on the
        // same frame isScrollInProgress flipped false — passive sample alone
        // would stay detached, so onPostFling reports onUserReachedEnd().
        t.onPositionSample(atEnd = false, isScrollInProgress = true, programmaticScroll = false)
        t.onUserReachedEnd()
        assertFalse(t.detachedByUser)
        assertTrue(t.stickyAtEnd)
        t.onPositionSample(atEnd = true, isScrollInProgress = false, programmaticScroll = false)
        assertTrue(t.stickyAtEnd)
        assertFalse(ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(true, hasNewBelow = true))
    }

    @Test
    fun localSendRepinsAndAPillTapIsAnExplicitRequest() {
        val t = tracker()
        t.onUserScrollAway()
        t.onLocalSend()
        assertTrue("the author is at the end by definition", t.stickyAtEnd)
        assertEquals(Action.FollowToBottom, ChatScrollFollowPolicy.onPillTapped().action)
        assertFalse(ChatScrollFollowPolicy.onPillTapped().hasNewBelow)
    }

    // ---- 问题 1: badge geometry and one counting vocabulary ---------------

    @Test
    fun oneDigitBadgeIsATrueCircleAndTwoDigitsAreACapsule() {
        assertEquals(18, CountBadgeSpec.HEIGHT_DP)
        assertEquals(18, CountBadgeSpec.MIN_WIDTH_DP)
        assertTrue(CountBadgeSpec.isCircle("1"))
        assertTrue(CountBadgeSpec.isCircle("7"))
        assertFalse(CountBadgeSpec.isCircle("12"))
        assertFalse(CountBadgeSpec.isCircle("99+"))
        // The property that actually makes it a circle: a single digit must
        // not be padded sideways (4–5 dp on a square frame is an ellipse).
        assertEquals(0, CountBadgeSpec.horizontalPaddingDp("1"))
        assertEquals("the capsule grows sideways", 5, CountBadgeSpec.horizontalPaddingDp("12"))
        assertEquals(5, CountBadgeSpec.horizontalPaddingDp("99+"))
        assertEquals(5, CountBadgeSpec.MULTI_DIGIT_H_PADDING_DP)
        assertEquals(11, CountBadgeSpec.fontSizeSp("1"))
    }

    @Test
    fun headerAndSubtitleCountTheSameRunningTurns() {
        val key = ConvKey(Source.Desktop, "cid-a")
        val hostRow = RunningSessionItem(source = "desktop", cid = "cid-a")
        // The host already reports the turn AND our local send is still in
        // flight: one turn, not two. This is the double count the header
        // used to show while the pane showed zero.
        assertEquals(1, HomeCounts.runningCount(listOf(hostRow), setOf(key)))
        // Local-only (just hit send, host has not answered yet): the pane
        // must see it too, which is the whole point of the shared function.
        assertEquals(1, HomeCounts.runningCount(emptyList(), setOf(key)))
        // A source-less host row is still one running turn.
        assertEquals(1, HomeCounts.runningCount(listOf(RunningSessionItem(source = "", cid = "cid-b")), emptySet()))
        // A source-less row for the same session folds into the sourced one.
        assertEquals(
            1,
            HomeCounts.runningCount(
                listOf(RunningSessionItem(source = "", cid = "cid-a"), hostRow),
                emptySet()
            )
        )
        assertEquals(0, HomeCounts.runningCount(emptyList(), emptySet()))
    }

    @Test
    fun rowDotMatchesTheSameRunningDefinition() {
        val key = ConvKey(Source.Desktop, "cid-a")
        assertTrue(HomeCounts.isRunning(key, listOf(RunningSessionItem("desktop", "cid-a")), emptySet()))
        assertTrue("a local send marks its own row", HomeCounts.isRunning(key, emptyList(), setOf(key)))
        assertTrue("a source-less host row matches by cid", HomeCounts.isRunning(key, listOf(RunningSessionItem("", "cid-a")), emptySet()))
        assertFalse(HomeCounts.isRunning(key, listOf(RunningSessionItem("desktop", "other")), emptySet()))
        assertEquals(0, HomeCounts.pendingCount(0, 0))
        assertEquals(3, HomeCounts.pendingCount(2, 1))
        assertEquals("negatives never produce a badge", 0, HomeCounts.pendingCount(-2, 0))
    }

    @Test
    fun theSheetDedupeUsesTheNormalizedHostReport() {
        // The 运行中的任务 sheet asked its own question ("is this conv in the
        // host's list?") with a bare `item.source == key.source.wire` and a
        // source drop, so "host reports it + this phone is still sending"
        // rendered twice. It now asks HomeCounts.
        val key = ConvKey(Source.Desktop, "cid-a")
        assertTrue(HomeCounts.hostReportsRunning(key, listOf(RunningSessionItem("desktop", "cid-a"))))
        assertTrue("a source-less row still covers the conversation", HomeCounts.hostReportsRunning(key, listOf(RunningSessionItem("", "cid-a"))))
        assertFalse(HomeCounts.hostReportsRunning(key, listOf(RunningSessionItem("desktop", "cid-b"))))
        assertFalse("a source string we do not know is not a match", HomeCounts.hostReportsRunning(key, listOf(RunningSessionItem("cli", "cid-a"))))
    }

    @Test
    fun sourceStringsAreComparedThroughFromWire() {
        // Every comparison of a frame's source string goes through
        // Source.fromWire, never `raw == wire`: an unknown spelling must not
        // match, and "the host did not say" must match everything.
        assertTrue(sourceMatches("", Source.Desktop))
        assertTrue(sourceMatches("desktop", Source.Desktop))
        assertFalse(sourceMatches("cli", Source.Desktop))
        assertFalse(sourceMatches("Desktop", Source.Desktop))
        // And the call sites that own the pending vocabulary use it.
        val store = File("src/main/java/com/example/agyandroid/compose/data/Store.kt")
            .readText().normalizeNewlines()
        assertTrue("pendingCards must normalize the source", !store.contains("permission.source == src.wire"))
        assertTrue("pendingLabel must normalize the source", !store.contains("it.source == src.wire) })"))
    }

    // ---- Source-shape gates: the structural half of both fixes ------------

    private fun sourceOf(relPath: String): String {
        val file = File("src/main/java/com/example/agyandroid/compose/$relPath")
        assertTrue("missing source $relPath", file.isFile)
        return file.readText().normalizeNewlines()
    }

    @Test
    fun chatListWiresTheFirstPixelNestedScrollGate() {
        val src = sourceOf("ui/ChatScreen.kt")
        assertTrue(
            "the LazyColumn must carry the pre-scroll hook",
            src.contains(".nestedScroll(chatNestedScroll)")
        )
        assertTrue("the hook must clear the pin unconditionally", src.contains("followTracker.onUserScrollAway()"))
        assertTrue("the hook must kill the in-flight follow", src.contains("cancelFollow()"))
        // The wiring, not just the pure function: the raw pre-scroll y is
        // passed through unmodified (an inverted `-available.y` here would
        // sail past the truth table above).
        assertTrue(
            "the hook must pass available.y itself",
            src.contains("ChatScrollFollowPolicy.isDragTowardHistory(mirrored, available.y)")
        )
        // ... and `mirrored` must come from the gesture's own source, not a
        // hardcoded UserInput that would unpin on flings too.
        assertTrue("the source must be mirrored, not assumed", src.contains("mirrorGestureSource(source)"))
        val mirror = src.substringAfter("internal fun mirrorGestureSource(", "")
        assertTrue(
            "only UserInput may mirror to UserInput",
            mirror.contains("source == NestedScrollSource.UserInput")
        )
        // A conversation shorter than the viewport can never be read up, so
        // it must not set the veto at all (that was the ghost-true path).
        assertTrue("only a list that can scroll back may unpin", src.contains("listState.canScrollForward"))
        // And the flag is cleared both directionally and when the gesture
        // ends, so no permanent veto can outlive the finger.
        assertTrue("dragging back toward the tail clears the veto", src.contains("available.y < 0f"))
        assertTrue("a finished gesture clears the veto", src.contains("onPostFling("))
        assertTrue("the bare Boolean must be gone", !src.contains("var programmaticFollow by remember"))
        assertTrue("follows must be single-flight", src.contains("followJob?.cancel()"))
        assertTrue("every follow must pass the second check", src.contains("canTakeOverFollow("))
        // The pill and the down button are explicit reader intent, so they
        // must force past the gate rather than merely animate the list.
        assertTrue(
            "pill/down button must re-pin and force",
            Regex("launchFollow\\(animate = true, force = true\\)").findAll(src).count() >= 2
        )
        assertTrue(
            "no signal handler may scroll directly any more",
            !Regex("runCatching \\{ listState\\.(animateScrollToItem|scrollToItem)\\(0\\) \\}").containsMatchIn(src)
        )
    }

    @Test
    fun oneRedReminderAndAGreenRunningDot() {
        val home = sourceOf("ui/HomeScreen.kt")
        assertTrue("全部会话 must not carry the pending dot", !home.contains("showDot = pending > 0"))
        assertTrue(
            "the stopwatch speaks green about running turns only",
            home.contains("dotColor = if (running > 0) palette.success else null")
        )
        assertTrue("the header count must come from HomeCounts", home.contains("HomeCounts.runningCount("))
        assertTrue("the old ad-hoc running count must be gone", !home.contains("state.activity?.running.orEmpty().forEach"))

        val today = sourceOf("ui/HomeTodayPane.kt")
        assertTrue("the section badge must use the shared CountBadge", today.contains("CountBadge("))
        assertTrue("the amber box badge must be gone", !today.contains(".background(palette.warning)"))
        assertTrue("the pane must read HomeCounts too", today.contains("HomeCounts.runningCount("))
        assertTrue(today.contains("HomeCounts.isRunning("))
        assertTrue("the subtitle must not count the host list raw", !today.contains("running = running.size"))

        // The sheet was the fourth copy of the vocabulary: its own host-key
        // set, built by hand, dropping source-less rows.
        val sheet = sourceOf("ui/RunningTasksSheet.kt")
        assertTrue(sheet.contains("HomeCounts.hostReportsRunning("))
        assertTrue("the hand-rolled host key set must be gone", !sheet.contains("val hostKeys"))
    }

    @Test
    fun sharedBadgePinsItsLineBoxAndCentres() {
        val chrome = sourceOf("ui/Chrome.kt")
        assertTrue(chrome.contains("fun CountBadge("))
        assertTrue("font padding must be off", chrome.contains("includeFontPadding = false"))
        assertTrue("the line box must follow the font size", chrome.contains("lineHeight = fontSize"))
        assertTrue("the digit must be centred", chrome.contains("contentAlignment = Alignment.Center"))
        assertTrue(chrome.contains("textAlign = TextAlign.Center"))
        assertTrue("single digit gets an exact square", chrome.contains("Modifier.width(CountBadgeSpec.HEIGHT_DP.dp)"))
        assertTrue("multi digit grows as a capsule", chrome.contains("Modifier.widthIn(min = CountBadgeSpec.MIN_WIDTH_DP.dp)"))
    }

    @Test
    fun retiredCliSourceStaysRetired() {
        // The v1.4.0 CLI removal landed before this branch; new UI code
        // must not reach for the data source it deleted.
        val uiFiles = File("src/main/java/com/example/agyandroid/compose")
            .walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
        val offenders = uiFiles
            .filter { it.readText().normalizeNewlines().contains("Source.Cli") }
            .map { it.name }
        assertTrue("Source.Cli is retired: $offenders", offenders.isEmpty())
    }
}
