package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test

class AuditBatch2Test {

    // ---- A06: sends are legal only after the handshake.
    @Test
    fun sendGateRejectsNonOnlineStates() {
        checkCanSend(ConnState.Online) // must not throw
        for (state in listOf(ConnState.Offline, ConnState.Connecting, ConnState.Reconnecting)) {
            try {
                checkCanSend(state)
                fail("checkCanSend($state) must throw")
            } catch (e: IllegalStateException) {
                assertTrue(e.message!!.isNotEmpty())
            }
        }
    }

    @Test
    fun handshakeIncompleteMessageIsSpecific() {
        try {
            checkCanSend(ConnState.Connecting)
            fail("must throw")
        } catch (e: IllegalStateException) {
            assertEquals("连接尚未完成握手", e.message)
        }
    }

    // ---- A06: echo consumption by clientMessageId, previews carried.
    @Test
    fun echoReplacedByServerCopyMatchedByClientId() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c1", "继续", listOf("content://img/1"), "cmid-1")
        assertEquals(setOf("cmid-1"), store.conversation(Source.Desktop, "c1").unconfirmedEchoIds)

        store.mergeIncremental(
            Source.Desktop, "c1",
            listOf(
                Message(
                    id = "srv-9", role = Role.User, text = "继续",
                    seq = 9, clientMessageId = "cmid-1"
                )
            )
        )
        val conv = store.conversation(Source.Desktop, "c1")
        assertEquals(1, conv.messages.size)
        assertEquals("srv-9", conv.messages[0].id)
        assertEquals(9L, conv.messages[0].seq)
        // Server copy had no images yet: local previews carried over.
        assertEquals(listOf("content://img/1"), conv.messages[0].images)
        assertTrue(conv.unconfirmedEchoIds.isEmpty())
    }

    @Test
    fun sameTextEchoesStayIndependentByClientId() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c2", "继续", emptyList(), "cmid-a")
        store.appendLocalUser(Source.Desktop, "c2", "继续", listOf("content://img/2"), "cmid-b")

        // Only the second (imaged) message comes back from the host.
        store.mergeIncremental(
            Source.Desktop, "c2",
            listOf(
                Message(
                    id = "srv-2", role = Role.User, text = "继续",
                    seq = 2, clientMessageId = "cmid-b"
                )
            )
        )
        val conv = store.conversation(Source.Desktop, "c2")
        assertEquals(2, conv.messages.size)
        assertTrue(conv.messages.any { it.id == "local:cmid-a" })
        assertTrue(conv.messages.any { it.id == "srv-2" && it.images == listOf("content://img/2") })
        assertEquals(setOf("cmid-a"), conv.unconfirmedEchoIds)
    }

    @Test
    fun echoConsumedByTextWhenBridgeStampsNothing() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c3", "你好", emptyList(), "cmid-x")
        store.mergeIncremental(
            Source.Desktop, "c3",
            listOf(Message(id = "srv-1", role = Role.User, text = "你好", seq = 1))
        )
        val conv = store.conversation(Source.Desktop, "c3")
        assertEquals(listOf("srv-1"), conv.messages.map { it.id })
        assertTrue(conv.unconfirmedEchoIds.isEmpty())
    }

    @Test
    fun rollbackLocalEchoPromptAndSteerShapes() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c4", "第一句", emptyList(), "cmid-p")
        store.setSending(Source.Desktop, "c4", true)
        assertTrue(store.rollbackLocalEcho(Source.Desktop, "c4", "cmid-p", clearSending = true))
        var conv = store.conversation(Source.Desktop, "c4")
        assertTrue(conv.messages.isEmpty())
        assertFalse(conv.sending)

        // Steer rejection: echo gone, queued decremented, sending stays.
        store.appendLocalUser(Source.Desktop, "c4", "追加", emptyList(), "cmid-s")
        store.setSending(Source.Desktop, "c4", true)
        store.addQueued(Source.Desktop, "c4", 1)
        assertTrue(store.rollbackLocalEcho(Source.Desktop, "c4", "cmid-s", clearSending = false))
        conv = store.conversation(Source.Desktop, "c4")
        assertTrue(conv.messages.isEmpty())
        assertTrue(conv.sending)
        assertEquals(0, conv.queued)

        // Unknown cmid: nothing existed.
        assertFalse(store.rollbackLocalEcho(Source.Desktop, "c4", "nope", clearSending = true))
    }

    @Test
    fun confirmEchoClearsUnconfirmedOnly() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c5", "你好", emptyList(), "cmid-ack")
        store.confirmEcho(Source.Desktop, "c5", "cmid-ack")
        val conv = store.conversation(Source.Desktop, "c5")
        assertTrue(conv.unconfirmedEchoIds.isEmpty())
        assertEquals(1, conv.messages.size) // echo itself stays until replaced
    }

    // ---- A07: submitting cards retire only on host-resolved frames.
    private fun permFrame(id: String) = ServerFrame(
        type = SERVER_PERMISSION_REQUEST, source = "desktop", cid = "c6",
        permission = PermissionRequest(
            id = id, source = "desktop", sessionId = "c6",
            toolName = "shell", options = listOf(PermissionOption("allow_once", "允许"))
        )
    )

    @Test
    fun resolvedFrameClearsCardSubmittingAndRowFlag() {
        val store = ChatStore()
        store.setSessions(
            Source.Desktop,
            listOf(SessionSummary(cid = "c6", source = "desktop", title = "会话"))
        )
        store.applyFrame(permFrame("p1"))
        assertEquals(1, store.pendingCards(Source.Desktop, "c6").size)
        assertTrue(store.current().sessions[Source.Desktop]!!.first().pending)

        store.markPendingSubmitting("p1")
        assertTrue(store.pendingSubmitting("p1"))

        store.applyFrame(
            ServerFrame(
                type = SERVER_PERMISSION_RESOLVED, source = "desktop", cid = "c6",
                permission = PermissionRequest(id = "p1")
            )
        )
        assertTrue(store.pendingCards(Source.Desktop, "c6").isEmpty())
        assertFalse(store.pendingSubmitting("p1"))
        assertFalse(store.current().sessions[Source.Desktop]!!.first().pending)
    }

    @Test
    fun reconcilePendingDropsStaleCards() {
        val store = ChatStore()
        store.applyFrame(permFrame("p1"))
        store.applyFrame(permFrame("p2"))
        assertEquals(2, store.pendingCards(Source.Desktop, "c6").size)

        store.reconcilePending(
            Source.Desktop, "c6",
            listOf(PermissionRequest(id = "p2", source = "desktop", sessionId = "c6")),
            emptyList()
        )
        assertEquals(listOf("p2"), store.pendingCards(Source.Desktop, "c6").map { it.id })

        store.reconcilePending(Source.Desktop, "c6", emptyList(), emptyList())
        assertTrue(store.pendingCards(Source.Desktop, "c6").isEmpty())
    }
}
