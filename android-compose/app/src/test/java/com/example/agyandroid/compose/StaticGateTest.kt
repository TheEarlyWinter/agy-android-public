package com.example.agyandroid.compose

import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

// Static gate over app/src/main: the shipped sources carry zero forbidden
// brand words, zero colour emoji, zero credential-store references and
// zero official-database paths. The test file itself lives under src/test
// and is never part of the scanned tree.
class StaticGateTest {

    private fun mainSources(): List<File> {
        val root = File("src/main")
        assertTrue("src/main must exist relative to the app module dir", root.isDirectory)
        val files = root.walkTopDown()
            .filter { it.isFile && (it.extension == "kt" || it.extension == "xml") }
            .toList()
        assertTrue("expected a real source tree, found ${files.size} files", files.size > 10)
        return files
    }

    private fun hits(predicate: (String) -> Boolean): List<String> {
        val out = mutableListOf<String>()
        for (file in mainSources()) {
            val text = file.readText()
            if (predicate(text)) out += file.path
        }
        return out
    }

    @Test
    fun noForbiddenBrandWord() {
        // Word-boundary match: the brand as a word. (The substring also
        // occurs inside Compose's own ExperimentalMaterial3Api marker
        // annotation name, which is a platform API spelling, not the brand;
        // the Go-era substring grep would false-positive on it.)
        val brand = Regex("(?i)\\balma\\b")
        val found = hits { text -> brand.containsMatchIn(text) }
        assertTrue("forbidden brand word found in: $found", found.isEmpty())
    }

    @Test
    fun noColourEmoji() {
        // Pictograph blocks that render as system colour emoji in UI text.
        val banned = intArrayOf(0x26A1, 0x1F5BC, 0x1F3A8, 0x1F600)
        fun hasEmoji(text: String): Boolean {
            var i = 0
            while (i < text.length) {
                val cp = text.codePointAt(i)
                if (cp in banned || cp in 0x1F300..0x1FAFF || cp in 0x2600..0x27BF) return true
                i += Character.charCount(cp)
            }
            return false
        }
        val found = hits { text -> hasEmoji(text) }
        assertTrue("colour emoji found in: $found", found.isEmpty())
    }

    @Test
    fun noCredentialStoreReferences() {
        val found = hits { text -> text.lowercase().contains("oauth") }
        assertTrue("credential-store reference found in: $found", found.isEmpty())
    }

    @Test
    fun noOfficialDatabasePaths() {
        val pattern = Regex("(?i)(antigravity|brain|\\.gemini)[^\\n\"']*\\.db")
        val found = hits { text -> pattern.containsMatchIn(text) }
        assertTrue("official database path found in: $found", found.isEmpty())
    }

    @Test
    fun noUnicodeSymbolIcons() {
        // Star/bolt/heart glyphs sometimes used to fake icons; the app draws
        // real vectors instead. (The middle dot and ellipsis are everyday
        // typography and stay allowed.)
        val glyphs = charArrayOf('★', '☆', '♥', '♡', '⚙', '⌂')
        val found = hits { text -> glyphs.any { text.contains(it) } }
        if (found.isNotEmpty()) fail("symbol-pasted icons found in: $found")
    }
}
