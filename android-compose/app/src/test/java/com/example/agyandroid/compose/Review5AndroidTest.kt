package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * Review round 5 (legion board 1, items B / C / D):
 *  - B: a zombie pending send whose echo is stuck at the bottom forever
 *    (session 11111111, stale user echo at L1865 while the chat
 *    already reached L2553).
 *  - C: a transient "未连接" red line left over after a failed send.
 *  - D: the duplicate SERVER_DESKTOP_BUSY_QUEUED arms (one unreachable).
 */
class Review5AndroidTest {

    private val cid = "11111111"
    private val zombieText = "please verify in a new session"

    // ---- B: persistence shape.

    @Test
    fun storedPendingSendLegacyJsonDecodesWithoutNewStamps() {
        // A record written by the previous build: no createdAtMs / baseSeq.
        val legacy = BridgeJson.decodeFromString<StoredPendingSend>(
            """{"clientMessageId":"cm-1","text":"$zombieText","accepted":true}"""
        )
        assertEquals("cm-1", legacy.clientMessageId)
        assertTrue(legacy.accepted)
        assertEquals(0L, legacy.createdAtMs)
        assertEquals(0L, legacy.baseSeq)

        // Unknown keys from a newer build must never crash the prefs read.
        val future = BridgeJson.decodeFromString<StoredPendingSend>(
            """{"clientMessageId":"cm-2","accepted":true,"createdAtMs":17,"baseSeq":9,"nope":[1,2]}"""
        )
        assertEquals(17L, future.createdAtMs)
        assertEquals(9L, future.baseSeq)
    }

    @Test
    fun storedPendingSendRoundTripsTheStamps() {
        val stored = StoredPendingSend(
            clientMessageId = "cm-3", text = "hi", accepted = true,
            createdAtMs = 1_700_000_000_000L, baseSeq = 1865L
        )
        val back = BridgeJson.decodeFromString<StoredPendingSend>(BridgeJson.encodeToString(stored))
        assertEquals(1_700_000_000_000L, back.createdAtMs)
        assertEquals(1865L, back.baseSeq)
    }

    // ---- B: the retirement decision table.

