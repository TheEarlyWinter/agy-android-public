package com.example.agyandroid.compose

import com.example.agyandroid.compose.ui.SANDBOX_HOST
import com.example.agyandroid.compose.ui.guessSandboxMime
import com.example.agyandroid.compose.ui.isAllowedMainFrameNavigation
import com.example.agyandroid.compose.ui.resolveSandboxRelativePath
import com.example.agyandroid.compose.ui.sandboxBaseUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The boundary of the HTML artifact sandbox: which URLs are addressed to
 * the virtual origin, which of those may be served, and which navigations
 * a document is allowed to make. Every rejection here is a load the app
 * refuses, so the rules are asserted one by one rather than by sample.
 */
class HtmlSandboxTest {

    private val site = "https://$SANDBOX_HOST/out/site/"

    // -----------------------------------------------------------------------
    // base URL construction
    // -----------------------------------------------------------------------

    @Test
    fun baseUrlForDocumentAtSessionRoot() {
        assertEquals("https://$SANDBOX_HOST/", sandboxBaseUrl("report.html"))
    }

    @Test
    fun baseUrlForEmptyPath() {
        assertEquals("https://$SANDBOX_HOST/", sandboxBaseUrl(""))
        assertEquals("https://$SANDBOX_HOST/", sandboxBaseUrl("/"))
    }

    @Test
    fun baseUrlForSubdirectory() {
        assertEquals("https://$SANDBOX_HOST/out/", sandboxBaseUrl("out/index.html"))
        assertEquals(
            "https://$SANDBOX_HOST/out/site/deep/",
            sandboxBaseUrl("out/site/deep/page.html")
        )
    }

    @Test
    fun baseUrlEncodesDirectorySegments() {
        assertEquals(
            "https://$SANDBOX_HOST/out/my%20site/",
            sandboxBaseUrl("out/my site/index.html")
        )
        // Non-ASCII directory names become UTF-8 percent escapes.
        assertEquals(
            "https://$SANDBOX_HOST/%E6%8A%A5%E5%91%8A/",
            sandboxBaseUrl("报告/index.html")
        )
    }

    @Test
    fun baseUrlDropsBareDotDirectory() {
        assertEquals("https://$SANDBOX_HOST/out/", sandboxBaseUrl("./out/./x.html"))
    }

    // -----------------------------------------------------------------------
    // relative resolution inside the sandbox
    // -----------------------------------------------------------------------

    @Test
    fun resolvesSiblingReference() {
        assertEquals("out/site/style.css", resolveSandboxRelativePath("${site}style.css"))
    }

    @Test
    fun resolvesSubdirectoryReference() {
        assertEquals(
            "out/site/assets/fig.png",
            resolveSandboxRelativePath("${site}assets/fig.png")
        )
    }

    @Test
    fun resolvesParentDirectoryReference() {
        assertEquals(
            "out/shared/base.css",
            resolveSandboxRelativePath("${site}../shared/base.css")
        )
    }

    @Test
    fun resolvesRootLevelReference() {
        assertEquals("root.css", resolveSandboxRelativePath("https://$SANDBOX_HOST/root.css"))
    }

    @Test
    fun resolvesDotSegmentInsidePath() {
        assertEquals(
            "out/site/style.css",
            resolveSandboxRelativePath("${site}./style.css")
        )
    }

    @Test
    fun resolvesPercentEncodedPath() {
        assertEquals(
            "out/my site/x.css",
            resolveSandboxRelativePath("https://$SANDBOX_HOST/out/my%20site/x.css")
        )
    }

    @Test
    fun keepsPlusAsLiteral() {
        assertEquals(
            "out/a+b.css",
            resolveSandboxRelativePath("https://$SANDBOX_HOST/out/a+b.css")
        )
    }

    @Test
    fun ignoresQueryAndFragment() {
        assertEquals("out/site/x.css", resolveSandboxRelativePath("${site}x.css?v=2"))
        assertEquals("out/site/x.css", resolveSandboxRelativePath("${site}x.css#frag"))
    }

    @Test
    fun acceptsHostCaseInsensitively() {
        assertEquals(
            "out/site/x.css",
            resolveSandboxRelativePath("https://AGY-ARTIFACT.invalid/out/site/x.css")
        )
    }

    @Test
    fun acceptsExplicitDefaultPort() {
        assertEquals(
            "out/x.css",
            resolveSandboxRelativePath("https://$SANDBOX_HOST:443/out/x.css")
        )
    }

