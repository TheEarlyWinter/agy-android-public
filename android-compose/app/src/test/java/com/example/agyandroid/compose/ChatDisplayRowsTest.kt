package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.Diff
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.ToolCall
import com.example.agyandroid.compose.ui.AssistantTurnRow
import com.example.agyandroid.compose.ui.ProcessGroupRow
import com.example.agyandroid.compose.ui.TurnHeaderRow
import com.example.agyandroid.compose.ui.contextUsageLabel
import com.example.agyandroid.compose.ui.turnExpandables
import com.example.agyandroid.compose.ui.SingleChatRow
import com.example.agyandroid.compose.ui.ThoughtGroupRow
import com.example.agyandroid.compose.ui.TurnExpandables
import com.example.agyandroid.compose.ui.buildChatDisplayRows
import com.example.agyandroid.compose.ui.diffLineStats
import com.example.agyandroid.compose.ui.reverseIndexOfSeq
import com.example.agyandroid.compose.ui.shouldShowExpandAll
import com.example.agyandroid.compose.ui.turnAlreadyHasHeader
import com.example.agyandroid.compose.ui.fileNameOf
import com.example.agyandroid.compose.ui.middleElide
import com.example.agyandroid.compose.ui.parentDirOf
import com.example.agyandroid.compose.ui.processStatusLabel
import com.example.agyandroid.compose.ui.thoughtSegmentsOf
import com.example.agyandroid.compose.ui.toolKindActionLabel
import com.example.agyandroid.compose.ui.toolRowText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatDisplayRowsTest {

    private fun tool(id: String, seq: Long, status: String = "completed") = Message(
        id = id, role = Role.Tool, seq = seq,
        tool = ToolCall(id = "tc-$id", title = "File", kind = "edit", status = status, path = "/C:/x/$id.txt")
    )

    private fun thought(id: String, seq: Long, text: String = "想了一会儿") = Message(
        id = id, role = Role.Thought, seq = seq, thought = text
    )

    private fun diffOnly(id: String, seq: Long) = Message(
        id = id, role = Role.Assistant, seq = seq,
        diff = Diff(path = "/C:/x/$id.txt", oldText = "a", newText = "a\nb")
    )

    private fun prose(id: String, seq: Long, text: String = "正文") = Message(
        id = id, role = Role.Assistant, seq = seq, text = text
    )

    @Test
    fun screenshotShapeCollapsesIntoOneProcessGroupAndOneNameplate() {
        // tool, thought, tool, thought, tool, thought, tool, tool,
        // diff-only, tool, diff-only, then two prose replies.
        val timeline = listOf(
            tool("t1", 1),
            thought("th1", 2),
            tool("t2", 3),
            thought("th2", 4),
            tool("t3", 5),
            thought("th3", 6),
            tool("t4", 7),
            tool("t5", 8),
            diffOnly("d1", 9),
            tool("t6", 10),
            diffOnly("d2", 11),
            prose("a1", 12, "第一段回复"),
            prose("a2", 13, "第二段回复")
        )
        val rows = buildChatDisplayRows(timeline)
        assertEquals(3, rows.size)
        assertTrue(rows[0] is TurnHeaderRow)
        assertTrue((rows[0] as TurnHeaderRow).showExpandAll)
        val group = rows[1] as ProcessGroupRow
        assertEquals(11, group.messages.size)
        val turn = rows[2] as AssistantTurnRow
        assertEquals(listOf("a1", "a2"), turn.messages.map { it.id })
        assertEquals(3, thoughtSegmentsOf(group.messages).size)
        assertEquals("全部完成", processStatusLabel(group.messages))
    }

    @Test
    fun thoughtOnlyRunBetweenProseIsItsOwnFaintGroup() {
        val rows = buildChatDisplayRows(
            listOf(
                prose("a1", 1),
                thought("th1", 2, "一"),
                thought("th2", 3, "二"),
                Message(id = "u1", role = Role.User, seq = 4, text = "继续")
            )
        )
        assertEquals(4, rows.size)
        assertTrue(rows[0] is TurnHeaderRow)
        // One merged thought line is already its own inline control.
        assertFalse((rows[0] as TurnHeaderRow).showExpandAll)
        assertTrue(rows[1] is AssistantTurnRow)
        val thoughts = rows[2] as ThoughtGroupRow
        assertEquals(2, thoughts.messages.size)
        assertTrue(rows[3] is SingleChatRow)
        assertNull(processStatusLabel(thoughts.messages))
    }

    @Test
    fun processStatusReflectsFailureAndRunningTools() {
        val failed = listOf(tool("t1", 1, status = "failed"), tool("t2", 2))
        assertEquals("有失败", processStatusLabel(failed))
        val running = listOf(tool("t1", 1, status = "in_progress"))
        assertEquals("进行中", processStatusLabel(running))
        val diffsOnly = listOf(diffOnly("d1", 1))
        assertNull(processStatusLabel(diffsOnly))
        val rows = buildChatDisplayRows(diffsOnly)
        assertTrue(rows.filterIsInstance<ProcessGroupRow>().single().messages.size == 1)
    }

    @Test
    fun userAndSystemMessagesBreakRunsAndStaySingle() {
        val rows = buildChatDisplayRows(
            listOf(
                tool("t1", 1),
                Message(id = "u1", role = Role.User, seq = 2, text = "停"),
                tool("t2", 3),
                Message(id = "s1", role = Role.System, seq = 4, text = "系统")
            )
        )
        assertEquals(6, rows.size)
        assertTrue(rows[0] is TurnHeaderRow)
        assertTrue(rows[1] is ProcessGroupRow)
        assertTrue(rows[2] is SingleChatRow)
        assertTrue(rows[3] is TurnHeaderRow)
        assertTrue(rows[4] is ProcessGroupRow)
        assertTrue(rows[5] is SingleChatRow)
    }

    @Test
    fun toolRowTextLeadsWithFileNameAndDemotesDirectory() {
        val file = toolRowText(
            ToolCall(
                title = "File /C:/Users/alice/.gemini/antigravity/brain/",
                kind = "edit", path = "C:\\Users\\alice\\.gemini\\antigravity\\brain\\transcript.jsonl"
            )
        )
        assertEquals("transcript.jsonl", file.primary)
        assertEquals("C:/Users/alice/.gemini/antigravity/brain", file.secondary)
        assertEquals("编辑", file.actionLabel)
        assertTrue(!file.monoPrimary)

        val command = toolRowText(
            ToolCall(title = "运行命令", kind = "execute", command = "Get-ChildItem brain\nsecond line")
        )
        assertEquals("Get-ChildItem brain", command.primary)
        assertEquals("运行命令", command.secondary)
        assertEquals("执行", command.actionLabel)
        assertTrue(command.monoPrimary)

        // Real-device find: agents echo the truncated command as the title;
        // the secondary line must fall back to the action, not repeat it.
        val cmd = '$' + "ErrorActionPreference = \"Stop\""
        val echoed = toolRowText(
            ToolCall(title = "$cmd...", kind = "execute", command = cmd)
        )
        assertEquals(cmd, echoed.primary)
        assertEquals("", echoed.secondary)
        assertEquals("执行", echoed.actionLabel)

        assertEquals("", toolKindActionLabel("unknown-kind"))
        assertEquals("setup.ps1", fileNameOf("/a/b/setup.ps1"))
        assertEquals("/a/b", parentDirOf("/a/b/setup.ps1"))
        assertEquals("", parentDirOf("setup.ps1"))
    }

    @Test
    fun middleElideKeepsBothEndsOfLongDirectories() {
        val long = "C:/Users/alice/.gemini/antigravity/brain/abc/.system_generated/logs"
        val elided = middleElide(long)
        assertTrue(elided.length <= 44)
        assertTrue(elided.startsWith("C:/Users/"))
        assertTrue(elided.endsWith("/logs"))
        assertEquals("short/path", middleElide("short/path"))
    }

    @Test
    fun turnHeaderSitsAfterUserRowAndCollectsExpandables() {
        val timeline = listOf(
            Message(id = "u1", role = Role.User, seq = 1, text = "跑一下"),
            thought("th1", 2),
            tool("t1", 3),
            diffOnly("d1", 4),
            prose("a1", 5, "好了")
        )
        val rows = buildChatDisplayRows(timeline)
        // User first, then the turn switch, then the reply's rows.
        assertTrue(rows[0] is SingleChatRow)
        val header = rows[1] as TurnHeaderRow
        assertEquals("u1", header.turnKey)
        val expandables = turnExpandables(header.messages)
        assertEquals(listOf("th1"), expandables.groupKeys)
        assertTrue(expandables.thoughtKeys.single().endsWith("-thought"))
        assertEquals(listOf("t1"), expandables.toolIds)
        assertEquals(listOf("d1"), expandables.diffIds)
    }

    // ---- Assistant turn header: exactly one nameplate per reply turn ------

    private fun user(id: String, seq: Long, text: String = "在吗") =
        Message(id = id, role = Role.User, seq = seq, text = text)

    @Test
    fun plainProseReplyGetsAHeaderWithoutTheSwitch() {
        val rows = buildChatDisplayRows(
            listOf(user("u1", 1, "你好"), prose("a1", 2, "你好，有什么可以帮你"))
        )
        assertEquals(3, rows.size)
        assertTrue(rows[0] is SingleChatRow)
        val header = rows[1] as TurnHeaderRow
        assertEquals("u1", header.turnKey)
        assertFalse("plain prose has nothing to expand", header.showExpandAll)
        assertTrue(rows[2] is AssistantTurnRow)
    }

    @Test
    fun loneThoughtKeepsTheHeaderAboveTheThoughtLineAndHidesTheSwitch() {
        val rows = buildChatDisplayRows(
            listOf(
                user("u1", 1, "讲讲"),
                thought("th1", 2, "想一下"),
                prose("a1", 3, "答案")
            )
        )
        assertEquals(4, rows.size)
        val header = rows[1] as TurnHeaderRow
        assertFalse(header.showExpandAll)
        // The nameplate row comes FIRST; the thought line hangs under it.
        assertTrue(rows[2] is ThoughtGroupRow)
        assertTrue(rows[3] is AssistantTurnRow)
    }

    @Test
    fun switchAppearsForToolsAndForTwoThoughtBlocks() {
        val oneTool = buildChatDisplayRows(listOf(user("u1", 1), tool("t1", 2)))
        assertTrue((oneTool[1] as TurnHeaderRow).showExpandAll)

        val ops = buildChatDisplayRows(
            listOf(user("u1", 1), thought("th1", 2), tool("t1", 3), diffOnly("d1", 4))
        )
        assertTrue("multi-step operation group needs the switch", (ops[1] as TurnHeaderRow).showExpandAll)

        val twoThoughts = buildChatDisplayRows(
            listOf(
                user("u1", 1), thought("th1", 2), prose("a1", 3),
                thought("th2", 4), prose("a2", 5)
            )
        )
        assertTrue("two separate thought blocks need the switch", (twoThoughts[1] as TurnHeaderRow).showExpandAll)
    }

    @Test
    fun pureUserTurnAndSystemNoticeGetNoHeader() {
        val rows = buildChatDisplayRows(
            listOf(
                user("u1", 1, "在吗"),
                Message(id = "s1", role = Role.System, seq = 2, text = "系统提示")
            )
        )
        assertEquals(2, rows.size)
        assertTrue(rows.none { it is TurnHeaderRow })
    }

    @Test
    fun complexTurnGetsExactlyOneHeaderAtItsHead() {
        val rows = buildChatDisplayRows(
            listOf(
                user("u1", 1, "干活"),
                thought("th1", 2),
                tool("t1", 3),
                prose("a1", 4, "第一段"),
                thought("th2", 5),
                tool("t2", 6),
                prose("a2", 7, "第二段")
            )
        )
        assertEquals(1, rows.count { it is TurnHeaderRow })
        assertEquals(1, rows.indexOfFirst { it is TurnHeaderRow })
        assertTrue((rows[1] as TurnHeaderRow).showExpandAll)
    }

    @Test
    fun systemFirstTurnGetsItsHeaderAboveTheReplyNotTheNotice() {
        // A turn that opens with a system notice: the nameplate belongs to
        // the reply, so it goes below the notice (it used to land on top).
        val rows = buildChatDisplayRows(
            listOf(
                Message(id = "s1", role = Role.System, seq = 1, text = "系统提示"),
                prose("a1", 2, "收到")
            )
        )
        assertEquals(3, rows.size)
        assertEquals(Role.System, (rows[0] as SingleChatRow).message.role)
        assertTrue(rows[1] is TurnHeaderRow)
        assertTrue(rows[2] is AssistantTurnRow)

        // Same inside a normal turn: user bubble, notice, then the header.
        val mixed = buildChatDisplayRows(
            listOf(
                user("u1", 1),
                Message(id = "s2", role = Role.System, seq = 2, text = "注意"),
                tool("t1", 3)
            )
        )
        assertEquals(4, mixed.size)
        assertTrue(mixed[0] is SingleChatRow)
        assertEquals(Role.System, (mixed[1] as SingleChatRow).message.role)
        assertEquals("u1", (mixed[2] as TurnHeaderRow).turnKey)
        assertTrue(mixed[3] is ProcessGroupRow)
    }

    @Test
    fun showExpandAllRuleOnlyCountsRealControls() {
        assertFalse(shouldShowExpandAll(TurnExpandables(emptyList(), emptyList(), emptyList(), emptyList())))
        assertFalse(shouldShowExpandAll(TurnExpandables(emptyList(), listOf("th"), emptyList(), emptyList())))
        assertTrue(shouldShowExpandAll(TurnExpandables(emptyList(), listOf("th1", "th2"), emptyList(), emptyList())))
        assertTrue(shouldShowExpandAll(TurnExpandables(listOf("g"), emptyList(), emptyList(), emptyList())))
        assertTrue(shouldShowExpandAll(TurnExpandables(emptyList(), emptyList(), listOf("t"), emptyList())))
        assertTrue(shouldShowExpandAll(TurnExpandables(emptyList(), emptyList(), emptyList(), listOf("d"))))
    }

    @Test
    fun liveTurnHeaderDetectionStopsAtTheLastUserBubble() {
        // Tools already landed as rows -> the turn owns its header.
        assertTrue(turnAlreadyHasHeader(buildChatDisplayRows(listOf(user("u1", 1), tool("t1", 2)))))
        // A fresh user bubble means a new turn with no header yet.
        assertFalse(turnAlreadyHasHeader(buildChatDisplayRows(listOf(user("u1", 1), tool("t1", 2), user("u2", 3)))))
        assertFalse(turnAlreadyHasHeader(emptyList()))
    }

    @Test
    fun findJumpLandsOnTheContentRowNotTheTurnHeader() {
        val rows = buildChatDisplayRows(listOf(user("u1", 1), prose("a1", 2)))
        // rows = [user, header, prose]; reverse list index of the prose is 0.
        assertEquals(0, reverseIndexOfSeq(rows, 2, streamOffset = 0))
        assertEquals(2, reverseIndexOfSeq(rows, 1, streamOffset = 0))
        // The header is still a fallback for a turn with no content row.
        val headerOnly = listOf(TurnHeaderRow(listOf(prose("a1", 5)), "k"))
        assertEquals(0, reverseIndexOfSeq(headerOnly, 5, streamOffset = 0))
    }

    @Test
    fun contextUsageLabelRoundsAndClamps() {
        assertEquals("82%", contextUsageLabel(82.4))
        assertEquals("83%", contextUsageLabel(82.6))
        assertEquals("0%", contextUsageLabel(0.0))
        assertEquals("100%", contextUsageLabel(104.0))
    }

    @Test
    fun diffStatsCountAddedAndRemovedLines() {
        val (added, removed) = diffLineStats(
            Diff(path = "f.txt", oldText = "a\nb\nc", newText = "a\nx\nc\nd")
        )
        assertEquals(2, added)
        assertEquals(1, removed)
        val (addOnly, removeOnly) = diffLineStats(Diff(path = "n.txt", oldText = "", newText = "一\n二"))
        assertEquals(2, addOnly)
        assertEquals(0, removeOnly)
    }
}
