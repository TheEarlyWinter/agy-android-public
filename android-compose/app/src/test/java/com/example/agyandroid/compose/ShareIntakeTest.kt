package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.SHARE_ACTION_SEND
import com.example.agyandroid.compose.data.SHARE_ACTION_SEND_MULTIPLE
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.ShareFile
import com.example.agyandroid.compose.data.ShareGate
import com.example.agyandroid.compose.data.ShareRequest
import com.example.agyandroid.compose.data.ShareSessionRef
import com.example.agyandroid.compose.data.ShareStream
import com.example.agyandroid.compose.data.ShareTargetKind
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.appendSharedText
import com.example.agyandroid.compose.data.composeSharedText
import com.example.agyandroid.compose.data.deleteShareFiles
import com.example.agyandroid.compose.data.extensionForMime
import com.example.agyandroid.compose.data.isAllowedShareStreamUri
import com.example.agyandroid.compose.data.isShareAction
import com.example.agyandroid.compose.data.isSupportedAttachmentName
import com.example.agyandroid.compose.data.resolveShareName
import com.example.agyandroid.compose.data.shareGate
import com.example.agyandroid.compose.data.sharePreview
import com.example.agyandroid.compose.data.shareSessionRefs
import com.example.agyandroid.compose.data.shareSignature
import com.example.agyandroid.compose.data.shareStreams
import com.example.agyandroid.compose.data.shareSummary
import com.example.agyandroid.compose.data.shareTargets
import com.example.agyandroid.compose.data.shouldConsumeShare
import com.example.agyandroid.compose.data.takeShareStreams
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// v1.5.0 system share intake: the pure chain from an ACTION_SEND intent to
// a draft plus an attachment queue. No row here sends anything — the whole
// point is that a share can only ever fill the composer.
class ShareIntakeTest {

    private fun stream(uri: String, name: String = "", mime: String = "") =
        ShareStream(uri = uri, name = name, mime = mime)

    private fun request(
        text: String = "",
        subject: String = "",
        streams: List<ShareStream> = emptyList(),
        action: String = SHARE_ACTION_SEND
    ) = ShareRequest(action = action, text = text, subject = subject, streams = streams)

    private fun session(
        cid: String,
        title: String = "",
        updatedMs: Long = 0L,
        archived: Boolean = false
    ) = ShareSessionRef(
        source = "desktop",
        cid = cid,
        title = title,
        subtitle = "",
        updatedMs = updatedMs,
        archived = archived
    )

    // -- 纯文本 ---------------------------------------------------------------

    @Test
    fun plainTextShareIsOneDraftAndNoFiles() {
        val req = request(text = "  明天十点开会  ")
        assertFalse(req.isEmpty())
        assertEquals("明天十点开会", composeSharedText(req.text, req.subject))
        assertTrue(shareStreams(req.streams).isEmpty())
        assertEquals("文字", shareSummary(req.text, 0))
        assertEquals(ShareGate.ShowTargets, shareGate(paired = true, request = req))
    }

    @Test
    fun anEmptyOrForeignActionIsIgnored() {
        assertFalse(isShareAction(null))
        assertFalse(isShareAction("android.intent.action.VIEW"))
        assertTrue(isShareAction(SHARE_ACTION_SEND))
        assertTrue(isShareAction(SHARE_ACTION_SEND_MULTIPLE))
        assertTrue(request().isEmpty())
        assertEquals(ShareGate.Ignore, shareGate(paired = true, request = request()))
        assertEquals(
            ShareGate.Ignore,
            shareGate(paired = true, request = request(text = "x", action = "android.intent.action.VIEW"))
        )
    }

    // -- URL + 标题 -----------------------------------------------------------

    @Test
    fun aBrowserSharePutsThePageTitleAboveTheLink() {
        val merged = composeSharedText("https://example.com/a?id=1", "示例页面")
        assertEquals("示例页面\nhttps://example.com/a?id=1", merged)
    }

    @Test
    fun aTitleAlreadyInsideTheBodyIsNotRepeated() {
        val merged = composeSharedText("示例页面 https://example.com", "示例页面")
        assertEquals("示例页面 https://example.com", merged)
        assertEquals("示例页面", composeSharedText("示例页面", "示例页面"))
        // Only the "body already opens with the title" shape is a repeat; a
        // title merely mentioned mid-sentence still gets its own line.
        assertEquals("示例页面\n见 示例页面 第二节", composeSharedText("见 示例页面 第二节", "示例页面"))
    }

    @Test
    fun aTitleAloneIsTheWholeBody() {
        assertEquals("示例页面", composeSharedText("", "示例页面"))
        assertEquals("只剩正文", composeSharedText("只剩正文", "  "))
        assertEquals("", composeSharedText("", ""))
    }

