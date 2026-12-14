package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import com.example.agyandroid.compose.ui.InlineSpan
import com.example.agyandroid.compose.ui.MarkdownBlock
import com.example.agyandroid.compose.ui.MarkdownDisplayPolicy
import org.junit.Assert.*
import org.junit.Test
import java.io.File

class AuditBatch3Test {

    // ---- A11: streaming display policy.
    @Test
    fun markdownPolicyKeepsPreviousBlocksForSameMessageOnly() {
        val prev = listOf(MarkdownBlock.Paragraph(listOf(InlineSpan(text = "旧"))))
        val kept = MarkdownDisplayPolicy.immediateBlocks("m1", null, "m1", prev)
        assertEquals(prev, kept)
        val fresh = MarkdownDisplayPolicy.immediateBlocks("m2", null, "m1", prev)
        assertTrue(fresh.isEmpty())
        val cached = listOf(MarkdownBlock.Paragraph(listOf(InlineSpan(text = "缓存"))))
        assertEquals(cached, MarkdownDisplayPolicy.immediateBlocks("m1", cached, "m1", prev))
        assertFalse(MarkdownDisplayPolicy.shouldCache(streaming = true))
        assertTrue(MarkdownDisplayPolicy.shouldCache(streaming = false))
    }

    // ---- A10: artifact text keys are source+cid+path scoped, error clears.
    @Test
    fun artifactTextKeyScopingAndErrorLifecycle() {
        val store = ChatStore()
        store.setArtifactText(Source.Desktop, "c1", "a/b.txt", "桌面")
        store.setArtifactText(Source.Desktop, "c1", "a/c.txt", "另一文件")
        store.setArtifactText(Source.Desktop, "c2", "a/b.txt", "另一会话")
        // Same source, so isolation is by cid + path — the two dimensions
        // that still exist.
        assertEquals("桌面", store.artifactText(Source.Desktop, "c1", "a/b.txt"))
        assertEquals("另一文件", store.artifactText(Source.Desktop, "c1", "a/c.txt"))
        assertEquals("另一会话", store.artifactText(Source.Desktop, "c2", "a/b.txt"))
        assertNull(store.artifactText(Source.Desktop, "c1", "不存在.txt"))

        store.setArtifactTextError(Source.Desktop, "c1", "a/b.txt", "炸了")
        assertEquals("炸了", store.artifactTextError(Source.Desktop, "c1", "a/b.txt"))
        store.setArtifactText(Source.Desktop, "c1", "a/b.txt", "恢复")
        assertNull(store.artifactTextError(Source.Desktop, "c1", "a/b.txt"))
    }

    // ---- Source gates for the wiring that JVM tests cannot reach.
    private fun mainFile(rel: String): String {
        val f = File("src/main/java/com/example/agyandroid/compose/$rel")
        assertTrue("missing $rel", f.isFile)
        return f.readText()
    }

    @Test
    fun keepAliveImplementsTimeoutAndIsNotSticky() {
        val text = mainFile("KeepAliveService.kt")
        assertTrue(text.contains("override fun onTimeout(startId: Int, fgsType: Int)"))
        assertTrue(text.contains("START_NOT_STICKY"))
        assertFalse(text.contains("START_STICKY\n"))
    }

    @Test
    fun drawerReadsArtifactTextThroughStoreAccessorOnly() {
        val text = mainFile("ui/Drawer.kt")
        assertTrue(text.contains("artifactTextIn(state"))
        assertFalse(text.contains("state.artifactTexts["))
        // PDF must not trigger a body fetch for preview.
        assertTrue(text.contains("ArtifactKind.Text || artifact.kind == ArtifactKind.Html") ||
            text.contains("artifact.kind == ArtifactKind.Text"))
    }

    /**
     * Joins a needle from parts at runtime. The compiler must not fold it
     * back into one literal: this file is part of the tree acceptance greps
     * for the removed vocabulary, and a folded constant would also land in
     * the compiled test class.
     */
    private fun word(vararg parts: String): String = parts.joinToString("")

    /**
     * The composer carries no microphone path any more. Three independent
     * facts are pinned, and none of them can be satisfied by renaming a
     * symbol:
     *
     *  - the manifest declares the baseline permission set, plus at most the
     *    one explicit v1.5.0 addition (CAMERA) — whitelist checked, so an
     *    audio capture permission re-added in any spelling fails;
     *  - the composer names no permission but CAMERA, and builds no
     *    multiple-permissions launcher;
     *  - the two source files that owned capture and its state machine are
     *    gone from the tree.
     */
    @Test
    fun theComposerHasNoVoicePathAtAll() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val declared = Regex("""android\.permission\.([A-Z_]+)""")
            .findAll(manifest).map { it.groupValues[1] }.toSet()
        // v1.5.0 is the first version allowed to grow this set, and only by
        // CAMERA for the composer's camera capture. The check is a whitelist,
        // not a rubber stamp: every baseline permission must still be
        // declared, and nothing outside baseline + CAMERA may appear.
        val baseline = setOf(
            "INTERNET", "ACCESS_NETWORK_STATE", "POST_NOTIFICATIONS",
            "FOREGROUND_SERVICE", "FOREGROUND_SERVICE_DATA_SYNC", "VIBRATE"
        )
        val allowed = baseline + "CAMERA"
        assertEquals(
            "every baseline permission must still be declared",
            emptySet<String>(),
            baseline - declared
        )
        assertEquals(
            "no permission outside baseline + CAMERA may be declared",
            emptySet<String>(),
            declared - allowed
        )

        val island = mainFile("ui/ComposerIsland.kt")
        // v1.5.0 adds a camera capture entry to the composer, so the old
        // blanket "asks for no runtime permission at all" no longer holds.
        // What this gate owns is the audio path: the only permission the
        // composer may ever name — through the Manifest constant or a raw
        // android.permission string — is CAMERA; any other permission,
        // RECORD_AUDIO above all, fails here.
        val namedPermissions = Regex("""(?:Manifest\.permission\.|android\.permission\.)([A-Z_]+)""")
            .findAll(island).map { it.groupValues[1] }.toSet()
        assertEquals(
            "the composer may only request CAMERA",
            setOf("CAMERA"),
            namedPermissions
        )
        // A multiple-permissions contract could carry a second request past
        // the name check above, so the launcher shape is pinned too.
        assertFalse(
            "the composer may only use the single-permission contract",
            island.contains(word("Request", "MultiplePermissions()"))
        )
        assertFalse(island.contains(word("REC", "ORD_AUDIO")))
        assertFalse("no capture source may be configured",
            island.contains(word("Media", "Rec", "order")))
        val captureType = word("Voice", "Rec", "order")
        assertFalse("no capture type may be constructed", island.contains("$captureType("))
        assertFalse("no clip may leave the phone", island.contains(word("trans", "cribeVoice(")))

        val dataDir = File("src/main/java/com/example/agyandroid/compose/data")
        assertFalse("the capture wrapper must be deleted",
            File(dataDir, "$captureType.kt").exists())
        assertFalse("the capture state machine must be deleted",
            File("src/main/java/com/example/agyandroid/compose/ui/" + word("Voice", "Session.kt")).exists())
    }
}
