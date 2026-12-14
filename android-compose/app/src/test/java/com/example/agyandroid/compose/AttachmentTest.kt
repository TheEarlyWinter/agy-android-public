package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.AttachmentKind
import com.example.agyandroid.compose.data.AttachmentRules
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.StoredAttachment
import com.example.agyandroid.compose.data.StoredPendingSend
import com.example.agyandroid.compose.data.attachmentExtension
import com.example.agyandroid.compose.data.attachmentKindOf
import com.example.agyandroid.compose.data.attachmentMimeFor
import com.example.agyandroid.compose.data.canAddAttachments
import com.example.agyandroid.compose.data.formatAttachmentBytes
import com.example.agyandroid.compose.data.isCodeAttachmentName
import com.example.agyandroid.compose.data.isSupportedAttachmentName
import com.example.agyandroid.compose.data.remainingAttachmentSlots
import com.example.agyandroid.compose.data.sanitizeAttachmentName
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// v1.5.0 attachments: the pure rules the composer and the upload queue share,
// plus the two persistence shapes that let a queued document survive process
// death without breaking a record written by 1.4.1.
class AttachmentTest {

    @Test
    fun pictureNamesArePictures() {
        for (name in listOf("a.png", "B.JPG", "c.jpeg", "d.webp", "e.gif")) {
            assertEquals(name, AttachmentKind.Image, attachmentKindOf(name))
            assertTrue(name, isSupportedAttachmentName(name))
        }
    }

    @Test
    fun documentsAndCodeAreFiles() {
        for (name in listOf(
            "spec.pdf", "notes.md", "log.txt", "data.json", "conf.yaml", "a.toml",
            "main.go", "Main.kt", "gradle.kts", "run.py", "schema.sql", "patch.diff"
        )) {
            assertEquals(name, AttachmentKind.File, attachmentKindOf(name))
            assertTrue(name, isSupportedAttachmentName(name))
        }
        assertTrue(isCodeAttachmentName("Main.kt"))
        assertTrue(isCodeAttachmentName("main.go"))
        assertFalse(isCodeAttachmentName("spec.pdf"))
        assertFalse(isCodeAttachmentName("notes.md"))
    }

    @Test
    fun executablesAreNotSupported() {
        for (name in listOf("run.exe", "go.bat", "go.ps1", "install.sh", "a.dll", "b.msi", "noext")) {
            assertFalse(name, isSupportedAttachmentName(name))
            assertEquals(name, AttachmentKind.File, attachmentKindOf(name))
        }
    }

    @Test
    fun wireKindWinsOverTheName() {
        assertEquals(AttachmentKind.File, attachmentKindOf("photo.jpg", "file"))
        assertEquals(AttachmentKind.Image, attachmentKindOf("report.pdf", "image"))
        assertEquals(AttachmentKind.Image, attachmentKindOf("photo.jpg"))
        assertEquals(AttachmentKind.File, attachmentKindOf("report.pdf"))
        // An empty wire kind (pre-1.5.0 bridge) falls back to the extension.
        assertEquals(AttachmentKind.Image, attachmentKindOf("photo.jpg", ""))
    }

    @Test
    fun mimeFollowsTheExtension() {
        assertEquals("image/png", attachmentMimeFor("a.png"))
        assertEquals("image/jpeg", attachmentMimeFor("a.jpeg"))
        assertEquals("application/pdf", attachmentMimeFor("a.pdf"))
        assertEquals("text/markdown", attachmentMimeFor("a.md"))
        assertEquals("application/json", attachmentMimeFor("a.json"))
        assertEquals("text/plain", attachmentMimeFor("a.kt"))
        assertEquals("application/octet-stream", attachmentMimeFor("a"))
    }

