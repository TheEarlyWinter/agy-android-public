package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.shouldAutoLoadOlder
import com.example.agyandroid.compose.ui.QUEUED_SEND_VISIBLE
import com.example.agyandroid.compose.ui.displayColumnUnits
import com.example.agyandroid.compose.ui.pendingCardMaxHeightDp
import com.example.agyandroid.compose.ui.queuedSendSummary
import com.example.agyandroid.compose.ui.shouldAutoLoadOlderNow
import com.example.agyandroid.compose.ui.tableColumnWidths
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Phase 10, step 10.5: the four chat-experience repairs.
//  * 10.5.1 markdown tables and code blocks scroll sideways under a
//    selection container that no longer wraps the scroller;
//  * 10.5.3 the constant "load older" pill is gone and the top buffer pages
//    silently;
//  * 10.5.4 the approval card is a three-section, height-capped card whose
//    action row is always reachable;
//  * 10.5.2 the desktop-busy queue bar above the island.
class Step105ChatExperienceTest {

    private fun sourceOf(relPath: String): String {
        val file = File("src/main/java/com/example/agyandroid/compose/$relPath")
        assertTrue("missing source file $relPath", file.isFile)
        return file.readText()
    }

    private fun region(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("marker not found: $from", start >= 0)
        val end = text.indexOf(to, start + from.length)
        assertTrue("closing marker not found: $to", end > start)
        return text.substring(start, end)
    }

    // -- 10.5.1: table column widths (pure) ----------------------------------

    @Test
    fun columnsFollowTheWidestCellInEachColumn() {
        val widths = tableColumnWidths(
            listOf(
                listOf("项目", "说明"),
                listOf("构建", "运行全部单元测试并打包"),
                listOf("部署", "上传到宿主机")
            )
        )
        assertEquals(2, widths.size)
        assertTrue("the prose column is wider than the short one", widths[1] > widths[0])
        assertTrue(widths.all { it in 72..220 })
    }

    @Test
    fun anOverlongColumnIsClampedToTheMaximum() {
        val huge = "x".repeat(400)
        val widths = tableColumnWidths(listOf(listOf("a", huge), listOf("b", huge)))
        assertEquals(listOf(72, 220), widths)
    }

    @Test
    fun aOneCharacterColumnIsLiftedToTheMinimum() {
        val widths = tableColumnWidths(listOf(listOf("a", "b"), listOf("c", "d")))
        assertEquals(listOf(72, 72), widths)
    }

    @Test
    fun anEmptyOrDegenerateTableIsSafe() {
        assertEquals(emptyList<Int>(), tableColumnWidths(emptyList()))
        assertEquals(emptyList<Int>(), tableColumnWidths(listOf(emptyList())))
    }

    @Test
    fun cjkCellsCountTwoColumnsAndDoNotCollapse() {
        // Four CJK characters are as wide as eight latin ones.
        assertEquals(8, displayColumnUnits("中文测试"))
        assertEquals(4, displayColumnUnits("abcd"))
        assertEquals(12, displayColumnUnits("中文测试abcd"))

        val cjk = tableColumnWidths(listOf(listOf("中文测试")))
        val latin = tableColumnWidths(listOf(listOf("abcd")))
        assertEquals(8 * 7 + 24, cjk[0])
        assertEquals("a four-character latin column stays at the floor", 72, latin[0])
        assertTrue("the CJK column must not collapse to the latin floor", cjk[0] > latin[0])
    }

    @Test
    fun aRaggedTableIsMeasuredByItsWidestRow() {
        val widths = tableColumnWidths(
            listOf(
                listOf("a"),
                listOf("b", "c", "d")
            )
        )
        assertEquals(3, widths.size)
    }

    // -- 10.5.1: the nesting order is reversed in the shipped source --------

    @Test
    fun codeBlocksScrollOutsideTheirSelectionContainer() {
        val markdown = sourceOf("ui/Markdown.kt")
        val code = region(markdown, "is MarkdownBlock.CodeBlock -> {", "is MarkdownBlock.BulletList ->")
        val scroll = code.indexOf("horizontalScroll")
        val selection = code.indexOf("SelectionContainer")
        assertTrue("the code block must scroll sideways", scroll >= 0)
        assertTrue("the code block must keep native selection", selection >= 0)
        assertTrue(
            "horizontalScroll must come BEFORE its SelectionContainer, or the " +
                "selection container swallows the sideways drag",
            scroll < selection
        )
        assertTrue("long lines must never wrap", code.contains("softWrap = false"))
        assertTrue("the copy button stays", code.contains("onCopyCode(block.code)"))
    }

