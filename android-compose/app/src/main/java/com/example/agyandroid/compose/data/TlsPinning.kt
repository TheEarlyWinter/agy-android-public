package com.example.agyandroid.compose.data

import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.X509TrustManager
import okhttp3.OkHttpClient

// TLS leaf-certificate SHA-256 pinning, mirroring the Go client's
// VerifyConnection check: the leaf's SHA-256 must equal the pinned value
// (constant-time compare) and the leaf must be inside its validity window.
// There is no skip switch anywhere: a route whose fingerprint does not
// parse is refused before any connection is made, and a mismatch throws a
// Chinese error the settings screen can show verbatim. One factory serves
// the API client, the WebSocket handshake and the Coil image loader.
const val FINGERPRINT_PREFIX = "sha256:"

/** Normalizes a pasted fingerprint to bare lowercase hex ("" when empty). */
fun normalizeFingerprint(s: String): String {
    var v = s.trim().lowercase()
    if (v.startsWith(FINGERPRINT_PREFIX)) v = v.removePrefix(FINGERPRINT_PREFIX)
    return v.replace(":", "").replace(" ", "").replace("-", "").replace("\t", "")
}

/** Parses "sha256:<64 hex>" or bare 64 hex into 32 bytes, or throws. */
fun parseFingerprint(s: String): ByteArray {
    val v = normalizeFingerprint(s)
    require(v.isNotEmpty()) { "TLS 指纹是空的" }
    require(v.length == 64) { "TLS 指纹要是 64 位十六进制（sha256:<hex>），现在是 ${v.length} 位" }
    val out = ByteArray(32)
    for (i in 0 until 32) {
        val hi = Character.digit(v[i * 2], 16)
        val lo = Character.digit(v[i * 2 + 1], 16)
        require(hi >= 0 && lo >= 0) { "TLS 指纹不是十六进制" }
        out[i] = ((hi shl 4) or lo).toByte()
    }
    return out
}

/** Canonical "sha256:<hex>" form, "" for an empty fingerprint. */
fun canonicalFingerprint(s: String): String {
    if (s.isBlank()) return ""
    return FINGERPRINT_PREFIX + parseFingerprint(s).toHexLower()
}

/** SHA-256 over a certificate's DER encoding (the pinned identity). */
fun leafSha256(cert: X509Certificate): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(cert.encoded)

/** The pinned leaf check: fingerprint equality, then validity window. */
class PinnedTrustManager(
    private val want: ByteArray,
    private val wantText: String
) : X509TrustManager {

    override fun checkClientTrusted(chain: Array<out X509Certificate>, authType: String) {
        throw CertificateException("客户端证书不受信任")
    }

    override fun checkServerTrusted(chain: Array<out X509Certificate>, authType: String) {
        checkLeaf(chain.firstOrNull())
    }

    fun checkLeaf(leaf: X509Certificate?) {
        if (leaf == null) throw CertificateException("TLS 指纹不匹配：对端没有下发证书，线路配置的是 $wantText")
        val got = leafSha256(leaf)
        if (!MessageDigest.isEqual(got, want)) {
            val gotText = FINGERPRINT_PREFIX + got.toHexLower()
            throw SSLPeerUnverifiedException(
                "TLS 指纹不匹配：对端证书是 $gotText，线路配置的是 $wantText。" +
                    "证书换过（重装小鸡 / 重新签过）就更新线路里的指纹；否则说明有人在中间人"
            )
        }
        val now = System.currentTimeMillis()
        if (now < leaf.notBefore.time || now > leaf.notAfter.time) {
            throw CertificateException(
                "TLS 指纹对得上，但这张证书已经过期或还没生效" +
                    "（有效期 ${leaf.notBefore} ~ ${leaf.notAfter}），去小鸡上重签一张"
            )
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

/** What the connection screens say about a route's TLS line. */
fun tlsStatus(route: Route): String {
    if (route.tlsFingerprint.isBlank()) return ""
    return try {
        parseFingerprint(route.tlsFingerprint)
        "已锁定证书指纹"
    } catch (_: IllegalArgumentException) {
        "指纹格式错误"
    }
}

/**
 * Builds OkHttp clients: a pinned base client per distinct fingerprint
 * (the leaf check above plus a hostname verifier that trusts the pin,
 * since the certificate is issued to a bare IP) and a system-default base
 * otherwise. Bases are cached and share one ConnectionPool per policy;
 * every call derives its client with `newBuilder()` and applies that
 * call's `configure` (the signing interceptor), so a cache hit can never
 * silently discard a caller's configuration. Callers that hold a client
 * long-term should cache the derived instance themselves (BridgeApi does,
 * keyed by fingerprint) to avoid minting dispatchers per request.
 */
object PinnedClients {
    private val baseCache = mutableMapOf<String, OkHttpClient>()
    private val lock = Any()

    fun clientFor(
        fingerprint: String,
        configure: (OkHttpClient.Builder) -> OkHttpClient.Builder = { it }
    ): OkHttpClient {
        val trimmed = fingerprint.trim()
        val canon = if (trimmed.isEmpty()) {
            ""
        } else {
            canonicalFingerprint(trimmed) // throws on a bad pin: fail closed
        }
        return configure(baseClientFor(canon).newBuilder()).build()
    }

    private fun baseClientFor(canon: String): OkHttpClient {
        synchronized(lock) {
            baseCache[canon]?.let { return it }
            val builder = baseBuilder()
            if (canon.isNotEmpty()) {
                val want = parseFingerprint(canon)
                val trustManager = PinnedTrustManager(want, canon)
                builder
                    .sslSocketFactory(
                        // Same socket factory family as the platform default; only
                        // the trust manager differs, which is the whole check.
                        javax.net.ssl.SSLContext.getInstance("TLS").apply {
                            init(null, arrayOf(trustManager), java.security.SecureRandom())
                        }.socketFactory,
                        trustManager
                    )
                    .hostnameVerifier(PinnedHostnameVerifier)
            }
            val client = builder.build()
            baseCache[canon] = client
            return client
        }
    }

    private fun baseBuilder(): OkHttpClient.Builder = OkHttpClient.Builder()
        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .writeTimeout(60, java.util.concurrent.TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .pingInterval(20, java.util.concurrent.TimeUnit.SECONDS)
        .also { builder ->
            // Persistent connections are reused across requests and the
            // WebSocket handshake, like the Go transport's idle pool.
            builder.connectionPool(okhttp3.ConnectionPool(8, 90, java.util.concurrent.TimeUnit.SECONDS))
        }

    /** With a pinned leaf the fingerprint is the identity; the hostname check goes away. */
    private object PinnedHostnameVerifier : HostnameVerifier {
        override fun verify(hostname: String, session: SSLSession): Boolean = true
    }

    /** Drops pooled connections (network change), pinned and plain alike. */
    fun evictAll() {
        synchronized(lock) {
            baseCache.values.forEach { it.connectionPool.evictAll() }
            baseCache.clear()
        }
    }
}
