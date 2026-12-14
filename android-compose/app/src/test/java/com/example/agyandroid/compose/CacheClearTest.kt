package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.Attachment
import com.example.agyandroid.compose.data.CacheClearResult
import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.ConnState
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.PermissionOption
import com.example.agyandroid.compose.data.PermissionRequest
import com.example.agyandroid.compose.data.QueuedSend
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.SERVER_PERMISSION_REQUEST
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.TodoStep
import com.example.agyandroid.compose.data.cacheClearMessage
import com.example.agyandroid.compose.data.syncCursorKey
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Audit Batch 3 (A04/A07/A11): clearing the local cache must not pose as
 * an unpair. The in-memory half (ChatStore) is tested for real; the
 * SQLite half has no JVM build in this repo (see SessionCacheMetaTest),
 * so LocalCache/SQL wiring is pinned by source assertions and honestly
 * labelled as wiring-level evidence, never as database behaviour.
 */
class CacheClearTest {
    @Test fun returnedWipeFailureBlocksRebind() = kotlinx.coroutines.runBlocking {
        for (result in CacheClearResult.values()) {
            assertEquals(result == CacheClearResult.Success,
                com.example.agyandroid.compose.data.identityWipeSucceeded { result })
        }
    }

    private fun seededStore(): ChatStore {
        val store = ChatStore()
        store.setConn(ConnState.Online)
        store.setSessions(
            Source.Desktop,
            listOf(SessionSummary(cid = "c1", source = "desktop", title = "t1", updatedMs = 1))
        )
        store.open(Source.Desktop, "c1", "t1")
        store.setHistory(
            Source.Desktop, "c1",
            listOf(
                Message(id = "m1", role = Role.User, text = "hi", seq = 1),
                Message(id = "m2", role = Role.Assistant, text = "old answer", seq = 2)
            )
        )
        store.setAttachments(
            Source.Desktop, "c1",
            listOf(Attachment(id = "a1", name = "n.png", localUri = "file:///n.png"))
        )
        store.enqueueQueuedSend(
            Source.Desktop, "c1",
            QueuedSend(queueId = "q1", clientMessageId = "cm1", text = "held", needsConfirm = true)
        )
        store.setSteps(Source.Desktop, "c1", listOf(TodoStep("s1", "done")))
        store.applyFrame(
            com.example.agyandroid.compose.data.ServerFrame(
                type = SERVER_PERMISSION_REQUEST, source = "desktop", cid = "c1",
                permission = PermissionRequest(
                    id = "p1", source = "desktop", sessionId = "c1", toolName = "run",
                    options = listOf(PermissionOption("o1", "允许", "allow_once"))
                )
            )
        )
        store.markPendingSubmitting("p1")
        return store
    }

    private fun mainSource(rel: String): String =
        File("src/main/java/com/example/agyandroid/compose/$rel")
            .readText()
            .replace("\r\n", "\n")

    // ---- A04: selective clearing -------------------------------------------

    @Test
    fun clearCachePreservesOnlineConnection() {
        val store = seededStore()
        store.clearCachedHistory()
        assertEquals(ConnState.Online, store.current().conn)
        assertEquals(Source.Desktop, store.current().source)
    }

    @Test
    fun clearCachePreservesDraftAndAttachments() {
        val store = seededStore()
        val before = store.conversation(Source.Desktop, "c1")
        assertEquals(1, before.attachments.size)
        store.clearCachedHistory()
        val after = store.conversation(Source.Desktop, "c1")
        assertEquals(before.attachments, after.attachments)
        // History-derived state is gone; the conversation shell remains.
        assertTrue(after.messages.isEmpty())
        assertFalse(after.loaded)
        assertTrue(after.steps.isEmpty())
        assertEquals("t1", after.title)
    }

    @Test
    fun clearCachePreservesQueuedMessages() {
        val store = seededStore()
        store.clearCachedHistory()
        val queued = store.conversation(Source.Desktop, "c1").queuedSends
        assertEquals(1, queued.size)
        assertEquals("q1", queued[0].queueId)
        assertTrue(queued[0].needsConfirm)
        assertEquals("held", queued[0].text)
    }

