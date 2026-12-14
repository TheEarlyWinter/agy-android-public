package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.AppPrefs
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.DEFAULT_QUICK_PHRASES
import com.example.agyandroid.compose.data.QUICK_PHRASES_MAX
import com.example.agyandroid.compose.data.QUICK_PHRASE_CONTENT_MAX
import com.example.agyandroid.compose.data.QuickPhrase
import com.example.agyandroid.compose.data.QuickPhrasesEdit
import com.example.agyandroid.compose.data.addQuickPhrase
import com.example.agyandroid.compose.data.appendToDraft
import com.example.agyandroid.compose.data.deleteQuickPhrase
import com.example.agyandroid.compose.data.filterQuickPhrases
import com.example.agyandroid.compose.data.moveQuickPhrase
import com.example.agyandroid.compose.data.nextQuickPhraseId
import com.example.agyandroid.compose.data.phraseDraftAfterPick
import com.example.agyandroid.compose.data.quickPhraseRejection
import com.example.agyandroid.compose.data.restoreDefaultQuickPhrases
import com.example.agyandroid.compose.data.stripLeadingSlashToken
import com.example.agyandroid.compose.data.updateQuickPhrase
import com.example.agyandroid.compose.data.withQuickPhrases
import com.example.agyandroid.compose.data.withQuickPhrasesSeeded
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickPhrasesTest {

    private fun ok(result: QuickPhrasesEdit): List<QuickPhrase> {
        assertTrue("expected Ok, got $result", result is QuickPhrasesEdit.Ok)
        return (result as QuickPhrasesEdit.Ok).phrases
    }

    // -- defaults ---------------------------------------------------------

    @Test
    fun defaultsAreTheFiveAgreedShortcutsInOrder() {
        assertEquals(5, DEFAULT_QUICK_PHRASES.size)
        assertEquals(
            listOf("继续", "看 git 状态", "跑全量测试", "总结进度", "提交推送"),
            DEFAULT_QUICK_PHRASES.map { it.label }
        )
        assertEquals("继续", DEFAULT_QUICK_PHRASES[0].content)
        assertEquals("帮我看一下当前 git status 和 git diff", DEFAULT_QUICK_PHRASES[1].content)
        assertEquals("跑一下当前项目的全量测试并汇报结果", DEFAULT_QUICK_PHRASES[2].content)
        assertEquals("总结一下目前完成的改动和剩余问题", DEFAULT_QUICK_PHRASES[3].content)
        assertEquals("确认无误，提交并推送", DEFAULT_QUICK_PHRASES[4].content)
        // Safe by default: inserting, never sending.
        assertTrue(DEFAULT_QUICK_PHRASES.none { it.autoSend })
        assertEquals(5, DEFAULT_QUICK_PHRASES.map { it.id }.toSet().size)
    }

    @Test
    fun aFreshPrefsStartsWithTheDefaultsButIsNotMarkedYet() {
        val prefs = AppPrefs()
        assertEquals(DEFAULT_QUICK_PHRASES, prefs.quickPhrases)
        assertFalse(prefs.quickPhrasesInitialized)
    }

    // -- the one-shot default fill ----------------------------------------

    @Test
    fun seedingFillsOnceAndStampsTheMarker() {
        val seeded = AppPrefs().withQuickPhrasesSeeded()
        assertEquals(DEFAULT_QUICK_PHRASES, seeded.quickPhrases)
        assertTrue(seeded.quickPhrasesInitialized)
        // Idempotent: a second pass changes nothing.
        assertEquals(seeded, seeded.withQuickPhrasesSeeded())
    }

    @Test
    fun anEmptiedListDoesNotComeBack() {
        val cleared = AppPrefs()
            .withQuickPhrases(emptyList())
        assertTrue(cleared.quickPhrases.isEmpty())
        assertTrue(cleared.quickPhrasesInitialized)
        // The exact bug the marker exists for: seeding must not refill.
        val reloaded = cleared.withQuickPhrasesSeeded()
        assertTrue(reloaded.quickPhrases.isEmpty())
    }

    @Test
    fun editingNeverDropsTheMarker() {
        val edited = AppPrefs().withQuickPhrases(emptyList())
            .withQuickPhrases(DEFAULT_QUICK_PHRASES.take(2))
        assertTrue(edited.quickPhrasesInitialized)
        assertEquals(2, edited.quickPhrases.size)
    }

    // -- serialization ----------------------------------------------------

    @Test
    fun legacyPrefsJsonWithoutTheFieldsDecodesToTheDefaults() {
        // A v1.4.1 file: no quickPhrases, no marker.
        val legacy = """{"mode":"cream-night","aiName":"小白","lastCid":"work-1"}"""
        val prefs = BridgeJson.decodeFromString<AppPrefs>(legacy)
        assertEquals("cream-night", prefs.mode)
        assertEquals(DEFAULT_QUICK_PHRASES, prefs.quickPhrases)
        assertFalse(prefs.quickPhrasesInitialized)
    }

    @Test
    fun phrasesRoundTripIncludingAutoSend() {
        val prefs = AppPrefs().withQuickPhrases(
            listOf(
                QuickPhrase(id = "qp-a", label = "部署", content = "部署到测试环境", autoSend = true),
                QuickPhrase(id = "qp-b", label = "空跑", content = "只加一条说明")
            )
        )
        val decoded = BridgeJson.decodeFromString<AppPrefs>(BridgeJson.encodeToString(prefs))
        assertEquals(prefs.quickPhrases, decoded.quickPhrases)
        assertEquals(prefs.quickPhrasesInitialized, decoded.quickPhrasesInitialized)
        assertTrue(decoded.quickPhrases[0].autoSend)
        assertFalse(decoded.quickPhrases[1].autoSend)
    }

    @Test
    fun aRowMissingFieldsStillDecodes() {
        val row = BridgeJson.decodeFromString<QuickPhrase>("""{"label":"继续"}""")
        assertEquals("继续", row.label)
        assertEquals("", row.id)
        assertEquals("", row.content)
        assertFalse(row.autoSend)
    }

    // -- validation -------------------------------------------------------

    @Test
    fun blankTitleOrBodyIsRefused() {
        assertNotNull(quickPhraseRejection("", "正文"))
        assertNotNull(quickPhraseRejection("   ", "正文"))
        assertNotNull(quickPhraseRejection("标题", ""))
        assertNotNull(quickPhraseRejection("标题", "  \n "))
        assertNull(quickPhraseRejection("标题", "正文"))
    }

    @Test
    fun theBodyCapIsOneThousandCharacters() {
        val atCap = "字".repeat(QUICK_PHRASE_CONTENT_MAX)
        val overCap = "字".repeat(QUICK_PHRASE_CONTENT_MAX + 1)
        assertNull(quickPhraseRejection("标题", atCap))
        assertNotNull(quickPhraseRejection("标题", overCap))
        // Surrounding whitespace never counts against the cap.
        assertNull(quickPhraseRejection("标题", "  $atCap  "))
    }

    @Test
    fun addingAThousandCharacterBodyIsAcceptedButThousandAndOneIsNot() {
        assertTrue(addQuickPhrase(emptyList(), "t", "字".repeat(QUICK_PHRASE_CONTENT_MAX)) is QuickPhrasesEdit.Ok)
        assertTrue(addQuickPhrase(emptyList(), "t", "字".repeat(QUICK_PHRASE_CONTENT_MAX + 1)) is QuickPhrasesEdit.Rejected)
    }

    // -- add / edit / delete ----------------------------------------------

    @Test
    fun addingAppendsTrimmedWithAFreshId() {
        val next = ok(addQuickPhrase(DEFAULT_QUICK_PHRASES, "  看日志  ", "  看一下最近的 bridge.log  ", autoSend = true))
        assertEquals(6, next.size)
        val added = next.last()
        assertEquals("看日志", added.label)
        assertEquals("看一下最近的 bridge.log", added.content)
        assertTrue(added.autoSend)
        assertEquals("qp-6", added.id)
        assertEquals(6, next.map { it.id }.toSet().size)
    }

    @Test
    fun theCapIsThirty() {
        val full = (1..QUICK_PHRASES_MAX).map { QuickPhrase(id = "qp-$it", label = "l$it", content = "c$it") }
        val refused = addQuickPhrase(full, "多一条", "正文")
        assertTrue(refused is QuickPhrasesEdit.Rejected)
        assertEquals(QUICK_PHRASES_MAX, full.size)
        // One below the cap still takes another.
        assertTrue(addQuickPhrase(full.dropLast(1), "多一条", "正文") is QuickPhrasesEdit.Ok)
    }

    @Test
    fun nextIdSkipsIdsAlreadyInUse() {
        val rows = listOf(
            QuickPhrase(id = "qp-2", label = "a", content = "a"),
            QuickPhrase(id = "qp-3", label = "b", content = "b")
        )
        val id = nextQuickPhraseId(rows)
        assertFalse(rows.any { it.id == id })
        assertEquals("qp-4", id)
    }

    @Test
    fun editingKeepsThePositionAndTheId() {
        val next = ok(
            updateQuickPhrase(DEFAULT_QUICK_PHRASES, "qp-default-2", "查 git", "看一下仓库状态", autoSend = true)
        )
        assertEquals(5, next.size)
        assertEquals("qp-default-2", next[1].id)
        assertEquals("查 git", next[1].label)
        assertEquals("看一下仓库状态", next[1].content)
        assertTrue(next[1].autoSend)
        // Everyone else untouched.
        assertEquals(DEFAULT_QUICK_PHRASES[0], next[0])
        assertEquals(DEFAULT_QUICK_PHRASES[4], next[4])
    }

    @Test
    fun editingRefusesAnEmptyBodyAndAnUnknownId() {
        assertTrue(
            updateQuickPhrase(DEFAULT_QUICK_PHRASES, "qp-default-2", "标题", "  ", false) is QuickPhrasesEdit.Rejected
        )
        val untouched = ok(updateQuickPhrase(DEFAULT_QUICK_PHRASES, "nope", "标题", "正文", false))
        assertEquals(DEFAULT_QUICK_PHRASES, untouched)
    }

    @Test
    fun deletingRemovesExactlyOneAndEmptyIsAllowed() {
        val afterOne = deleteQuickPhrase(DEFAULT_QUICK_PHRASES, "qp-default-3")
        assertEquals(4, afterOne.size)
        assertTrue(afterOne.none { it.id == "qp-default-3" })
        val afterAll = DEFAULT_QUICK_PHRASES.fold(DEFAULT_QUICK_PHRASES) { acc, p -> deleteQuickPhrase(acc, p.id) }
        assertTrue(afterAll.isEmpty())
    }

    // -- ordering ---------------------------------------------------------

    @Test
    fun movingReordersAndBoundariesAreNoOps() {
        val moved = moveQuickPhrase(DEFAULT_QUICK_PHRASES, 3, 1)
        assertEquals(
            listOf("继续", "总结进度", "看 git 状态", "跑全量测试", "提交推送"),
            moved.map { it.label }
        )
        assertEquals(DEFAULT_QUICK_PHRASES, moveQuickPhrase(DEFAULT_QUICK_PHRASES, 0, -1))
        assertEquals(DEFAULT_QUICK_PHRASES, moveQuickPhrase(DEFAULT_QUICK_PHRASES, 4, 5))
        assertEquals(DEFAULT_QUICK_PHRASES, moveQuickPhrase(DEFAULT_QUICK_PHRASES, 2, 2))
        // Up-then-down is the identity.
        assertEquals(DEFAULT_QUICK_PHRASES, moveQuickPhrase(moveQuickPhrase(DEFAULT_QUICK_PHRASES, 2, 1), 1, 2))
    }

    // -- restore ----------------------------------------------------------

    @Test
    fun restoreBringsTheBuiltInsBackAndKeepsCustomOnes() {
        val current = listOf(
            QuickPhrase(id = "mine", label = "我的", content = "自己写的"),
            QuickPhrase(id = "qp-default-1", label = "继续", content = "被改过的正文", autoSend = true)
        )
        val restored = restoreDefaultQuickPhrases(current)
        assertEquals(6, restored.size)
        assertEquals(DEFAULT_QUICK_PHRASES.map { it.label }, restored.take(5).map { it.label })
        // The edited built-in is reset to its original text and switch.
        assertEquals("继续", restored[0].content)
        assertFalse(restored[0].autoSend)
        // The user's own row survives, at the end.
        assertEquals("我的", restored.last().label)
        assertEquals("自己写的", restored.last().content)
    }

    @Test
    fun restoreAfterRenamingABuiltInDoesNotDuplicateItsId() {
        // F8: a renamed built-in keeps its qp-default-N id. Restoring must
        // match on the id as well as the label, or the list ends up with two
        // rows sharing one id (one edit/delete then hits both).
        val current = listOf(
            QuickPhrase(id = "qp-default-2", label = "我改的名", content = "被改过的正文", autoSend = true),
            QuickPhrase(id = "mine", label = "我的", content = "自己写的")
        )
        val restored = restoreDefaultQuickPhrases(current)
        assertEquals(6, restored.size)
        assertEquals(restored.map { it.id }.size, restored.map { it.id }.toSet().size)
        assertEquals(1, restored.count { it.id == "qp-default-2" })
        assertEquals("看 git 状态", restored[1].label)
        assertEquals("帮我看一下当前 git status 和 git diff", restored[1].content)
        assertFalse(restored[1].autoSend)
        assertEquals("我的", restored.last().label)
    }

    @Test
    fun restoreOnAnEmptyListIsJustTheDefaults() {
        assertEquals(DEFAULT_QUICK_PHRASES, restoreDefaultQuickPhrases(emptyList()))
    }

    // -- filtering --------------------------------------------------------

    @Test
    fun filteringMatchesLabelAndBodyAndBlankShowsAll() {
        assertEquals(DEFAULT_QUICK_PHRASES, filterQuickPhrases(DEFAULT_QUICK_PHRASES, ""))
        assertEquals(DEFAULT_QUICK_PHRASES, filterQuickPhrases(DEFAULT_QUICK_PHRASES, "   "))
        assertEquals(listOf("看 git 状态"), filterQuickPhrases(DEFAULT_QUICK_PHRASES, "git").map { it.label })
        assertEquals(listOf("看 git 状态"), filterQuickPhrases(DEFAULT_QUICK_PHRASES, "GIT").map { it.label })
        // Body-only match.
        assertEquals(listOf("跑全量测试"), filterQuickPhrases(DEFAULT_QUICK_PHRASES, "全量").map { it.label })
        assertTrue(filterQuickPhrases(DEFAULT_QUICK_PHRASES, "zzz").isEmpty())
    }

    // -- draft composition ------------------------------------------------

    @Test
    fun appendingJoinsWithOneNewline() {
        assertEquals("继续", appendToDraft("", "继续"))
        assertEquals("继续", appendToDraft("   ", "继续"))
        assertEquals("abc\n继续", appendToDraft("abc", "继续"))
        assertEquals("abc\n继续", appendToDraft("abc\n", "继续"))
        assertEquals("abc 继续", appendToDraft("abc ", "继续"))
        // Blank bodies never add dangling whitespace.
        assertEquals("abc", appendToDraft("abc", "   "))
    }

    @Test
    fun aSlashTypedDraftLosesItsTokenBeforeThePhraseLands() {
        // The token is the whole non-space run, so a bare "/查" leaves
        // nothing behind — the picked phrase replaces what was typed.
        assertEquals("", stripLeadingSlashToken("/查"))
        assertEquals("查", stripLeadingSlashToken("/compact 查"))
        assertEquals("", stripLeadingSlashToken("/compact"))
        assertEquals("abc", stripLeadingSlashToken("abc"))
        // Only a LEADING slash token is a command.
        assertEquals("abc /x", stripLeadingSlashToken("abc /x"))

        assertEquals("继续", phraseDraftAfterPick("/继", "继续", fromSlash = true))
        assertEquals("已有\n继续", phraseDraftAfterPick("已有", "继续", fromSlash = false))
        // From the menu the draft is kept as typed, slash included, and the
        // body lands on the next line.
        assertEquals("/x\n继续", phraseDraftAfterPick("/x", "继续", fromSlash = false))
    }
}
