package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.EMPTY_BODY_SHA256
import com.example.agyandroid.compose.data.HEADER_DEVICE_ID
import com.example.agyandroid.compose.data.HEADER_NONCE
import com.example.agyandroid.compose.data.HEADER_SIGNATURE
import com.example.agyandroid.compose.data.HEADER_TIMESTAMP
import com.example.agyandroid.compose.data.Signer
import com.example.agyandroid.compose.data.bodyDigestHex
import com.example.agyandroid.compose.data.canonicalString
import com.example.agyandroid.compose.data.decodeSecret
import com.example.agyandroid.compose.data.deviceKey
import com.example.agyandroid.compose.data.hmacSha256Hex
import com.example.agyandroid.compose.data.requestPathOf
import com.example.agyandroid.compose.data.signRequest
import com.example.agyandroid.compose.data.toHexLower
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// The canonical string is a contract with the bridge. The expected strings
// below were written out by hand from SIGNATURE.md, and the HMAC vectors
// were produced independently (openssl in the Go suite, Python hashlib /
// hmac here) — never by running the code under test.
class SignTest {

    @Test
    fun canonicalEmptyBody() {
        assertEquals(
            "POST\n/api/v1/pair\n1700000000\n0123456789abcdef0123456789abcdef\n$EMPTY_BODY_SHA256",
            canonicalString("POST", "/api/v1/pair", "1700000000", "0123456789abcdef0123456789abcdef", null)
        )
    }

    @Test
    fun canonicalQueryIsPartOfThePath() {
        assertEquals(
            "GET\n/api/v1/sessions?source=desktop\n1700000100\nffffffffffffffffffffffffffffffff\n$EMPTY_BODY_SHA256",
            canonicalString(
                "GET", "/api/v1/sessions?source=desktop", "1700000100",
                "ffffffffffffffffffffffffffffffff", ByteArray(0)
            )
        )
    }

    @Test
    fun canonicalMethodIsUpperCaseAndBodyHashes() {
        assertEquals(
            "POST\n/x\n1\nn\n44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a",
            canonicalString("post", "/x", "1", "n", "{}".encodeToByteArray())
        )
    }

    @Test
    fun emptyBodyDigestIsTheKnownConstant() {
        assertEquals(EMPTY_BODY_SHA256, bodyDigestHex(null))
        assertEquals(EMPTY_BODY_SHA256, bodyDigestHex(ByteArray(0)))
    }

    // openssl-produced vectors from the Go suite, key "k3y".
    @Test
    fun signMatchesGoVectors() {
        val canonical1 = "POST\n/api/v1/pair\n1700000000\n0123456789abcdef0123456789abcdef\n$EMPTY_BODY_SHA256"
        assertEquals(
            "d356425e853710e6ac6ec9a262d5405f669ff52361b96e965fdbaf7438233fe3",
            hmacSha256Hex("k3y".encodeToByteArray(), canonical1)
        )
        val canonical2 =
            "GET\n/api/v1/sessions?source=desktop\n1700000100\nffffffffffffffffffffffffffffffff\n$EMPTY_BODY_SHA256"
        assertEquals(
            "b59ef7cf491980b050d11f3315b3e877d6a81f028c835d3dd7890a1f0e834e91",
            hmacSha256Hex("k3y".encodeToByteArray(), canonical2)
        )
    }

    // Cross-lock with the Go derivation: deviceKey = UTF8(hex(SHA256(secret)))
    // for the fixed 256-bit secret (01 02 03 04) x8, base64url-unpadded.
    // Expected values computed independently in Python (hashlib + hmac).
    private val fixedSecretB64Url = "AQIDBAECAwQBAgMEAQIDBAECAwQBAgMEAQIDBAECAwQ"
    private val fixedDeviceKeyHex =
        "a4312851330b784c801c339c557b463d3d23e53783453916ba6716c8f57028f6"

    @Test
    fun deviceKeyDerivationMatchesGo() {
        val secretBytes = decodeSecret(fixedSecretB64Url)
        assertEquals(fixedDeviceKeyHex, deviceKey(secretBytes).decodeToString())
    }

