package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.BridgeWs
import com.example.agyandroid.compose.data.BridgeApi
import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.ClientFrame
import com.example.agyandroid.compose.data.CLIENT_PROMPT
import com.example.agyandroid.compose.data.CLIENT_UNSUBSCRIBE
import com.example.agyandroid.compose.data.DirtyRefreshGate
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.ResumeSyncGate
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.SERVER_EXTERNAL_BUSY
import com.example.agyandroid.compose.data.SERVER_HISTORY_SYNC
import com.example.agyandroid.compose.data.SERVER_SESSIONS_DIRTY
import com.example.agyandroid.compose.data.ServerFrame
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Signer
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.sortSessions
import com.example.agyandroid.compose.ui.MarkdownBlock
import com.example.agyandroid.compose.ui.cachedMarkdownBlocks
import com.example.agyandroid.compose.ui.warmMarkdownCache
import kotlinx.coroutines.CoroutineScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

class Phase8SyncTest {

    @Test
    fun historySyncMergesIncrementOnceAndStampsTheRow() {
        val store = ChatStore()
        store.setSessions(
            Source.Desktop,
            listOf(SessionSummary(cid = "c1", source = "desktop", title = "t", updatedMs = 100))
        )
        store.setHistory(
            Source.Desktop, "c1",
            listOf(Message(id = "m1", role = Role.User, text = "问", seq = 1))
        )
        val frame = ServerFrame(
            type = SERVER_HISTORY_SYNC, source = "desktop", cid = "c1",
            messages = listOf(
                Message(id = "m2", role = Role.Assistant, text = "电脑端回复", atMs = 5000, seq = 2)
            ),
            totalSeq = 2, lastAssistantAt = 5000
        )
        store.applyFrame(frame)
        var conv = store.conversation(Source.Desktop, "c1")
        assertEquals(2, conv.messages.size)
        assertEquals("电脑端回复", conv.messages[1].text)
        val row = store.current().sessions[Source.Desktop]!!.first()
        assertEquals(5000L, row.lastAssistantAt)
        assertEquals(5000L, row.updatedMs)

        // The same increment again (watcher + resume race) merges to nothing new.
        store.applyFrame(frame)
        conv = store.conversation(Source.Desktop, "c1")
        assertEquals(2, conv.messages.size)
    }

    @Test
    fun historySyncTruncatedCarriesTheCursorForTheFollowUpPull() {
        val store = ChatStore()
        val msgs = (1..40).map { i ->
            Message(id = "s$i", role = Role.Assistant, text = "条$i", seq = i.toLong())
        }
        val frame = ServerFrame(
            type = SERVER_HISTORY_SYNC, source = "desktop", cid = "c9",
            messages = msgs, totalSeq = 55, truncated = true
        )
        store.applyFrame(frame)
        val conv = store.conversation(Source.Desktop, "c9")
        assertEquals(40, conv.messages.size)
        // The controller pulls since_seq=<this max> when truncated is set.
        assertEquals(40L, conv.messages.maxOf { it.seq })
        assertTrue(frame.truncated)
        assertEquals(55L, frame.totalSeq)
    }

    @Test
    fun sessionsDirtyResortsAndLightsTheRowButNeverInventsOne() {
        val store = ChatStore()
        store.setSessions(
            Source.Desktop,
            listOf(
                SessionSummary(cid = "a", source = "desktop", updatedMs = 300),
                SessionSummary(cid = "b", source = "desktop", updatedMs = 100)
            )
        )
        store.applyFrame(
            ServerFrame(
                type = SERVER_SESSIONS_DIRTY, source = "desktop", cid = "b",
                updatedMs = 999, lastAssistantAt = 888
            )
        )
        val rows = store.current().sessions[Source.Desktop]!!
        val b = rows.first { it.cid == "b" }
        assertEquals(999L, b.updatedMs)
        assertEquals(888L, b.lastAssistantAt)
        assertEquals("b", sortSessions(rows).first().cid)

        // Unknown cid (created on the desktop): no phantom row is invented;
        // the controller pulls the real list instead.
        store.applyFrame(
            ServerFrame(
                type = SERVER_SESSIONS_DIRTY, source = "desktop", cid = "ghost",
                updatedMs = 5000, lastAssistantAt = 5000
            )
        )
        assertEquals(2, store.current().sessions[Source.Desktop]!!.size)
    }

