package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AuditRound3Test {

    // ---- A06 round 3: incomplete snapshots never declare sends unknown.
    @Test
    fun reconcileKeepsEverythingOnIncompleteSnapshot() {
        assertEquals(
            PendingReconcile.Keep,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = false, snapshotValid = false)
        )
        assertEquals(
            PendingReconcile.Keep,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = null, snapshotValid = false)
        )
        // Incomplete snapshot: even a missing echo proves nothing (round 4).
        assertEquals(
            PendingReconcile.Keep,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = null, snapshotValid = false)
        )
        // Complete snapshot + idle host: unknown (parked, not resent).
        assertEquals(
            PendingReconcile.RestoreUnknown,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = false, snapshotValid = true)
        )
        // Complete snapshot + unknown running (null): NOT idle, retain.
        assertEquals(
            PendingReconcile.Keep,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = null, snapshotValid = true)
        )
    }

    @Test
    fun recoveredTrayKeepsEveryDisplacedSendPerItem() {
        val store = ChatStore()
        val a = RecoveredSend("cmid-1", "第一条", listOf(Attachment("a1", "one.png", "content://1")))
        val b = RecoveredSend("cmid-2", "第二条", emptyList(), steer = true)
        store.addRecoveredSends(Source.Desktop, "c1", listOf(a, b))
        store.addRecoveredSends(Source.Desktop, "c1", listOf(a)) // dedup by id
        var conv = store.conversation(Source.Desktop, "c1")
        assertEquals(listOf("cmid-1", "cmid-2"), conv.recoveredSends.map { it.clientMessageId })

        // Taking one leaves the other untouched, text AND picks intact.
        assertEquals(a, store.takeRecoveredSend(Source.Desktop, "c1", "cmid-1"))
        conv = store.conversation(Source.Desktop, "c1")
        assertEquals(listOf(b), conv.recoveredSends)
        assertNull(store.takeRecoveredSend(Source.Desktop, "c1", "cmid-1"))
        assertEquals(b, store.takeRecoveredSend(Source.Desktop, "c1", "cmid-2"))
        assertTrue(store.conversation(Source.Desktop, "c1").recoveredSends.isEmpty())
    }

    // ---- A03 round 3: confirmed-empty vs legacy-missing total.
    private fun hostPage(total: Int, messages: List<Message>): HistoryResponse =
        HistoryResponse(source = "desktop", cid = "c", messages = messages, running = false, totalSeq = total.toLong())

    @Test
    fun confirmedEmptyHistoryIsStaleBaselineNotNothingNew() = runBlocking {
        val result = fetchIncrementalInterval(oldBoundary = 350) { _, _ ->
            hostPage(0, emptyList())
        }
        assertTrue(result.staleBaseline)
        assertEquals(0L, result.lockedUpper)
    }

    @Test
    fun legacyMissingTotalWithMessagesIsNotEmptyReset() = runBlocking {
        val msgs = (301L..305L).map { Message(id = "m-$it", role = Role.Assistant, text = "x$it", seq = it) }
        val result = fetchIncrementalInterval(oldBoundary = 300) { _, _ -> hostPage(0, msgs) }
        assertFalse(result.staleBaseline)
    }

    @Test
    fun oldHistoryToConfirmedEmptyToRegrownSequence() = runBlocking {
        // Phase 1: boundary 350, host now confirms empty history.
        val reset = fetchIncrementalInterval(oldBoundary = 350) { _, _ -> hostPage(0, emptyList()) }
        assertTrue(reset.staleBaseline)
        // Phase 2 (rebuild committed the empty timeline): boundary 0,
        // host regrew to 5. The interval fetch must deliver exactly 1..5.
        val regrown = fetchIncrementalInterval(oldBoundary = 0) { since, before ->
            var all = (1..5).map { Message(id = "n-$it", role = Role.Assistant, text = "新$it", seq = it.toLong()) }
            if (since > 0) all = all.filter { it.seq > since }
            if (before > 0) all = all.filter { it.seq < before }
            hostPage(5, all)
        }
        assertTrue(regrown.complete)
        assertEquals((1L..5L).toList(), regrown.messages.map { it.seq })
        assertEquals(5L, regrown.lockedUpper)
    }

    @Test
    fun tailCursorPolicyDistinguishesResetJumpAndFresh() {
        // Confirmed empty against an existing cursor -> rebuild.
        assertEquals(TailCursorAction.Rebuild, tailCursorAction(350, 0, 0))
        // Fresh install, empty page: ordinary advance (nothing to reset).
        assertEquals(TailCursorAction.Advance, tailCursorAction(null, 0, 0))
        assertEquals(TailCursorAction.Advance, tailCursorAction(0, 0, 0))
        // Behind by more than a page: display only, fill owns the cursor.
        assertEquals(TailCursorAction.KeepAndFill, tailCursorAction(10, 300, 80))
        // Legacy missing total (0) but messages present: not a reset.
        assertEquals(TailCursorAction.Advance, tailCursorAction(350, 0, 3))
        // Caught up: advance is a no-op write of the same value.
        assertEquals(TailCursorAction.Advance, tailCursorAction(300, 300, 0))
        assertEquals(TailCursorAction.Advance, tailCursorAction(null, 300, 80))
    }

    @Test
    fun coldStartBehindMoreThanOnePageFillsWholeInterval() = runBlocking {
        // Page semantics of the bridge: since -> newest 80 of the tail.
        val result = fetchIncrementalInterval(oldBoundary = 10) { since, before ->
            var all = (1..300).map { Message(id = "m-$it", role = Role.Assistant, text = "x$it", seq = it.toLong()) }
            if (since > 0) all = all.filter { it.seq > since }
            if (before > 0) all = all.filter { it.seq < before }
            if (all.size > 80) all = all.takeLast(80)
            hostPage(300, all)
        }
        assertTrue(result.complete)
        assertEquals(300L, result.lockedUpper)
        assertEquals((11L..300L).toList(), result.messages.map { it.seq })
    }

    // ---- A16 round 3 source gates.
    private fun mainFile(rel: String): String {
        val f = File("src/main/java/com/example/agyandroid/compose/$rel")
        assertTrue("missing $rel", f.isFile)
        return f.readText()
    }

    @Test
    fun connectionAndIdentityFencingWiringPresent() {
        val ws = mainFile("data/WsClient.kt")
        assertTrue(ws.contains("clearSubscribeTarget"))
        assertTrue(ws.contains("onFrame?.invoke(ctx.generation, frame)"))
        val controller = mainFile("data/AppController.kt")
        assertTrue(controller.contains("ws.stop()"))
        assertTrue(controller.contains("connGen != ws.connectionGeneration()"))
        assertTrue(controller.contains("captureWriteFence()"))
        assertTrue(controller.contains("parkRecovered"))
        assertTrue(controller.contains("snapshotValid = snapshotValid"))
    }
}
