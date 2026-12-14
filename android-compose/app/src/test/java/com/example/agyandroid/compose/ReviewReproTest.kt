package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test

class ReviewReproTest {
    @Test fun oldUserRevisionMustNotConsumeANewIdenticalPendingSend() {
        val store = ChatStore()
        val old = Message(id = "tr-old", role = Role.User, text = "continue", seq = 1)
        store.setHistory(Source.Desktop, "c1", listOf(old))
        store.appendLocalUser(Source.Desktop, "c1", "continue", emptyList(), "new-send")
        // A reread/backfill of an existing transcript user row has no cmid.
        store.mergeIncremental(Source.Desktop, "c1", listOf(old))
        val conv = store.conversation(Source.Desktop, "c1")
        println("REPRO rows=" + conv.messages.map { it.id + ":" + it.seq })
        assertEquals("Existing history must occur once", 1, conv.messages.count { it.seq == 1L })
        assertTrue("Pending new send must survive", conv.messages.any { it.id == "local:new-send" })
    }

    @Test fun continuousIdenticalSendsEachLandOnceInOrder() {
        val store = ChatStore()
        val old = Message(id = "tr-old", role = Role.User, text = "continue", seq = 1)
        store.setHistory(Source.Desktop, "c1", listOf(old))
        store.appendLocalUser(Source.Desktop, "c1", "continue", emptyList(), "send-a")
        store.appendLocalUser(Source.Desktop, "c1", "continue", emptyList(), "send-b")
        // Backfill noise first: the old row must not eat either pending send.
        store.mergeIncremental(Source.Desktop, "c1", listOf(old))
        // Server copies land FIFO (unstamped bridge rows, seq beyond known tail).
        store.mergeIncremental(Source.Desktop, "c1", listOf(Message(id = "tr-2", role = Role.User, text = "continue", seq = 2)))
        store.mergeIncremental(Source.Desktop, "c1", listOf(Message(id = "tr-3", role = Role.User, text = "continue", seq = 3)))
        val conv = store.conversation(Source.Desktop, "c1")
        assertEquals(listOf(1L, 2L, 3L), conv.messages.map { it.seq })
        assertEquals(3, conv.messages.count { it.text == "continue" })
        assertTrue(conv.messages.none { it.id.startsWith("local:") })
        assertTrue(conv.unconfirmedEchoIds.isEmpty())
    }

    @Test fun olderPageBackfillMustNotConsumePendingSend() {
        val store = ChatStore()
        store.setHistory(
            Source.Desktop, "c1",
            listOf(
                Message(id = "tr-5", role = Role.Assistant, text = "a5", seq = 5),
                Message(id = "tr-6", role = Role.Assistant, text = "a6", seq = 6)
            )
        )
        store.appendLocalUser(Source.Desktop, "c1", "continue", emptyList(), "new-send")
        // Upward pagination delivers an older same-text row the conv never had.
        store.prependOlder(
            Source.Desktop, "c1",
            listOf(
                Message(id = "tr-3", role = Role.User, text = "continue", seq = 3),
                Message(id = "tr-4", role = Role.Assistant, text = "a4", seq = 4)
            )
        )
        val conv = store.conversation(Source.Desktop, "c1")
        assertTrue("Pending send must survive backfill", conv.messages.any { it.id == "local:new-send" })
        assertEquals(1, conv.messages.count { it.seq == 3L })
        assertEquals(listOf(3L, 4L, 5L, 6L), conv.messages.filter { it.seq > 0 }.map { it.seq })
    }

    @Test fun pendingImagesSurviveBackfillThenCarryToServerCopy() {
        val store = ChatStore()
        val old = Message(id = "tr-old", role = Role.User, text = "look", seq = 1)
        store.setHistory(Source.Desktop, "c1", listOf(old))
        store.appendLocalUser(Source.Desktop, "c1", "look", listOf("content://img/9"), "img-send")
        store.mergeIncremental(Source.Desktop, "c1", listOf(old))
        var conv = store.conversation(Source.Desktop, "c1")
        assertEquals(listOf("content://img/9"), conv.messages.first { it.id == "local:img-send" }.images)
        // The real server copy (stamped) replaces the echo and inherits previews.
        store.mergeIncremental(
            Source.Desktop, "c1",
            listOf(Message(id = "tr-2", role = Role.User, text = "look", seq = 2, clientMessageId = "img-send"))
        )
        conv = store.conversation(Source.Desktop, "c1")
        assertEquals(listOf(1L, 2L), conv.messages.map { it.seq })
        assertEquals(listOf("content://img/9"), conv.messages.first { it.seq == 2L }.images)
        assertTrue(conv.messages.none { it.id.startsWith("local:") })
    }

    @Test fun ackedEchoIsConsumedByItsLateServerRowBelowTail() {
        val store = ChatStore()
        store.setHistory(
            Source.Desktop, "c1",
            listOf(1L, 2L, 3L, 7L, 8L, 9L).map { Message(id = "tr-$it", role = Role.Assistant, text = "a$it", seq = it) }
        )
        store.appendLocalUser(Source.Desktop, "c1", "late", emptyList(), "ack-send")
        store.confirmEcho(Source.Desktop, "c1", "ack-send")
        // Host acked it, so its unstamped transcript row (seq below the
        // already-synced tail) is proof enough on text match.
        store.mergeIncremental(
            Source.Desktop, "c1",
            listOf(Message(id = "tr-late", role = Role.User, text = "late", seq = 5))
        )
        val conv = store.conversation(Source.Desktop, "c1")
        assertTrue(conv.messages.none { it.id == "local:ack-send" })
        assertTrue(conv.messages.any { it.id == "tr-late" && it.seq == 5L })
    }

    @Test fun tailRefetchMustNotEraseANewIdenticalPendingSend() {
        val store = ChatStore()
        val old = Message(id = "tr-old", role = Role.User, text = "continue", seq = 1)
        store.setHistory(Source.Desktop, "c1", listOf(old))
        store.appendLocalUser(Source.Desktop, "c1", "continue", emptyList(), "new-send")
        store.setHistory(Source.Desktop, "c1", listOf(old))
        val conv = store.conversation(Source.Desktop, "c1")
        println("REPRO tail rows=" + conv.messages.map { it.id + ":" + it.seq })
        assertTrue("Pending new send must survive old tail fetch", conv.messages.any { it.id == "local:new-send" })
    }
}
