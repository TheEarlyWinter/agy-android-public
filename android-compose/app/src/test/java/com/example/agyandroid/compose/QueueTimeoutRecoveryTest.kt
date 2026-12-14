package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test

class QueueTimeoutRecoveryTest {
    private fun frame(type: String, cid: String = "c1", text: String = "held") =
        ServerFrame(type = type, source = "desktop", cid = cid, queueId = "q1",
            clientMessageId = "m1", reason = "timeout", text = text, images = listOf("att1"))

    @Test fun missedBroadcastRecoversFromCancelReplyWithoutCard() {
        val gate = QueueTimeoutRecovery()
        val restored = mutableListOf<QueuedSend>()
        assertTrue(gate.recover(Source.Desktop, frame(SERVER_QUEUE_CANCEL_RESULT), null) { restored.add(it) })
        assertEquals("held", restored.single().text)
        assertEquals(listOf("att1"), restored.single().images)
    }

    @Test fun bothNotificationOrdersAndDuplicatesRestoreExactlyOnce() {
        for (order in listOf(
            listOf(SERVER_QUEUE_CANCEL_RESULT, SERVER_DESKTOP_QUEUE_CLEARED),
            listOf(SERVER_DESKTOP_QUEUE_CLEARED, SERVER_QUEUE_CANCEL_RESULT)
        )) {
            val gate = QueueTimeoutRecovery()
            val store = ChatStore()
            store.enqueueQueuedSend(Source.Desktop, "c1", QueuedSend(queueId = "q1", text = "original", images = listOf("original-image"), forceAfterCancel = true))
            val restored = mutableListOf<QueuedSend>()
            for (type in order + order) {
                val f = frame(type)
                val before = store.queuedSendOf(Source.Desktop, "c1", "q1")
                store.applyFrame(f)
                gate.recover(Source.Desktop, f, before) { restored.add(it) }
            }
            assertEquals(order.toString(), 1, restored.size)
            assertEquals("original", restored.single().text)
            assertEquals(listOf("original-image"), restored.single().images)
            assertFalse("Timeout never carries force-resend intent", restored.single().forceAfterCancel)
        }
    }

    @Test fun emptyNotificationDoesNotBlockLaterCompleteReply() {
        val gate = QueueTimeoutRecovery()
        val empty = frame(SERVER_DESKTOP_QUEUE_CLEARED, text = "").copy(images = emptyList())
        assertFalse(gate.recover(Source.Desktop, empty, null) { fail("nothing to recover") })
        assertTrue(gate.recover(Source.Desktop, frame(SERVER_QUEUE_CANCEL_RESULT), null) {})
    }

    @Test fun imageOnlyAndFrameFallbackPreserveAttachments() {
        val gate = QueueTimeoutRecovery()
        var restored: QueuedSend? = null
        val f = frame(SERVER_QUEUE_CANCEL_RESULT, text = "")
        gate.recover(Source.Desktop, f, QueuedSend(queueId = "q1")) { restored = it }
        assertEquals(listOf("att1"), restored!!.images)
    }

    @Test fun ledgerIsScopedToConversationAndIdentity() {
        val gate = QueueTimeoutRecovery()
        val f = frame(SERVER_QUEUE_CANCEL_RESULT)
        assertTrue(gate.recover(Source.Desktop, f, null) {})
        assertFalse(gate.recover(Source.Desktop, f, null) {})
        assertTrue(gate.recover(Source.Desktop, f.copy(cid = "c2"), null) {})
        // A different queueId in the same conversation is its own ledger key.
        assertTrue(gate.recover(Source.Desktop, f.copy(queueId = "q9"), null) {})
        gate.reset()
        assertTrue(gate.recover(Source.Desktop, f, null) {})
    }

    @Test fun failedRestoreCanRetryAndOtherVerdictsDoNotRecover() {
        val gate = QueueTimeoutRecovery()
        val f = frame(SERVER_QUEUE_CANCEL_RESULT)
        try { gate.recover(Source.Desktop, f, null) { error("restore failed") } } catch (_: IllegalStateException) {}
        assertTrue(gate.recover(Source.Desktop, f, null) {})
        assertFalse(gate.recover(Source.Desktop, f.copy(queueId = "q2", reason = "already_started"), null) { fail("must not recover") })
    }
}
