package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.Meta
import com.example.agyandroid.compose.data.ModelOption
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.cwdChipIndex
import com.example.agyandroid.compose.data.cwdLeafName
import com.example.agyandroid.compose.data.modelSuggestions
import com.example.agyandroid.compose.data.normalizeHostCwd
import com.example.agyandroid.compose.data.recentCwdSuggestions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// F2 (v1.5.0): the new-session sheet's folder and model rows are pure data,
// merged on the JVM so the sheet itself only draws.
class NewSessionSuggestTest {

    private fun session(cid: String, cwd: String, updated: Long) =
        SessionSummary(cid = cid, cwd = cwd, updatedMs = updated)

    @Test
    fun leafNameHandlesBothSeparators() {
        assertEquals("agy-android", cwdLeafName("C:\\work\\agy-android"))
        assertEquals("agy-android", cwdLeafName("/home/alice/agy-android"))
        assertEquals("agy-android", cwdLeafName("C:\\work\\agy-android\\"))
        assertEquals("agy-android", cwdLeafName("  /work/agy-android/  "))
        assertEquals("C:", cwdLeafName("C:\\"))
        assertEquals("/", cwdLeafName("/"))
        assertEquals("repo", cwdLeafName("repo"))
        assertEquals("", cwdLeafName(""))
    }

    @Test
    fun hostListComesFirstThenSessionsNewestFirst() {
        val rows = listOf(
            session("old", "C:\\work\\old", 10),
            session("new", "C:\\work\\new", 30),
            session("mid", "C:\\work\\mid", 20)
        )
        val out = recentCwdSuggestions(
            recentFromMeta = listOf("C:\\work\\meta"),
            defaultCwd = "C:\\work\\default",
            sessions = rows
        )
        assertEquals(
            listOf(
                "C:\\work\\default",
                "C:\\work\\meta",
                "C:\\work\\new",
                "C:\\work\\mid",
                "C:\\work\\old"
            ),
            out.map { it.path }
        )
        assertTrue("first chip is the default", out.first().isDefault)
        assertTrue("only one default", out.count { it.isDefault } == 1)
    }

    @Test
    fun duplicatesAreDroppedAcrossBothSources() {
        val out = recentCwdSuggestions(
            recentFromMeta = listOf("C:\\work\\proj", "C:\\work\\proj\\", "c:\\WORK\\proj"),
            defaultCwd = "C:\\work\\proj",
            sessions = listOf(
                session("a", "C:\\work\\proj", 50),
                session("b", "C:/work/proj", 40),
                session("c", "", 60),
                session("d", "   ", 70)
            )
        )
        assertEquals(listOf("C:\\work\\proj"), out.map { it.path })
    }

    @Test
    fun slashVariantOfTheSameFolderIsOneChip() {
        val out = recentCwdSuggestions(
            recentFromMeta = emptyList(),
            defaultCwd = "",
            sessions = listOf(
                session("a", "C:/work/proj", 20),
                session("b", "C:\\work\\proj", 10)
            )
        )
        // Different separators are the same folder for the user's purposes:
        // one chip, the newest spelling kept.
        assertEquals(listOf("C:/work/proj"), out.filter { !it.isDefault }.map { it.path })
    }

    @Test
    fun blankDefaultStillOffersTheEscapeHatch() {
        val out = recentCwdSuggestions(emptyList(), "", emptyList())
        assertEquals(1, out.size)
        assertTrue(out[0].isDefault)
        assertEquals("", out[0].path)
        assertEquals(0, cwdChipIndex("", out))
    }

    @Test
    fun limitCapsOnlyTheTail() {
        val many = (1..20).map { session("s$it", "C:\\work\\p$it", it.toLong()) }
        val out = recentCwdSuggestions(emptyList(), "C:\\work\\def", many, limit = 3)
        assertEquals(4, out.size) // default + 3
        assertEquals("C:\\work\\p20", out[1].path)
        assertEquals("C:\\work\\p19", out[2].path)
        assertEquals("C:\\work\\p18", out[3].path)
        assertEquals(1, recentCwdSuggestions(emptyList(), "", many, limit = 0).size)
    }

    @Test
    fun selectionIgnoresTrailingSeparatorAndCase() {
        val out = recentCwdSuggestions(listOf("C:\\work\\proj"), "", emptyList())
        val index = cwdChipIndex("C:\\work\\proj", out)
        assertEquals("C:\\work\\proj", out[index].path)
        assertEquals(index, cwdChipIndex("C:\\work\\proj\\", out))
        assertEquals(index, cwdChipIndex("c:\\work\\PROJ", out))
        assertEquals(-1, cwdChipIndex("C:\\work\\other", out))

        // A blank field is "host decides", not a concrete folder's chip:
        // with a named default, nothing is lit...
        val withDefault = recentCwdSuggestions(listOf("C:\\work\\proj"), "C:\\work\\def", emptyList())
        assertEquals(-1, cwdChipIndex("", withDefault))
        // ...but with no default the blank chip IS the blank field.
        val blank = recentCwdSuggestions(emptyList(), "", emptyList())
        assertEquals(0, cwdChipIndex("", blank))
    }

    @Test
    fun modelRowStartsWithHostDefault() {
        val out = modelSuggestions(
            listOf(
                ModelOption(id = "gemini-4-neon", name = "Gemini 4 Neon"),
                ModelOption(id = "gemini-4-neon", name = "dup"),
                ModelOption(id = "  ", name = "blank"),
                ModelOption(id = "gemini-4-lite", name = "")
            )
        )
        assertEquals(listOf("", "gemini-4-neon", "gemini-4-lite"), out.map { it.id })
        assertEquals("宿主机默认", out[0].label)
        assertEquals("Gemini 4 Neon", out[1].label)
        // A nameless model still gets a readable chip.
        assertEquals("gemini-4-lite", out[2].label)
    }

    // A 1.4.x bridge sends neither new field: the sheet must fall back to the
    // session cache instead of showing an empty row.
    @Test
    fun oldBridgePayloadFallsBackToSessionCache() {
        val meta = BridgeJson.decodeFromString(
            Meta.serializer(),
            """{"sources":[],"appName":"agy-bridge","protocolMajor":1}"""
        )
        assertEquals("", meta.defaultCwd)
        assertTrue(meta.recentCwds.isEmpty())
        val out = recentCwdSuggestions(
            meta.recentCwds, meta.defaultCwd,
            listOf(session("a", "C:\\work\\agy-android", 5))
        )
        assertEquals(listOf("", "C:\\work\\agy-android"), out.map { it.path })
    }

    @Test
    fun leadingSlashWindowsCwdIsNormalizedAndDeduped() {
        assertEquals("C:/Users/alice", normalizeHostCwd("/C:/Users/alice"))
        assertEquals("C:\\Users\\alice", normalizeHostCwd("\\C:\\Users\\alice"))
        assertEquals("/home/alice/proj", normalizeHostCwd("/home/alice/proj"))

        val out = recentCwdSuggestions(
            recentFromMeta = listOf("/C:/Users/alice"),
            defaultCwd = "\\C:\\Users\\alice",
            sessions = listOf(session("a", "C:\\Users\\alice", 10))
        )
        assertEquals(listOf("C:\\Users\\alice"), out.map { it.path })
        assertEquals(0, cwdChipIndex("/C:/Users/alice", out))
    }
}
