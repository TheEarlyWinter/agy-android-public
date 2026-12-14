package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.HistoryResponse
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.SERVER_HISTORY_SYNC
import com.example.agyandroid.compose.data.SERVER_STEPS_UPDATE
import com.example.agyandroid.compose.data.ServerFrame
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.TodoStep
import com.example.agyandroid.compose.data.todoStepStatus
import com.example.agyandroid.compose.ui.shouldShowTodoBar
import com.example.agyandroid.compose.ui.summarizeTodoSteps
import com.example.agyandroid.compose.ui.todoBarHeaderTitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.4.0 (问题 4, Android half): the todo checklist wire + bar rules and
 * the companion avatar's built-in art. Source gates normalize line
 * endings first (CRLF checkouts).
 */
class TodoStepsTest {

    private fun sourceOf(relPath: String): String =
        File("src/main/java/com/example/agyandroid/compose/$relPath")
            .readText()
            .normalizeNewlines()

    // The companion frames are density-independent art and live in
    // res/drawable-nodpi; a plain drawable/ lookup would miss them.
    private fun resourceExists(name: String): Boolean =
        File("src/main/res/drawable-nodpi/$name").isFile ||
            File("src/main/res/drawable/$name").isFile

    // ------------------------------------------------------------------
    // Protocol: the wire contract, field for field
    // ------------------------------------------------------------------

    @Test
    fun todoStepDecodesTheAgreedFieldNames() {
        val step = BridgeJson.decodeFromString<TodoStep>("""{"title":"跑测试","status":"in_progress"}""")
        assertEquals("跑测试", step.title)
        assertEquals("in_progress", step.status)
    }

    @Test
    fun historyWithoutStepsFieldDecodesToNullAndDoesNotCrash() {
        val page = BridgeJson.decodeFromString<HistoryResponse>("""{"cid":"c1","messages":[]}""")
        assertNull("absent steps must stay distinguishable from an empty list", page.steps)
    }

    @Test
    fun historyCarriesStepsWhenPresentAndAnEmptyArrayIsNotAClear() {
        val withSteps = BridgeJson.decodeFromString<HistoryResponse>(
            """{"cid":"c1","steps":[{"title":"一","status":"done"},{"title":"二","status":"pending"}]}"""
        )
        assertEquals(2, withSteps.steps?.size)
        // The bridge tags the field `omitempty`, so [] never reaches the
        // wire; a hand-rolled one must read as "nothing to say", not
        // "delete the checklist".
        val empty = BridgeJson.decodeFromString<HistoryResponse>("""{"cid":"c1","steps":[]}""")
        assertEquals(emptyList<TodoStep>(), empty.steps)
        val store = ChatStore()
        store.setSteps(Source.Desktop, "c1", listOf(TodoStep("保留", "in_progress")))
        store.setSteps(Source.Desktop, "c1", emptyList())
        assertEquals("setSteps([]) is a no-op",
            listOf(TodoStep("保留", "in_progress")), store.conversation(Source.Desktop, "c1").steps)
    }

