package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.MessageSearchHit
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.tailCasFallbackCursor
import com.example.agyandroid.compose.ui.ChatFollowTracker
import com.example.agyandroid.compose.ui.ChatScrollFollowPolicy
import com.example.agyandroid.compose.ui.SingleChatRow
import com.example.agyandroid.compose.ui.findStep
import com.example.agyandroid.compose.ui.groupSearchHits
import com.example.agyandroid.compose.ui.mergeFindSeqs
import com.example.agyandroid.compose.ui.reverseIndexOfSeq
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.2.0 regression locks for the four device bugs plus the search UI's
 * pure helpers.
 *
 * The behaviour tests exercise the pure state machines directly. The
 * source-shape tests read `src/main` the way StaticGateTest does, because
 * these particular defects are structural — "the second load entry is
 * gone", "the composer row is no longer built inside ChatScreen" — and a
 * JVM test cannot compose a LazyColumn.
 */
class Phase9RegressionTest {

    private fun mainSources(): List<File> =
        File("src/main").walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .toList()

    private fun sourceOf(relPath: String): String {
        val file = File("src/main/java/com/example/agyandroid/compose/$relPath")
        assertTrue("missing source: $relPath", file.isFile)
        // The multi-line shape assertions below spell their needles with
        // plain "\n". A Windows checkout with core.autocrlf materializes
        // the file as CRLF, so match on the normalized text instead of
        // tying the gate to one machine's line endings.
        return file.readText().normalizeNewlines()
    }

    // -- Bug 1: one load entry, and a graceful cursor CAS --------------------

    @Test
    fun openChatDoesNotStartTheLoadItself() {
        val text = sourceOf("data/AppController.kt")
        val openChat = text.substringAfter("fun openChat(source: Source, cid: String) {")
            .substringBefore("\n    fun openSettings(")
        assertTrue("openChat must still push the chat route", openChat.contains("push(Screen.Chat("))
        assertFalse(
            "openChat must not call loadConversation: ChatScreen's single " +
                "LaunchedEffect(key) owns the first load (bug 1)",
            openChat.contains("loadConversation(")
        )
    }

