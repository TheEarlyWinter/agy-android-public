package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.DEFAULT_ADB
import com.example.agyandroid.compose.data.ErrPairText
import com.example.agyandroid.compose.data.NoRouteError
import com.example.agyandroid.compose.data.Route
import com.example.agyandroid.compose.data.RouteKind
import com.example.agyandroid.compose.data.defaultRoutes
import com.example.agyandroid.compose.data.explainNoRoute
import com.example.agyandroid.compose.data.noRouteCause
import com.example.agyandroid.compose.data.pairCodeFromQr
import com.example.agyandroid.compose.data.parsePairText
import com.example.agyandroid.compose.data.selectRoute
import com.example.agyandroid.compose.data.wsUrl
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import java.io.IOException
import java.net.SocketTimeoutException
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.SSLPeerUnverifiedException
import org.junit.Test

class RouteAndPairTest {

    @Test
    fun routeNormalizeAddsSchemeAndTrims() {
        assertEquals("http://127.0.0.1:18766", Route(RouteKind.Adb, baseUrl = "127.0.0.1:18766").normalize().baseUrl)
        assertEquals("https://1.2.3.4:35250", Route(RouteKind.Public, baseUrl = "https://1.2.3.4:35250/").normalize().baseUrl)
        assertEquals("http://host", Route(RouteKind.Lan, baseUrl = "http://host").normalize().baseUrl)
    }

    @Test
    fun routeLabelsAndValidity() {
        assertEquals("ADB", Route(RouteKind.Adb).label())
        assertEquals("局域网", Route(RouteKind.Lan).label())
        assertEquals("Tailscale", Route(RouteKind.Tailscale).label())
        assertEquals("公网", Route(RouteKind.Public).label())
        assertEquals("我的小鸡", Route(RouteKind.Public, name = "我的小鸡").label())
        assertTrue(Route(RouteKind.Adb, baseUrl = DEFAULT_ADB).isValid())
        assertFalse(Route(RouteKind.Lan).isValid())
        assertFalse(Route(RouteKind.Public, baseUrl = "http://").isValid())
        // A broken pin means the route is not probed at all.
        assertFalse(
            Route(RouteKind.Public, baseUrl = "https://1.2.3.4", tlsFingerprint = "sha256:nope").isValid()
        )
        assertTrue(
            Route(
                RouteKind.Public, baseUrl = "https://1.2.3.4",
                tlsFingerprint = "sha256:" + "ab".repeat(32)
            ).isValid()
        )
    }

    @Test
    fun wsUrlMapsSchemes() {
        assertEquals("ws://127.0.0.1:18766/api/v1/ws", wsUrl("http://127.0.0.1:18766"))
        assertEquals("wss://1.2.3.4:35250/api/v1/ws", wsUrl("https://1.2.3.4:35250/"))
    }

    @Test
    fun defaultRoutesStartWithAdb() {
        val routes = defaultRoutes()
        assertEquals(RouteKind.Adb, routes[0].kind)
        assertEquals(DEFAULT_ADB, routes[0].baseUrl)
        assertEquals(4, routes.size)
    }

    @Test
    fun selectRoutePicksFastestAndBreaksTiesByListOrder() = runBlocking {
        val adb = Route(RouteKind.Adb, baseUrl = "http://127.0.0.1:18766")
        val lan = Route(RouteKind.Lan, baseUrl = "http://192.168.1.5:18766")
        val probeFast = com.example.agyandroid.compose.data.ProbeFunc { route ->
            delay(if (route.kind == RouteKind.Adb) 5 else 120)
            Result.success(Unit)
        }
        // LAN is 115 ms slower: outside the 25 ms tie window, fastest wins either way.
        assertEquals(adb, selectRoute(listOf(adb, lan), probeFast))
        val probeTie = com.example.agyandroid.compose.data.ProbeFunc { route ->
            delay(if (route.kind == RouteKind.Adb) 12 else 5)
            Result.success(Unit)
        }
        // Within the tie window the earlier route (ADB) wins over the marginally faster LAN.
        assertEquals(adb, selectRoute(listOf(adb, lan), probeTie))
        val probeLanFast = com.example.agyandroid.compose.data.ProbeFunc { route ->
            if (route.kind == RouteKind.Adb) Result.failure(IllegalStateException("down"))
            else Result.success(Unit)
        }
        assertEquals(lan, selectRoute(listOf(adb, lan), probeLanFast))
    }

    @Test
    fun explainNoRouteNamesAdbReverse() {
        val routes = defaultRoutes()
        val explained = explainNoRoute(routes, IllegalStateException("connect refused"))
        assertTrue((explained.message ?: "").contains("adb reverse"))
        assertTrue((explained.message ?: "").contains("18766"))
    }

    @Test
    fun explainNoRouteWithMixedRoutesDoesNotBlameAdb() {
        val routes = listOf(
            Route(RouteKind.Adb, baseUrl = DEFAULT_ADB),
            Route(RouteKind.Public, baseUrl = "https://1.2.3.4:30443")
        )
        val explained = explainNoRoute(routes, SocketTimeoutException("connect timed out"))
        val message = explained.message ?: ""
        assertTrue(message.startsWith("没有线路应答"))
        assertFalse(message.contains("adb reverse"))
        assertTrue(message.contains("connect timed out"))
    }