    @Test
    fun clearCachePreservesPendingPermissions() {
        val store = seededStore()
        assertEquals(1, store.pendingCards(Source.Desktop, "c1").size)
        store.clearCachedHistory()
        assertEquals(1, store.pendingCards(Source.Desktop, "c1").size)
        assertTrue(store.pendingSubmitting("p1"))
        assertTrue(store.current().perms.containsKey("p1"))
    }

    @Test
    fun clearCachePreservesActiveTurn() {
        val store = seededStore()
        store.setSending(Source.Desktop, "c1", true)
        store.clearCachedHistory()
        val conv = store.conversation(Source.Desktop, "c1")
        assertTrue(conv.sending)
        assertEquals(2, conv.messages.size)
    }

    @Test
    fun clearCacheRejectsOldAsyncWrites() {
        val store = seededStore()
        val generationBefore = store.current().generation
        store.clearCachedHistory()
        assertEquals(generationBefore + 1, store.current().generation)
        // The durable half of the same fence: LocalCache.clear bumps the
        // write epoch so pre-clear async writes are rejected at exec time.
        val cache = mainSource("data/LocalCache.kt")
        val clearBody = cache.substringAfter("suspend fun clear()")
            .substringBefore("suspend fun purgeLegacyCli")
        assertTrue(
            "LocalCache.clear must bump the write epoch",
            clearBody.contains("bumpWriteEpoch()")
        )
        // And the controller must no longer fake an unpair to clear cache.
        val controller = mainSource("data/AppController.kt")
        val clearLocal = controller.substringAfter("fun clearLocalCache()")
            .substringBefore("// -- Keep-alive")
        assertFalse(
            "cache clear must not resetForUnpair",
            clearLocal.contains("store.resetForUnpair()")
        )
        assertTrue(clearLocal.contains("store.clearCachedHistory()"))
    }

    @Test
    fun unpairStillClearsAllHostState() {
        val store = seededStore()
        store.resetForUnpair()
        val state = store.current()
        assertTrue(state.convs.isEmpty())
        assertTrue(state.perms.isEmpty())
        assertTrue(state.quests.isEmpty())
        assertTrue(state.sessions.isEmpty())
        assertEquals(ConnState.Offline, state.conn) // StoreState default
    }

    // ---- A11: honest result reporting --------------------------------------

    @Test
    fun cacheClearSuccessReportsSuccess() {
        assertEquals("本地缓存已清空", cacheClearMessage(CacheClearResult.Success, memOk = true, diskOk = true))
        assertEquals("历史已清理，索引或空间回收未完成", cacheClearMessage(CacheClearResult.PartialFailure, memOk = true, diskOk = true))
    }

    @Test
    fun cacheClearDatabaseFailureKeepsRuntimeState() {
        assertEquals(
            "本地缓存清理失败，请重试",
            cacheClearMessage(CacheClearResult.Failure, memOk = true, diskOk = true)
        )
        // Controller wiring: only a non-failure touches the runtime store.
        val controller = mainSource("data/AppController.kt")
        val clearLocal = controller.substringAfter("fun clearLocalCache()")
            .substringBefore("// -- Keep-alive")
        assertTrue(clearLocal.contains("CacheClearResult.Failure"))
        assertTrue(clearLocal.contains("cacheClearMessage("))
    }

    @Test
    fun cacheClearImageFailureReportsPartialFailure() {
        val expected = "历史缓存已清理，部分图片缓存清理失败"
        assertEquals(expected, cacheClearMessage(CacheClearResult.Success, memOk = false, diskOk = true))
        assertEquals(expected, cacheClearMessage(CacheClearResult.Success, memOk = true, diskOk = false))
        assertEquals(expected, cacheClearMessage(CacheClearResult.PartialFailure, memOk = false, diskOk = false))
    }

