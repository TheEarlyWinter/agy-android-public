package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.PinnedClients
import com.example.agyandroid.compose.data.PinnedTrustManager
import com.example.agyandroid.compose.data.Route
import com.example.agyandroid.compose.data.RouteKind
import com.example.agyandroid.compose.data.canonicalFingerprint
import com.example.agyandroid.compose.data.leafSha256
import com.example.agyandroid.compose.data.normalizeFingerprint
import com.example.agyandroid.compose.data.parseFingerprint
import com.example.agyandroid.compose.data.tlsStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import javax.net.ssl.SSLPeerUnverifiedException

// The public line is trusted by fingerprint alone: the leaf must hash to
// exactly the pinned value, inside its validity window, with no skip
// switch anywhere. These tests pin that behaviour against real generated
// certificates (src/test/resources/certs).
class TlsPinningTest {

    private fun loadCert(name: String): X509Certificate {
        val stream = javaClass.classLoader?.getResourceAsStream("certs/$name")
            ?: throw IllegalStateException("missing test cert $name")
        return stream.use {
            CertificateFactory.getInstance("X.509").generateCertificate(it) as X509Certificate
        }
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    @Test
    fun parseFingerprintAcceptsPrefixedAndBareForms() {
        val hex = "ab".repeat(32)
        assertEquals(32, parseFingerprint("sha256:$hex").size)
        assertEquals(32, parseFingerprint(hex).size)
        assertEquals(32, parseFingerprint(hex.uppercase()).size)
        assertEquals("sha256:$hex", canonicalFingerprint("sha256:$hex"))
        assertEquals("sha256:$hex", canonicalFingerprint(hex))
        assertEquals("", canonicalFingerprint(""))
        assertEquals("", canonicalFingerprint("   "))
    }

    @Test
    fun parseFingerprintNormalizesPastedColons() {
        val hex = "ab".repeat(32)
        val colonized = hex.chunked(2).joinToString(":")
        assertEquals(hex, normalizeFingerprint("sha256:$colonized"))
        assertEquals("sha256:$hex", canonicalFingerprint(colonized))
    }

    @Test
    fun parseFingerprintRejectsBadInputWithChineseErrors() {
        for ((input, fragment) in listOf(
            "" to "空的",
            "abcd" to "64 位",
            "zz".repeat(32) to "十六进制"
        )) {
            try {
                parseFingerprint(input)
                fail("expected rejection for '$input'")
            } catch (e: IllegalArgumentException) {
                assertTrue(
                    "message '${e.message}' should mention $fragment",
                    (e.message ?: "").contains(fragment)
                )
            }
        }
    }

    @Test
    fun matchingLeafIsAccepted() {
        val leaf = loadCert("test-leaf.der")
        val fingerprint = "sha256:" + sha256Hex(leaf.encoded)
        val manager = PinnedTrustManager(parseFingerprint(fingerprint), fingerprint)
        manager.checkLeaf(leaf)
        manager.checkServerTrusted(arrayOf(leaf), "RSA")
    }

    @Test
    fun wrongLeafIsHardRejectedWithChineseError() {
        val leaf = loadCert("test-leaf.der")
        val other = loadCert("test-leaf-other.der")
        val otherFingerprint = "sha256:" + sha256Hex(other.encoded)
        val manager = PinnedTrustManager(parseFingerprint(otherFingerprint), otherFingerprint)
        try {
            manager.checkLeaf(leaf)
            fail("a mismatched leaf must never pass")
        } catch (e: SSLPeerUnverifiedException) {
            val message = e.message ?: ""
            assertTrue(message.contains("TLS 指纹不匹配"))
            assertTrue(message.contains("对端证书是 sha256:" + sha256Hex(leaf.encoded)))
            assertTrue(message.contains("线路配置的是 $otherFingerprint"))
        }
    }

    @Test
    fun expiredLeafIsRejectedEvenWhenTheFingerprintMatches() {
        val expired = loadCert("test-expired.der")
        val fingerprint = "sha256:" + sha256Hex(expired.encoded)
        val manager = PinnedTrustManager(parseFingerprint(fingerprint), fingerprint)
        try {
            manager.checkLeaf(expired)
            fail("an expired leaf must never pass")
        } catch (e: CertificateException) {
            assertTrue((e.message ?: "").contains("已经过期或还没生效"))
        }
    }

    @Test
    fun leafSha256IsOverTheDerEncoding() {
        val leaf = loadCert("test-leaf.der")
        assertEquals(sha256Hex(leaf.encoded), leafSha256(leaf).joinToString("") { "%02x".format(it) })
    }

    @Test
    fun clientFactoryFailsClosedOnBadFingerprint() {
        try {
            PinnedClients.clientFor("sha256:not-hex")
            fail("a broken pin must refuse before any connection")
        } catch (e: IllegalArgumentException) {
            assertTrue((e.message ?: "").contains("十六进制") || (e.message ?: "").contains("64 位"))
        }
    }

    @Test
    fun tlsStatusSpeaksForTheSettingsRow() {
        val leaf = loadCert("test-leaf.der")
        val good = Route(
            RouteKind.Public,
            baseUrl = "https://127.0.0.1:35250",
            tlsFingerprint = "sha256:" + sha256Hex(leaf.encoded)
        )
        assertEquals("已锁定证书指纹", tlsStatus(good))
        val bad = good.copy(tlsFingerprint = "sha256:nope")
        assertEquals("指纹格式错误", tlsStatus(bad))
        val plain = good.copy(tlsFingerprint = "")
        assertEquals("", tlsStatus(plain))
    }
}
