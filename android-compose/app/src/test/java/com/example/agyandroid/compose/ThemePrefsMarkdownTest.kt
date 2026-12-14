package com.example.agyandroid.compose

import androidx.compose.ui.graphics.Color
import com.example.agyandroid.compose.data.AppPrefs
import com.example.agyandroid.compose.data.DEFAULT_ADB
import com.example.agyandroid.compose.data.LEGACY_ADB
import com.example.agyandroid.compose.data.RouteKind
import com.example.agyandroid.compose.data.effectiveRoutes
import com.example.agyandroid.compose.data.modeLabel
import com.example.agyandroid.compose.ui.MarkdownBlock
import com.example.agyandroid.compose.ui.MarkdownParser
import com.example.agyandroid.compose.ui.isDarkMode
import com.example.agyandroid.compose.ui.lastCodeBlock
import com.example.agyandroid.compose.ui.paletteFor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePrefsMarkdownTest {

    @Test
    fun fourPalettesCarryTheReferenceCanvasTokens() {
        assertEquals(Color(0xFFF4F4F6), paletteFor(AppPrefs.MODE_MINIMAL_LIGHT, false).canvas)
        assertEquals(Color(0xFF0F0F12), paletteFor(AppPrefs.MODE_MINIMAL_DARK, false).canvas)
        assertEquals(Color(0xFFFAF7F2), paletteFor(AppPrefs.MODE_CREAM_DAY, false).canvas)
        assertEquals(Color(0xFF1C1829), paletteFor(AppPrefs.MODE_CREAM_NIGHT, false).canvas)
        // Auto follows the system with the minimal pair.
        assertEquals(Color(0xFFF4F4F6), paletteFor(AppPrefs.MODE_MINIMAL_AUTO, false).canvas)
        assertEquals(Color(0xFF0F0F12), paletteFor(AppPrefs.MODE_MINIMAL_AUTO, true).canvas)
    }

    @Test
    fun darkResolutionPerMode() {
        assertFalse(isDarkMode(AppPrefs.MODE_MINIMAL_LIGHT, true))
        assertTrue(isDarkMode(AppPrefs.MODE_MINIMAL_DARK, false))
        assertFalse(isDarkMode(AppPrefs.MODE_CREAM_DAY, true))
        assertTrue(isDarkMode(AppPrefs.MODE_CREAM_NIGHT, false))
        assertTrue(isDarkMode(AppPrefs.MODE_MINIMAL_AUTO, true))
        assertFalse(isDarkMode(AppPrefs.MODE_MINIMAL_AUTO, false))
    }

    @Test
    fun prefsDefaultsMatchTheOldApp() {
        val prefs = AppPrefs()
        assertEquals(AppPrefs.MODE_MINIMAL_AUTO, prefs.mode)
        assertEquals("AGY", prefs.name())
        assertFalse("cat ears default off", prefs.catEars)
        assertTrue(prefs.pawIcon)
        assertTrue(prefs.notifyReplies)
        assertTrue(prefs.keepAlive)
        assertEquals(DEFAULT_ADB, prefs.adb())
        assertEquals("极简（跟随系统）", modeLabel(prefs.mode))
        assertEquals("奶霜夜间", modeLabel(AppPrefs.MODE_CREAM_NIGHT))
    }

    @Test
    fun legacyAdbDefaultMigratesOnce() {
        val legacy = AppPrefs(adbUrl = LEGACY_ADB, adbPortMigrated = false)
        val (migrated, changed) = legacy.migratedLegacyAdb()
        assertTrue(changed)
        assertEquals("", migrated.adbUrl)
        assertEquals(DEFAULT_ADB, migrated.adb())
        // A hand-typed port on the legacy number survives via the flag.
        val intentional = AppPrefs(adbUrl = LEGACY_ADB, adbPortMigrated = true)
        val (kept, keptChanged) = intentional.migratedLegacyAdb()
        assertFalse(keptChanged)
        assertEquals(LEGACY_ADB, kept.adb())
    }

    @Test
    fun effectiveRoutesKeepSkeletonAndFoldSavedLines() {
        val routes = effectiveRoutes(AppPrefs())
        assertEquals(RouteKind.Adb, routes[0].kind)
        assertEquals(DEFAULT_ADB, routes[0].baseUrl)
        assertEquals(4, routes.size)
        val custom = effectiveRoutes(
            AppPrefs(
                routes = listOf(
                    com.example.agyandroid.compose.data.RoutePref(
                        "public", "", "https://1.2.3.4:35250", "sha256:" + "ab".repeat(32)
                    )
                )
            )
        )
        val pub = custom.first { it.kind == RouteKind.Public }
        assertEquals("https://1.2.3.4:35250", pub.baseUrl)
        assertEquals("sha256:" + "ab".repeat(32), pub.tlsFingerprint)
    }

    @Test
    fun markdownParsesBlocks() {
        val text = """
            # 标题一
            一段 **粗体** 与 `代码` 和 [链接](https://example.com)。

            - 第一项
            - 第二项

            1. 编号一
            2. 编号二

            > 引用一句

            | 模块 | 状态 |
            |---|---|
            | bridge | 就绪 |

            ```kotlin
            val x = 1
            ```

            ---
        """.trimIndent()
        val blocks = MarkdownParser.parse(text)
        assertTrue(blocks[0] is MarkdownBlock.Heading)
        assertEquals(1, (blocks[0] as MarkdownBlock.Heading).level)
        val paragraph = blocks.filterIsInstance<MarkdownBlock.Paragraph>().first()
        val joined = paragraph.spans.joinToString("") { it.text }
        assertTrue(joined.contains("粗体"))
        assertTrue(paragraph.spans.any { it.bold })
        assertTrue(paragraph.spans.any { it.code })
        assertTrue(paragraph.spans.any { it.link == "https://example.com" })
        val bullets = blocks.filterIsInstance<MarkdownBlock.BulletList>().first()
        assertEquals(2, bullets.items.size)
        val ordered = blocks.filterIsInstance<MarkdownBlock.OrderedList>().first()
        assertEquals(2, ordered.items.size)
        assertTrue(blocks.any { it is MarkdownBlock.Quote })
        val table = blocks.filterIsInstance<MarkdownBlock.Table>().first()
        assertEquals(2, table.headers.size)
        assertEquals(1, table.rows.size)
        val code = blocks.filterIsInstance<MarkdownBlock.CodeBlock>().first()
        assertEquals("kotlin", code.language)
        assertEquals("val x = 1", code.code)
        assertTrue(blocks.any { it is MarkdownBlock.Rule })
    }

    @Test
    fun markdownStreamingUnclosedFenceIsACodeBlock() {
        val blocks = MarkdownParser.parse("前文\n\n```go\nfmt.Println(1)")
        val code = blocks.filterIsInstance<MarkdownBlock.CodeBlock>().single()
        assertEquals("fmt.Println(1)", code.code)
    }

    @Test
    fun lastCodeBlockExtractsLastClosedFence() {
        val text = "a\n```\nfirst\n```\n中\n```py\nsecond\n```\n尾"
        assertEquals("second", lastCodeBlock(text))
        assertEquals("", lastCodeBlock("没有代码块"))
        assertEquals("", lastCodeBlock("```\nunclosed"))
    }

    @Test
    fun markdownBoldRecursesIntoInlineCodeWithoutLiteralBackticks() {
        val blocks = MarkdownParser.parse("- **`sample-mobile` (`main`)**: `clean`")
        val bullets = blocks.filterIsInstance<MarkdownBlock.BulletList>().single()
        val spans = bullets.items.single()
        assertFalse(spans.any { it.text.contains('`') })
        assertTrue(spans.any { it.text == "sample-mobile" && it.bold && it.code })
        assertTrue(spans.any { it.text == "main" && it.bold && it.code })
        assertTrue(spans.any { it.text == "clean" && !it.bold && it.code })
    }

    @Test
    fun markdownOrderedListPreservesStartingNumberAcrossParagraphs() {
        val text = """
            1. 叠加

            说明一

            2. 纠缠

            说明二

            3. 干涉
        """.trimIndent()
        val lists = MarkdownParser.parse(text).filterIsInstance<MarkdownBlock.OrderedList>()
        assertEquals(listOf(1, 2, 3), lists.map { it.start })
    }
}