    @Test
    fun cacheClearCancellationPropagates() {
        // Wiring-level: neither layer may swallow CancellationException
        // into a success/failure verdict.
        val cache = mainSource("data/LocalCache.kt")
        val clearBody = cache.substringAfter("suspend fun clear()")
            .substringBefore("suspend fun purgeLegacyCli")
        assertTrue(clearBody.contains("CancellationException"))
        val controller = mainSource("data/AppController.kt")
        val clearLocal = controller.substringAfter("fun clearLocalCache()")
            .substringBefore("// -- Keep-alive")
        assertTrue(clearLocal.contains("CancellationException"))
    }

    @Test
    fun cacheClearPreservesOwnerIdentity() {
        val cache = mainSource("data/LocalCache.kt")
        val clearBody = cache.substringAfter("suspend fun clear()")
            .substringBefore("suspend fun purgeLegacyCli")
        assertTrue(
            "clear must snapshot the owner before wiping kv_meta",
            clearBody.contains("OWNER_KEY")
        )
        assertTrue(
            "clear must restore the owner row it just deleted",
            clearBody.contains("put(OWNER_KEY") || clearBody.contains("put(\"key\", OWNER_KEY)")
        )
    }

    // ---- A07: eviction deletes the real cursor with the rows ---------------

    private fun evictBody(cache: String): String =
        cache.substringAfter("private fun evictIfNeeded")
            .substringBefore("private fun roleWire")

    @Test
    fun evictionRemovesMessageCursorAndTimelineTogether() {
        val cache = mainSource("data/LocalCache.kt")
        val body = evictBody(cache)
        assertTrue(body.contains("db.delete(\"messages\""))
        assertTrue(body.contains("db.delete(\"sessions\""))
        assertTrue(body.contains("db.delete(\"sync_cursors\""))
        assertTrue(
            "eviction must delete the kv_meta cursor row in the same transaction",
            body.contains("syncCursorKey(src, cid)")
        )
        assertTrue(body.contains("\"kv_meta\""))
        // Writer and evictor must agree on the exact key (no prefix scans).
        assertEquals("sync_cursor\u0000desktop\u0000c1", syncCursorKey("desktop", "c1"))
    }

    @Test
    fun evictionPreservesOtherConversations() {
        val cache = mainSource("data/LocalCache.kt")
        val body = evictBody(cache)
        assertFalse("eviction must not LIKE-scan kv_meta", body.contains("LIKE"))
        assertTrue(body.contains("\"key=?\""))
        assertTrue(body.contains("\"source=? AND cid=?\""))
    }

    @Test
    fun evictionPreservesOwner() {
        val cache = mainSource("data/LocalCache.kt")
        val body = evictBody(cache)
        assertFalse(
            "eviction must never delete the owner row",
            body.contains("OWNER_KEY")
        )
    }

    @Test
    fun evictedConversationReopensWithCleanBaseline() {
        // Wiring-level (no JVM SQLite): the evictor deletes by the very
        // key the cursor writer writes, so a reopened conversation finds
        // no stale cursor and re-derives its baseline from history.
        val cache = mainSource("data/LocalCache.kt")
        assertTrue(cache.contains("put(\"key\", syncCursorKey(source.wire, cid))"))
        assertTrue(evictBody(cache).contains("syncCursorKey(src, cid)"))
    }

    @Test
    fun pairingPersistsCredentialsBeforeStampingDbOwner() {
        val controller = mainSource("data/AppController.kt")
        val pairBody = controller.substringAfter("fun pairWithTarget(")
            .substringBefore("private fun pairDeviceName(")
        val saveIdx = pairBody.indexOf("vault.save(")
        val ownerIdx = pairBody.indexOf("localCache.setOwnerDeviceId(")
        assertTrue("vault.save must be present in pairWithTarget", saveIdx > 0)
        assertTrue("setOwnerDeviceId must be present in pairWithTarget", ownerIdx > 0)
        assertTrue(
            "vault.save must succeed before stamping ownerDeviceId into SQLite",
            saveIdx < ownerIdx
        )
    }
}