    // -- 单图 ---------------------------------------------------------------

    @Test
    fun oneImageGetsAsafeNameAndFitsTheCap() {
        val uri = "content://media/external/images/media/image%3A1042"
        val req = request(text = "", streams = listOf(stream(uri, mime = "image/jpeg")))
        val window = takeShareStreams(shareStreams(req.streams))
        assertEquals(1, window.kept.size)
        assertEquals(0, window.dropped)

        val name = resolveShareName("", uri, "image/jpeg")
        assertEquals("image1042.jpg", name)
        assertTrue(isSupportedAttachmentName(name))
        assertEquals("jpg", extensionForMime("image/jpeg"))
    }

    @Test
    fun onlyForeignContentStreamsMayBeOpened() {
        // F3 security gate: MainActivity is exported, so file:// (and our
        // own FileProvider) must never reach openInputStream via a share.
        val own = "io.github.theearlywinter.agyandroid.fileprovider"
        assertTrue(isAllowedShareStreamUri("content://media/external/images/media/1042", own))
        assertTrue(
            isAllowedShareStreamUri(
                "content://com.android.providers.media.documents/document/image%3A1042", own
            )
        )
        assertFalse(
            isAllowedShareStreamUri(
                "file:///data/data/io.github.theearlywinter.agyandroid/files/secret.json", own
            )
        )
        assertFalse(isAllowedShareStreamUri("content://$own/cache/camera/IMG_1.jpg", own))
        assertFalse(isAllowedShareStreamUri("content://IO.GITHUB.THEEARLYWINTER.AGYANDROID.FILEPROVIDER/x", own))
        // An empty authority names no provider at all: refuse instead of
        // treating "" != own as "foreign, therefore fine".
        assertFalse(isAllowedShareStreamUri("content:///sdcard/photo.jpg", own))
        assertFalse(isAllowedShareStreamUri("content://", own))
        // Android multi-user URIs prefix a userId@ before the authority:
        // our own FileProvider behind that prefix is still our own.
        assertFalse(isAllowedShareStreamUri("content://0@$own/cache/camera/IMG_1.jpg", own))
        assertFalse(
            isAllowedShareStreamUri(
                "content://10@IO.GITHUB.THEEARLYWINTER.AGYANDROID.FILEPROVIDER/x", own
            )
        )
        assertFalse(isAllowedShareStreamUri("content://0@/photo.jpg", own))
        // …but a foreign provider behind a user prefix stays share material.
        assertTrue(
            isAllowedShareStreamUri(
                "content://0@com.android.providers.media.documents/document/image%3A1042", own
            )
        )
        assertFalse(isAllowedShareStreamUri("https://example.com/photo.jpg", own))
        assertFalse(isAllowedShareStreamUri("", own))
        assertFalse(isAllowedShareStreamUri("relative/path.jpg", own))
    }

    @Test
    fun anExtensionlessNameBorrowsTheProvidersMimeType() {
        // A picker/share name without a suffix (or a wildcard mime from the
        // sender) resolves through the resolver's concrete type instead of
        // being refused as an unsupported "file".
        val name = resolveShareName("IMG_2026", "content://media/1042", "image/jpeg")
        assertEquals("IMG_2026.jpg", name)
        assertTrue(isSupportedAttachmentName(name))
    }

    @Test
    fun theProvidersOwnNameWins() {
        assertEquals("IMG_0001.JPG", resolveShareName("IMG_0001.JPG", "content://x/9", "image/jpeg"))
        assertEquals("截图.png", resolveShareName("截图.png", "content://x/9", "image/*"))
        // A name without an extension borrows one from the MIME type.
        assertEquals("photo.png", resolveShareName("photo", "content://x/9", "image/png"))
        // A hostile hint never escapes into a path.
        assertEquals("passwd.pdf", resolveShareName("../../etc/passwd", "content://x/9", "application/pdf"))
    }

    // -- 多图 ---------------------------------------------------------------

    @Test
    fun multipleImagesKeepTheirOrderAndCollapseRepeats() {
        val streams = (1..5).map { stream("content://media/$it", mime = "image/jpeg") } +
            stream("content://media/3", mime = "image/jpeg")
        val unique = shareStreams(streams)
        assertEquals(5, unique.size)
        assertEquals("content://media/1", unique.first().uri)
        assertEquals("content://media/5", unique.last().uri)
    }

    @Test
    fun blankUrisAreDroppedBeforeAnythingElse() {
        val streams = listOf(stream(""), stream("   "), stream("content://media/7"))
        val unique = shareStreams(streams)
        assertEquals(1, unique.size)
        assertEquals("content://media/7", unique.first().uri)
    }