    @Test
    fun stepsUpdateFrameDecodes() {
        val frame = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"steps_update","source":"desktop","cid":"c1","steps":[{"title":"x","status":"done"}]}"""
        )
        assertEquals("steps_update", SERVER_STEPS_UPDATE)
        assertEquals(SERVER_STEPS_UPDATE, frame.type)
        assertEquals(listOf(TodoStep("x", "done")), frame.steps)
    }

    @Test
    fun historySyncFrameWithoutStepsLeavesThemNull() {
        val frame = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"history_sync","source":"desktop","cid":"c1","messages":[]}"""
        )
        assertNull(frame.steps)
    }

    @Test
    fun unknownStatusRendersAsPending() {
        assertEquals("pending", todoStepStatus(TodoStep("a", "weird")))
        assertEquals("pending", todoStepStatus(TodoStep("a", "")))
        // The bridge may normalize completed → done; either spelling works.
        assertEquals("done", todoStepStatus(TodoStep("a", "completed")))
        assertEquals("done", todoStepStatus(TodoStep("a", "done")))
        assertEquals("in_progress", todoStepStatus(TodoStep("a", "in_progress")))
        assertEquals("failed", todoStepStatus(TodoStep("a", "failed")))
        assertEquals("skipped", todoStepStatus(TodoStep("a", "skipped")))
    }

    // ------------------------------------------------------------------
    // Store: three sources, one conversation each, no bleed between chats
    // ------------------------------------------------------------------

    @Test
    fun setStepsTouchesOnlyTheNamedConversation() {
        val store = ChatStore()
        store.setSteps(Source.Desktop, "c1", listOf(TodoStep("A 的步骤", "in_progress")))
        store.setSteps(Source.Desktop, "c2", listOf(TodoStep("B 的步骤", "pending")))
        assertEquals(listOf(TodoStep("A 的步骤", "in_progress")), store.conversation(Source.Desktop, "c1").steps)
        assertEquals(listOf(TodoStep("B 的步骤", "pending")), store.conversation(Source.Desktop, "c2").steps)
        // A brand-new conversation starts empty — it can never inherit.
        assertEquals(emptyList<TodoStep>(), store.conversation(Source.Desktop, "c3").steps)
    }

    @Test
    fun stepsUpdateFrameReplacesTheWholeList() {
        val store = ChatStore()
        store.setSteps(Source.Desktop, "c1", listOf(TodoStep("旧 1", "pending"), TodoStep("旧 2", "pending")))
        store.applyFrame(
            ServerFrame(
                type = SERVER_STEPS_UPDATE, source = "desktop", cid = "c1",
                steps = listOf(TodoStep("新 1", "done"))
            )
        )
        assertEquals(listOf(TodoStep("新 1", "done")), store.conversation(Source.Desktop, "c1").steps)
    }

    @Test
    fun stepsUpdateWithoutStepsListKeepsTheBar() {
        val store = ChatStore()
        store.setSteps(Source.Desktop, "c1", listOf(TodoStep("保留", "in_progress")))
        store.applyFrame(
            ServerFrame(type = SERVER_STEPS_UPDATE, source = "desktop", cid = "c1", steps = null)
        )
        assertEquals(listOf(TodoStep("保留", "in_progress")), store.conversation(Source.Desktop, "c1").steps)
    }

    @Test
    fun anEmptyStepListNeverRetiresTheBar() {
        // No clear semantics exist: `omitempty` means [] cannot be told
        // apart from "the host said nothing", so both keep the checklist.
        val store = ChatStore()
        store.setSteps(Source.Desktop, "c1", listOf(TodoStep("还在", "in_progress")))
        store.applyFrame(
            ServerFrame(type = SERVER_STEPS_UPDATE, source = "desktop", cid = "c1", steps = emptyList())
        )
        assertEquals(listOf(TodoStep("还在", "in_progress")), store.conversation(Source.Desktop, "c1").steps)
        store.applyFrame(
            ServerFrame(
                type = SERVER_HISTORY_SYNC, source = "desktop", cid = "c1",
                messages = listOf(Message(id = "m9", role = Role.Assistant, text = "hi", seq = 9)),
                steps = emptyList()
            )
        )
        assertEquals(listOf(TodoStep("还在", "in_progress")), store.conversation(Source.Desktop, "c1").steps)
    }

    @Test
    fun historySyncAppliesStepsWhenCarriedAndKeepsThemWhenAbsent() {
        val store = ChatStore()
        store.setSteps(Source.Desktop, "c1", listOf(TodoStep("旧的", "pending")))
        store.applyFrame(
            ServerFrame(
                type = SERVER_HISTORY_SYNC, source = "desktop", cid = "c1",
                messages = listOf(Message(id = "m1", role = Role.Assistant, text = "hi", seq = 1)),
                steps = null
            )
        )
        assertEquals("an absent steps field must not wipe the bar",
            listOf(TodoStep("旧的", "pending")), store.conversation(Source.Desktop, "c1").steps)
        store.applyFrame(
            ServerFrame(
                type = SERVER_HISTORY_SYNC, source = "desktop", cid = "c1",
                messages = listOf(Message(id = "m2", role = Role.Assistant, text = "hi2", seq = 2)),
                steps = listOf(TodoStep("全新的", "done"))
            )
        )
        assertEquals(listOf(TodoStep("全新的", "done")), store.conversation(Source.Desktop, "c1").steps)
    }

    // ------------------------------------------------------------------
    // The bar's collapsed summary
    // ------------------------------------------------------------------

    @Test
    fun summaryShowsTheRunningStepAndTheDoneCounter() {
        val steps = listOf(
            TodoStep("读方案", "done"),
            TodoStep("改代码", "in_progress"),
            TodoStep("跑测试", "pending")
        )
        val s = summarizeTodoSteps(steps)
        assertEquals(3, s.total)
        assertEquals(1, s.done)
        assertEquals("改代码", s.activeTitle)
        assertEquals("改代码", s.headline)
        assertFalse(s.finished)
    }

    @Test
    fun summarySaysEverythingIsDoneOnlyWhenNoWorkIsLeft() {
        val done = summarizeTodoSteps(listOf(TodoStep("a", "done"), TodoStep("b", "done")))
        assertEquals("全部步骤已完成", done.headline)
        assertTrue(done.finished)
        // Skipped counts as finished (the plan is over) but never inflates
        // the done/total counter.
        val skipped = summarizeTodoSteps(listOf(TodoStep("a", "done"), TodoStep("b", "skipped")))
        assertEquals("全部步骤已完成", skipped.headline)
        assertTrue(skipped.finished)
        assertEquals(1, skipped.done)
        // A failed step is NOT finished: the bar must stay open on it.
        val failed = summarizeTodoSteps(listOf(TodoStep("a", "done"), TodoStep("b", "failed")))
        assertFalse(failed.finished)
        assertFalse(failed.headline == "全部步骤已完成")
    }

    @Test
    fun headerTitleNeverRepeatsTheRunningStep() {
        // v1.4.1 (fix 1): expanded, the list below already prints every
        // step, so the header must not repeat the running step's title.
        val running = summarizeTodoSteps(
            listOf(
                TodoStep("Run pwd command", "in_progress"),
                TodoStep("改代码", "pending"),
                TodoStep("跑测试", "pending")
            )
        )
        assertEquals("Run pwd command", todoBarHeaderTitle(running, expanded = false))
        assertEquals("执行步骤", todoBarHeaderTitle(running, expanded = true))
        val finished = summarizeTodoSteps(listOf(TodoStep("a", "done")))
        assertEquals("全部步骤已完成", todoBarHeaderTitle(finished, expanded = false))
        assertEquals("全部步骤已完成", todoBarHeaderTitle(finished, expanded = true))
        val bar = sourceOf("ui/TodoStepsBar.kt")
        assertTrue("the header reads the pure title fn", bar.contains("todoBarHeaderTitle(summary, expanded)"))
        assertFalse("the header must not print the headline raw", bar.contains("text = summary.headline"))
    }

    @Test
    fun summaryFallsBackToARemainingCountAndHandlesEmpty() {
        val noneRunning = summarizeTodoSteps(listOf(TodoStep("a", "done"), TodoStep("b", "pending")))
        assertEquals("还剩 1 步", noneRunning.headline)
        val empty = summarizeTodoSteps(emptyList())
        assertEquals(0, empty.total)
        assertEquals("", empty.headline)
        assertFalse("an empty plan is not a finished plan", empty.finished)
    }

    // ------------------------------------------------------------------
    // Source gates: the pieces that must actually be wired
    // ------------------------------------------------------------------

    @Test
    fun theThinkingRowWearsTheThinkingFrameAndOthersStayIdle() {
        val shared = sourceOf("ui/Shared.kt")
        assertTrue(
            "AvatarView gains an optional thinking flag",
            shared.contains("thinking: Boolean = false")
        )
        assertTrue(shared.contains("R.drawable.avatar_companion_thinking"))
        assertTrue(shared.contains("R.drawable.avatar_companion_idle"))
        val chat = sourceOf("ui/ChatScreen.kt")
        val thinkingRow = chat.substringAfter("private fun ThinkingRow(")
            .substringBefore("private fun ThinkingBlock(")
        assertTrue(
            "the 正在思考… row must pass thinking = true",
            thinkingRow.contains("thinking = true")
        )
    }

    @Test
    fun bothCompanionDrawablesExist() {
        assertTrue(
            "avatar_companion_thinking is missing from res/drawable",
            resourceExists("avatar_companion_thinking.webp")
        )
        assertTrue(
            "avatar_companion_idle is missing from res/drawable",
            resourceExists("avatar_companion_idle.webp")
        )
    }

    @Test
    fun chatScreenRendersTheTodoBarOnlyWhenStepsExist() {
        val chat = sourceOf("ui/ChatScreen.kt")
        assertTrue(chat.contains("if (conv.steps.isNotEmpty())"))
        assertTrue(chat.contains("TodoStepsBar("))
        val bar = sourceOf("ui/TodoStepsBar.kt")
        assertTrue("an empty plan draws nothing", bar.contains("if (steps.isEmpty()) return"))
        assertTrue("expanded list is height-capped and scrollable", bar.contains(".heightIn(max = 200.dp)"))
        assertTrue(bar.contains("verticalScroll("))
        assertTrue(bar.contains("全部步骤已完成"))
        assertTrue("chat passes the live turn flag down", chat.contains("turnActive = turnActive"))
        assertTrue(
            "the bar retires itself once a finished plan's turn is over",
            bar.contains("if (!shouldShowTodoBar(steps, turnActive)) return")
        )
        assertTrue("the collapsed row shows done/total", bar.contains("\"\${summary.done}/\${summary.total}\""))
    }

    @Test
    fun shouldShowTodoBarHidesOnlyAFinishedIdlePlan() {
        val finished = listOf(TodoStep("a", "done"), TodoStep("b", "skipped"))
        assertFalse(shouldShowTodoBar(emptyList(), turnActive = false))
        assertFalse(shouldShowTodoBar(emptyList(), turnActive = true))
        // Finished and over: zero placeholder, completed history included.
        assertFalse(shouldShowTodoBar(finished, turnActive = false))
        // Finished this very moment, turn still active: stays up.
        assertTrue(shouldShowTodoBar(finished, turnActive = true))
        assertTrue(shouldShowTodoBar(listOf(TodoStep("a", "in_progress")), turnActive = false))
        assertTrue(shouldShowTodoBar(listOf(TodoStep("a", "pending")), turnActive = false))
        assertTrue(shouldShowTodoBar(listOf(TodoStep("a", "failed")), turnActive = false))
        assertTrue(
            "a fresh unfinished plan brings the bar back",
            shouldShowTodoBar(
                listOf(TodoStep("a", "done"), TodoStep("b", "pending")),
                turnActive = false
            )
        )
    }

    @Test
    fun protocolKeepsTheAgreedWireNames() {
        val protocol = sourceOf("data/Protocol.kt")
        assertTrue(protocol.contains("const val SERVER_STEPS_UPDATE = \"steps_update\""))
        assertTrue(protocol.contains("val steps: List<TodoStep>? = null"))
        val step = protocol.substringAfter("data class TodoStep(").substringBefore(")")
        assertTrue(step.contains("val title: String = \"\""))
        assertTrue(step.contains("val status: String = \"\""))
    }

    @Test
    fun previousWarsAreNotUndone() {
        // CLI purge, CountBadge, the scroll iron gate and the turn layout
        // from the first four fronts must all still be in place.
        val store = File("src/main/java/com/example/agyandroid/compose/data/LocalCache.kt")
            .readText()
        assertTrue(store.contains("purgeLegacyCli"))
        val badge = sourceOf("ui/HomeTodayPane.kt")
        assertTrue(badge.contains("CountBadge") || badge.contains("countBadge"))
        val layout = sourceOf("ui/ChatScreen.kt")
        assertTrue("the scroll iron gate lives on the screen", layout.contains("onPreScroll"))
        assertTrue(layout.contains("showExpandAll"))
    }
}
