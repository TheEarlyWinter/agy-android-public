package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.CLIENT_CANCEL_QUEUED
import com.example.agyandroid.compose.data.ClientFrame
import com.example.agyandroid.compose.data.QueuedSend
import com.example.agyandroid.compose.data.SERVER_DESKTOP_BUSY_QUEUED
import com.example.agyandroid.compose.data.SERVER_DESKTOP_QUEUE_CLEARED
import com.example.agyandroid.compose.data.AppPrefs
import com.example.agyandroid.compose.data.QueuedItemFrame
import com.example.agyandroid.compose.data.SERVER_PROMPT_ACK
import com.example.agyandroid.compose.data.SERVER_QUEUE_CANCEL_RESULT
import com.example.agyandroid.compose.data.SERVER_QUEUE_SNAPSHOT
import com.example.agyandroid.compose.data.StoredQueuedSend
import com.example.agyandroid.compose.data.ServerFrame
import com.example.agyandroid.compose.data.Source
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Phase 10, step 10.5.2: the desktop-busy queue on the wire and in the store.
class QueueProtocolTest {

    private val cid = "c1"

    private fun sourceOf(relPath: String): String =
        File("src/main/java/com/example/agyandroid/compose/$relPath").readText()

    private fun echoThenQueue(store: ChatStore, queueId: String = "q1", text: String = "跑一下测试") {
        store.appendLocalUser(Source.Desktop, cid, text, listOf("content://pick/1"), "m1")
        store.setSending(Source.Desktop, cid, true)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_BUSY_QUEUED,
                source = "desktop",
                cid = cid,
                clientMessageId = "m1",
                text = text,
                queueId = queueId,
                images = listOf("att-1"),
                reason = "desktop_running_step",
                atMs = 1_000
            )
        )
    }

    // -- wire format ---------------------------------------------------------

    @Test
    fun busyQueuedFrameParsesEveryField() {
        val json = """
            {"type":"desktop_busy_queued","source":"desktop","cid":"c1","messageId":"",
             "text":"跑一下测试","clientMessageId":"m1","queueId":"q1",
             "images":["att-1","att-2"],"reason":"desktop_pending_tool","atMs":1700000000000}
        """.trimIndent()
        val frame = BridgeJson.decodeFromString<ServerFrame>(json)
        assertEquals(SERVER_DESKTOP_BUSY_QUEUED, frame.type)
        assertEquals("q1", frame.queueId)
        assertEquals("m1", frame.clientMessageId)
        assertEquals("跑一下测试", frame.text)
        assertEquals(listOf("att-1", "att-2"), frame.images)
        assertEquals("desktop_pending_tool", frame.reason)
        assertEquals(1_700_000_000_000L, frame.atMs)
    }

    @Test
    fun queueClearedFrameParsesTheClearingReason() {
        val json = """
            {"type":"desktop_queue_cleared","source":"desktop","cid":"c1","queueId":"q1","reason":"canceled"}
        """.trimIndent()
        val frame = BridgeJson.decodeFromString<ServerFrame>(json)
        assertEquals(SERVER_DESKTOP_QUEUE_CLEARED, frame.type)
        assertEquals("q1", frame.queueId)
        assertEquals("canceled", frame.reason)
        assertTrue("an older bridge omits the images array", frame.images.isEmpty())
    }

    @Test
    fun olderBridgeFramesStillDecode() {
        // A bridge that predates phase 10 sends neither queueId nor reason.
        val retired = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"desktop_queue_cleared","source":"desktop","cid":"c1"}"""
        )
        assertEquals(SERVER_DESKTOP_QUEUE_CLEARED, retired.type)
        assertEquals("", retired.queueId)
        assertEquals("", retired.reason)
        assertTrue(retired.images.isEmpty())

        val busy = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"desktop_busy_queued","cid":"c1","text":"hi"}"""
        )
        assertEquals("", busy.queueId)
        assertEquals("hi", busy.text)
    }

    @Test
    fun unknownFieldsFromANewerBridgeAreIgnored() {
        val frame = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"desktop_busy_queued","cid":"c1","queueId":"q1","somethingNew":42}"""
        )
        assertEquals("q1", frame.queueId)
    }

    @Test
    fun cancelQueuedUpstreamFrameCarriesOnlyWhatItNeeds() {
        val text = BridgeJson.encodeToString(
            ClientFrame.serializer(),
            ClientFrame(type = CLIENT_CANCEL_QUEUED, source = "desktop", cid = cid, queueId = "q1")
        )
        assertTrue(text.contains("\"type\":\"cancel_queued\""))
        assertTrue(text.contains("\"queueId\":\"q1\""))
        assertTrue(text.contains("\"source\":\"desktop\""))
        assertTrue(text.contains("\"cid\":\"c1\""))
        assertFalse("an empty draft must not be sent upstream", text.contains("\"text\""))
        assertFalse(text.contains("\"images\""))
        assertFalse(text.contains("\"force\""))
    }

    @Test
    fun aPromptFrameCanStillCarryAQueueId() {
        val text = BridgeJson.encodeToString(
            ClientFrame.serializer(),
            ClientFrame(
                type = "prompt", source = "desktop", cid = cid, text = "hi",
                force = true, clientMessageId = "m1", queueId = "q1"
            )
        )
        assertTrue(text.contains("\"queueId\":\"q1\""))
        assertTrue(text.contains("\"force\":true"))
    }

    // -- store transitions ---------------------------------------------------

    @Test
    fun enqueuingDropsTheEchoAndKeepsTheContent() {
        val store = ChatStore()
        echoThenQueue(store)
        val conv = store.conversation(Source.Desktop, cid)
        assertTrue(
            "the optimistic echo must not linger as history",
            conv.messages.none { it.id == "local:m1" }
        )
        assertFalse("the send button is not stuck busy", conv.sending)
        assertTrue(conv.unconfirmedEchoIds.isEmpty())
        assertEquals(1, conv.queuedSends.size)
        val item = conv.queuedSends.first()
        assertEquals("q1", item.queueId)
        assertEquals("m1", item.clientMessageId)
        assertEquals("跑一下测试", item.text)
        assertEquals(listOf("att-1"), item.images)
        assertEquals("desktop_running_step", item.reason)
        assertEquals(1_000L, item.atMs)
    }

    @Test
    fun enqueuingIsIdempotentPerQueueId() {
        val store = ChatStore()
        echoThenQueue(store)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_BUSY_QUEUED, source = "desktop", cid = cid,
                clientMessageId = "m1", text = "跑一下测试", queueId = "q1"
            )
        )
        assertEquals(1, store.conversation(Source.Desktop, cid).queuedSends.size)
    }

    @Test
    fun cancelHandsTheTextAndPicturesBack() {
        val store = ChatStore()
        echoThenQueue(store)
        val item = store.takeQueuedSend(Source.Desktop, cid, "q1")
        assertNotNull(item)
        assertEquals("跑一下测试", item?.text)
        assertEquals(listOf("att-1"), item?.images)
        assertTrue(
            "the queue row goes once it is withdrawn",
            store.conversation(Source.Desktop, cid).queuedSends.isEmpty()
        )
        assertNull("nothing to hand back twice", store.takeQueuedSend(Source.Desktop, cid, "q1"))
    }

    @Test
    fun cancelRestoresTextAndPicturesOnTheControllerPath() {
        // Review fix 2: the tap only marks 撤回中 and sends the frame; the
        // local row is retired (and the draft restored) only when the
        // bridge confirms — never optimistically on click.
        val text = sourceOf("data/AppController.kt")
        val body = text.substringAfter("fun cancelQueuedSend(")
            .substringBefore("fun forceQueuedSend(")
        assertTrue("cancel must mark withdrawing first", body.contains("markQueuedWithdrawing"))
        assertTrue("cancel must send the withdraw frame", body.contains("trySendCancelQueued"))
        assertFalse(
            "cancel must not drop the local row before confirmation",
            body.contains("takeQueuedSend")
        )
        assertTrue(
            "the confirmation path restores the draft",
            text.contains("SERVER_QUEUE_CANCEL_RESULT")
        )
        val restore = text.substringAfter("private fun restoreQueuedToComposer(")
            .substringBefore("\n    fun ")
        assertTrue("the text goes back into the draft", restore.contains("onDraftChanged(source, cid, item.text)"))
        assertTrue("the pictures go back too", restore.contains("setAttachments"))
    }

    @Test
    fun dispatchedReceiptLeavesNoResidue() {
        val store = ChatStore()
        echoThenQueue(store)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_QUEUE_CLEARED, source = "desktop", cid = cid,
                queueId = "q1", reason = "dispatched", atMs = 2_000
            )
        )
        assertTrue(store.conversation(Source.Desktop, cid).queuedSends.isEmpty())
    }

    @Test
    fun canceledReceiptLeavesNoResidueEvenAfterTheLocalRemoval() {
        val store = ChatStore()
        echoThenQueue(store)
        // The controller drops the row locally on the tap, then the host
        // confirms: both orders must end with an empty queue.
        store.takeQueuedSend(Source.Desktop, cid, "q1")
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_QUEUE_CLEARED, source = "desktop", cid = cid,
                queueId = "q1", reason = "canceled"
            )
        )
        assertTrue(store.conversation(Source.Desktop, cid).queuedSends.isEmpty())
    }

    @Test
    fun timeoutReceiptLeavesNoResidue() {
        val store = ChatStore()
        echoThenQueue(store)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_QUEUE_CLEARED, source = "desktop", cid = cid,
                queueId = "q1", reason = "timeout"
            )
        )
        assertTrue(store.conversation(Source.Desktop, cid).queuedSends.isEmpty())
    }

    @Test
    fun clearingByClientMessageIdWorksWhenTheQueueIdIsMissing() {
        val store = ChatStore()
        store.enqueueQueuedSend(
            Source.Desktop, cid,
            QueuedSend(queueId = "", clientMessageId = "m9", text = "没有队列号")
        )
        assertEquals(1, store.conversation(Source.Desktop, cid).queuedSends.size)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_QUEUE_CLEARED, source = "desktop", cid = cid,
                clientMessageId = "m9", reason = "dispatched"
            )
        )
        assertTrue(store.conversation(Source.Desktop, cid).queuedSends.isEmpty())
    }

    // -- review fix 2: confirmed cancel ------------------------------------

    @Test
    fun withdrawStaysOnCardUntilCanceledConfirmation() {
        val store = ChatStore()
        echoThenQueue(store)
        store.markQueuedWithdrawing(Source.Desktop, cid, "q1", forceAfterCancel = false)
        var item = store.queuedSendOf(Source.Desktop, cid, "q1")
        assertNotNull(item)
        assertTrue("card shows 撤回中, not gone", item!!.withdrawing)
        store.applyFrame(
            ServerFrame(
                type = SERVER_QUEUE_CANCEL_RESULT, source = "desktop", cid = cid,
                queueId = "q1", reason = "canceled"
            )
        )
        assertNull(store.queuedSendOf(Source.Desktop, cid, "q1"))
        item = null
        assertTrue(store.conversation(Source.Desktop, cid).queuedSends.isEmpty())
    }

    @Test
    fun alreadyStartedVerdictRetiresWithoutNeedsConfirm() {
        val store = ChatStore()
        echoThenQueue(store)
        store.markQueuedWithdrawing(Source.Desktop, cid, "q1", forceAfterCancel = true)
        store.applyFrame(
            ServerFrame(
                type = SERVER_QUEUE_CANCEL_RESULT, source = "desktop", cid = cid,
                queueId = "q1", reason = "already_started"
            )
        )
        assertTrue(store.conversation(Source.Desktop, cid).queuedSends.isEmpty())
    }

    @Test
    fun notFoundVerdictDemotesToNeedsConfirmKeepingContent() {
        val store = ChatStore()
        echoThenQueue(store)
        store.markQueuedWithdrawing(Source.Desktop, cid, "q1", forceAfterCancel = true)
        store.applyFrame(
            ServerFrame(
                type = SERVER_QUEUE_CANCEL_RESULT, source = "desktop", cid = cid,
                queueId = "q1", reason = "not_found"
            )
        )
        val item = store.queuedSendOf(Source.Desktop, cid, "q1")
        assertNotNull("content must survive a not_found verdict", item)
        assertTrue(item!!.needsConfirm)
        assertFalse(item.withdrawing)
        assertEquals("跑一下测试", item.text)
        assertEquals(listOf("att-1"), item.images)
    }

    @Test
    fun staleQueueVersionFramesAreIgnored() {
        val store = ChatStore()
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_BUSY_QUEUED, source = "desktop", cid = cid,
                clientMessageId = "m1", text = "版本化", queueId = "q1", queueVersion = 5
            )
        )
        assertEquals(5L, store.conversation(Source.Desktop, cid).queueVersion)
        // A stale not_found (v3) arriving after v5 must not demote the card.
        store.applyFrame(
            ServerFrame(
                type = SERVER_QUEUE_CANCEL_RESULT, source = "desktop", cid = cid,
                queueId = "q1", reason = "not_found", queueVersion = 3
            )
        )
        val item = store.queuedSendOf(Source.Desktop, cid, "q1")
        assertNotNull(item)
        assertFalse(item!!.needsConfirm)
    }

    // -- review fix 3: snapshot alignment + persistence ---------------------

    private fun snapshotFrame(version: Long, items: List<QueuedItemFrame>, epoch: String = "") = ServerFrame(
        type = SERVER_QUEUE_SNAPSHOT, source = "desktop", cid = cid,
        queued = items, queueVersion = version, queueEpoch = epoch
    )

    @Test
    fun snapshotDemotesOrphanedRestoredButDropsOrphanedLive() {
        val store = ChatStore()
        store.enqueueQueuedSend(
            Source.Desktop, cid,
            QueuedSend(queueId = "q-restored", clientMessageId = "m-r", text = "重启恢复", restored = true, withdrawing = true, forceAfterCancel = true)
        )
        store.enqueueQueuedSend(
            Source.Desktop, cid,
            QueuedSend(queueId = "q-live", clientMessageId = "m-l", text = "本次会话", restored = false)
        )
        store.enqueueQueuedSend(
            Source.Desktop, cid,
            QueuedSend(queueId = "q-gone", clientMessageId = "m-g", text = "已不在服务端", restored = false)
        )
        store.applyFrame(
            snapshotFrame(
                7,
                listOf(QueuedItemFrame(queueId = "q-live", clientMessageId = "m-l", text = "本次会话", state = "queued"))
            )
        )
        val conv = store.conversation(Source.Desktop, cid)
        val restored = store.queuedSendOf(Source.Desktop, cid, "q-restored")
        assertNotNull("restored orphan must survive as needs-confirm", restored)
        assertTrue(restored!!.needsConfirm)
        assertTrue("withdraw intent survives for the post-snapshot retry", restored.withdrawing)
        assertTrue(restored.forceAfterCancel)
        assertNotNull("q-live is in the snapshot, so it stays", store.queuedSendOf(Source.Desktop, cid, "q-live"))
        assertNull(
            "live orphan retired while away is simply dropped",
            store.queuedSendOf(Source.Desktop, cid, "q-gone")
        )
        assertEquals(7L, conv.queueVersion)
    }

    @Test
    fun staleSnapshotIsIgnoredAndDispatchingStateLands() {
        val store = ChatStore()
        echoThenQueue(store)
        store.applyFrame(
            snapshotFrame(
                9,
                listOf(QueuedItemFrame(queueId = "q1", clientMessageId = "m1", text = "跑一下测试", state = "dispatching")),
                epoch = "ep1"
            )
        )
        assertTrue(store.queuedSendOf(Source.Desktop, cid, "q1")!!.dispatching)
        // Same incarnation, older version: genuinely stale, ignored.
        store.applyFrame(
            snapshotFrame(
                4,
                listOf(QueuedItemFrame(queueId = "q-ghost", clientMessageId = "m9", text = "旧快照", state = "queued")),
                epoch = "ep1"
            )
        )
        val conv = store.conversation(Source.Desktop, cid)
        assertEquals(listOf("q1"), conv.queuedSends.map { it.queueId })
        assertEquals(9L, conv.queueVersion)
    }

    @Test
    fun freshBridgeIncarnationResetsQueueVersion() {
        val store = ChatStore()
        echoThenQueue(store)
        store.applyFrame(snapshotFrame(9, listOf(QueuedItemFrame(queueId = "q1", clientMessageId = "m1", text = "跑一下测试", state = "queued"))))
        assertEquals(9L, store.conversation(Source.Desktop, cid).queueVersion)
        // Bridge restarted: its queue memory and version counter are gone.
        // The v0 snapshot applies and resets, so the new incarnation's
        // v1 enqueue is not gated out as stale.
        store.applyFrame(snapshotFrame(0, emptyList()))
        assertEquals(0L, store.conversation(Source.Desktop, cid).queueVersion)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_BUSY_QUEUED, source = "desktop", cid = cid,
                clientMessageId = "m2", text = "重启后新排队", queueId = "q2", queueVersion = 1
            )
        )
        assertNotNull(store.queuedSendOf(Source.Desktop, cid, "q2"))
    }

    @Test
    fun epochChangeDemotesLiveItemsAndAdoptsNewNumbering() {
        val store = ChatStore()
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_BUSY_QUEUED, source = "desktop", cid = cid,
                clientMessageId = "m1", text = "旧实例的", queueId = "q-old",
                queueVersion = 9, queueEpoch = "ep1"
            )
        )
        // New incarnation: version restarted at 1, queue has another
        // client's item. The old live item is unprovable -> needs-confirm.
        store.applyFrame(
            snapshotFrame(
                1,
                listOf(QueuedItemFrame(queueId = "q-new", clientMessageId = "m2", text = "新实例的", state = "queued")),
                epoch = "ep2"
            )
        )
        val conv = store.conversation(Source.Desktop, cid)
        assertEquals("ep2", conv.queueEpoch)
        assertEquals(1L, conv.queueVersion)
        val old = store.queuedSendOf(Source.Desktop, cid, "q-old")
        assertNotNull("live item from the dead incarnation must survive", old)
        assertTrue(old!!.needsConfirm)
        assertNotNull(store.queuedSendOf(Source.Desktop, cid, "q-new"))
    }

    @Test
    fun clearedVerdictBlocksLaterStaleResurrectionButNotOtherItems() {
        val store = ChatStore()
        // Cleared (v5) lands before the busy_queued (v3) it retires.
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_QUEUE_CLEARED, source = "desktop", cid = cid,
                queueId = "q1", reason = "canceled", queueVersion = 5, queueEpoch = "ep1"
            )
        )
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_BUSY_QUEUED, source = "desktop", cid = cid,
                clientMessageId = "m1", text = "不该复活", queueId = "q1",
                queueVersion = 3, queueEpoch = "ep1"
            )
        )
        assertNull(store.queuedSendOf(Source.Desktop, cid, "q1"))
        // A different item's older event is still valid on its own track.
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_BUSY_QUEUED, source = "desktop", cid = cid,
                clientMessageId = "m2", text = "别的消息", queueId = "q2",
                queueVersion = 4, queueEpoch = "ep1"
            )
        )
        assertNotNull(store.queuedSendOf(Source.Desktop, cid, "q2"))
    }

    @Test
    fun queuedSendsPersistCallbackFiresOnChanges() {
        val store = ChatStore()
        val events = mutableListOf<List<QueuedSend>>()
        store.onQueuedSendsChanged = { _, items -> events.add(items) }
        echoThenQueue(store)
        assertTrue(events.isNotEmpty() && events.last().any { it.queueId == "q1" })
        store.takeQueuedSend(Source.Desktop, cid, "q1")
        assertTrue(events.last().isEmpty())
    }

    @Test
    fun storedQueuedSendsSurvivePrefsRoundTrip() {
        val prefs = AppPrefs(
            queuedSends = mapOf(
                "desktop|c1" to listOf(
                    StoredQueuedSend(
                        queueId = "q1", clientMessageId = "m1", text = "跑一下测试",
                        images = listOf("att-1"), reason = "desktop_running_step",
                        atMs = 42, withdrawing = true, forceAfterCancel = true
                    )
                )
            )
        )
        val decoded = BridgeJson.decodeFromString<AppPrefs>(
            BridgeJson.encodeToString(prefs)
        )
        val stored = decoded.queuedSends["desktop|c1"]!!.single()
        assertEquals("q1", stored.queueId)
        assertTrue(stored.withdrawing && stored.forceAfterCancel)
        // Older prefs JSON without the field decodes to the empty default.
        val legacy = BridgeJson.decodeFromString<AppPrefs>("""{"mode":"cream-day"}""")
        assertTrue(legacy.queuedSends.isEmpty())
    }

    @Test
    fun dispatchFailedClearedRetiresTheCard() {
        val store = ChatStore()
        store.applyFrame(
            snapshotFrame(
                3,
                listOf(QueuedItemFrame(queueId = "q1", clientMessageId = "m1", text = "run", state = "dispatching")),
                epoch = "ep1"
            )
        )
        assertTrue(store.queuedSendOf(Source.Desktop, cid, "q1")!!.dispatching)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_QUEUE_CLEARED, source = "desktop", cid = cid,
                queueId = "q1", clientMessageId = "m1", text = "run",
                reason = "dispatch_failed", queueVersion = 4, queueEpoch = "ep1"
            )
        )
        assertNull(store.queuedSendOf(Source.Desktop, cid, "q1"))
    }

    @Test
    fun aQueuedMessageStillCompletesNormallyAfterDispatch() {
        val store = ChatStore()
        echoThenQueue(store)
        store.applyFrame(
            ServerFrame(
                type = SERVER_DESKTOP_QUEUE_CLEARED, source = "desktop", cid = cid,
                queueId = "q1", reason = "dispatched"
            )
        )
        // The dispatched message comes back as a normal turn: ack, deltas,
        // done. The queue being empty must not interfere with any of it.
        store.applyFrame(
            ServerFrame(
                type = SERVER_PROMPT_ACK, source = "desktop", cid = cid, clientMessageId = "m1"
            )
        )
        store.applyFrame(
            ServerFrame(type = "text_delta", source = "desktop", cid = cid, messageId = "a1", delta = "好的")
        )
        store.applyFrame(ServerFrame(type = "turn_done", source = "desktop", cid = cid, messageId = "a1"))
        val conv = store.conversation(Source.Desktop, cid)
        assertFalse(conv.sending)
        assertTrue(conv.queuedSends.isEmpty())
        assertTrue(conv.messages.any { it.text == "好的" })
    }
}