    @Test
    fun namesCannotTraverse() {
        assertEquals("evil.txt", sanitizeAttachmentName("..\\..\\Windows\\evil.txt"))
        assertEquals("passwd.txt", sanitizeAttachmentName("/etc/passwd.txt"))
        assertEquals("a.b.c.txt", sanitizeAttachmentName("a..b..c.txt"))
        assertEquals("hidden.md", sanitizeAttachmentName(".hidden.md"))
        assertEquals("", sanitizeAttachmentName("..\\..\\"))
        assertEquals("", sanitizeAttachmentName("..."))
        assertEquals("abc.txt", sanitizeAttachmentName("a\u0000b\u001fc.txt"))
        // Windows-illegal runes and colons never reach the disk name.
        assertEquals("abcdefgh.txt", sanitizeAttachmentName("a:b*c?d\"e<f>g|h.txt"))
        // A CJK name is ordinary text, not a traversal risk.
        assertEquals("实验记录.md", sanitizeAttachmentName("实验记录.md"))
    }

    @Test
    fun nameCapKeepsTheExtension() {
        val long = "长".repeat(400) + ".pdf"
        val got = sanitizeAttachmentName(long)
        assertTrue(got.length <= AttachmentRules.MAX_NAME_CHARS)
        assertTrue(got.endsWith(".pdf"))
        assertEquals("pdf", attachmentExtension(got))
    }

    @Test
    fun nineAttachmentsPerMessage() {
        assertEquals(0, remainingAttachmentSlots(9))
        assertEquals(6, remainingAttachmentSlots(3))
        assertEquals(0, remainingAttachmentSlots(12))
        assertTrue(canAddAttachments(8, 1))
        assertFalse(canAddAttachments(9, 1))
        assertTrue(canAddAttachments(0, 9))
        assertFalse(canAddAttachments(1, 9))
    }

    @Test
    fun byteFormatting() {
        assertEquals("0 B", formatAttachmentBytes(0))
        assertEquals("512 B", formatAttachmentBytes(512))
        assertEquals("1.0 KB", formatAttachmentBytes(1024))
        assertEquals("64.0 KB", formatAttachmentBytes(64L * 1024))
        assertEquals("15.0 MB", formatAttachmentBytes(15L * 1024 * 1024))
    }

    @Test
    fun legacyStoredAttachmentDecodesAsPicture() {
        // Exactly what a 1.4.1 build wrote: no mime, kind or bytes.
        val legacy = """{"id":"att_1","name":"a.jpg","localUri":"content://x/1"}"""
        val got = BridgeJson.decodeFromString<StoredAttachment>(legacy)
        assertEquals("att_1", got.id)
        assertEquals("", got.mime)
        assertEquals("image", got.kind)
        assertEquals(0L, got.bytes)
    }

    @Test
    fun storedPendingSendRoundTripsDocuments() {
        val send = StoredPendingSend(
            clientMessageId = "c1",
            text = "看下这个附件",
            attachments = listOf(
                StoredAttachment("att_2", "Main.kt", "content://y/2", "text/plain", "file", 1234L),
                StoredAttachment("att_3", "shot.jpg", "content://z/3")
            ),
            steer = false
        )
        val back = BridgeJson.decodeFromString<StoredPendingSend>(BridgeJson.encodeToString(send))
        assertEquals("c1", back.clientMessageId)
        assertEquals(2, back.attachments.size)
        assertEquals("Main.kt", back.attachments[0].name)
        assertEquals("file", back.attachments[0].kind)
        assertEquals("text/plain", back.attachments[0].mime)
        assertEquals(1234L, back.attachments[0].bytes)
        // The picture kept every pre-1.5.0 default.
        assertEquals("image", back.attachments[1].kind)
        assertEquals(0L, back.attachments[1].bytes)
    }

    @Test
    fun uploadResponseDecodesWithoutTheNewFields() {
        // A 1.4.1 bridge answers with three keys only; the defaults must hold.
        val legacy = """{"attachmentId":"att_9","mime":"image/png","bytes":321}"""
        val got = BridgeJson.decodeFromString<com.example.agyandroid.compose.data.UploadResponse>(legacy)
        assertEquals("att_9", got.attachmentId)
        assertEquals("", got.kind)
        assertEquals("", got.name)

        val modern = """{"attachmentId":"att_9","mime":"text/plain","bytes":12,"name":"a.kt","kind":"file"}"""
        val doc = BridgeJson.decodeFromString<com.example.agyandroid.compose.data.UploadResponse>(modern)
        assertEquals("file", doc.kind)
        assertEquals("a.kt", doc.name)
    }
}