    // -----------------------------------------------------------------------
    // rejections: origin, scheme, escapes, hidden paths
    // -----------------------------------------------------------------------

    @Test
    fun rejectsForeignHost() {
        assertNull(resolveSandboxRelativePath("https://evil.invalid/out/x.css"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST.evil.invalid/x.css"))
    }

    @Test
    fun rejectsUserInfoTrick() {
        assertNull(resolveSandboxRelativePath("https://evil.invalid@$SANDBOX_HOST/out/x.css"))
    }

    @Test
    fun rejectsNonHttpsScheme() {
        assertNull(resolveSandboxRelativePath("http://$SANDBOX_HOST/out/x.css"))
        assertNull(resolveSandboxRelativePath("file://$SANDBOX_HOST/out/x.css"))
        assertNull(resolveSandboxRelativePath("content://$SANDBOX_HOST/out/x.css"))
        assertNull(resolveSandboxRelativePath("javascript:alert(1)"))
    }

    @Test
    fun rejectsForeignPort() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST:8443/out/x.css"))
    }

    @Test
    fun rejectsBareRootRequest() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST"))
    }

    @Test
    fun rejectsDotDotEscapeAtRoot() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/../etc/passwd"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/../../x"))
    }

    @Test
    fun rejectsDotDotEscapeFromSubdirectory() {
        // Three levels up from a two-level directory passes the root.
        assertNull(resolveSandboxRelativePath("${site}../../../etc/passwd"))
        // Exactly reaching the root is inside the session, not an escape,
        // so it resolves; what it cannot do is name no file at all.
        assertEquals("x", resolveSandboxRelativePath("${site}../../x"))
        assertEquals("etc/passwd", resolveSandboxRelativePath("${site}../../etc/passwd"))
        assertNull(resolveSandboxRelativePath("${site}../../"))
    }

    @Test
    fun rejectsEncodedDotDotEscape() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/%2e%2e/etc/passwd"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/%2E%2E/etc/passwd"))
        // Decoding happens before normalisation, so the escape cannot hide
        // behind a percent sign: four levels up from three passes the root.
        assertNull(
            resolveSandboxRelativePath(
                "https://$SANDBOX_HOST/a/b/c/%2e%2e%2f%2e%2e%2f%2e%2e%2f%2e%2e/x.txt"
            )
        )
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/%2e%2e%2f%2e%2e/x.txt"))
        // Two levels up from a two-level directory stays at the session root.
        assertEquals("etc/passwd", resolveSandboxRelativePath("${site}%2e%2e%2f%2e%2e%2fetc/passwd"))
        assertEquals("secret.txt", resolveSandboxRelativePath("https://$SANDBOX_HOST/out/%2e%2e/secret.txt"))
    }

    @Test
    fun rejectsHiddenSystemDirectory() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/.system_generated/log.txt"))
        assertNull(resolveSandboxRelativePath("${site}.system_generated/log.txt"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out/%2Esystem_generated/log.txt"))
    }

    @Test
    fun rejectsAnyHiddenSegment() {
        assertNull(resolveSandboxRelativePath("${site}.env"))
        assertNull(resolveSandboxRelativePath("${site}.git/config"))
        assertNull(resolveSandboxRelativePath("${site}.../x.css"))
    }

    @Test
    fun rejectsBackslash() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out\\windows\\x.css"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out%5Cwindows%5Cx.css"))
    }

    @Test
    fun rejectsDriveLetterStyle() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out/C:/Windows/win.ini"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out/C%3A/win.ini"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/C:foo"))
    }

    @Test
    fun rejectsNulByte() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out/x\u0000.css"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out/x%00.css"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out%00x/y.css"))
    }

    @Test
    fun rejectsMalformedPercentEscape() {
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out/%zz.css"))
        assertNull(resolveSandboxRelativePath("https://$SANDBOX_HOST/out/%2.css"))
    }

    @Test
    fun rejectsRelativeAddress() {
        assertNull(resolveSandboxRelativePath("out/x.css"))
        assertNull(resolveSandboxRelativePath(""))
    }

    // -----------------------------------------------------------------------
    // main-frame navigation whitelist
    // -----------------------------------------------------------------------

    @Test
    fun allowsNullAndEmptyAreRefused() {
        assertFalse(isAllowedMainFrameNavigation(null, site))
        assertFalse(isAllowedMainFrameNavigation("", site))
        assertFalse(isAllowedMainFrameNavigation("   ", site))
    }

    @Test
    fun allowsInDocumentFragment() {
        assertTrue(isAllowedMainFrameNavigation("#foo", site))
        assertTrue(isAllowedMainFrameNavigation("#", site))
    }

    @Test
    fun allowsInlineSchemes() {
        assertTrue(isAllowedMainFrameNavigation("about:blank", site))
        assertTrue(isAllowedMainFrameNavigation("data:text/html,hi", site))
        assertTrue(isAllowedMainFrameNavigation("blob:https://$SANDBOX_HOST/abc", site))
    }

    @Test
    fun allowsPlainRelativeReference() {
        assertTrue(isAllowedMainFrameNavigation("page2.html", site))
        assertTrue(isAllowedMainFrameNavigation("./page2.html", site))
        assertTrue(isAllowedMainFrameNavigation("sub/page2.html", site))
    }

    @Test
    fun refusesProtocolRelativeReference() {
        assertFalse(isAllowedMainFrameNavigation("//evil.example/x", site))
    }

    @Test
    fun allowsSameHostWithinBasePath() {
        assertTrue(isAllowedMainFrameNavigation("${site}page2.html", site))
        assertTrue(isAllowedMainFrameNavigation("https://$SANDBOX_HOST/out/site/sub/x", site))
    }

    @Test
    fun refusesSameHostOutsideBasePath() {
        assertFalse(isAllowedMainFrameNavigation("https://$SANDBOX_HOST/other/x", site))
        assertFalse(isAllowedMainFrameNavigation("https://$SANDBOX_HOST/", site))
    }

    @Test
    fun refusesForeignOrigin() {
        assertFalse(isAllowedMainFrameNavigation("https://evil.example/x", site))
        assertFalse(isAllowedMainFrameNavigation("http://evil.example/x", site))
    }

    @Test
    fun refusesLocalSchemes() {
        assertFalse(isAllowedMainFrameNavigation("file:///etc/passwd", site))
        assertFalse(isAllowedMainFrameNavigation("content://media/external/images/1", site))
        assertFalse(isAllowedMainFrameNavigation("intent://x#Intent;scheme=https;end", site))
        assertFalse(isAllowedMainFrameNavigation("javascript:alert(1)", site))
        assertFalse(isAllowedMainFrameNavigation("C:/Windows/win.ini", site))
    }

    @Test
    fun refusesEverythingWithoutABase() {
        assertFalse(isAllowedMainFrameNavigation("https://evil.example/x", ""))
        assertFalse(isAllowedMainFrameNavigation("https://$SANDBOX_HOST/x", ""))
        // The inline schemes never needed a base and still do not.
        assertTrue(isAllowedMainFrameNavigation("about:blank", ""))
    }

    // -----------------------------------------------------------------------
    // MIME mapping
    // -----------------------------------------------------------------------

    @Test
    fun mimeMappingIsExact() {
        val expected = listOf(
            "index.html" to ("text/html" to "UTF-8"),
            "index.htm" to ("text/html" to "UTF-8"),
            "style.css" to ("text/css" to "UTF-8"),
            "app.js" to ("application/javascript" to "UTF-8"),
            "module.mjs" to ("application/javascript" to "UTF-8"),
            "data.json" to ("application/json" to "UTF-8"),
            "logo.svg" to ("image/svg+xml" to "UTF-8"),
            "notes.txt" to ("text/plain" to "UTF-8"),
            "pic.png" to ("image/png" to null),
            "pic.jpg" to ("image/jpeg" to null),
            "pic.jpeg" to ("image/jpeg" to null),
            "pic.webp" to ("image/webp" to null),
            "pic.gif" to ("image/gif" to null),
            "font.woff" to ("font/woff" to null),
            "font.woff2" to ("font/woff2" to null),
            "font.ttf" to ("font/ttf" to null)
        )
        for ((path, mime) in expected) {
            assertEquals("mime for $path", mime, guessSandboxMime(path))
        }
    }

    @Test
    fun mimeMappingIsCaseInsensitiveAndPathAware() {
        assertEquals("text/css" to "UTF-8", guessSandboxMime("out/site/STYLE.CSS"))
        assertEquals("image/png" to null, guessSandboxMime("out/assets.2024/fig.PNG"))
    }

    @Test
    fun unknownTypeFallsBackToBinary() {
        assertEquals("application/octet-stream" to null, guessSandboxMime("archive.zip"))
        assertEquals("application/octet-stream" to null, guessSandboxMime("vector.eps"))
        assertEquals("application/octet-stream" to null, guessSandboxMime("no-extension"))
        assertEquals("application/octet-stream" to null, guessSandboxMime(""))
    }
}
