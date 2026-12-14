package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import com.example.agyandroid.compose.ui.*
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class AuditBatch4Test {

    // ---- A14: bounded reads.
    @Test
    fun readLimitedExactAndOverCap() {
        assertEquals(3, readLimited(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 3).size)
        try {
            readLimited(ByteArrayInputStream(ByteArray(11)), 10)
            fail("over cap must throw")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("停止下载"))
        }
        // Chunked delivery past the cap aborts mid-stream.
        var produced = 0
        val lying = object : java.io.InputStream() {
            override fun read(): Int {
                produced++
                return if (produced <= 10_000) 65 else -1
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                val n = minOf(len, 10_000 - produced)
                if (n <= 0) return -1
                produced += n
                return n
            }
        }
        try {
            readLimited(lying, 100)
            fail("lying stream past cap must throw")
        } catch (e: IllegalStateException) {
            assertTrue(produced <= 100 + 16 * 1024)
        }
    }

    @Test
    fun artifactTextCacheEvictsEldestByCount() {
        val store = ChatStore()
        for (i in 0 until 30) {
            store.setArtifactText(Source.Desktop, "c1", "f$i.txt", "内容$i")
        }
        assertEquals(ChatStore.ARTIFACT_TEXT_MAX_ENTRIES, store.current().artifactTexts.size)
        assertNull(store.artifactText(Source.Desktop, "c1", "f0.txt"))
        assertEquals("内容29", store.artifactText(Source.Desktop, "c1", "f29.txt"))
    }

    // ---- A18/A16 pure policy.
    @Test
    fun notificationsEffectiveTruthTable() {
        assertTrue(notificationsEffective(prefOn = true, permissionGranted = true))
        assertFalse(notificationsEffective(prefOn = true, permissionGranted = false))
        assertFalse(notificationsEffective(prefOn = false, permissionGranted = true))
        assertFalse(notificationsEffective(prefOn = false, permissionGranted = false))
    }

    @Test
    fun identityClearedKeepsRoutesAndSettings() {
        val prefs = AppPrefs(
            lastCid = "old-cid",
            lastSource = "desktop",
            routes = listOf(RoutePref("lan", "", "http://192.168.1.5:18766", "")),
            lastReadAt = mapOf("desktop|old-cid" to 42L),
            drafts = mapOf("desktop|old-cid" to "没发出去的草稿")
        )
        val cleared = prefs.withIdentityCleared()
        assertTrue(cleared.drafts.isEmpty())
        assertTrue(cleared.lastReadAt.isEmpty())
        assertEquals("", cleared.lastCid)
        assertEquals("", cleared.lastSource)
        assertEquals(prefs.routes, cleared.routes)
    }

    // ---- A19/A27 anchor math.
    @Test
    fun anchorMathSignsAndAbort() {
        assertEquals(0, AnchorMath.visualTop(viewportEndOffset = 1000, offset = 800, size = 200))
        assertEquals(200f, AnchorMath.scrollDelta(beforeTop = 300, nowTop = 100))
        assertEquals(-50f, AnchorMath.scrollDelta(beforeTop = 100, nowTop = 150))
        assertTrue(AnchorMath.shouldAbort(userScrolling = true))
        assertFalse(AnchorMath.shouldAbort(userScrolling = false))
    }

    // ---- A20: preview-capped diff math.
    @Test
    fun diffCountsAreCappedAndHonestlyFlagged() {
        val old = (1..401).joinToString("\n") { "line$it" }
        val changed = (1..400).joinToString("\n") { "line$it" } + "\nCHANGED"
        val diff = Diff(path = "f.txt", oldText = old, newText = changed)
        assertTrue(diffIsCapped(diff))
        assertEquals(400, computeDiffLines(old, changed).size)

        // Short diffs stay exact.
        val small = Diff(path = "f.txt", oldText = "a\nb", newText = "a\nB")
        assertFalse(diffIsCapped(small))
        assertEquals(1 to 1, diffLineStats(small))

        // Empty-side fast path is capped too.
        val huge = (1..500).joinToString("\n") { "x$it" }
        assertEquals(400, computeDiffLines("", huge).size)
        assertTrue(diffIsCapped(Diff(path = "f", oldText = "", newText = huge)))
    }

    // ---- A21: title/command dedupe only on exact or trusted-truncated echo.
    private fun tool(title: String, command: String) =
        ToolCall(title = title, command = command)

    @Test
    fun toolTitleEchoRules() {
        assertTrue(toolTitleEchoesCommand(tool("git status", "git status")))
        assertTrue(toolTitleEchoesCommand(tool("git  status", "git status")))
        assertTrue(toolTitleEchoesCommand(tool("git status --porcelain…", "git status --porcelain -z")))
        assertFalse(toolTitleEchoesCommand(tool("git status：提交前检查", "git status")))
        assertFalse(toolTitleEchoesCommand(tool("Get", "Get-ChildItem -Recurse")))
        assertFalse(toolTitleEchoesCommand(tool("cd /project", "cd")))
        assertFalse(toolTitleEchoesCommand(tool("", "git status")))
        assertFalse(toolTitleEchoesCommand(tool("git status", "")))
    }

    // ---- A22: underscore emphasis respects word boundaries.
    private fun plainText(spans: List<InlineSpan>): String = spans.joinToString("") { it.text }

    @Test
    fun underscoreIdentifiersStayLiteral() {
        val spans = MarkdownParser.parseInline("my_project_file")
        assertEquals("my_project_file", plainText(spans))
        assertTrue(spans.none { it.italic || it.bold })

        val bold = MarkdownParser.parseInline("**my_project_file**")
        assertEquals("my_project_file", plainText(bold))
        assertTrue(bold.all { it.bold })
    }

    @Test
    fun spacedUnderscoreEmphasisStillParses() {
        val italic = MarkdownParser.parseInline("a _project_ b")
        assertEquals("a project b", plainText(italic))
        assertTrue(italic.any { it.italic && it.text == "project" })

        val code = MarkdownParser.parseInline("`my_file`")
        assertEquals(listOf("my_file"), code.filter { it.code }.map { it.text })
    }

    // ---- A28: expandable targets match the real controls.
    private fun toolMsg(id: String, seq: Long, tool: ToolCall?) =
        Message(id = id, role = Role.Tool, tool = tool, seq = seq)

    private fun userMsg(id: String, seq: Long) =
        Message(id = id, role = Role.User, text = "你好", seq = seq)

    @Test
    fun loneToolTurnGetsHeaderNullToolDoesNot() {
        val withTool = listOf(
            userMsg("u1", 1),
            toolMsg("t1", 2, ToolCall(id = "tc1", title = "看文件", kind = "read"))
        )
        val rows = buildChatDisplayRows(withTool)
        assertTrue("lone tool turn needs the switch", rows.any { it is TurnHeaderRow })
        assertTrue((rows[1] as TurnHeaderRow).showExpandAll)
        assertEquals(listOf("t1"), turnExpandables(withTool).toolIds)

        // A null tool has no tool-DETAIL toggle (toolIds stays empty), but
        // its process group card itself is a real expandable — the switch
        // state must be driven by the group alone, not a phantom detail.
        val nullTool = listOf(userMsg("u1", 1), toolMsg("t1", 2, null))
        assertTrue(turnExpandables(nullTool).toolIds.isEmpty())
        assertEquals(listOf("t1"), turnExpandables(nullTool).groupKeys)
    }

    @Test
    fun emptyIdToolUsesStableFallbackKeyNotSharedEmpty() {
        val msgs = listOf(
            userMsg("u1", 1),
            toolMsg("", 7, ToolCall(id = "tc", title = "x"))
        )
        val expandables = turnExpandables(msgs)
        assertEquals(listOf(chatRowKeyOf(msgs[1])), expandables.toolIds)
        assertEquals("row-7-tool", expandables.toolIds.single())
    }

    @Test
    fun plainTextTurnGetsAHeaderWithoutSwitchAndToolWithDiffCollectsBoth() {
        // Every reply turn carries ONE nameplate; a plain prose answer has
        // nothing to expand, so the header shows the name alone.
        val plain = listOf(
            userMsg("u1", 1),
            Message(id = "a1", role = Role.Assistant, text = "只是正文", seq = 2)
        )
        val plainRows = buildChatDisplayRows(plain)
        assertEquals(1, plainRows.count { it is TurnHeaderRow })
        assertFalse((plainRows[1] as TurnHeaderRow).showExpandAll)

        val both = Message(
            id = "m1", role = Role.Tool, seq = 3,
            tool = ToolCall(id = "tc", title = "改文件"),
            diff = Diff(path = "a.txt", oldText = "a", newText = "b")
        )
        val expandables = turnExpandables(listOf(userMsg("u1", 1), both))
        assertEquals(listOf("m1"), expandables.toolIds)
        assertEquals(listOf("m1"), expandables.diffIds)
    }

    // ---- A24: synthetic long-history grouping smoke (no wall-clock asserts).
    @Test
    fun longHistoryGroupingSmoke() {
        val msgs = mutableListOf<Message>()
        var seq = 0L
        repeat(2500) { turn ->
            seq++
            msgs += userMsg("u$turn", seq)
            seq++
            msgs += Message(id = "a$turn", role = Role.Assistant, text = "回复 ${"长".repeat(200)}", seq = seq)
            seq++
            msgs += toolMsg("t$turn", seq, ToolCall(id = "tc$turn", title = "x"))
        }
        val rows = buildChatDisplayRows(msgs)
        assertTrue(rows.isNotEmpty())
        assertTrue(rows.any { it is TurnHeaderRow })
        val expandables = turnExpandables(msgs)
        assertEquals(2500, expandables.toolIds.size)
    }
}
