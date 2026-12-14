package com.example.agyandroid.compose.data

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// Device request signing, byte-identical to shared/protocol/sign.go and the
// phone-side agreement in the old app's SIGNATURE.md:
//
//   deviceKey  = UTF8(hex_lower(SHA256(decode(deviceSecret))))
//   canonical  = METHOD + "\n" + PATH_WITH_RAW_QUERY + "\n" + TIMESTAMP_SEC
//                + "\n" + NONCE_HEX32 + "\n" + HEX_LOWER(SHA256(body))
//   signature  = hex_lower(HMAC-SHA256(deviceKey, canonical))
//
// The path is the escaped request path plus the raw query, without scheme or
// host, so one signature serves all four routes. GET and the WebSocket
// handshake sign the empty body (SHA-256 of "" below). Only the health and
// pair endpoints go unsigned.
const val EMPTY_BODY_SHA256 =
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"

const val HEADER_DEVICE_ID = "X-Device-Id"
const val HEADER_TIMESTAMP = "X-Timestamp"
const val HEADER_NONCE = "X-Nonce"
const val HEADER_SIGNATURE = "X-Signature"

/** Lowercase hex of SHA-256 over [body] (empty byte array when null). */
fun bodyDigestHex(body: ByteArray?): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(body ?: ByteArray(0))
    return digest.toHexLower()
}

fun ByteArray.toHexLower(): String {
    val sb = StringBuilder(size * 2)
    for (b in this) {
        val v = b.toInt() and 0xFF
        sb.append(HEX_DIGITS[v ushr 4]).append(HEX_DIGITS[v and 0x0F])
    }
    return sb.toString()
}

private const val HEX_DIGITS = "0123456789abcdef"

/**
 * Decodes a device secret exactly like the Go phone client: base64url
 * without padding, then padded URL-safe, then standard base64, and finally
 * the string's own bytes for a secret that is not base64 at all.
 */
fun decodeSecret(s: String): ByteArray {
    val trimmed = s.trim()
    require(trimmed.isNotEmpty()) { "设备凭据为空" }
    // URL_SAFE_NO_PADDING -> URL_SAFE -> STD: pad to a multiple of four so
    // the JDK decoders accept the unpadded forms, then fall back to the
    // string's own bytes for a secret that is not base64 at all.
    val padded = trimmed + "=".repeat((4 - trimmed.length % 4) % 4)
    for (decoder in listOf(java.util.Base64.getUrlDecoder(), java.util.Base64.getDecoder())) {
        try {
            val decoded = decoder.decode(padded)
            if (decoded.isNotEmpty()) return decoded
        } catch (_: IllegalArgumentException) {
            // fall through to the next alphabet, then to raw bytes
        }
    }
    return trimmed.toByteArray(Charsets.UTF_8)
}

/**
 * The HMAC key both sides use: the 64 ASCII bytes of hex(SHA-256(secret)).
 * The host stores exactly this string, so verifying needs no secret.
 */
fun deviceKey(secretBytes: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(secretBytes).toHexLower()
        .toByteArray(Charsets.UTF_8)

/** The canonical string a request signs. */
fun canonicalString(method: String, pathWithQuery: String, timestampSec: String, nonce: String, body: ByteArray?): String =
    method.uppercase() + "\n" + pathWithQuery + "\n" + timestampSec + "\n" + nonce + "\n" + bodyDigestHex(body)

fun hmacSha256Hex(key: ByteArray, data: String): String {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(data.toByteArray(Charsets.UTF_8)).toHexLower()
}

fun signRequest(key: ByteArray, method: String, pathWithQuery: String, timestampSec: String, nonce: String, body: ByteArray?): String =
    hmacSha256Hex(key, canonicalString(method, pathWithQuery, timestampSec, nonce, body))

/** 16 random bytes as lowercase hex (32 chars), the per-request nonce. */
fun newNonce(random: SecureRandom = SecureRandom()): String {
    val bytes = ByteArray(16)
    random.nextBytes(bytes)
    return bytes.toHexLower()
}

/** The PATH part of the signature: escaped path plus raw query, no host. */
fun requestPathOf(encodedPath: String, encodedQuery: String?): String =
    if (encodedQuery.isNullOrEmpty()) encodedPath else "$encodedPath?$encodedQuery"

/**
 * Holds the paired device's signing material in memory. Only the derived
 * deviceKey is kept: the raw secret is decoded once at pairing time and
 * discarded, so nothing recoverable ever reaches disk.
 */
class Signer(
    var deviceId: String = "",
    keyBytes: ByteArray? = null
) {
    @Volatile
    var key: ByteArray? = keyBytes
        private set

    fun setKeyBytes(bytes: ByteArray?) {
        key = bytes
    }

    /** Stores credentials derived from a fresh pair response. */
    fun setFromPair(deviceId: String, deviceSecret: String) {
        this.deviceId = deviceId
        key = deviceKey(decodeSecret(deviceSecret))
    }

    fun ready(): Boolean = deviceId.isNotEmpty() && key?.isNotEmpty() == true

    fun clear() {
        deviceId = ""
        key = null
    }

    /** The four signature headers for one request. */
    fun headers(method: String, pathWithQuery: String, body: ByteArray?, nowSec: Long = System.currentTimeMillis() / 1000): Map<String, String> {
        val k = key
        if (!ready() || k == null) throw IllegalStateException("尚未配对")
        val timestamp = nowSec.toString()
        val nonce = newNonce()
        val signature = signRequest(k, method, pathWithQuery, timestamp, nonce, body)
        return mapOf(
            HEADER_DEVICE_ID to deviceId,
            HEADER_TIMESTAMP to timestamp,
            HEADER_NONCE to nonce,
            HEADER_SIGNATURE to signature
        )
    }
}