    @Test
    fun tablesScrollOutsideTheirSelectionContainerAndShareOneGrid() {
        val markdown = sourceOf("ui/Markdown.kt")
        val table = region(markdown, "is MarkdownBlock.Table -> {", "MarkdownBlock.Rule ->")
        val scroll = table.indexOf("horizontalScroll")
        val selection = table.indexOf("SelectionContainer")
        assertTrue(scroll >= 0)
        assertTrue(selection >= 0)
        assertTrue("horizontalScroll must come BEFORE its SelectionContainer", scroll < selection)
        assertTrue(
            "one intrinsic width keeps header, rows and hairlines aligned",
            table.contains("Modifier.width(IntrinsicSize.Max)")
        )
        assertTrue("the column grid comes from the pure estimator", table.contains("tableColumnWidths("))
        assertTrue("the header carries a light fill", table.contains("background(palette.subtle)"))
    }

    @Test
    fun theSelectionContainerNoLongerWrapsTheWholeTree() {
        val markdown = sourceOf("ui/Markdown.kt")
        val text = region(markdown, "fun MarkdownText(", "val blocks = rememberMarkdownBlocks")
        assertFalse(
            "MarkdownText must not wrap the whole body: the code and table " +
                "scrollers live inside it",
            text.contains("SelectionContainer")
        )
        // The prose blocks own their own container instead, inside their
        // own branch (never around the whole body).
        for (marker in listOf(
            "is MarkdownBlock.Heading ->",
            "is MarkdownBlock.Paragraph ->",
            "is MarkdownBlock.BulletList ->",
            "is MarkdownBlock.OrderedList ->",
            "is MarkdownBlock.Quote ->"
        )) {
            val branch = region(markdown, marker, "is MarkdownBlock.")
            assertTrue("$marker must own a SelectionContainer", branch.contains("SelectionContainer"))
        }
    }

    // -- 10.5.3: silent upward pagination -----------------------------------

    @Test
    fun theConstantLoadOlderPillIsGone() {
        val chat = sourceOf("ui/ChatScreen.kt")
        assertFalse(
            "the standing top pill was the thing being removed",
            chat.contains("加载更早的消息")
        )
        assertTrue(
            "the failure pill is the only thing left in the oldest slot",
            chat.contains("加载失败，点此重试")
        )
    }

    @Test
    fun theWatcherUsesTheStoreDecisionAndTheOldestSeqGuard() {
        val chat = sourceOf("ui/ChatScreen.kt")
        assertTrue("the buffer band decision is the store's", chat.contains("shouldAutoLoadOlder("))
        assertTrue("the reverse list is watched", chat.contains("snapshotFlow {"))
        assertTrue(
            "the largest visible index is the visually topmost row",
            chat.contains("visibleItemsInfo.maxOfOrNull { it.index }")
        )
        assertTrue(
            "one request per boundary",
            chat.contains("olderRequestedFor = oldestSeq")
        )
        // Both slots are in the list, and the idle state renders neither.
        assertTrue(chat.contains("OlderLoadingSlot(palette)"))
        assertTrue(chat.contains("OlderRetrySlot(palette)"))
    }

    @Test
    fun theBufferBandMatchesTheStoreRule() {
        // The UI helper is a guard on top of the store decision, never a
        // re-implementation of it.
        val total = 30
        val top = total - 1
        assertTrue(shouldAutoLoadOlder(true, false, false, total, top))
        assertTrue(shouldAutoLoadOlderNow(true, false, false, total, top, 40L, 0L))
        assertFalse(
            "a page already asked for at this oldest seq must not be asked again",
            shouldAutoLoadOlderNow(true, false, false, total, top, 40L, 40L)
        )
        assertFalse(
            "seq 1 is the first message: nothing exists above it",
            shouldAutoLoadOlderNow(true, false, false, total, top, 1L, 0L)
        )
        assertFalse(
            "the buffer band still decides",
            shouldAutoLoadOlderNow(true, false, false, total, 0, 40L, 0L)
        )
        assertFalse(
            "a page in flight is not restarted",
            shouldAutoLoadOlderNow(true, true, false, total, top, 40L, 0L)
        )
        assertFalse(
            "a failure waits for the retry pill",
            shouldAutoLoadOlderNow(true, false, true, total, top, 40L, 0L)
        )
        assertFalse(
            "a complete timeline never pages",
            shouldAutoLoadOlderNow(false, false, false, total, top, 40L, 0L)
        )
    }

    // -- 10.5.4: the three-section approval card ----------------------------

