package com.example.agyandroid.compose

import com.example.agyandroid.compose.ui.clearAvatarFilesIn
import com.example.agyandroid.compose.ui.isChatAvatarFile
import com.example.agyandroid.compose.ui.isCompanionAvatarFile
import com.example.agyandroid.compose.ui.versionedChatAvatarFileName
import com.example.agyandroid.compose.ui.versionedCompanionAvatarFileName
import com.example.agyandroid.compose.ui.writeAvatarFileAtomic
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Audit Batch 5 (A01/A09): avatar saves are atomic streamed replaces.
 * A failed save must leave the previous avatar byte-identical and no
 * temp residue; the two slots' cleanups must never cross. Real temp
 * directories, real file contents — no path-string theatre.
 */
class AvatarAtomicSaveTest {

    /** Emits [data], then throws: a copy interrupted mid-stream. */
    private class FailingStream(private val data: ByteArray) : InputStream() {
        private var pos = 0
        override fun read(): Int {
            if (pos >= data.size) throw IOException("stream died mid-copy")
            return data[pos++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (pos >= data.size) throw IOException("stream died mid-copy")
            val n = minOf(len, data.size - pos)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            return n
        }
    }

    /** Zero-fill stream of [total] bytes without allocating them. */
    private class ZeroStream(private var remaining: Long) : InputStream() {
        override fun read(): Int = if (remaining-- > 0) 0 else -1
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (remaining <= 0) return -1
            val n = minOf(len.toLong(), remaining).toInt()
            java.util.Arrays.fill(b, off, off + n, 0)
            remaining -= n
            return n
        }
    }

