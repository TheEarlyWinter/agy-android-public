package com.example.agyandroid.compose.data

import java.net.URI
import java.net.URLDecoder

// Everything a pairing text can carry: the six digits the bridge prints,
// and — from `agy-bridge pair -qr` — the address to reach the host at and
// the certificate fingerprint that address must present. A link whose
// fingerprint or address does not parse is refused rather than parked: a
// typo in the pin would otherwise surface later as "connection refused"
// with nothing pointing at the cause.
data class PairTarget(
    val code: String = "",
    val url: String = "",
    val fingerprint: String = "" // canonical sha256:<hex>, "" when the link had none
)

val ErrPairText = IllegalArgumentException(
    "配对码是 6 位数字，或粘贴 agy-bridge 打印的配对链接（agy://pair?…）"
)

private fun isPairCode(s: String): Boolean =
    s.length == 6 && s.all { it in '0'..'9' }

private fun queryParams(rawQuery: String?): Map<String, String> {
    if (rawQuery.isNullOrEmpty()) return emptyMap()
    val out = mutableMapOf<String, String>()
    for (part in rawQuery.split("&")) {
        if (part.isEmpty()) continue
        val eq = part.indexOf('=')
        val key = if (eq >= 0) part.substring(0, eq) else part
        val value = if (eq >= 0) part.substring(eq + 1) else ""
        out[URLDecoder.decode(key, "UTF-8")] = URLDecoder.decode(value, "UTF-8")
    }
    return out
}

/**
 * Reads what the user typed, pasted or scanned:
 *
 *   123456
 *   agy://pair?url=https%3A%2F%2F1.2.3.4%3A30443&code=123456&fp=sha256:<hex>
 *   agy-bridge://pair?code=123456&host=192.168.1.2      (first release)
 */
fun parsePairText(text: String): PairTarget {
    val s = text.trim()
    if (s.isEmpty()) throw ErrPairText
    val uri = runCatching { URI(s) }.getOrNull()
    if (uri != null && !uri.scheme.isNullOrEmpty() &&
        (!uri.host.isNullOrEmpty() || !uri.rawSchemeSpecificPart.isNullOrEmpty())
    ) {
        val query = queryParams(uri.rawQuery)
        var code = query["code"] ?: query["c"] ?: ""
        if (!isPairCode(code)) throw ErrPairText
        var url = ""
        val rawUrl = query["url"]?.takeIf { it.isNotEmpty() } ?: query["host"] ?: ""
        if (rawUrl.isNotEmpty()) {
            val route = Route(RouteKind.Public, baseUrl = rawUrl).normalize()
            if (!route.isValid()) {
                throw IllegalArgumentException("配对链接里的地址不对：\"$rawUrl\"")
            }
            url = route.baseUrl
        }
        var fingerprint = ""
        val rawFp = query["fp"] ?: ""
        if (rawFp.isNotEmpty()) {
            fingerprint = try {
                canonicalFingerprint(rawFp)
            } catch (e: IllegalArgumentException) {
                throw IllegalArgumentException("配对链接里的 TLS 指纹不对：${e.message}")
            }
            if (fingerprint.isEmpty()) {
                throw IllegalArgumentException("配对链接里的 TLS 指纹不对")
            }
        }
        return PairTarget(code = code, url = url, fingerprint = fingerprint)
    }
    if (isPairCode(s)) return PairTarget(code = s)
    throw ErrPairText
}

/**
 * Pulls the six digits out of a scanned text: a pairing link, a bare code,
 * or — for text scanned off a screen by hand — the first run of digits.
 */
fun pairCodeFromQr(text: String): String {
    runCatching { parsePairText(text) }.getOrNull()?.let { return it.code }
    val digits = StringBuilder()
    for (ch in text.trim()) {
        if (ch in '0'..'9') {
            digits.append(ch)
        } else if (digits.isNotEmpty()) {
            break
        }
    }
    return digits.toString()
}