    @Test
    fun externalBusyRollsBackTheEchoAndParksTheDraft() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c1", "你好")
        store.setSending(Source.Desktop, "c1", true)
        store.applyFrame(
            ServerFrame(
                type = SERVER_EXTERNAL_BUSY, source = "desktop", cid = "c1",
                text = "你好",
                error = "电脑端刚刚有新输出，已同步最新回复；确认继续发送吗？"
            )
        )
        var conv = store.conversation(Source.Desktop, "c1")
        assertTrue("optimistic echo must be rolled back", conv.messages.isEmpty())
        assertEquals("你好", conv.externalBusyText)
        assertTrue(conv.externalBusyMsg.contains("电脑端刚刚有新输出"))
        assertFalse(conv.sending)

        store.clearExternalBusy(Source.Desktop, "c1")
        conv = store.conversation(Source.Desktop, "c1")
        assertEquals("", conv.externalBusyText)
        assertEquals("", conv.externalBusyMsg)
    }

    @Test
    fun externalBusyKeepsUnrelatedEchoesAndUnwindsTheSteerCount() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c1", "别删我")
        store.addQueued(Source.Desktop, "c1", 1)
        store.applyFrame(
            ServerFrame(
                type = SERVER_EXTERNAL_BUSY, source = "desktop", cid = "c1",
                text = "你好", error = "冲突"
            )
        )
        val conv = store.conversation(Source.Desktop, "c1")
        assertEquals(1, conv.messages.size)
        assertEquals("别删我", conv.messages[0].text)
        assertEquals(0, conv.queued)
        assertEquals("冲突", conv.externalBusyMsg)
    }

    @Test
    fun phase8WireFormatForceUnsubscribeAndNewFrames() {
        // force=true is on the wire; the default stays off it (omitempty).
        val forced = BridgeJson.encodeToString(
            ClientFrame.serializer(),
            ClientFrame(type = CLIENT_PROMPT, source = "desktop", cid = "c1", text = "hi", force = true)
        )
        assertTrue(forced.contains("\"force\":true"))
        val plain = BridgeJson.encodeToString(
            ClientFrame.serializer(),
            ClientFrame(type = CLIENT_PROMPT, source = "desktop", cid = "c1", text = "hi")
        )
        assertFalse(plain.contains("force"))
        val unsub = BridgeJson.encodeToString(
            ClientFrame.serializer(),
            ClientFrame(type = CLIENT_UNSUBSCRIBE, source = "desktop", cid = "c1")
        )
        assertTrue(unsub.contains("\"unsubscribe\""))

        val sync = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"history_sync","source":"desktop","cid":"c1",""" +
                """"messages":[{"id":"m9","role":"assistant","text":"新","seq":9}],""" +
                """"totalSeq":9,"lastAssistantAt":1234,"updatedMs":2000,"truncated":true}"""
        )
        assertEquals(SERVER_HISTORY_SYNC, sync.type)
        assertEquals(1, sync.messages.size)
        assertEquals(9L, sync.messages[0].seq)
        assertEquals(9L, sync.totalSeq)
        assertEquals(1234L, sync.lastAssistantAt)
        assertEquals(2000L, sync.updatedMs)
        assertTrue(sync.truncated)

        val busy = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"external_busy","source":"desktop","cid":"c2","text":"原稿","error":"忙"}"""
        )
        assertEquals(SERVER_EXTERNAL_BUSY, busy.type)
        assertEquals("原稿", busy.text)

        val dirty = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"sessions_dirty","source":"desktop","cid":"c3","updatedMs":42,"lastAssistantAt":7}"""
        )
        assertEquals(SERVER_SESSIONS_DIRTY, dirty.type)
        assertEquals(42L, dirty.updatedMs)
        assertEquals(7L, dirty.lastAssistantAt)

        // An old-shape frame still decodes with the new fields at defaults.
        val legacy = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"text_delta","source":"desktop","cid":"c1","messageId":"m1","delta":"x"}"""
        )
        assertEquals("x", legacy.delta)
        assertTrue(legacy.messages.isEmpty())
        assertFalse(legacy.truncated)
        assertEquals("", legacy.text)
    }

    @Test
    fun resumeAndDirtyGatesHoldTheirWindows() {
        val resume = ResumeSyncGate(windowMs = 2000)
        assertTrue(resume.shouldRun(10_000))
        assertFalse(resume.shouldRun(11_999))
        assertTrue(resume.shouldRun(12_000))

        val dirty = DirtyRefreshGate(windowMs = 1500)
        assertTrue(dirty.shouldRun("desktop", 1_000))
        assertFalse(dirty.shouldRun("desktop", 2_000))
        assertTrue(dirty.shouldRun("desktop", 2_600))
        // The gate windows each key it is handed separately (one live key
        // today, but one key's window must never swallow another's).
        assertTrue("a different key opens its own window", dirty.shouldRun("desktop|c9", 2_600))
        assertFalse(dirty.shouldRun("desktop|c9", 2_601))
    }

    @Test
    fun unsubscribeForgetsTheReconnectTarget() {
        val signer = Signer()
        val ws = BridgeWs(BridgeApi(signer), signer, CoroutineScope(EmptyCoroutineContext))
        ws.subscribeSource = Source.Desktop
        ws.subscribeCid = "c1"
        ws.unsubscribe(Source.Desktop, "c1") // never connected: must not throw
        assertNull(ws.subscribeSource)
        assertEquals("", ws.subscribeCid)

        // Unsubscribing a different conversation leaves the target alone.
        ws.subscribeSource = Source.Desktop
        ws.subscribeCid = "c2"
        ws.unsubscribe(Source.Desktop, "c1")
        assertEquals(Source.Desktop, ws.subscribeSource)
        assertEquals("c2", ws.subscribeCid)
    }

    @Test
    fun markdownPrewarmFillsTheCacheBeforePaint() {
        val text = "# 标题\n\n正文 **粗** 一段"
        warmMarkdownCache("phase8-warm-1", text)
        val blocks = cachedMarkdownBlocks("phase8-warm-1", text)
        assertNotNull(blocks)
        assertTrue(blocks!!.any { it is MarkdownBlock.Heading })
        assertTrue(blocks.any { it is MarkdownBlock.Paragraph })
        // Empty id/text never poison the cache.
        warmMarkdownCache("", text)
        warmMarkdownCache("phase8-warm-2", "")
        assertNull(cachedMarkdownBlocks("phase8-warm-2", ""))
    }

    @Test
    fun setHistoryDropsStaleSeededCacheAndKeepsNewestAtTail() {
        val store = ChatStore()
        // Simulate a long desktop chat seeded from stale SQLite cache (seq 800..940).
        val staleCache = (800L..940L).map { s ->
            Message(id = "c-$s", role = Role.Assistant, text = "旧消息$s", seq = s)
        }
        store.seedConversation(Source.Desktop, "long1", staleCache, partial = true)
        // Fresh server tail returns newest 80 (seq 942..1021), disjoint from stale cache.
        val freshTail = (942L..1021L).map { s ->
            Message(id = "c-$s", role = Role.Assistant, text = "新消息$s", seq = s)
        }
        store.setHistory(Source.Desktop, "long1", freshTail)
        val msgs = store.conversation(Source.Desktop, "long1").messages
        assertEquals(80, msgs.size)
        assertEquals(942L, msgs.first().seq)
        assertEquals(1021L, msgs.last().seq)
        assertEquals("新消息1021", msgs.last().text)

        // Unconsumed local echoes and strictly newer WS-pushed messages still stay at the tail.
        store.appendLocalUser(Source.Desktop, "long1", "刚发出的草稿")
        store.mergeIncremental(
            Source.Desktop, "long1",
            listOf(Message(id = "c-1022", role = Role.Assistant, text = "实时推送", seq = 1022L))
        )
        store.setHistory(Source.Desktop, "long1", freshTail)
        val after = store.conversation(Source.Desktop, "long1").messages
        assertEquals(82, after.size)
        assertEquals(1022L, after[after.lastIndex - 1].seq)
        assertEquals(0L, after.last().seq)
        assertEquals("刚发出的草稿", after.last().text)
    }
}