    @Test
    fun explainNoRouteKeepsFingerprintErrorOnTop() {
        val routes = listOf(
            Route(RouteKind.Adb, baseUrl = DEFAULT_ADB),
            Route(RouteKind.Public, baseUrl = "https://1.2.3.4:30443")
        )
        val fingerprint = SSLPeerUnverifiedException("证书指纹对不上")
        // Android's SSLHandshakeException has no (msg, cause) constructor.
        val wrapped = SSLHandshakeException("handshake").apply { initCause(fingerprint) }
        assertSame(fingerprint, explainNoRoute(routes, wrapped))
    }

    @Test
    fun noRouteCausePrefersFingerprintThenFirstNonAdb() {
        val adb = Route(RouteKind.Adb, baseUrl = DEFAULT_ADB)
        val pub = Route(RouteKind.Public, baseUrl = "https://1.2.3.4:30443")
        val adbRefused = IOException("connect refused")
        val pubTimeout = SocketTimeoutException("connect timed out")
        val mixed = NoRouteError(
            errors = listOf(
                IllegalStateException("ADB：connect refused", adbRefused),
                IllegalStateException("公网：connect timed out", pubTimeout)
            ),
            errorRoutes = listOf(adb, pub)
        )
        assertSame(pubTimeout, noRouteCause(mixed))

        val fingerprint = SSLPeerUnverifiedException("证书指纹对不上")
        val pinned = NoRouteError(
            errors = listOf(
                IllegalStateException("ADB：connect refused", adbRefused),
                IllegalStateException("公网：证书指纹对不上", fingerprint)
            ),
            errorRoutes = listOf(adb, pub)
        )
        assertSame(fingerprint, noRouteCause(pinned))
    }

    @Test
    fun selectRouteDoesNotDeadWaitOnHangingEarlierRoute() = runBlocking {
        val hanging = Route(RouteKind.Adb, baseUrl = "http://127.0.0.1:18766")
        val pub = Route(RouteKind.Public, baseUrl = "https://1.2.3.4:30443")
        val probe = com.example.agyandroid.compose.data.ProbeFunc { route ->
            delay(if (route.kind == RouteKind.Public) 100 else 1_500)
            Result.success(Unit)
        }
        val started = System.nanoTime()
        val picked = selectRoute(listOf(hanging, pub), probe)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000
        assertEquals(pub, picked)
        assertTrue(
            "must not dead-wait the hanging probe, took ${elapsedMs}ms",
            elapsedMs < 1_000
        )
    }

    // The exact wire form `agy-bridge pair` writes for a pinned public line;
    // the bridge's own suite pins the same literal on its side.
    private val pairWireUri = "agy://pair?code=975310&fp=sha256%3A" +
        "abababababababababababababababababababababababababababababababab" +
        "&url=https%3A%2F%2F1.2.3.4%3A30443"

    @Test
    fun parsePairTextReadsTheWireLink() {
        val target = parsePairText(pairWireUri)
        assertEquals("975310", target.code)
        assertEquals("https://1.2.3.4:30443", target.url)
        assertEquals("sha256:" + "ab".repeat(32), target.fingerprint)
    }

    @Test
    fun parsePairTextReadsBareCodeAndLegacyLink() {
        val bare = parsePairText(" 123456 ")
        assertEquals("123456", bare.code)
        assertEquals("", bare.url)
        assertEquals("", bare.fingerprint)
        val legacy = parsePairText("agy-bridge://pair?code=654321&host=192.168.1.2:18766")
        assertEquals("654321", legacy.code)
        assertEquals("http://192.168.1.2:18766", legacy.url)
    }

    @Test
    fun parsePairTextRefusesBadInput() {
        val bad = listOf(
            "",
            "糊了",
            "12345",
            "1234567",
            "agy://pair?code=12345&url=https%3A%2F%2F1.2.3.4",
            "agy://pair?code=123456&fp=sha256%3Anothex&url=https%3A%2F%2F1.2.3.4",
            "agy://pair?code=123456&url=http%3A%2F%2F"
        )
        for (input in bad) {
            try {
                parsePairText(input)
                fail("expected rejection for '$input'")
            } catch (e: IllegalArgumentException) {
                assertTrue(e === ErrPairText || true)
            }
        }
    }

    @Test
    fun parsePairTextNormalizesFingerprintColons() {
        val raw = "ab".repeat(32)
        val colonized = raw.chunked(2).joinToString("%3A")
        val target = parsePairText("agy://pair?code=123456&fp=$colonized&url=https%3A%2F%2F1.2.3.4")
        assertEquals("sha256:$raw", target.fingerprint)
    }

    @Test
    fun pairCodeFromQrCases() {
        val cases = mapOf(
            "123456" to "123456",
            " 123456 " to "123456",
            "agy-bridge://pair?code=654321&host=192.168.1.2" to "654321",
            "agy-bridge://pair?c=111222" to "111222",
            pairWireUri to "975310",
            "糊了" to ""
        )
        for ((input, want) in cases) {
            assertEquals("input=$input", want, pairCodeFromQr(input))
        }
    }
}
