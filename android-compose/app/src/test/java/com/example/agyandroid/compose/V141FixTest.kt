package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.ActivityResponse
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.ClientFrame
import com.example.agyandroid.compose.data.ModelOption
import com.example.agyandroid.compose.data.PendingQuestionItem
import com.example.agyandroid.compose.data.Question
import com.example.agyandroid.compose.data.QuestionItem
import com.example.agyandroid.compose.data.QuestionOption
import com.example.agyandroid.compose.data.SERVER_PROMPT_ACK
import com.example.agyandroid.compose.data.SERVER_SESSION_CONFIG
import com.example.agyandroid.compose.data.SERVER_TEXT_DELTA
import com.example.agyandroid.compose.data.SERVER_TURN_DONE
import com.example.agyandroid.compose.data.ServerFrame
import com.example.agyandroid.compose.data.SessionConfig
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.itemsOrSingle
import com.example.agyandroid.compose.data.mergeSessionConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * v1.4.1 locks: cold-bridge config survival (fix 6.2), the activity
 * snapshot staying in step with streams/reconciles (fix 7.1), and the
 * multi-question wire additions (fix 4.3).
 */
class V141FixTest {

    private val fullConfig = SessionConfig(
        model = "gemini-4-neon", thoughtLevel = "high", mode = "default",
        models = listOf(ModelOption("gemini-4-neon", "Neon")),
        thoughtLevels = listOf(com.example.agyandroid.compose.data.ConfigOption("high", "High")),
        modes = listOf(com.example.agyandroid.compose.data.ConfigOption("default", "Default"))
    )

    // ---- fix 6.2: merge, never blank ------------------------------------

    @Test
    fun mergeSessionConfigKeepsKnownAxesWhenIncomingIsEmpty() {
        assertEquals(fullConfig, mergeSessionConfig(fullConfig, SessionConfig()))
        val partial = SessionConfig(thoughtLevel = "xhigh")
        val merged = mergeSessionConfig(fullConfig, partial)
        assertEquals("gemini-4-neon", merged.model)
        assertEquals("xhigh", merged.thoughtLevel)
        assertEquals(fullConfig.models, merged.models)
        assertEquals(fullConfig, mergeSessionConfig(SessionConfig(), fullConfig))
    }

    @Test
    fun setConfigNeverBlanksAKnownConfig() {
        val store = ChatStore()
        store.setConfig(Source.Desktop, "c1", fullConfig)
        store.setConfig(Source.Desktop, "c1", SessionConfig())
        assertEquals(fullConfig, store.conversation(Source.Desktop, "c1").config)
    }

    @Test
    fun sessionConfigFrameMergesIntoTheOpenChat() {
        val store = ChatStore()
        store.setConfig(Source.Desktop, "c1", fullConfig)
        store.applyFrame(
            ServerFrame(
                type = SERVER_SESSION_CONFIG, source = "desktop", cid = "c1",
                config = SessionConfig(thoughtLevel = "low", mode = "plan")
            )
        )
        val cfg = store.conversation(Source.Desktop, "c1").config
        assertEquals("gemini-4-neon", cfg.model)
        assertEquals("low", cfg.thoughtLevel)
        assertEquals("plan", cfg.mode)
        assertEquals(fullConfig.models, cfg.models)
    }