    @Test
    fun signWithDerivedKeyMatchesIndependentVector() {
        val key = deviceKey(decodeSecret(fixedSecretB64Url))
        assertEquals(
            "37024c41e4a1f6ad736b29441b1eda8c31f4fff632c8dbd479648ef86fe2d99f",
            signRequest(
                key, "GET", "/api/v1/sessions?source=desktop", "1700000100",
                "ffffffffffffffffffffffffffffffff", null
            )
        )
        assertEquals(
            "363a36b0d21d7f155c66df25b3ed7f547d8392a84cd3ff746c5f51cfb011a632",
            signRequest(
                key, "POST", "/api/v1/prompt", "1700000000",
                "abababababababababababababababab", "{\"type\":\"prompt\"}".encodeToByteArray()
            )
        )
    }

    @Test
    fun decodeSecretAcceptsAllGoEncodings() {
        val raw = ByteArray(32) { i -> ((i % 4) + 1).toByte() }
        val urlDecoder = java.util.Base64.getUrlEncoder().withoutPadding()
        val urlPadded = java.util.Base64.getUrlEncoder()
        val std = java.util.Base64.getEncoder()
        assertArrayEquals(raw, decodeSecret(urlDecoder.encodeToString(raw)))
        assertArrayEquals(raw, decodeSecret(urlPadded.encodeToString(raw)))
        assertArrayEquals(raw, decodeSecret(std.encodeToString(raw)))
        // Not base64 at all: the string's own bytes, as Go does.
        assertArrayEquals("plain secret".encodeToByteArray(), decodeSecret("plain secret"))
    }

    @Test
    fun requestPathKeepsEscapedPathAndRawQuery() {
        assertEquals(
            "/api/v1/sessions/a%2Fb/config?source=cli&x=1",
            requestPathOf("/api/v1/sessions/a%2Fb/config", "source=cli&x=1")
        )
        assertEquals("/api/v1/ws", requestPathOf("/api/v1/ws", null))
        assertEquals("/api/v1/ws", requestPathOf("/api/v1/ws", ""))
    }

    @Test
    fun signerHeadersCarryDerivedSignature() {
        val signer = Signer()
        signer.setFromPair("dev-1", fixedSecretB64Url)
        assertTrue(signer.ready())
        val headers = signer.headers(
            "POST", "/api/v1/promp".replace("promp", "prompt"),
            "{\"type\":\"prompt\"}".encodeToByteArray(), nowSec = 1700000000L
        )
        assertEquals("dev-1", headers[HEADER_DEVICE_ID])
        assertEquals("1700000000", headers[HEADER_TIMESTAMP])
        val nonce = headers[HEADER_NONCE].orEmpty()
        assertEquals(32, nonce.length)
        assertTrue("nonce is lowercase hex", nonce.all { it in '0'..'9' || it in 'a'..'f' })
        // Recompute the signature from the header values themselves.
        val expected = signRequest(
            signer.key!!, "POST", "/api/v1/prompt", "1700000000", nonce,
            "{\"type\":\"prompt\"}".encodeToByteArray()
        )
        assertEquals(expected, headers[HEADER_SIGNATURE])
    }

    @Test
    fun storedKeyNormalizationUndoesDoubleEncoding() {
        val key = deviceKey(decodeSecret(fixedSecretB64Url))
        val keyText = key.decodeToString()
        // Correct storage shape: the 64-char key text itself.
        assertEquals(keyText, com.example.agyandroid.compose.data.normalizeStoredDeviceKey(key))
        // The early-build mistake: hex encoding of the key bytes (128 chars).
        val doubleEncoded = key.toHexLower().encodeToByteArray()
        assertEquals(128, doubleEncoded.size)
        assertEquals(keyText, com.example.agyandroid.compose.data.normalizeStoredDeviceKey(doubleEncoded))
    }

    @Test
    fun signerRefusesBeforePairing() {
        val signer = Signer()
        var threw = false
        try {
            signer.headers("GET", "/x", null)
        } catch (_: IllegalStateException) {
            threw = true
        }
        assertTrue(threw)
    }
}
