package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.Attachment
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.ConversationState
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.ui.ChatScrollFollowPolicy
import com.example.agyandroid.compose.ui.userImageIsLocal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class V111PolishTest {

    // -- Message.images wire compatibility ------------------------------------

    @Test
    fun messageImagesRoundTripAndLegacyDecode() {
        val withImages = Message(
            id = "m2", role = Role.User, text = "看图", seq = 4,
            images = listOf(".user_uploaded/a.jpg", ".user_uploaded/b.png")
        )
        val encoded = BridgeJson.encodeToString(Message.serializer(), withImages)
        assertTrue(encoded.contains("\"images\":[\".user_uploaded/a.jpg\",\".user_uploaded/b.png\"]"))
        val decoded = BridgeJson.decodeFromString<Message>(encoded)
        assertEquals(withImages.images, decoded.images)
        assertEquals(Role.User, decoded.role)

        // A legacy frame with no images key decodes to the empty default.
        val legacy = BridgeJson.decodeFromString<Message>(
            """{"id":"m1","role":"user","text":"继续","seq":3}"""
        )
        assertEquals("继续", legacy.text)
        assertEquals(3L, legacy.seq)
        assertTrue(legacy.images.isEmpty())

        // And a message without images puts no images key on the wire.
        val plain = BridgeJson.encodeToString(
            Message.serializer(),
            Message(id = "m1", role = Role.User, text = "继续", seq = 3)
        )
        assertFalse(plain.contains("images"))
    }

    @Test
    fun localEchoCarriesContentPreviewRefs() {
        val store = ChatStore()
        store.appendLocalUser(
            Source.Desktop, "c1", "看图",
            listOf("content://media/external/images/42")
        )
        val conv = store.conversation(Source.Desktop, "c1")
        assertEquals(1, conv.messages.size)
        assertEquals(listOf("content://media/external/images/42"), conv.messages[0].images)
        assertTrue(userImageIsLocal(conv.messages[0].images[0]))

        val picked = Attachment(id = "att1", name = "a.jpg", localUri = "content://media/external/images/42")
        assertEquals("content://media/external/images/42", picked.localUri)
        assertTrue(userImageIsLocal(picked.localUri))
        assertFalse(userImageIsLocal(".user_uploaded/a.jpg"))
        assertFalse(userImageIsLocal(""))
    }

    // -- Strict atEnd ------------------------------------------------------------

    @Test
    fun atEndIsIndexZeroWithin48pxOnly() {
        assertTrue(ChatScrollFollowPolicy.isAtEnd(0, 0))
        assertTrue(ChatScrollFollowPolicy.isAtEnd(0, 48))
        assertFalse(ChatScrollFollowPolicy.isAtEnd(0, 49))
        assertFalse(ChatScrollFollowPolicy.isAtEnd(1, 0))
        assertFalse(ChatScrollFollowPolicy.isAtEnd(2, 10))
        assertEquals(48, ChatScrollFollowPolicy.AT_END_MAX_OFFSET)
    }

    // -- Follow policy: every signal, every position ------------------------------

    /**
     * [sticky] is the tracker's pinned state; it defaults to the live
     * position, which is the only reading the old three-argument shape
     * could express. v1.5.0 added the live [atEnd] as a separate input, so
     * the two are spelled out separately here.
     */
    private fun decide(
        signal: ChatScrollFollowPolicy.Signal,
        atEnd: Boolean,
        scrolling: Boolean,
        pill: Boolean,
        sticky: Boolean = atEnd
    ) = ChatScrollFollowPolicy.decide(signal, sticky, scrolling, pill, atEnd = atEnd)

    @Test
    fun newContentFollowsOnlyFromTrueEndWhileNotDragging() {
        for (signal in listOf(
            ChatScrollFollowPolicy.Signal.MaxSeqAdvanced,
            ChatScrollFollowPolicy.Signal.StreamGrew,
            ChatScrollFollowPolicy.Signal.TailUpdated
        )) {
            // Truly at the end, not dragging: follow and clear any pill.
            var d = decide(signal, atEnd = true, scrolling = false, pill = true)
            assertEquals(ChatScrollFollowPolicy.Action.FollowToBottom, d.action)
            assertFalse(d.hasNewBelow)
            d = decide(signal, atEnd = true, scrolling = false, pill = false)
            assertEquals(ChatScrollFollowPolicy.Action.FollowToBottom, d.action)
            assertFalse(d.hasNewBelow)

            // At the end but mid-drag: never grab the screen. v1.5.0: and
            // never latch the pill either — the reader is still looking at
            // the newest row (this is the reverse list's rubber band), so
            // the answer is a plain no-op.
            d = decide(signal, atEnd = true, scrolling = true, pill = false)
            assertEquals(ChatScrollFollowPolicy.Action.None, d.action)
            assertFalse(d.hasNewBelow)

            // Pinned, but the live sample has moved off the end mid-drag:
            // a genuine read-up, so the pill still lights.
            d = decide(signal, atEnd = false, scrolling = true, pill = false, sticky = true)
            assertEquals(ChatScrollFollowPolicy.Action.ShowNewBelow, d.action)
            assertTrue(d.hasNewBelow)

            // Scrolled up any distance (even inside one long reply): hold.
            d = decide(signal, atEnd = false, scrolling = false, pill = false)
            assertEquals(ChatScrollFollowPolicy.Action.ShowNewBelow, d.action)
            assertTrue(d.hasNewBelow)
            d = decide(signal, atEnd = false, scrolling = true, pill = true)
            assertEquals(ChatScrollFollowPolicy.Action.ShowNewBelow, d.action)
            assertTrue(d.hasNewBelow)
        }
    }

    @Test
    fun prependAndRollbackNeverTriggerOrClearThePill() {
        for (signal in listOf(
            ChatScrollFollowPolicy.Signal.PrependOlder,
            ChatScrollFollowPolicy.Signal.ExternalBusyRollback
        )) {
            for (atEnd in listOf(true, false)) {
                for (scrolling in listOf(true, false)) {
                    for (pill in listOf(true, false)) {
                        val d = decide(signal, atEnd, scrolling, pill)
                        assertEquals(ChatScrollFollowPolicy.Action.None, d.action)
                        assertEquals(pill, d.hasNewBelow)
                    }
                }
            }
        }
    }

    @Test
    fun pillClearsOnlyOnTapOrTrueEnd() {
        // Returning to the true end clears; being away never sets it.
        assertFalse(ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(atEnd = true, hasNewBelow = true))
        assertFalse(ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(atEnd = true, hasNewBelow = false))
        assertTrue(ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(atEnd = false, hasNewBelow = true))
        assertFalse(ChatScrollFollowPolicy.hasNewBelowAfterPositionChange(atEnd = false, hasNewBelow = false))

        val tapped = ChatScrollFollowPolicy.onPillTapped()
        assertEquals(ChatScrollFollowPolicy.Action.FollowToBottom, tapped.action)
        assertFalse(tapped.hasNewBelow)
    }

    @Test
    fun conversationStateDefaultsStayStable() {
        // The new Attachment/Message defaults keep old constructions compiling
        // and equal: no schema-like break in stored snapshots.
        val conv = ConversationState(source = Source.Desktop, cid = "c1")
        assertTrue(conv.attachments.isEmpty())
        assertEquals("", Attachment().localUri)
        assertTrue(Message(images = emptyList()).images.isEmpty())
    }

    @Test
    fun bridgeJsonCoercesGoNilSlicesInHistoryConfig() {
        // Go's encoding/json emits null for uninitialized nil slices on a cold
        // TryLock snapshot; BridgeJson must coerce those to emptyList() cleanly.
        val wire = """{"source":"desktop","cid":"c1","config":{"model":"","thoughtLevel":"","mode":"","models":null,"thoughtLevels":null,"modes":null},"messages":null}"""
        val decoded = BridgeJson.decodeFromString<com.example.agyandroid.compose.data.HistoryResponse>(wire)
        assertTrue(decoded.messages.isEmpty())
        assertTrue(decoded.config!!.models.isEmpty())
        assertTrue(decoded.config!!.thoughtLevels.isEmpty())
        assertTrue(decoded.config!!.modes.isEmpty())
    }
}