    @Test
    fun sessionConfigFrameDecodesFromTheWire() {
        val frame = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"session_config","source":"desktop","cid":"c1","config":{"model":"gemini-4-neon","thoughtLevel":"high","mode":"default","models":[{"id":"gemini-4-neon","name":"Neon"}],"thoughtLevels":[],"modes":[]}}"""
        )
        assertEquals(SERVER_SESSION_CONFIG, frame.type)
        assertEquals("gemini-4-neon", frame.config?.model)
        assertEquals("high", frame.config?.thoughtLevel)
    }

    // ---- fix 7.1: activity stays in step ---------------------------------

    @Test
    fun liveFramesLightTheRunningCountOnceAndTurnDoneClearsIt() {
        val store = ChatStore()
        store.setActivity(ActivityResponse())
        store.applyFrame(ServerFrame(type = SERVER_PROMPT_ACK, source = "desktop", cid = "c1", atMs = 100))
        assertEquals(1, store.current().activity?.running?.size)
        store.applyFrame(
            ServerFrame(type = SERVER_TEXT_DELTA, source = "desktop", cid = "c1", messageId = "m1", delta = "你好", atMs = 110)
        )
        assertEquals("still one running turn, no duplicate", 1, store.current().activity?.running?.size)
        store.applyFrame(ServerFrame(type = SERVER_TURN_DONE, source = "desktop", cid = "c1", atMs = 120))
        assertEquals(0, store.current().activity?.running?.size)
    }

    @Test
    fun reconcilePendingKeepsTheActivitySliceInStep() {
        val store = ChatStore()
        store.setActivity(ActivityResponse())
        val question = Question(
            id = "q-req", source = "desktop", sessionId = "c1",
            question = "Which fruit?",
            items = listOf(
                QuestionItem(id = "q1", question = "Which fruit?", allowCustom = true,
                    options = listOf(QuestionOption("q1_opt1", "apple")))
            )
        )
        store.reconcilePending(Source.Desktop, "c1", emptyList(), listOf(question))
        val act = store.current().activity!!
        assertEquals(1, act.questions.size)
        assertEquals("q-req", act.questions[0].question.id)
        assertEquals(1, act.questions[0].question.items.size)
        store.reconcilePending(Source.Desktop, "c1", emptyList(), emptyList())
        assertEquals("snapshot-empty clears the activity slice too", 0, store.current().activity?.questions?.size)
    }

    // ---- fix 4.3: multi-question wire ------------------------------------

    @Test
    fun questionWithItemsDecodesAndFoldsToOneItemOnLegacyFrames() {
        val q = BridgeJson.decodeFromString<Question>(
            """{"id":"r1","source":"desktop","sessionId":"c1","header":"The agent has 2 questions.","question":"Fruit?","multiSelect":false,"options":[{"optionId":"q1_opt1","label":"apple"}],"atMs":5,"items":[{"id":"q1","question":"Fruit?","multiSelect":false,"allowCustom":true,"options":[{"optionId":"q1_opt1","label":"apple"}]},{"id":"q2","question":"Toppings?","multiSelect":true,"allowCustom":true,"options":[{"optionId":"q2_opt1","label":"cheese"}]}],"allowCustom":true}"""
        )
        assertEquals(2, q.items.size)
        assertTrue(q.items[1].multiSelect)
        assertTrue(q.allowCustom)
        assertEquals(2, q.itemsOrSingle().size)

        val legacy = BridgeJson.decodeFromString<Question>(
            """{"id":"r2","source":"desktop","sessionId":"c1","question":"Old?","multiSelect":true,"options":[{"optionId":"allow_once","label":"allow"}],"atMs":5}"""
        )
        val folded = legacy.itemsOrSingle()
        assertEquals(1, folded.size)
        assertEquals("Old?", folded[0].question)
        assertTrue(folded[0].multiSelect)
    }

    @Test
    fun questionReplyEncodesItemAnswers() {
        val frame = ClientFrame(
            type = "question_reply", source = "desktop", cid = "c1", requestId = "r1",
            answers = listOf("q1_opt1"),
            itemAnswers = mapOf("q1" to listOf("q1_opt1"), "q2" to listOf("q2_opt1", "custom"))
        )
        val wire = BridgeJson.encodeToString(ClientFrame.serializer(), frame)
        assertTrue(wire.contains("\"itemAnswers\""))
        assertTrue(wire.contains("\"q2\""))
        // And a legacy reply without itemAnswers stays lean.
        val legacy = BridgeJson.encodeToString(
            ClientFrame.serializer(),
            ClientFrame(type = "question_reply", answers = listOf("x"))
        )
        assertFalse(legacy.contains("itemAnswers"))
    }
}