    // -- 混合文档 -------------------------------------------------------------

    @Test
    fun mixedDocumentsKeepTheirTypes() {
        val cases = mapOf(
            ("报告" to "application/pdf") to "报告.pdf",
            ("notes" to "text/markdown") to "notes.md",
            ("data" to "application/json") to "data.json",
            ("Main.kt" to "text/plain") to "Main.kt",
            ("src" to "text/x-kotlin") to "src"
        )
        for ((input, expected) in cases) {
            assertEquals(expected, resolveShareName(input.first, "content://docs/1", input.second))
        }
        assertEquals("pdf", extensionForMime("application/pdf; charset=binary"))
        assertEquals("", extensionForMime("audio/mpeg"))
        // A type the bridge's allowlist has no room for is refused, not guessed.
        assertFalse(isSupportedAttachmentName(resolveShareName("song", "content://x/1", "audio/mpeg")))
        assertFalse(isSupportedAttachmentName(resolveShareName("run", "content://x/1", "application/x-msdownload")))
    }

    // -- 超量截断 -------------------------------------------------------------

    @Test
    fun overTheCapKeepsNineAndReportsTheRest() {
        val streams = (1..12).map { stream("content://media/$it", mime = "image/jpeg") }
        val window = takeShareStreams(shareStreams(streams))
        assertEquals(9, window.kept.size)
        assertEquals(3, window.dropped)
        assertEquals("content://media/1", window.kept.first().uri)
        assertEquals("content://media/9", window.kept.last().uri)
    }

    @Test
    fun underTheCapDropsNothing() {
        val window = takeShareStreams((1..3).map { stream("content://media/$it") })
        assertEquals(3, window.kept.size)
        assertEquals(0, window.dropped)
    }

    // -- 草稿非空拼接 ----------------------------------------------------------

    @Test
    fun theDraftIsExtendedNeverReplaced() {
        assertEquals("分享来的", appendSharedText("", "分享来的"))
        assertEquals("abc\ndef", appendSharedText("abc", "def"))
        assertEquals("abc\ndef", appendSharedText("abc\n", "def"))
        assertEquals("abc", appendSharedText("abc", "   "))
        assertEquals("abc\ndef", appendSharedText("abc", "  def  "))
        assertEquals("第一行\n第二行", appendSharedText("", " 第一行\n第二行 "))
    }

    // -- 防重复消费 -----------------------------------------------------------

    @Test
    fun aConsumedIntentIsNotConsumedTwice() {
        val req = request(text = "同一个分享", streams = listOf(stream("content://media/1")))
        assertTrue(shouldConsumeShare("", req))
        val handled = shareSignature(req)
        assertFalse(shouldConsumeShare(handled, req))

        // The activity clears the action after reading it; a rebuilt intent
        // then carries no share at all.
        assertFalse(shouldConsumeShare("", req.copy(action = "")))
        // Nothing in it, nothing to consume.
        assertFalse(shouldConsumeShare("", request()))
    }

    @Test
    fun theSignatureFollowsThePayload() {
        val first = request(text = "a")
        val second = request(text = "b")
        assertTrue(shareSignature(first) != shareSignature(second))
        assertEquals(shareSignature(first), shareSignature(request(text = "a")))
    }

    // -- 未配对分支 -----------------------------------------------------------

    @Test
    fun anUnpairedPhoneGoesToPairingInsteadOfStaging() {
        val req = request(text = "分享内容", streams = listOf(stream("content://media/1")))
        assertEquals(ShareGate.NeedsPairing, shareGate(paired = false, request = req))
        assertEquals(ShareGate.ShowTargets, shareGate(paired = true, request = req))
        // An unpaired phone still ignores a non-share.
        assertEquals(
            ShareGate.Ignore,
            shareGate(paired = false, request = request(action = "android.intent.action.VIEW"))
        )
    }

    // -- 目标选择 -------------------------------------------------------------

    @Test
    fun theOpenChatIsTheFirstRowAndRecentsFollow() {
        val sessions = listOf(
            session("aaa", "甲", updatedMs = 300),
            session("bbb", "乙", updatedMs = 200),
            session("ccc", "丙", updatedMs = 100)
        )
        val targets = shareTargets(sessions, current = session("aaa", "甲", updatedMs = 300))
        assertEquals(ShareTargetKind.CurrentChat, targets[0].kind)
        assertEquals("当前对话", targets[0].title)
        assertEquals("aaa", targets[0].cid)
        assertEquals(ShareTargetKind.NewChat, targets[1].kind)
        assertEquals(listOf("bbb", "ccc"), targets.drop(2).map { it.cid })
    }

