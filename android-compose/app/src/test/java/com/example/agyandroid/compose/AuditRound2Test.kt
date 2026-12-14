package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AuditRound2Test {

    // ---- A16: identity fence rotation invalidates old captures.
    @Test
    fun identityGuardRotationInvalidatesCaptures() {
        val guard = IdentityGuard()
        guard.rotate("device-A")
        val capA = guard.capture()
        assertTrue(guard.isCurrent(capA))

        guard.rotate("") // unpair wipe
        assertFalse(guard.isCurrent(capA))

        val capEmpty = guard.capture()
        assertTrue(guard.isCurrent(capEmpty))

        guard.rotate("device-B") // rebind to a different host
        assertFalse(guard.isCurrent(capEmpty))
        assertFalse(guard.isCurrent(capA))
        assertTrue(guard.isCurrent(guard.capture()))
        assertEquals("device-B", guard.currentDeviceId())
    }

    // ---- A06: reconcile decisions across the three send states.
    @Test
    fun pendingReconcileDecisionTable() {
        // Echo replaced by its history copy -> complete, whatever else.
        assertEquals(PendingReconcile.Complete, pendingReconcileAction(accepted = true, confirmedInHistory = true, hostRunning = true))
        assertEquals(PendingReconcile.Complete, pendingReconcileAction(accepted = false, confirmedInHistory = true, hostRunning = false))
        // Host-accepted but not yet in history -> keep waiting.
        assertEquals(PendingReconcile.Keep, pendingReconcileAction(accepted = true, confirmedInHistory = false, hostRunning = false))
        assertEquals(PendingReconcile.Keep, pendingReconcileAction(accepted = true, confirmedInHistory = false, hostRunning = null))
        // Merely queued, host idle/unknown -> restore as unknown (never resend).
        assertEquals(PendingReconcile.RestoreUnknown, pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = false))
        assertEquals(PendingReconcile.Keep, pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = null))
        // Merely queued but a turn is running on the host: it may be ours.
        assertEquals(PendingReconcile.Keep, pendingReconcileAction(accepted = false, confirmedInHistory = false, hostRunning = true))
    }

    @Test
    fun turnDoneAloneDoesNotRetireUnconfirmedSteerEcho() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, "c1", "主问题", emptyList(), "cmid-main")
        store.confirmEcho(Source.Desktop, "c1", "cmid-main")
        store.appendLocalUser(Source.Desktop, "c1", "补充一句", emptyList(), "cmid-steer")
        store.applyFrame(
            ServerFrame(type = SERVER_TURN_DONE, source = "desktop", cid = "c1", stopReason = "end_turn", atMs = 10)
        )
        val conv = store.conversation(Source.Desktop, "c1")
        // The still-unconfirmed supplement survives the main turn's end.
        assertEquals(setOf("cmid-steer"), conv.unconfirmedEchoIds)
        assertTrue(conv.messages.any { it.id == "local:cmid-steer" })
    }

    @Test
    fun pendingSendsPersistRoundTripAndClearOnIdentityWipe() {
        val stored = StoredPendingSend(
            clientMessageId = "cmid-9", text = "断线前的草稿",
            attachments = listOf(StoredAttachment("a1", "图.png", "content://img/1")),
            steer = false, accepted = true
        )
        val prefs = AppPrefs().withPendingSendsStored(mapOf("desktop|c1" to listOf(stored)))
        val json = BridgeJson.encodeToString(AppPrefs.serializer(), prefs)
        val decoded = BridgeJson.decodeFromString<AppPrefs>(json)
        assertEquals(listOf(stored), decoded.pendingSends["desktop|c1"])
        assertTrue(decoded.withIdentityCleared().pendingSends.isEmpty())
    }

    // ---- A03: rebuild drops the dead timeline wholesale.
    private fun m(seq: Long) = Message(id = "m-$seq", role = Role.Assistant, text = "消息$seq", seq = seq)

    @Test
    fun rebuildDropsOldHighSeqRowsNormalTailKeepsThem() {
        val store = ChatStore()
        store.seedConversation(Source.Desktop, "c1", (300L..350L).map { m(it) }, partial = false)
        val startSeqs = (300L..350L).toSet()
        val shortHistory = (1L..5L).map { m(it) }

        // Normal tail merge shelters rows newer than the page (old rules)...
        store.setHistory(Source.Desktop, "c1", shortHistory, requestStartSeqs = startSeqs)
        assertTrue(store.conversation(Source.Desktop, "c1").messages.any { it.seq == 350L })

        // ...but the rebuild path must not.
        val store2 = ChatStore()
        store2.seedConversation(Source.Desktop, "c1", (300L..350L).map { m(it) }, partial = false)
        store2.setHistory(Source.Desktop, "c1", shortHistory, requestStartSeqs = startSeqs, rebuild = true)
        val seqs = store2.conversation(Source.Desktop, "c1").messages.map { it.seq }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L), seqs)
    }

    @Test
    fun rebuildKeepsInflightArrivalsAndLocalEchoesOnly() {
        val store = ChatStore()
        store.seedConversation(Source.Desktop, "c2", (300L..305L).map { m(it) }, partial = false)
        store.appendLocalUser(Source.Desktop, "c2", "还没确认的", emptyList(), "cmid-live")
        // A new-timeline live row lands during the rebuild flight.
        store.mergeIncremental(Source.Desktop, "c2", listOf(m(6)))
        store.setHistory(
            Source.Desktop, "c2", (1L..5L).map { m(it) },
            requestStartSeqs = (300L..305L).toSet(), rebuild = true
        )
        val conv = store.conversation(Source.Desktop, "c2")
        val seqs = conv.messages.map { it.seq }
        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 0L), seqs)
        assertEquals(setOf("cmid-live"), conv.unconfirmedEchoIds)
    }

    // ---- Source gates for wiring JVM tests cannot reach.
    private fun mainFile(rel: String): String {
        val f = File("src/main/java/com/example/agyandroid/compose/$rel")
        assertTrue("missing $rel", f.isFile)
        return f.readText()
    }

    @Test
    fun atomicCacheCommitAndRebuildWiringPresent() {
        val cache = mainFile("data/LocalCache.kt")
        assertTrue(cache.contains("fun saveMessagesAndCursor"))
        assertTrue(cache.contains("fun replaceConversation"))
        assertTrue(cache.contains("bumpWriteEpoch"))
        val controller = mainFile("data/AppController.kt")
        assertTrue(controller.contains("rebuild = true"))
        assertTrue(controller.contains("saveMessagesAndCursor"))
        assertTrue(controller.contains("reconcilePendings"))
        assertTrue(controller.contains("identityGuard.rotate"))
        val service = mainFile("KeepAliveService.kt")
        assertTrue(service.contains("override fun onTimeout(startId: Int, fgsType: Int)"))
        assertTrue(service.contains("FOREGROUND_SERVICE_TYPE_DATA_SYNC"))
    }
}
