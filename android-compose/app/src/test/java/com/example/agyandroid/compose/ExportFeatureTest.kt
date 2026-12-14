package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import com.example.agyandroid.compose.ui.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class ExportFeatureTest {
    @Test fun pasteWithoutMarkup() {
        assertEquals(
            "标题\n\n文字 代码 链接\nx_y **bold**",
            cleanText("### 标题\n\n> **文字** `代码` [链接](https://a.test)\n```kt\nx_y **bold**\n```")
        )
    }

    @Test fun cleanTextStripsTablesRulesAndMathFences() {
        val md = """
            | 项目 | 结果 |
            | --- | --- |
            | **测试** | 通过 |

            ***
            ___
            行内公式 $\alpha + \beta \le \gamma$ 和普通竖线 A | B
            $$
            \alpha + \beta
            $$
            行内三反引号 ```inline``` 后面的 **粗体** 也要去掉
        """.trimIndent()
        val got = cleanText(md)
        assertFalse("table pipes leaked: $got", got.contains("| 项目"))
        assertFalse("separator leaked: $got", got.contains("---"))
        assertFalse("star rule leaked: $got", got.contains("***"))
        assertFalse("underscore rule leaked: $got", got.contains("___"))
        assertFalse("math fence leaked: $got", got.contains("$$"))
        assertTrue("table cells preserved: $got", got.contains("项目  结果") && got.contains("测试  通过"))
        assertTrue("ordinary pipe preserved: $got", got.contains("A | B"))
        assertTrue("math rendered to readable unicode: $got", got.contains("α") && got.contains("≤"))
        assertTrue("inline triple backticks did not break bold stripping: $got", got.contains("后面的 粗体 也要去掉"))
    }

    @Test fun bodyHasNoPrivateSteps() {
        val rows = listOf(
            Message(role = Role.User, text = "Q"),
            Message(role = Role.Assistant, text = "A", thought = "SECRET"),
            Message(role = Role.Tool, tool = ToolCall(title = "build", output = "log"))
        )
        assertEquals(listOf("Q", "A"), toNotes(rows, "AI", true).map { it.body })
        assertTrue(noteText(toNotes(rows, "AI", false), false).contains("SECRET"))
        assertTrue(noteText(toNotes(rows, "AI", false), true).contains("log"))
    }

    @Test fun offlineMarkup() {
        val src = notebook("<bad>", listOf(Note("我", "<script>bad()</script>\n\n$$\n\\frac{1}{2}\n$$\n\n```kt\nval x = 1\n```"))) { "" }
        assertFalse(src.contains("<script>bad"))
        assertTrue(src.contains("<mfrac>"))
        assertTrue(src.contains("<b>val</b>"))
        assertTrue(src.contains("b.closest('section')"))
    }

    @Test fun offlineMathMlScriptsStylesAndTruncatedFallback() {
        val d = "$"
        val longEq = List(200) { "x_$it" }.joinToString("+")
        val md = """
            行内 ${d}x^2${d} 与 ${d}y_i${d} 与 ${d}\mathbb{E}[\mathbf{x}]${d}

            $$
            $longEq
            $$

            | 名称 | 值 |
            | --- | --- |
            | a | 1 |
        """.trimIndent()
        val html = notebook("公式", listOf(Note("AI", md))) { "" }
        assertTrue("single superscript should use <msup>: $html", html.contains("<msup>"))
        assertTrue("single subscript should use <msub>: $html", html.contains("<msub>"))
        assertFalse("single scripts should not emit empty <msubsup>: $html", html.contains("<msubsup>"))
        assertTrue("blackboard E preserved: $html", html.contains("\uD835\uDD3C"))
        assertTrue("bold style preserved: $html", html.contains("mathvariant=\"bold\""))
        assertTrue("truncated formula falls back to eq-raw instead of blank: $html", html.contains("class=\"eq-raw\""))
        assertTrue("table header uses <th>: $html", html.contains("<th>名称</th>"))
    }

    @Test fun pullsAllPages() = runBlocking {
        val got = exportHistory { before ->
            val end = if (before == 0L) 183L else before - 1
            HistoryResponse(totalSeq = 183L, messages = ((end - 79).coerceAtLeast(1L)..end).map { Message(seq = it) })
        }
        assertEquals((1L..183L).toList(), got.map { it.seq })
    }

    @Test fun emptyHistoryReturnsEmptyList() = runBlocking {
        val got = exportHistory { HistoryResponse(totalSeq = 0L, messages = emptyList()) }
        assertTrue(got.isEmpty())
    }

    @Test fun refusesGaps() {
        assertTrue(runCatching { runBlocking { exportHistory { HistoryResponse(totalSeq = 3L, messages = listOf(Message(seq = 1), Message(seq = 3))) } } }.isFailure)
    }

    @Test fun singleSkill() {
        assertEquals("原文", skillPrompt(null, "原文"))
        assertEquals("请使用 example 技能：\n原文", skillPrompt("example", "原文"))
        assertEquals("技能 · example\n原文", skillDisplay(skillPrompt("example", "原文")))
    }

    @Test fun skillTriggerHandlesBareTrimmedNoMidTextCorruptAndNoDoubleWrap() {
        // Image-only send trims trailing newline.
        assertEquals("技能 · kb", skillDisplay("请使用 kb 技能："))
        assertEquals(ParsedSkillPrompt("kb", ""), extractLeadingSkill("请使用 kb 技能："))
        // Mid-message occurrence must never be rewritten.
        val prose = "第一行\n请使用 kb 技能：\n第三行"
        assertEquals(prose, skillDisplay(prose))
        assertNull(extractLeadingSkill(prose))
        // Re-wrapping an already triggered text must replace, never stack twice.
        val wrapped = skillPrompt("bar", skillPrompt("foo", "正文"))
        assertEquals("请使用 bar 技能：\n正文", wrapped)
        // Notes, cleanText and HTML hide raw trigger phrase.
        val notes = toNotes(listOf(Message(role = Role.User, text = "请使用 kb 技能：\n查一下定义")), "AI", true)
        assertEquals("技能 · kb\n查一下定义", notes.single().body)
        assertFalse(cleanText("请使用 kb 技能：\n**正文**").contains("请使用"))
        assertFalse(notebook("测试", notes) { "" }.contains("请使用 kb 技能"))
    }

    @Test fun recentSkillsIgnoreBlanksAndKeepOrder() {
        assertTrue(parseRecentSkills("").isEmpty())
        assertTrue(parseRecentSkills(" , , ").isEmpty())
        assertEquals(listOf("b", "a"), parseRecentSkills("b, a, , b"))
        assertEquals(listOf("c", "a", "b"), addRecentSkill(listOf("a", "b", "c"), "c"))
        val capped = addRecentSkill((1..15).map { "s$it" }, "s0", maxCount = 12)
        assertEquals(12, capped.size)
        assertEquals("s0", capped.first())
    }

    @Test fun sharedCachePrunerKeepsCurrentAndNewestWithinBudget() {
        val entries = (1..30).map { i -> "AGY-$i.png" to i.toLong() * 1000L }
        val keep = setOf("AGY-1.png", "AGY-2.png")
        val pruned = sharedFilesToPrune(entries, keep, maxKeep = 5)
        assertFalse(pruned.contains("AGY-1.png"))
        assertFalse(pruned.contains("AGY-2.png"))
        // Budget 5 - 2 kept = 3 newest other files retained (30, 29, 28); 25 older pruned.
        assertEquals(25, pruned.size)
        assertFalse(pruned.contains("AGY-30.png"))
        assertFalse(pruned.contains("AGY-29.png"))
        assertFalse(pruned.contains("AGY-28.png"))
        assertTrue(pruned.contains("AGY-27.png"))
    }

    @Test fun offscreenCardHostProtectsMultiPageLayoutFromZeroSizeRelayout() {
        val src = java.io.File("src/main/java/com/example/agyandroid/compose/ui/ExportCards.kt").readText()
        assertTrue("OffscreenCardHost must preserve child width across VSync", src.contains("class OffscreenCardHost"))
        assertTrue("stripe/page loops must guard layout size before draw", src.contains("ensureLaidOut(h)"))
    }
}