    /** Blocks the first read until released (concurrency choreography). */
    private class GatedStream(
        private val data: ByteArray,
        private val entered: CountDownLatch,
        private val release: CountDownLatch
    ) : InputStream() {
        private var pos = 0
        private var gated = true

        override fun read(): Int {
            val buf = ByteArray(1)
            val n = read(buf, 0, 1)
            return if (n < 0) -1 else buf[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (gated) {
                gated = false
                entered.countDown()
                release.await(10, TimeUnit.SECONDS)
            }
            if (pos >= data.size) return -1
            val n = minOf(len, data.size - pos)
            System.arraycopy(data, pos, b, off, n)
            pos += n
            return n
        }
    }

    private fun dirWithOldAvatar(): Pair<File, File> {
        val dir = File.createTempFile("avatar-atomic", "").let {
            it.delete()
            it.mkdirs()
            it
        }
        val target = File(dir, "companion_avatar.png")
        target.writeBytes(byteArrayOf(1, 2, 3, 4))
        return dir to target
    }

    private fun assertOnlyFiles(dir: File, vararg names: String) {
        val actual = dir.listFiles().orEmpty().map { it.name }.sorted()
        assertEquals(names.toList().sorted(), actual)
    }

    @Test
    fun invalidNonemptyFileKeepsOldBytes() {
        val (dir, target) = dirWithOldAvatar()
        val before = target.readBytes()
        assertFalse(writeAvatarFileAtomic(dir, target, { false }) { ByteArrayInputStream(byteArrayOf(42)) })
        assertTrue(before.contentEquals(target.readBytes()))
    }

    @Test
    fun sameExtensionFailurePreservesPreviousAvatar() {
        val (dir, target) = dirWithOldAvatar()
        val ok = writeAvatarFileAtomic(dir, target) {
            FailingStream(byteArrayOf(9, 9, 9))
        }
        assertFalse(ok)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), target.readBytes())
        assertOnlyFiles(dir, "companion_avatar.png")
    }

    @Test
    fun nullInputStreamPreservesPreviousAvatar() {
        val (dir, target) = dirWithOldAvatar()
        val ok = writeAvatarFileAtomic(dir, target) { null }
        assertFalse(ok)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), target.readBytes())
        assertOnlyFiles(dir, "companion_avatar.png")
    }

    @Test
    fun interruptedCopyPreservesPreviousAvatar() {
        val (dir, target) = dirWithOldAvatar()
        val ok = writeAvatarFileAtomic(dir, target) {
            FailingStream(ByteArray(64) { 7 })
        }
        assertFalse(ok)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), target.readBytes())
        assertOnlyFiles(dir, "companion_avatar.png")
    }

    @Test
    fun oversizedAvatarPreservesPreviousAvatar() {
        val (dir, target) = dirWithOldAvatar()
        val ok = writeAvatarFileAtomic(dir, target) {
            ZeroStream((8L shl 20) + 1)
        }
        assertFalse(ok)
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), target.readBytes())
        assertOnlyFiles(dir, "companion_avatar.png")
    }

    @Test
    fun successfulReplacementRemovesOldExtension() {
        val (dir, _) = dirWithOldAvatar()
        val gif = File(dir, "companion_avatar.gif")
        val ok = writeAvatarFileAtomic(dir, gif) {
            ByteArrayInputStream(byteArrayOf(5, 6, 7))
        }
        assertTrue(ok)
        assertArrayEquals(byteArrayOf(5, 6, 7), gif.readBytes())
        // The slot cleanup that follows a successful save drops the
        // superseded .png and keeps only the new .gif.
        clearAvatarFilesIn(dir, keep = gif.name, isAvatar = ::isCompanionAvatarFile)
        assertOnlyFiles(dir, "companion_avatar.gif")
    }

    @Test
    fun chatAvatarNeverDeletesCompanionAvatar() {
        val (dir, _) = dirWithOldAvatar()
        File(dir, "chat_avatar.png").writeBytes(byteArrayOf(8))
        clearAvatarFilesIn(dir, keep = "", isAvatar = ::isChatAvatarFile)
        assertOnlyFiles(dir, "companion_avatar.png")
    }

    @Test
    fun companionAvatarNeverDeletesChatAvatar() {
        val (dir, _) = dirWithOldAvatar()
        File(dir, "chat_avatar.png").writeBytes(byteArrayOf(8))
        clearAvatarFilesIn(dir, keep = "", isAvatar = ::isCompanionAvatarFile)
        assertOnlyFiles(dir, "chat_avatar.png")
    }

    @Test
    fun failedSaveLeavesNoTemporaryFiles() {
        val (dir, target) = dirWithOldAvatar()
        writeAvatarFileAtomic(dir, target) { FailingStream(byteArrayOf(1)) }
        writeAvatarFileAtomic(dir, target) { null }
        val leftovers = dir.listFiles().orEmpty().filter { it.name.contains(".tmp-") }
        assertTrue("temp residue: $leftovers", leftovers.isEmpty())
        assertOnlyFiles(dir, "companion_avatar.png")
    }

    @Test
    fun latestAvatarSelectionWins() {
        val (dir, target) = dirWithOldAvatar()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        var resultA = false
        var resultB = false
        val threadA = thread {
            resultA = writeAvatarFileAtomic(dir, target) {
                GatedStream("AAAA".toByteArray(), entered, release)
            }
        }
        assertTrue("first save must reach its stream", entered.await(10, TimeUnit.SECONDS))
        val threadB = thread {
            resultB = writeAvatarFileAtomic(dir, target) {
                ByteArrayInputStream("BBBB".toByteArray())
            }
        }
        release.countDown()
        threadA.join(10_000)
        threadB.join(10_000)
        assertFalse(threadA.isAlive)
        assertFalse(threadB.isAlive)
        assertTrue(resultA)
        assertTrue(resultB)
        assertEquals("BBBB", target.readText())
        assertOnlyFiles(dir, "companion_avatar.png")
    }

    @Test
    fun versionedSameExtensionPicksProduceDistinctNamesAndStayIsolated() {
        val firstHome = versionedCompanionAvatarFileName("image/png")
        val secondHome = versionedCompanionAvatarFileName("image/png")
        assertFalse("consecutive same-ext picks must differ so StateFlow/Coil reload", firstHome == secondHome)
        assertTrue(isCompanionAvatarFile(firstHome))
        assertTrue(isCompanionAvatarFile(secondHome))
        assertFalse(isChatAvatarFile(firstHome))

        val firstChat = versionedChatAvatarFileName("image/png")
        val secondChat = versionedChatAvatarFileName("image/png")
        assertFalse(firstChat == secondChat)
        assertTrue(isChatAvatarFile(firstChat))
        assertTrue(isChatAvatarFile(secondChat))
        assertFalse(isCompanionAvatarFile(firstChat))

        // Cleanup keeps only the newest versioned copy of its own slot.
        val (dir, _) = dirWithOldAvatar()
        File(dir, firstHome).writeBytes(byteArrayOf(1))
        File(dir, secondHome).writeBytes(byteArrayOf(2))
        File(dir, firstChat).writeBytes(byteArrayOf(3))
        clearAvatarFilesIn(dir, keep = secondHome, isAvatar = ::isCompanionAvatarFile)
        assertOnlyFiles(dir, secondHome, firstChat)
    }

    @Test
    fun avatarSavesRunInControllerScopeAndNotScreenScope() {
        val settings = File("src/main/java/com/example/agyandroid/compose/ui/SettingsScreen.kt").readText()
        assertFalse("SettingsScreen must delegate avatar saves to viewModelScope", settings.contains("avatarScope"))
        assertTrue(settings.contains("controller.pickAvatar("))
        assertTrue(settings.contains("controller.pickChatAvatar("))
        assertTrue(settings.contains("controller.clearAvatar()"))
        assertTrue(settings.contains("controller.clearChatAvatar()"))
    }
}
