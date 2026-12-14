package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.DeltaCoalescer
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.PermissionOption
import com.example.agyandroid.compose.data.PermissionRequest
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.SERVER_PERMISSION_REQUEST
import com.example.agyandroid.compose.data.SERVER_PERMISSION_RESOLVED
import com.example.agyandroid.compose.data.SERVER_TEXT_DELTA
import com.example.agyandroid.compose.data.SERVER_TURN_DONE
import com.example.agyandroid.compose.data.ServerFrame
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.filterSessions
import com.example.agyandroid.compose.data.sortSessions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StoreAndStreamTest {

    private fun frame(
        type: String,
        cid: String = "c1",
        source: String = "desktop",
        messageId: String = "",
        delta: String = "",
        atMs: Long = 0,
        stopReason: String = ""
    ) = ServerFrame(
        type = type, source = source, cid = cid, messageId = messageId,
        delta = delta, atMs = atMs, stopReason = stopReason
    )

    @Test
    fun streamingDeltasAccumulateAndFlushOnTurnDone() {
        val store = ChatStore()
        store.applyFrame(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = "你好"))
        store.applyFrame(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = "，世界"))
        var conv = store.conversation(Source.Desktop, "c1")
        assertEquals("你好，世界", conv.stream?.text)
        store.applyFrame(frame(SERVER_TURN_DONE, messageId = "m1"))
        conv = store.conversation(Source.Desktop, "c1")
        assertEquals(null, conv.stream)
        assertEquals(1, conv.messages.size)
        assertEquals("你好，世界", conv.messages[0].text)
        assertEquals(Role.Assistant, conv.messages[0].role)
        assertFalse(conv.sending)
    }

    @Test
    fun turnDoneStampsUnreadCursorOnTheSessionRow() {
        val store = ChatStore()
        store.setSessions(
            Source.Desktop,
            listOf(SessionSummary(cid = "c1", source = "desktop", title = "t", updatedMs = 100))
        )
        store.applyFrame(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = "hi"))
        store.applyFrame(frame(SERVER_TURN_DONE, messageId = "m1", atMs = 5000))
        val row = store.current().sessions[Source.Desktop]!!.first()
        assertEquals(5000L, row.lastAssistantAt)
        assertEquals(5000L, row.updatedMs)
    }

    @Test
    fun deltasExtendAMessageHistoryAlreadyCarries() {
        val store = ChatStore()
        store.setHistory(
            Source.Desktop, "c1",
            listOf(Message(id = "m1", role = Role.Assistant, text = "开始", seq = 3))
        )
        store.applyFrame(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = "继续"))
        val conv = store.conversation(Source.Desktop, "c1")
        assertEquals(null, conv.stream)
        assertEquals("开始继续", conv.messages[0].text)
    }

    @Test
    fun localEchoIsConsumedByHistoryCopy() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c1", "问一句")
        store.setHistory(
            Source.Desktop, "c1",
            listOf(Message(id = "srv-9", role = Role.User, text = "问一句", seq = 1))
        )
        val conv = store.conversation(Source.Desktop, "c1")
        assertEquals(1, conv.messages.size)
        assertEquals("srv-9", conv.messages[0].id)
    }

    @Test
    fun mergeIncrementalDedupesBySeqAndId() {
        val store = ChatStore()
        store.setHistory(
            Source.Desktop, "c1",
            listOf(Message(id = "a", role = Role.User, text = "1", seq = 1))
        )
        store.mergeIncremental(
            Source.Desktop, "c1",
            listOf(
                Message(id = "a", role = Role.User, text = "1", seq = 1),
                Message(id = "b", role = Role.Assistant, text = "2", seq = 2),
                Message(id = "b", role = Role.Assistant, text = "2", seq = 2)
            )
        )
        val conv = store.conversation(Source.Desktop, "c1")
        assertEquals(2, conv.messages.size)
        assertEquals(listOf(1L, 2L), conv.messages.map { it.seq })
    }

    @Test
    fun permissionCardsMarkPendingAndResolveByMessageIdOrCardId() {
        val store = ChatStore()
        store.setSessions(
            Source.Desktop,
            listOf(SessionSummary(cid = "c1", source = "desktop", title = "t", pending = false))
        )
        val request = PermissionRequest(
            id = "p1", source = "desktop", sessionId = "c1", toolName = "run",
            options = listOf(PermissionOption("o1", "允许", "allow_once"))
        )
        store.applyFrame(frame(SERVER_PERMISSION_REQUEST).copy(permission = request))
        assertTrue(store.current().sessions[Source.Desktop]!!.first().pending)
        assertEquals(1, store.pendingCards(Source.Desktop, "c1").size)
        assertEquals("待审批", store.pendingLabel(Source.Desktop, "c1"))

        store.applyFrame(frame(SERVER_PERMISSION_RESOLVED, messageId = "p1"))
        assertEquals(0, store.pendingCards(Source.Desktop, "c1").size)

        // The other wire shape: the resolved frame carries the card itself.
        store.applyFrame(frame(SERVER_PERMISSION_REQUEST).copy(permission = request))
        store.applyFrame(
            frame(SERVER_PERMISSION_RESOLVED).copy(permission = request.copy(id = "p1"))
        )
        assertEquals(0, store.pendingCards(Source.Desktop, "c1").size)
    }

    @Test
    fun sessionsSortPendingFirstThenNewestAndFilter() {
        val rows = sortSessions(
            listOf(
                SessionSummary(cid = "a", updatedMs = 300),
                SessionSummary(cid = "b", updatedMs = 100, pending = true),
                SessionSummary(cid = "c", updatedMs = 200)
            )
        )
        assertEquals(listOf("b", "a", "c"), rows.map { it.cid })
        val filtered = filterSessions(
            listOf(
                SessionSummary(cid = "a", title = "Hello World"),
                SessionSummary(cid = "b", cwd = "C:\\work\\Proj")
            ),
            "proj"
        )
        assertEquals(listOf("b"), filtered.map { it.cid })
    }

    @Test
    fun coalescerBatchesWithinWindowAndFlushesOnTurnDoneFirst() {
        var now = 1000L
        val delivered = mutableListOf<ServerFrame>()
        val coalescer = DeltaCoalescer(flush = { delivered += it }, nowMs = { now })
        coalescer.deliver(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = "你"))
        coalescer.deliver(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = "好"))
        assertEquals(0, delivered.size)
        now += 8
        coalescer.tick()
        assertEquals(0, delivered.size)
        now += 16
        coalescer.tick()
        assertEquals(1, delivered.size)
        assertEquals("你好", delivered[0].delta)

        coalescer.deliver(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = "再"))
        coalescer.deliver(frame(SERVER_TURN_DONE, messageId = "m1", atMs = 1))
        assertEquals(3, delivered.size)
        assertEquals("再", delivered[1].delta)
        assertEquals(SERVER_TURN_DONE, delivered[2].type)
    }

    @Test
    fun coalescerFlushesEarlyAtFourKiB() {
        val delivered = mutableListOf<ServerFrame>()
        val coalescer = DeltaCoalescer(flush = { delivered += it }, nowMs = { 0L })
        val chunk = "字".repeat(1500) // 4500 bytes in UTF-8
        coalescer.deliver(frame(SERVER_TEXT_DELTA, messageId = "m1", delta = chunk))
        assertEquals(1, delivered.size)
        assertEquals(chunk, delivered[0].delta)
    }
}
