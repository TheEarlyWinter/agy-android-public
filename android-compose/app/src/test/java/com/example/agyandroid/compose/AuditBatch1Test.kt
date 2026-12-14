package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class AuditBatch1Test {

    // ---- A01: the no-cursor page must not carry a cursor clause at all.
    // Android binds every selectionArg as TEXT, so the old
    // "(?<=0 OR seq<?)" matched nothing without a cursor and cold-start
    // offline history read back empty.
    @Test
    fun loadMessagesQueryOmitsCursorClauseWhenNoCursor() {
        val (selection, args) = messagesPageQuery("desktop", "cid-1", beforeSeq = 0)
        assertEquals("source=? AND cid=?", selection)
        assertArrayEquals(arrayOf("desktop", "cid-1"), args)

        val (olderSelection, olderArgs) = messagesPageQuery("desktop", "cid-2", beforeSeq = 4)
        assertEquals("source=? AND cid=? AND seq<?", olderSelection)
        assertArrayEquals(arrayOf("desktop", "cid-2", "4"), olderArgs)
    }

    // ---- A03: a fake host with the bridge's tail-page semantics.
    private fun fakeHost(total: Int): suspend (Long, Long) -> HistoryResponse = { since, before ->
        val all = (1..total).map { s ->
            Message(id = "m-$s", role = Role.Assistant, text = "消息$s", seq = s.toLong())
        }
        var page = all
        if (since > 0) page = page.filter { it.seq > since }
        if (before > 0) page = page.filter { it.seq < before }
        if (page.size > 80) page = page.takeLast(80)
        HistoryResponse(
            source = "desktop", cid = "c", messages = page,
            running = false, totalSeq = total.toLong()
        )
    }

    private fun assertInterval(result: IncrementalResult, from: Long, to: Long) {
        assertTrue("complete expected", result.complete)
        assertEquals(to, result.lockedUpper)
        assertEquals((from..to).toList(), result.messages.map { it.seq })
    }

    @Test
    fun incrementalFillCovers100NewWithoutGap() = runBlocking {
        val result = fetchIncrementalInterval(oldBoundary = 10, fetch = fakeHost(total = 110))
        assertInterval(result, 11, 110)
    }

    @Test
    fun incrementalFillCovers161NewWithoutGap() = runBlocking {
        val result = fetchIncrementalInterval(oldBoundary = 10, fetch = fakeHost(total = 171))
        assertInterval(result, 11, 171)
    }

    @Test
    fun incrementalFillCovers350NewWithoutGap() = runBlocking {
        val result = fetchIncrementalInterval(oldBoundary = 10, fetch = fakeHost(total = 360))
        assertInterval(result, 11, 360)
    }

    @Test
    fun incrementalFillNothingNewIsComplete() = runBlocking {
        val result = fetchIncrementalInterval(oldBoundary = 50, fetch = fakeHost(total = 50))
        assertTrue(result.complete)
        assertTrue(result.messages.isEmpty())
        assertEquals(50L, result.lockedUpper)
    }

    @Test
    fun incrementalFillMidFailureStaysIncomplete() = runBlocking {
        val host = fakeHost(total = 210)
        var calls = 0
        val flaky: suspend (Long, Long) -> HistoryResponse = { since, before ->
            calls++
            if (calls == 2) throw IllegalStateException("网络断了")
            host(since, before)
        }
        val result = fetchIncrementalInterval(oldBoundary = 10, fetch = flaky)
        assertFalse(result.complete)
        assertFalse(result.staleBaseline)
        // Only the tail page was collected; the caller must not advance.
        assertEquals(210L, result.lockedUpper)
        assertTrue(result.messages.all { it.seq > 130 })
    }

    @Test
    fun incrementalFillDuplicatePageTerminatesIncomplete() = runBlocking {
        val host = fakeHost(total = 210)
        var calls = 0
        val stuck: suspend (Long, Long) -> HistoryResponse = { since, before ->
            calls++
            if (calls == 1) host(since, before) else host(0, Long.MAX_VALUE / 4)
        }
        val result = fetchIncrementalInterval(oldBoundary = 10, fetch = stuck)
        assertFalse(result.complete)
        assertTrue("walk must terminate, calls=$calls", calls <= 3)
    }

    @Test
    fun incrementalFillDetectsSeqResetAsStaleBaseline() = runBlocking {
        val result = fetchIncrementalInterval(oldBoundary = 500, fetch = fakeHost(total = 120))
        assertTrue(result.staleBaseline)
        assertFalse(result.complete)
    }

    // ---- A04: host-confirmed calibration.
    private fun msg(seq: Long, text: String = "消息$seq", id: String = "m-$seq") =
        Message(id = id, role = Role.Assistant, text = text, seq = seq)

    @Test
    fun calibrateNotRunningFinishesStreamAndQueue() {
        val store = ChatStore()
        store.seedConversation(Source.Desktop, "c1", listOf(msg(1, "你好", "u-1").copy(role = Role.User)), partial = false)
        store.setSending(Source.Desktop, "c1", true)
        store.addQueued(Source.Desktop, "c1", 2)
        store.applyFrame(
            ServerFrame(
                type = SERVER_TEXT_DELTA, source = "desktop", cid = "c1",
                messageId = "a-live", delta = "正在生成", atMs = 10
            )
        )
        assertNotNull(store.conversation(Source.Desktop, "c1").stream)

        store.calibrateRunning(Source.Desktop, "c1", running = false, pageMessages = emptyList())

        val conv = store.conversation(Source.Desktop, "c1")
        assertFalse(conv.sending)
        assertEquals(0, conv.queued)
        assertNull(conv.stream)
        assertTrue(conv.messages.any { it.id == "a-live" && it.text == "正在生成" })
    }

    @Test
    fun calibrateRunningKeepsSending() {
        val store = ChatStore()
        store.calibrateRunning(Source.Desktop, "c2", running = true, pageMessages = emptyList())
        assertTrue(store.conversation(Source.Desktop, "c2").sending)
    }

    // ---- A13: an authoritative empty page deletes stale seed but never
    // a row that arrived while the request was in flight.
    @Test
    fun emptyHistoryPageKeepsInflightArrivalDropsSeed() {
        val store = ChatStore()
        store.seedConversation(
            Source.Desktop, "c3",
            (1L..5L).map { msg(it) }, partial = false
        )
        val startSeqs = (1L..5L).toSet()
        // Real-time frame lands while the tail request is in flight.
        store.mergeIncremental(Source.Desktop, "c3", listOf(msg(6, "刚到的回复")))
        store.setHistory(Source.Desktop, "c3", emptyList(), requestStartSeqs = startSeqs)
        val seqs = store.conversation(Source.Desktop, "c3").messages.map { it.seq }
        assertEquals(listOf(6L), seqs)
    }

    @Test
    fun setHistoryKeepsContiguousTileBelowPage() {
        val store = ChatStore()
        store.seedConversation(
            Source.Desktop, "c4",
            (1L..10L).map { msg(it) }, partial = false
        )
        store.setHistory(Source.Desktop, "c4", (8L..12L).map { msg(it) })
        val seqs = store.conversation(Source.Desktop, "c4").messages.map { it.seq }
        assertEquals((1L..12L).toList(), seqs)
    }
}