    @Test
    fun theHomeChatIsOfferedExactlyOnce() {
        val sessions = listOf(
            session("home", "主对话", updatedMs = 100),
            session("work", "工作", updatedMs = 200)
        )
        val targets = shareTargets(sessions, home = session("home", "主对话"))
        assertEquals(ShareTargetKind.HomeChat, targets[0].kind)
        assertEquals("当前主对话", targets[0].title)
        assertEquals(listOf("work"), targets.drop(2).map { it.cid })

        // Already on the home chat: the same conversation never appears twice.
        val onHome = shareTargets(
            sessions,
            current = session("home", "主对话"),
            home = session("home", "主对话")
        )
        assertEquals(1, onHome.count { it.cid == "home" })
        assertEquals(ShareTargetKind.CurrentChat, onHome[0].kind)
    }

    @Test
    fun archivedRowsAreNotOffered() {
        val sessions = listOf(
            session("live", "在用", updatedMs = 100),
            session("gone", "归档了", updatedMs = 900, archived = true)
        )
        val targets = shareTargets(sessions)
        assertEquals(listOf("live"), targets.drop(1).map { it.cid })
        assertTrue(targets.none { it.cid == "gone" })
    }

    // The sheet's rows come from the store, not from a hand-built ref: the
    // archive flag has to travel summary -> ref -> filter. (An earlier build
    // hardcoded archived = false while mapping, so the pure filter below was
    // green while every archived session still showed up on a phone.)
    @Test
    fun theSheetReadsTheArchiveFlagOffTheSummary() {
        val sessions = mapOf(
            Source.Desktop to listOf(
                SessionSummary(cid = "live", source = "desktop", title = "在用", updatedMs = 100),
                SessionSummary(
                    cid = "gone", source = "desktop", title = "归档了",
                    updatedMs = 900, archived = true
                ),
                SessionSummary(cid = "cdonly", source = "desktop", cwd = "/w/project", updatedMs = 50)
            )
        )
        val refs = shareSessionRefs(sessions)
        assertEquals(listOf("live", "gone", "cdonly"), refs.map { it.cid })
        assertEquals(listOf(false, true, false), refs.map { it.archived })
        assertEquals("desktop", refs.first().source)
        assertEquals("/w/project", refs.last().subtitle)
        assertEquals("project", refs.last().title)

        // And the flag survives into the sheet: archived rows are not offered.
        val targets = shareTargets(refs)
        assertEquals(listOf("live", "cdonly"), targets.drop(1).map { it.cid })
        assertTrue(targets.none { it.cid == "gone" })
    }

    @Test
    fun theSheetShowsTheCustomAliasNotTheHostTitle() {
        // F5 in the share sheet: shareSessionRefs must read the display
        // title (alias first), or a renamed conversation shows its host name.
        val sessions = mapOf(
            Source.Desktop to listOf(
                SessionSummary(
                    cid = "renamed", source = "desktop",
                    title = "宿主机标题", customTitle = "装修别名", updatedMs = 100
                )
            )
        )
        val refs = shareSessionRefs(sessions)
        assertEquals("装修别名", refs.single().title)
        val targets = shareTargets(refs)
        assertEquals("装修别名", targets.drop(1).single().title)
    }

    @Test
    fun recentsFollowTheClockAndStopAtTheLimit() {
        val sessions = (1..12).map { session("c$it", "会话$it", updatedMs = it.toLong()) }
        val targets = shareTargets(sessions, recentLimit = 4)
        assertEquals(listOf("c12", "c11", "c10", "c9"), targets.drop(1).map { it.cid })
    }

    // -- 取消即清理 -----------------------------------------------------------

    @Test
    fun cancellingDeletesTheCacheCopies() {
        val a = File.createTempFile("share_a", ".jpg")
        val b = File.createTempFile("share_b", ".pdf")
        assertTrue(a.exists() && b.exists())
        deleteShareFiles(
            listOf(
                ShareFile(name = "a.jpg", path = a.absolutePath),
                ShareFile(name = "b.pdf", path = b.absolutePath),
                ShareFile(name = "missing", path = "")
            )
        )
        assertFalse(a.exists())
        assertFalse(b.exists())
    }

    // -- 预览文案 -------------------------------------------------------------

    @Test
    fun theSheetPreviewStaysToOneShortLine() {
        assertEquals("文字 + 2 个附件", shareSummary("hi", 2))
        assertEquals("2 个附件", shareSummary("", 2))
        assertEquals("", shareSummary("", 0))
        assertEquals("a b", sharePreview(" a\n b "))
        val long = "字".repeat(200)
        val short = sharePreview(long, max = 10)
        assertTrue(short.endsWith("\u2026"))
        assertEquals(11, short.length)
    }
}
