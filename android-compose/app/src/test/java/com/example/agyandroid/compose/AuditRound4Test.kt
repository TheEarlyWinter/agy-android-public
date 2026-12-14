package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AuditRound4Test {

    // ---- A03 round 4: total_seq presence is the unknown/confirmed line.
    @Test
    fun historyTotalSeqMissingDecodesToUnknownExplicitZeroToZero() {
        val missing = BridgeJson.decodeFromString<HistoryResponse>(
            """{"source":"desktop","cid":"c1","messages":[]}"""
        )
        assertNull(missing.totalSeq)
        val explicitZero = BridgeJson.decodeFromString<HistoryResponse>(
            """{"source":"desktop","cid":"c1","messages":[],"total_seq":0}"""
        )
        assertEquals(0L, explicitZero.totalSeq)
        val explicit = BridgeJson.decodeFromString<HistoryResponse>(
            """{"source":"desktop","cid":"c1","messages":[],"total_seq":135}"""
        )
        assertEquals(135L, explicit.totalSeq)
    }

    @Test
    fun tailCursorActionWithUnknownTotalNeverAdvancesOrRebuilds() {
        // Missing total_seq: display/feed only — never a confirmed reset,
        // never a cursor write.
        assertEquals(TailCursorAction.KeepAndFill, tailCursorAction(350, null, 0))
        assertEquals(TailCursorAction.KeepAndFill, tailCursorAction(350, null, 80))
        assertEquals(TailCursorAction.KeepAndFill, tailCursorAction(null, null, 80))
        // Confirmed zero against held history stays the rebuild trigger.
        assertEquals(TailCursorAction.Rebuild, tailCursorAction(350, 0L, 0))
    }

    @Test
    fun unknownTotalIntervalCollectsButNeverCompletesOrResets() = runBlocking {
        val msgs = (301L..305L).map {
            Message(id = "m-$it", role = Role.Assistant, text = "x$it", seq = it)
        }
        val page = HistoryResponse(
            source = "desktop", cid = "c", messages = msgs, totalSeq = null
        )
        val result = fetchIncrementalInterval(oldBoundary = 300) { _, _ -> page }
        assertFalse(result.staleBaseline)
        assertFalse(result.complete)
        assertFalse(result.totalKnown)
        assertEquals(300L, result.lockedUpper)
        assertEquals((301L..305L).toList(), result.messages.map { it.seq })

        // Empty page + unknown total + positive boundary: NOT a reset.
        val emptyUnknown = fetchIncrementalInterval(oldBoundary = 300) { _, _ ->
            HistoryResponse(source = "desktop", cid = "c", messages = emptyList(), totalSeq = null)
        }
        assertFalse(emptyUnknown.staleBaseline)
        assertFalse(emptyUnknown.complete)
        assertFalse(emptyUnknown.totalKnown)
    }

    @Test
    fun confirmedEmptyThenRegrowthThroughIntervalFetcher() = runBlocking {
        // Explicit zero: stale (rebuild owns the replacement).
        val reset = fetchIncrementalInterval(oldBoundary = 350) { _, _ ->
            HistoryResponse(source = "desktop", cid = "c", messages = emptyList(), totalSeq = 0L)
        }
        assertTrue(reset.staleBaseline)
        // Rebuild landed the empty timeline (cursor 0); host regrows.
        val regrown = fetchIncrementalInterval(oldBoundary = 0) { since, before ->
            var all = (1..4).map { Message(id = "n-$it", role = Role.Assistant, text = "新$it", seq = it.toLong()) }
            if (since > 0) all = all.filter { it.seq > since }
            if (before > 0) all = all.filter { it.seq < before }
            HistoryResponse(source = "desktop", cid = "c", messages = all, totalSeq = 4L)
        }
        assertTrue(regrown.complete)
        assertEquals((1L..4L).toList(), regrown.messages.map { it.seq })
    }

    // ---- A06 round 4: decision table for the three named regressions.
    @Test
    fun reconcileDecisionLateSnapshotUnknownRunningIncomplete() {
        // Late snapshot modelling: caller passes snapshotValid=false when
        // epoch/connGen/identity moved mid-fetch. Nothing finalizes.
        assertEquals(
            PendingReconcile.Keep,
            pendingReconcileAction(accepted = true, confirmedInHistory = false, hostRunning = false, snapshotValid = false)
        )
        // running=null on a complete snapshot: unknown is not idle.
        assertEquals(
            PendingReconcile.Keep,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = null, snapshotValid = true)
        )
        // Incomplete snapshot with missing echo: retain, never Complete.
        assertEquals(
            PendingReconcile.Keep,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = false, snapshotValid = false)
        )
        // The only RestoreUnknown path: valid + complete + explicit idle.
        assertEquals(
            PendingReconcile.RestoreUnknown,
            pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = false, snapshotValid = true)
        )
        // The only Complete path: valid snapshot, echo consumed by history.
        assertEquals(
            PendingReconcile.Complete,
            pendingReconcileAction(accepted = false, confirmedInHistory = true, hostRunning = null, snapshotValid = true)
        )
    }

    // ---- A16 round 4 source gates.
    private fun mainFile(rel: String): String {
        val f = File("src/main/java/com/example/agyandroid/compose/$rel")
        assertTrue("missing $rel", f.isFile)
        return f.readText()
    }

    @Test
    fun perConnectionContextAndStartFenceWiringPresent() {
        val ws = mainFile("data/WsClient.kt")
        assertTrue(ws.contains("class SessionCtx"))
        assertTrue(ws.contains("activeSession === ctx"))
        assertFalse("shared sessionGen field must be gone", ws.contains("private var sessionGen"))
        assertTrue(ws.contains("onFrame?.invoke(ctx.generation, frame)"))
        val controller = mainFile("data/AppController.kt")
        assertTrue(controller.contains("captureWriteFence()"))
        assertTrue(controller.contains("snapshotValid = snapshotValid"))
        assertFalse(
            "ordinary tail must not write the captured cursor back",
            controller.contains("saveMessagesAndCursor(source, cid, page.messages, existingCursor!!)")
        )
        val cache = mainFile("data/LocalCache.kt")
        assertTrue(cache.contains("fun captureWriteFence()"))
    }
}