    @Test
    fun exactlyOneLoadConversationCallSiteInTheScreens() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val calls = Regex("controller\\.loadConversation\\(").findAll(chat).count()
        assertEquals("ChatScreen must trigger the first load exactly once", 1, calls)
    }

    @Test
    fun fetchHistoryTailDegradesInsteadOfDroppingThePage() {
        val text = sourceOf("data/AppController.kt")
        val body = text.substringAfter("suspend fun fetchHistoryTail(")
            .substringBefore("fun retryLoad(")
        assertTrue(
            "fetchHistoryTail must consult the pure fallback decision",
            body.contains("tailCasFallbackCursor(")
        )
        assertTrue(
            "the degraded path must still persist the rows",
            body.contains("degradedCursor")
        )
        assertTrue(
            "the fill must resume from the cursor that won the race",
            body.contains("val fillBoundary = degradedCursor ?: existingCursor")
        )
    }

    @Test
    fun tailCasFallbackOnlyForgivesAConcurrentCursor() {
        val concurrent = 40L
        // A concurrent writer landed a cursor: degrade, fill from it.
        assertEquals(
            concurrent,
            tailCasFallbackCursor(
                rebuild = false, existingCursor = null,
                casCommitted = false, cursorAfterFailure = concurrent
            )
        )
        // Committed: nothing to fall back from.
        assertNull(
            tailCasFallbackCursor(
                rebuild = false, existingCursor = null,
                casCommitted = true, cursorAfterFailure = concurrent
            )
        )
        // Rebuild conflicts stay strict.
        assertNull(
            tailCasFallbackCursor(
                rebuild = true, existingCursor = null,
                casCommitted = false, cursorAfterFailure = concurrent
            )
        )
        // We already had a cursor: the strict rules own it.
        assertNull(
            tailCasFallbackCursor(
                rebuild = false, existingCursor = 10L,
                casCommitted = false, cursorAfterFailure = concurrent
            )
        )
        // Nobody wrote a cursor: a genuine rejection must surface.
        assertNull(
            tailCasFallbackCursor(
                rebuild = false, existingCursor = null,
                casCommitted = false, cursorAfterFailure = null
            )
        )
    }

    // -- Bug 2: sticky end-of-list follow ------------------------------------

    @Test
    fun insertionJumpAtTheTrueEndStillFollows() {
        // The reader is at the end; a row lands and Compose anchors the old
        // key, so the live position reads index 2, not scrolling.
        val tracker = ChatFollowTracker(initiallyAtEnd = true)
        tracker.noteTailInsert()
        val decision = ChatScrollFollowPolicy.decide(
            ChatScrollFollowPolicy.Signal.MaxSeqAdvanced,
            tracker.stickyAtEnd,
            isScrollInProgress = false,
            hasNewBelow = false
        )
        assertEquals(ChatScrollFollowPolicy.Action.FollowToBottom, decision.action)
        assertFalse(decision.hasNewBelow)
        // The post-insertion sample must not poison the marker.
        tracker.onPositionSample(atEnd = false, isScrollInProgress = false)
        assertTrue("an insertion-induced jump is not a read-up", tracker.stickyAtEnd)
    }

    @Test
    fun oneMessageScrollUpNeverStealsTheReader() {
        val tracker = ChatFollowTracker(initiallyAtEnd = true)
        // The reader drags up one row.
        tracker.onPositionSample(atEnd = false, isScrollInProgress = true)
        assertFalse(tracker.stickyAtEnd)
        tracker.noteTailInsert()
        val decision = ChatScrollFollowPolicy.decide(
            ChatScrollFollowPolicy.Signal.MaxSeqAdvanced,
            tracker.stickyAtEnd,
            isScrollInProgress = false,
            hasNewBelow = false
        )
        assertEquals(ChatScrollFollowPolicy.Action.ShowNewBelow, decision.action)
        assertTrue(decision.hasNewBelow)
    }

    @Test
    fun settlingAwayFromTheEndWithoutNewRowsIsAReadUp() {
        val tracker = ChatFollowTracker(initiallyAtEnd = true)
        tracker.onPositionSample(atEnd = false, isScrollInProgress = false)
        assertFalse(tracker.stickyAtEnd)
    }

    @Test
    fun returningToTheEndRepinsAndLocalSendRepins() {
        val tracker = ChatFollowTracker(initiallyAtEnd = true)
        tracker.onPositionSample(atEnd = false, isScrollInProgress = true)
        assertFalse(tracker.stickyAtEnd)
        // v1.4.1: that scrolling-away sample marks a gesture detach, and
        // a passive settled at-end frame may no longer re-pin it (the
        // silent re-pin was defect 6.2). Only the reader's own scroll
        // arriving at the end is a deliberate return.
        assertTrue("a scrolling-away sample is a user detach", tracker.detachedByUser)
        tracker.onPositionSample(atEnd = true, isScrollInProgress = false)
        assertFalse("a passive settled frame must not re-pin a detached reader", tracker.stickyAtEnd)
        tracker.onPositionSample(atEnd = true, isScrollInProgress = true)
        assertTrue("the reader's own scroll back clears the read-up state", tracker.stickyAtEnd)
        assertFalse(tracker.detachedByUser)

        val second = ChatFollowTracker(initiallyAtEnd = true)
        second.onPositionSample(atEnd = false, isScrollInProgress = true)
        second.onLocalSend()
        assertTrue("the reader is the author after sending", second.stickyAtEnd)
        // Optimistic user bubble + ThinkingRow push index > 0 before scrollToItem(0)
        // finishes: the pre-scroll sample must keep stickyAtEnd pinned (audit fix).
        second.onPositionSample(atEnd = false, isScrollInProgress = false)
        assertTrue("pre-scroll sample after local send must not clear stickyAtEnd", second.stickyAtEnd)
        // Programmatic auto-follow animation sets isScrollInProgress=true while
        // moving back to 0: must never be mistaken for a user drag.
        second.onPositionSample(atEnd = false, isScrollInProgress = true, programmaticScroll = true)
        assertTrue("programmatic follow animation must keep stickyAtEnd", second.stickyAtEnd)
        val decision = ChatScrollFollowPolicy.decide(
            ChatScrollFollowPolicy.Signal.MaxSeqAdvanced,
            second.stickyAtEnd,
            isScrollInProgress = false,
            hasNewBelow = true
        )
        assertEquals(ChatScrollFollowPolicy.Action.FollowToBottom, decision.action)
    }

    @Test
    fun midDragNeverStealsEvenAtTheEnd() {
        // v1.5.0 narrowed this case: a drag while the live sample has moved
        // the reader OFF the end still lights the pill (a genuine read-up
        // mid-stream), and it still never follows. The pinned-and-still-at-
        // end rubber band is the new Action.None branch, asserted in
        // ChatScrollFollowTest.rubberBandAtTheEndNeverFlashesThePill.
        val decision = ChatScrollFollowPolicy.decide(
            ChatScrollFollowPolicy.Signal.StreamGrew,
            stickyAtEnd = true,
            isScrollInProgress = true,
            hasNewBelow = false,
            atEnd = false
        )
        assertEquals(ChatScrollFollowPolicy.Action.ShowNewBelow, decision.action)
    }

    @Test
    fun prependAndRollbackNeverMoveTheReader() {
        for (signal in listOf(
            ChatScrollFollowPolicy.Signal.PrependOlder,
            ChatScrollFollowPolicy.Signal.ExternalBusyRollback
        )) {
            val decision = ChatScrollFollowPolicy.decide(
                signal, stickyAtEnd = true, isScrollInProgress = false, hasNewBelow = false
            )
            assertEquals(ChatScrollFollowPolicy.Action.None, decision.action)
            assertFalse(decision.hasNewBelow)
        }
    }

    @Test
    fun chatScreenUpdatesTheTrackerOnEverySignal() {
        val text = sourceOf("ui/ChatScreen.kt")
        assertTrue(
            "the insertion must be noted before the position sample",
            text.indexOf("followTracker.noteTailInsert()") <
                text.indexOf("followTracker.onPositionSample(")
        )
        assertTrue(
            "the follow decision must read the sticky marker, not the live atEnd",
            text.contains("followTracker.stickyAtEnd,\n                    userScrolling")
        )
    }

    // -- Bug 3: the top placeholder reserves the status bar ------------------

    @Test
    fun topPlaceholderReservesTheStatusBarInset() {
        val text = sourceOf("ui/ChatScreen.kt")
        assertTrue(
            "the 60 dp placeholder must carry statusBarsPadding (bug 3)",
            text.contains("Modifier.statusBarsPadding().height(60.dp)")
        )
        assertFalse(
            "a bare 60 dp spacer is the bug being fixed",
            Regex("Spacer\\(modifier = Modifier\\.height\\(60\\.dp\\)\\)").containsMatchIn(text)
        )
    }

    // -- Bug 4: the composer lives in its own file and protects the circle ---

    @Test
    fun composerIslandWasSplitOutOfChatScreen() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val island = sourceOf("ui/ComposerIsland.kt")
        assertFalse(
            "ChatScreen must no longer declare the composer island",
            chat.contains("fun ComposerIsland(")
        )
        assertTrue(
            "the island is now module-internal so the screen can call it",
            island.contains("internal fun ComposerIsland(")
        )
        assertTrue("the tool row moved with it", island.contains("private fun IslandToolRow("))
        assertTrue("the send circle moved with it", island.contains("private fun SendCircle("))
    }

    @Test
    fun sendCircleCannotBeSqueezedIntoAnEllipse() {
        val island = sourceOf("ui/ComposerIsland.kt")
        assertTrue(
            "the send circle must be requiredSize(36.dp) (bug 4)",
            island.contains(".requiredSize(36.dp)")
        )
        assertTrue(
            "the model capsule lives in a fill-weighted box so SendCircle stays flush right",
            island.contains("modifier = Modifier.weight(1f),\n            contentAlignment = Alignment.CenterStart")
        )
        assertTrue(
            "the model name must ellipsize instead of stretching",
            island.contains("overflow = TextOverflow.Ellipsis")
        )
        assertTrue(
            "the trailing cluster keeps its intrinsic width",
            island.contains("Modifier.wrapContentWidth(unbounded = false)")
        )
        assertTrue(
            "the tool row tightened its spacing",
            island.contains("horizontalArrangement = Arrangement.spacedBy(2.dp)")
        )
    }

    // -- P1.1 pure helpers ---------------------------------------------------

    private fun hit(cid: String, seq: Long, src: Source = Source.Desktop) = MessageSearchHit(
        source = src,
        cid = cid,
        seq = seq,
        messageId = "m$seq",
        role = "user",
        snippet = "…snippet…",
        matchStart = 2,
        matchEnd = 5
    )

    @Test
    fun hitsGroupByConversationKeepingOrder() {
        // Grouping is by cid: interleaved hits from three conversations fold
        // into three groups, in first-appearance order, each keeping its own
        // newest-first order.
        val groups = groupSearchHits(
            listOf(
                hit("b", 9), hit("a", 8), hit("b", 7), hit("c", 6)
            )
        )
        assertEquals(3, groups.size)
        assertEquals("b", groups[0].cid)
        assertEquals(2, groups[0].count)
        assertEquals(listOf(9L, 7L), groups[0].hits.map { it.seq })
        assertEquals("c", groups[2].cid)
        assertEquals(Source.Desktop, groups[2].hits.first().source)
    }

    @Test
    fun findStepWrapsInBothDirections() {
        assertEquals(1, findStep(0, 3, 1))
        assertEquals(0, findStep(2, 3, 1))
        assertEquals(2, findStep(0, 3, -1))
        assertEquals(0, findStep(0, 0, 1))
        assertEquals(0, findStep(5, 1, 1))
    }

    @Test
    fun findSeqsMergeDedupesAndKeepsOrder() {
        assertEquals(
            listOf(9L, 8L, 7L),
            mergeFindSeqs(listOf(9L, 8L), listOf(8L, 7L, 9L))
        )
        assertEquals(listOf(3L), mergeFindSeqs(listOf(0L, 3L), listOf(-1L)))
    }

    @Test
    fun reverseIndexMapsRowsToTheReverseList() {
        val rows = listOf(
            SingleChatRow(Message(id = "a", role = Role.User, seq = 1)),
            SingleChatRow(Message(id = "b", role = Role.Assistant, seq = 2)),
            SingleChatRow(Message(id = "c", role = Role.User, seq = 3))
        )
        assertEquals(2, reverseIndexOfSeq(rows, 1, streamOffset = 0))
        assertEquals(1, reverseIndexOfSeq(rows, 2, streamOffset = 0))
        assertEquals(0, reverseIndexOfSeq(rows, 3, streamOffset = 0))
        assertEquals(1, reverseIndexOfSeq(rows, 3, streamOffset = 1))
        assertNull(reverseIndexOfSeq(rows, 42, streamOffset = 0))
        assertNull(reverseIndexOfSeq(rows, 0, streamOffset = 0))
    }

    @Test
    fun findBarAndGlobalSearchAreWired() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val sessions = sourceOf("ui/SessionsScreen.kt")
        val ui = sourceOf("ui/SearchUi.kt")
        assertTrue(chat.contains("ChatFindBar("))
        assertTrue(chat.contains("controller.localCache\n                .searchInConversation("))
        assertTrue(sessions.contains("controller.localCache.searchGlobal("))
        assertTrue(sessions.contains("controller.openChatAtSeq("))
        assertTrue(ui.contains("fun rememberDebouncedQuery("))
    }

    // -- Static gate hygiene for every file this phase added -----------------

    @Test
    fun newSourcesStayClean() {
        val brand = Regex("(?i)\\\\balma\\\\b")
        val dbPath = Regex("(?i)(antigravity|brain|\\\\.gemini)[^\\n\"']*\\\\.db")
        val offenders = mainSources().filter { file ->
            val text = file.readText()
            brand.containsMatchIn(text) ||
                text.lowercase().contains("oauth") ||
                dbPath.containsMatchIn(text) ||
                text.any { it in '\u2600'..'\u27BF' }
        }.map { it.path }
        assertTrue("forbidden content in: $offenders", offenders.isEmpty())
    }
}