    @Test
    fun consumedEchoRetiresOnlyForAcceptedSends() {
        // Accepted + echo replaced by history + not held by the queue.
        assertEquals(
            PendingRetire.Consumed,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = false,
                cmidInQueue = false, hostRunning = true, createdAtMs = 5_000, baseSeq = 10,
                historyMaxSeq = 12, lastAssistantAt = 0, textFollowedByStep = false, nowMs = 6_000
            )
        )
        // F5: the echo is also removed by an identity wipe, which clears
        // the store but not pendingSends. Without evidence that the
        // timeline moved on, a vanished echo is NOT a delivery.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = false,
                cmidInQueue = false, hostRunning = false, createdAtMs = 5_000, baseSeq = 100,
                historyMaxSeq = 100, lastAssistantAt = 0, textFollowedByStep = false, nowMs = 9_000_000
            )
        )
        // …but a consumed echo with the text visible above the baseline
        // still completes (no history row carries the cmid).
        assertEquals(
            PendingRetire.Consumed,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = false,
                cmidInQueue = false, hostRunning = false, createdAtMs = 5_000, baseSeq = 100,
                historyMaxSeq = 100, lastAssistantAt = 0, textFollowedByStep = true, nowMs = 9_000_000
            )
        )
        // Still held by the desktop-busy queue: the queue owns its text.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = false,
                cmidInQueue = true, hostRunning = false, createdAtMs = 5_000, baseSeq = 10,
                historyMaxSeq = 12, lastAssistantAt = 0, textFollowedByStep = true, nowMs = 9_000_000
            )
        )
        // Unaccepted: never dropped here — A06 hands it to the tray.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = false, snapshotValid = true, echoStillLocal = false,
                cmidInQueue = false, hostRunning = false, createdAtMs = 0, baseSeq = 0,
                historyMaxSeq = 2553, lastAssistantAt = 9_000, textFollowedByStep = true,
                nowMs = 9_000_000
            )
        )
    }

    @Test
    fun staleAcceptedRetiresOnlyWhenTheHostProvablyMovedOn() {
        val now = 10_000_000L
        // Same text above the baseline, followed by a newer step, and old
        // enough that the row cannot be a stale ack window.
        assertEquals(
            PendingRetire.StaleAccepted,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = now - 120_000, baseSeq = 1865,
                historyMaxSeq = 2553, lastAssistantAt = 0, textFollowedByStep = true, nowMs = now
            )
        )
        // F2: the same evidence on a send that left the phone seconds ago
        // is NOT retirement — the ack just landed, the history row may
        // still be in flight, and the host could still reject the turn.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = now - 2_000, baseSeq = 1865,
                historyMaxSeq = 2553, lastAssistantAt = 0, textFollowedByStep = true, nowMs = now
            )
        )
        // Legacy record (no clock) with the text proof.
        assertEquals(
            PendingRetire.StaleAccepted,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = 0, baseSeq = 0,
                historyMaxSeq = 2553, lastAssistantAt = 1_700_000_000_000L,
                textFollowedByStep = true, nowMs = 1_700_000_100_000L
            )
        )
        // F3: a legacy record with no clock and no text proof must NEVER be
        // retired — with baseSeq 0 "history advanced" is trivially true.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = 0, baseSeq = 0,
                historyMaxSeq = 2553, lastAssistantAt = 1_700_000_000_000L,
                textFollowedByStep = false, nowMs = 1_700_000_100_000L
            )
        )
        // Same text in history but nothing after it, and no row above the
        // baseline: the turn may still be running our send — keep.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = now - 120_000, baseSeq = 1865,
                historyMaxSeq = 1865, lastAssistantAt = 0, textFollowedByStep = false, nowMs = now
            )
        )
        // The trap in the old data: the same text sits EARLIER, but no
        // newer row exists, so nothing proves our send was consumed.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = now - 120_000, baseSeq = 0,
                historyMaxSeq = 0, lastAssistantAt = 0, textFollowedByStep = false, nowMs = now
            )
        )
    }

    @Test
    fun anOldIdenticalLineDoesNotRetireAFreshPending() {
        // F2 counterexample: "继续" was already sent long ago (seq 100) and
        // answered (101). The user sends "继续" again — baseSeq is the
        // newest known row, so the OLD line is below the baseline and can
        // never stand in for this send, even when the host reports idle.
        val history = listOf(
            Message(id = "old-u", role = Role.User, text = "继续", seq = 100),
            Message(id = "old-a", role = Role.Assistant, text = "好的", seq = 101),
        )
        val baseSeq = 2553L
        val textProof = historyTextFollowedByStep(history, "继续", sinceSeq = baseSeq)
        assertFalse("a row below the baseline is not proof", textProof)
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false,
                createdAtMs = 1_000, baseSeq = baseSeq,
                // Nothing newer than the baseline exists yet: the host
                // simply has not started this turn.
                historyMaxSeq = baseSeq, lastAssistantAt = 0,
                textFollowedByStep = textProof,
                nowMs = 1_000 + 10 * STALE_PENDING_MS
            )
        )
    }

    @Test
    fun staleAcceptedIsWindowedAndNeverFiresWhileRunningOrOnStaleSnapshots() {
        val now = 10_000_000L
        fun decide(ageMs: Long, running: Boolean?, valid: Boolean = true) =
            pendingRetireAction(
                accepted = true, snapshotValid = valid, echoStillLocal = true,
                cmidInQueue = false, hostRunning = running, createdAtMs = now - ageMs,
                baseSeq = 100, historyMaxSeq = 200, lastAssistantAt = now - 5_000,
                textFollowedByStep = false, nowMs = now
            )
        // Age alone does not decide anything: 30s is inside the window.
        assertEquals(PendingRetire.None, decide(ageMs = 30_000, running = false))
        assertEquals(PendingRetire.StaleAccepted, decide(ageMs = 120_000, running = false))
        assertEquals(PendingRetire.None, decide(ageMs = 120_000, running = true))
        // Unknown running (old bridge) is never idle.
        assertEquals(PendingRetire.None, decide(ageMs = 120_000, running = null))
        // Late / failed / partial snapshots retain every record.
        assertEquals(PendingRetire.None, decide(ageMs = 120_000, running = false, valid = false))
    }

    @Test
    fun historyTextMatchUsesTheNewestIdenticalLineAndNeedsANewerStep() {
        val history = listOf(
            Message(id = "a", role = Role.User, text = "继续", seq = 10),
            Message(id = "b", role = Role.Assistant, text = "好", seq = 11),
            Message(id = "c", role = Role.User, text = "继续", seq = 12),
        )
        // The newest "继续" has nothing after it → not proof.
        assertFalse(historyTextFollowedByStep(history, "继续"))
        assertTrue(
            historyTextFollowedByStep(
                history + Message(id = "d", role = Role.Assistant, text = "嗯", seq = 13),
                "继续"
            )
        )
        // Unknown text, blank text and an echo-only page never match.
        assertFalse(historyTextFollowedByStep(history, "从没说过"))
        assertFalse(historyTextFollowedByStep(history, "   "))
        assertFalse(historyTextFollowedByStep(emptyList(), "继续"))
        // F2: only rows ABOVE the send's baseline count, so an older
        // identical line (with its reply after it) proves nothing.
        assertFalse(historyTextFollowedByStep(history.take(2), "继续", sinceSeq = 11))
        assertFalse(historyTextFollowedByStep(history, "继续", sinceSeq = 12))
        assertTrue(historyTextFollowedByStep(history.take(2), "继续", sinceSeq = 9))
    }

    // ---- B: the zombie bubble actually disappears.

    @Test
    fun zombieEchoAtTheBottomIsClearedByStaleRetirement() {
        val store = ChatStore()
        val history = listOf(
            Message(id = "m-1865", role = Role.User, text = zombieText, seq = 1865),
            Message(id = "m-1866", role = Role.Assistant, text = "收到，我这就开", seq = 1866),
            Message(id = "m-2553", role = Role.User, text = "继续", seq = 2553),
        )
        store.setHistory(Source.Desktop, cid, history)
        // The restart rebuilds the echo from persistedPendingSends (seq 0).
        store.appendLocalUser(Source.Desktop, cid, zombieText, emptyList(), "cm-zombie")
        // Opening the chat refetches the same tail page: every row is
        // already known, so nothing consumes the echo — this is exactly
        // how the bubble survived forever before the fix.
        store.setHistory(Source.Desktop, cid, history)
        assertTrue(
            "premise: the zombie echo is still at the tail",
            store.conversation(Source.Desktop, cid).messages.any { it.id == "local:cm-zombie" }
        )

        val decision = pendingRetireAction(
            accepted = true, snapshotValid = true,
            echoStillLocal = true, cmidInQueue = false,
            hostRunning = false,
            createdAtMs = 0, baseSeq = 0,
            historyMaxSeq = 2553, lastAssistantAt = 0,
            textFollowedByStep = historyTextFollowedByStep(history, zombieText),
            nowMs = 1_700_000_100_000L
        )
        assertEquals(PendingRetire.StaleAccepted, decision)

        assertTrue(store.rollbackLocalEcho(Source.Desktop, cid, "cm-zombie", clearSending = false))
        val after = store.conversation(Source.Desktop, cid)
        assertFalse(
            "the seq-0 bubble must be gone",
            after.messages.any { it.id == "local:cm-zombie" }
        )
        assertFalse(after.unconfirmedEchoIds.contains("cm-zombie"))
        assertEquals(3, after.messages.size)
    }

    @Test
    fun acceptedPendingWithTheHostStillRunningKeepsItsEcho() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, cid, "在吗", emptyList(), "cm-run")
        val decision = pendingRetireAction(
            accepted = true, snapshotValid = true, echoStillLocal = true,
            cmidInQueue = false, hostRunning = true, createdAtMs = 1_000, baseSeq = 10,
            historyMaxSeq = 40, lastAssistantAt = 9_000, textFollowedByStep = true,
            nowMs = 9_000_000
        )
        assertEquals(PendingRetire.None, decision)
        assertTrue(store.conversation(Source.Desktop, cid).messages.any { it.id == "local:cm-run" })
    }

    // ---- C: transient red line.

    @Test
    fun transientConnectionErrorsAreRecognisedAndBusinessMessagesAreNot() {
        assertTrue(isTransientConnError("未连接"))
        assertTrue(isTransientConnError("连接尚未完成握手"))
        assertTrue(isTransientConnError("发送队列已满或连接正在关闭"))
        assertTrue(isTransientConnError("连接已关闭 (1006)"))
        assertTrue(isTransientConnError("  未连接  "))
        // Cold-start public line: no route answered on first probe, the
        // probe timed out, or the pinned line refused — same stale class.
        assertTrue(isTransientConnError("没有线路应答 · ADB 127.0.0.1:18766 连不上：宿主机这个端口没有人在听（桥接没起，或 adb reverse 没做）。执行 adb reverse tcp:18766 tcp:18766，或把这里的端口改成 agy-bridge 实际监听的那个（connect refused）"))
        assertTrue(isTransientConnError("没有线路应答：宿主机没起来，或地址、网络不对（connect timed out）"))
        assertTrue(isTransientConnError("探测超时"))
        assertTrue(isTransientConnError("锁定的线路 公网 连不上：connect timed out"))

        assertFalse(isTransientConnError(""))
        assertFalse(isTransientConnError("有消息未确认送达，已放入待恢复区，请核对后手动恢复重发"))
        assertFalse(isTransientConnError("撤回请求发送失败，排队消息还在，可重试"))
        assertFalse(isTransientConnError("发送超时，宿主机没有响应"))
        assertFalse(isTransientConnError("读取失败"))
        assertFalse(isTransientConnError("宿主机拒绝了这次发送"))
    }

    @Test
    fun clearTransientErrorsKeepsBusinessMessages() {
        val store = ChatStore()
        store.setConvErr(Source.Desktop, "a", "未连接")
        store.setConvErr(Source.Desktop, "b", "有消息未确认送达，已放入待恢复区，请核对后手动恢复重发")
        store.open(Source.Desktop, "c")
        store.setConvErr(Source.Desktop, "c", "连接尚未完成握手")

        store.clearTransientConvErrs(::isTransientConnError)

        assertEquals("", store.conversation(Source.Desktop, "a").err)
        assertEquals(
            "有消息未确认送达，已放入待恢复区，请核对后手动恢复重发",
            store.conversation(Source.Desktop, "b").err
        )
        assertEquals("", store.conversation(Source.Desktop, "c").err)
    }

    @Test
    fun coldStartRouteErrorsClearButBusinessErrorsSurvive() {
        val store = ChatStore()
        store.setConvErr(Source.Desktop, "cold", "没有线路应答 · ADB 127.0.0.1:18766 连不上")
        store.setConvErr(Source.Desktop, "slow", "探测超时")
        store.setConvErr(Source.Desktop, "locked", "锁定的线路 公网 连不上：connect timed out")
        store.setConvErr(Source.Desktop, "biz", "宿主机拒绝了这次发送")

        store.clearTransientConvErrs(::isTransientConnError)

        assertEquals("", store.conversation(Source.Desktop, "cold").err)
        assertEquals("", store.conversation(Source.Desktop, "slow").err)
        assertEquals("", store.conversation(Source.Desktop, "locked").err)
        assertEquals("宿主机拒绝了这次发送", store.conversation(Source.Desktop, "biz").err)
    }

    // ---- C / D: the wiring that makes the above reachable.

    private fun mainSource(rel: String): String {
        val f = File("src/main/java/com/example/agyandroid/compose/$rel")
        assertTrue("missing $rel", f.isFile)
        // Same CRLF trap as Phase9RegressionTest: a Windows checkout writes
        // these files with \r\n, so match on normalized text.
        return f.readText().normalizeNewlines()
    }

    @Test
    fun submitClearsTheErrorAndAckAndReconnectClearTransientOnes() {
        val controller = mainSource("data/AppController.kt")
        // F1: a successful submit clears only the transient red line — the
        // business messages (recovery tray hint, desktop-wait timeout,
        // withdraw failures) must survive it.
        val submitBody = controller.substringAfter("fun submit(source: Source")
            .substringBefore("private fun clearTransientConvErr(")
        assertTrue(
            "submit must clear the stale line through the guarded helper",
            submitBody.contains("clearTransientConvErr(source, cid)")
        )
        assertFalse(
            "submit must not wipe every business hint with an unconditional clear",
            submitBody.contains("store.setConvErr(source, cid, \"\")")
        )
        // prompt_ack and the Online transition go through the guarded clear.
        assertTrue(controller.contains("private fun clearTransientConvErr("))
        assertTrue(controller.contains("clearTransientConvErr(source, frame.cid)"))
        assertTrue(controller.contains("store.clearTransientConvErrs(::isTransientConnError)"))
        // Reconcile applies the stale-retire path with a real echo rollback.
        assertTrue(controller.contains("pendingRetireAction("))
        assertTrue(controller.contains("PendingRetire.StaleAccepted"))
        assertTrue(controller.contains("store.rollbackLocalEcho(key.source, key.cid, cmid, clearSending = false)"))
        // The stamps are written and restored, not just declared.
        assertTrue(controller.contains("createdAtMs = System.currentTimeMillis()"))
        // v1.4.0 review: the baseline is the MAX of the store and what the
        // cache already knows (a durable sync can land before the merge), not
        // the store alone — see GhostEchoTest.sendBaselineTakesTheHigherOfStoreAndCache.
        assertTrue(controller.contains("baseSeq = echoBaseSeq("))
        assertTrue(controller.contains("storeMaxSeq = conv.messages.maxOfOrNull { it.seq } ?: 0L"))
        assertTrue(controller.contains("cacheMaxSeq = knownMaxSeq[key] ?: 0L"))
        assertTrue(controller.contains("createdAtMs = stored.createdAtMs"))
        assertTrue(controller.contains("baseSeq = stored.baseSeq"))
    }

    @Test
    fun fillIncrementalClearsTransientErrAfterSuccessfulPull() {
        val controller = mainSource("data/AppController.kt")
        val start = controller.indexOf("private suspend fun fillIncremental(")
        assertTrue(start >= 0)
        val end = controller.indexOf("fun onForegroundResumed(", start)
        assertTrue(end > start)
        val body = controller.substring(start, end)
        // A successful incremental pull (even one carrying zero new rows)
        // must drop the cold-start route red line through the guarded
        // helper — it is not a submit, so no unconditional wipe either.
        assertTrue(
            "fillIncremental must clear the stale cold-start line after a successful pull",
            body.contains("clearTransientConvErr(source, cid)")
        )
    }

    @Test
    fun trayOnlyForTheBranchThatCouldReallyLoseWords() {
        // Text proof ⇒ the words are visibly in history ⇒ the zombie just
        // disappears, no recovery card.
        assertFalse(retiredSendNeedsTray(textFollowedByStep = true))
        // Pure "timeline moved on" ⇒ nothing proves delivery ⇒ park first.
        assertTrue(retiredSendNeedsTray(textFollowedByStep = false))

        val controller = mainSource("data/AppController.kt")
        val start = controller.indexOf("if (retire == PendingRetire.StaleAccepted) {")
        assertTrue("stale-retire arm must exist", start > 0)
        val arm = controller.substring(start, controller.indexOf("continue", start))
        val parked = arm.indexOf("parkRecovered(key, cmid, pending.text, pending.attachments, pending.steer)")
        val cleared = arm.indexOf("store.rollbackLocalEcho(")
        assertTrue("the tray must receive the unparkable send", parked >= 0)
        assertTrue("the echo must be cleared too", cleared >= 0)
        assertTrue("park FIRST, then clear — never silently drop", parked < cleared)
        assertTrue(
            "parking is gated on the text proof",
            arm.contains("if (retiredSendNeedsTray(textProof))")
        )
        // F2/F3 evidence wiring: the text match is baseline-relative.
        assertTrue(
            controller.contains("historyTextFollowedByStep(history, pending.text, sinceSeq = pending.baseSeq)")
        )
    }

    @Test
    fun duplicateBusyQueuedBranchIsGoneAndTheMergedOneDoesBothJobs() {
        val controller = mainSource("data/AppController.kt")
        val arms = Regex("""SERVER_DESKTOP_BUSY_QUEUED ->""").findAll(controller).count()
        assertEquals("exactly one SERVER_DESKTOP_BUSY_QUEUED arm", 1, arms)

        val start = controller.indexOf("SERVER_DESKTOP_BUSY_QUEUED ->")
        val arm = controller.substring(start, controller.indexOf("SERVER_DESKTOP_QUEUE_CLEARED", start))
        assertTrue("pending cleanup survives", arm.contains("pendingSends[key]?.remove(frame.clientMessageId)"))
        assertTrue("persisted deletion survives", arm.contains("persistPendingSends()"))
        assertTrue("pre version captured", arm.contains("queuePreVersion = convBefore.queueVersion"))
        assertTrue("pre epoch captured", arm.contains("queuePreEpoch = convBefore.queueEpoch"))
    }
}