    @Test
    fun thePendingCardIsHeightCappedAndItsMiddleScrolls() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val card = region(chat, "private fun PendingCardView(", "private fun isAllowKind(")
        assertTrue("the card is capped", card.contains("heightIn(max = maxHeight)"))
        assertTrue("the budget is a pure function", card.contains("pendingCardMaxHeightDp("))
        assertTrue(
            "the middle section scrolls on its own and takes no free space",
            card.contains("weight(1f, fill = false)") && card.contains("verticalScroll(rememberScrollState())")
        )
        assertTrue(
            "the command box is bounded and scrolls inside the card",
            card.contains("heightIn(max = 160.dp)")
        )
        assertTrue("the command keeps a one-tap copy", card.contains("contentDescription = \"复制命令\""))
        assertFalse(
            "the paths were dead-truncated at four lines",
            card.contains("maxLines = 4")
        )
    }

    @Test
    fun theActionRowIsTheLastThingInTheCard() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val permission = region(
            chat, "ColumnScope.PermissionCardBody(", "private fun isAllowKind("
        )
        val scrollAt = permission.indexOf("verticalScroll(rememberScrollState())")
        val actionAt = permission.indexOf("controller.replyPermission(")
        assertTrue(scrollAt >= 0)
        assertTrue(
            "允许 / 拒绝 must come after the scrolling middle, so they are pinned",
            actionAt > scrollAt
        )
        val question = region(
            chat, "ColumnScope.QuestionCardBody(", "private fun QuestionItemBody("
        )
        // v1.4.1: the collected-answers submit row is pinned after the
        // scrolling questions section (submitAll itself is defined above
        // the column, so the pinned row is what the ordering locks).
        assertTrue(
            "the collected submit row is pinned below the scrolling questions",
            question.indexOf("val allAnswered") >
                question.indexOf("verticalScroll(rememberScrollState())")
        )
        assertTrue(
            "answers go out with per-question itemAnswers",
            question.contains("itemAnswers")
        )
    }

    @Test
    fun theHeightBudgetIs42PercentClampedToStringCardDp() {
        assertEquals(220, pendingCardMaxHeightDp(0))
        assertEquals(220, pendingCardMaxHeightDp(400))   // 168 -> floor
        assertEquals(265, pendingCardMaxHeightDp(631))   // 265
        assertEquals(380, pendingCardMaxHeightDp(1200))  // 504 -> ceiling
        assertEquals(380, pendingCardMaxHeightDp(2000))
    }

    // -- 10.5.2: the desktop-busy queue bar ---------------------------------

    @Test
    fun theQueueBarSitsAboveTheIslandWithBothEscapes() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val barAt = chat.indexOf("if (conv.queuedSends.isNotEmpty())")
        val islandAt = chat.indexOf("ComposerIsland(")
        assertTrue("the bar is rendered", barAt >= 0)
        assertTrue("it rides directly above the input island", barAt in 1 until islandAt)
        assertTrue(
            "it explains itself in the agreed words",
            chat.contains("电脑端正在干活，消息已排队，本轮结束后自动发出")
        )
        val bar = region(chat, "private fun QueuedSendBar(", "private fun QuietAction(")
        assertTrue(bar.contains("RoundedCornerShape(16.dp)"))
        assertFalse("no hard outline on the bar", bar.contains(".border("))
        assertTrue(bar.contains("cancelQueuedSend(source, cid, item.queueId)"))
        assertTrue(bar.contains("forceQueuedSend(source, cid, item.queueId)"))
        assertTrue("at most two rows, then a count", bar.contains("QUEUED_SEND_VISIBLE"))
        assertTrue(
            "the remainder is summarised instead of pushing the island",
            chat.contains("\"还有 ${'$'}{items.size - QUEUED_SEND_VISIBLE} 条\"")
        )
        assertEquals(2, QUEUED_SEND_VISIBLE)
    }

    @Test
    fun theQueueSummaryIsOneTrimmedLine() {
        assertEquals("第一行", queuedSendSummary("  第一行  \n第二行"))
        assertEquals("", queuedSendSummary("   \n\n  "))
        val long = "a".repeat(120)
        assertEquals(29, queuedSendSummary(long).length) // 28 chars + the ellipsis
        assertTrue(queuedSendSummary(long).endsWith("…"))
        // A cut never splits a surrogate pair.
        val emoji = "\uD83D\uDE00".repeat(40)
        val cut = queuedSendSummary(emoji, maxChars = 5)
        assertEquals(5, cut.dropLast(1).length / 2)
        assertTrue(cut.endsWith("…"))
    }

    // -- 10.5.1 #4: the gallery's markdown preview --------------------------

    @Test
    fun theMarkdownPreviewUsesTheLiveSurfaceAndPalette() {
        val drawer = sourceOf("ui/Drawer.kt")
        val md = region(drawer, "} else if (markdownDoc) {", "                    } else {")
        assertTrue("the reader sits on the themed surface", md.contains("palette.surface"))
        assertTrue("the reader keeps 16dp gutters", md.contains("horizontal = 16.dp"))
        assertTrue(
            "the copy button is wired to the clipboard",
            md.contains("onCopyCode = { copyCode(it) }")
        )
        assertTrue("the copy is acknowledged", md.contains("\"已复制\""))
        assertFalse(
            "no dark-stage constant may back the markdown page",
            md.contains("0xFF0C0B12") || md.contains("onDark")
        )
        // The detail page itself is themed when it is showing markdown.
        assertTrue(drawer.contains("val pageBg = if (markdownDoc) palette.surface else darkBg"))
        assertTrue(drawer.contains("fun copyCode(code: String)"))
    }
}
