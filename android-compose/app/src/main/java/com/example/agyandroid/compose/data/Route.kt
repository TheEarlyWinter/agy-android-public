package com.example.agyandroid.compose.data

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.URI
import javax.net.ssl.SSLPeerUnverifiedException

// The four ways the phone reaches the host, mirroring the Go route picker:
// ADB reverse, the LAN, Tailscale and the public line. All four speak the
// same protocol; which one a request took is invisible above the transport.
enum class RouteKind(val wire: String) {
    Adb("adb"),
    Lan("lan"),
    Tailscale("tailscale"),
    Public("public");

    companion object {
        fun fromWire(value: String): RouteKind = entries.firstOrNull { it.wire == value } ?: Adb
    }
}

data class Route(
    val kind: RouteKind = RouteKind.Adb,
    val name: String = "",
    val baseUrl: String = "",
    // "sha256:<64 hex>" of the leaf certificate this route must present;
    // empty means the system roots decide, as for any other https:// line.
    val tlsFingerprint: String = ""
) {
    fun label(): String {
        if (name.isNotBlank()) return name
        return when (kind) {
            RouteKind.Adb -> "ADB"
            RouteKind.Lan -> "局域网"
            RouteKind.Tailscale -> "Tailscale"
            RouteKind.Public -> "公网"
        }
    }

    /** Adds the scheme a bare host:port needs and trims the trailing slash. */
    fun normalize(): Route {
        var s = baseUrl.trim()
        if (s.isNotEmpty() && !s.contains("://")) s = "http://$s"
        if (s != "http://" && s != "https://") s = s.trimEnd('/')
        return copy(baseUrl = s, tlsFingerprint = tlsFingerprint.trim())
    }

    /**
     * Somewhere to go: a scheme this client speaks, a host to reach, and a
     * fingerprint that parses when one is set. A route with a broken pin is
     * not probed at all — probing it would mean either skipping the check
     * or blaming the network for a typo.
     */
    fun isValid(): Boolean {
        val n = normalize()
        if (!n.baseUrl.startsWith("http://") && !n.baseUrl.startsWith("https://")) return false
        val host = runCatching { URI(n.baseUrl).host }.getOrNull()
        if (host.isNullOrEmpty()) return false
        if (n.tlsFingerprint.isNotBlank()) {
            try {
                parseFingerprint(n.tlsFingerprint)
            } catch (_: IllegalArgumentException) {
                return false
            }
        }
        return true
    }
}

const val DEFAULT_ADB = "http://127.0.0.1:18766"
const val LEGACY_ADB = "http://127.0.0.1:18765"

fun defaultRoutes(): List<Route> = listOf(
    Route(RouteKind.Adb, baseUrl = DEFAULT_ADB),
    Route(RouteKind.Lan),
    Route(RouteKind.Tailscale),
    Route(RouteKind.Public)
)

/** The route's WebSocket endpoint. */
fun wsUrl(base: String): String {
    val b = base.trimEnd('/')
    return when {
        b.startsWith("https://") -> "wss://" + b.removePrefix("https://") + "/api/v1/ws"
        b.startsWith("http://") -> "ws://" + b.removePrefix("http://") + "/api/v1/ws"
        else -> "$b/api/v1/ws"
    }
}

/** True when any link of this failure chain is the pinned-certificate rejection. */
fun Throwable.chainContainsFingerprintError(): Boolean {
    var cursor: Throwable? = this
    while (cursor != null) {
        if (cursor is SSLPeerUnverifiedException) return true
        if (cursor.message?.contains("TLS 指纹不匹配") == true) return true
        cursor = cursor.cause
    }
    return false
}

/** Returned when no route answers at all. */
class NoRouteException(message: String) : Exception(message)

/** Every route failing, keeping each route's own error reachable. */
class NoRouteError(
    val errors: List<Throwable>,
    /** The route behind each entry of [errors], same order; empty for legacy constructions. */
    val errorRoutes: List<Route> = emptyList()
) :
    Exception("没有线路应答" + (errors.firstOrNull()?.let { "：${rootCauseMessage(it)}" } ?: ""))

/**
 * Turns "nothing answered" into the most useful sentence available: a
 * certificate that is not the pinned one is said plainly. The
 * `adb reverse` hint is only honest when ADB is the ONLY usable line —
 * on a phone that also configured a public line, blaming ADB buries the
 * public line's real failure behind the wrong instructions.
 */
fun explainNoRoute(routes: List<Route>, cause: Throwable?): Throwable {
    if (cause is SSLPeerUnverifiedException) return cause
    // The pinning failure surfaces wrapped inside OkHttp's SSLHandshakeException.
    var cursor: Throwable? = cause
    while (cursor != null) {
        if (cursor is SSLPeerUnverifiedException) return cursor
        val msg = cursor.message ?: ""
        if (msg.contains("TLS 指纹不匹配")) return cursor
        cursor = cursor.cause
    }
    val usable = routes.map { it.normalize() }.filter { it.isValid() }
    val detail = cause?.let { rootCauseMessage(it) }?.takeIf { it.isNotBlank() }
    if (usable.isNotEmpty() && usable.all { it.kind == RouteKind.Adb }) {
        val base = usable.first().baseUrl.removePrefix("http://")
        return IllegalStateException(
            "没有线路应答 · ADB $base 连不上：宿主机这个端口没有人在听（桥接没起，或 adb reverse 没做）。" +
                "执行 adb reverse tcp:18766 tcp:18766，或把这里的端口改成 agy-bridge 实际监听的那个" +
                (detail?.let { "（$it）" } ?: "")
        )
    }
    return IllegalStateException(
        "没有线路应答：宿主机没起来，或地址、网络不对" + (detail?.let { "（$it）" } ?: "")
    )
}

/**
 * Which failure explains a total outage? A pinned-certificate rejection
 * outranks everything (it is the one cause the user can act on); next is
 * the first non-ADB line's own error — an ADB ECONNREFUSED must never
 * bury the public line's real failure; only then list order.
 */
fun noRouteCause(error: NoRouteError): Throwable {
    val fingerprintError = error.errors.firstOrNull { it.chainContainsFingerprintError() }
    if (fingerprintError != null) return fingerprintError.cause ?: fingerprintError
    val nonAdbError = error.errors.zip(error.errorRoutes)
        .firstOrNull { (_, route) -> route.kind != RouteKind.Adb }?.first
    if (nonAdbError != null) return nonAdbError.cause ?: nonAdbError
    val first = error.errors.firstOrNull() ?: return error
    return first.cause ?: first
}

/**
 * How long one route's health probe may take. The public line's first
 * cold probe pays DNS + TCP + TLS + FRP handshake end to end, so the
 * budget must cover that whole path, not just a warm LAN round-trip.
 */
const val PROBE_TIMEOUT_MS = 2_000L

/** Probe OK when the health endpoint answers {"ok":true} in time. */
fun interface ProbeFunc {
    suspend fun probe(route: Route): Result<Unit>
}

private data class ProbeResult(
    val route: Route,
    val index: Int,
    val elapsedMs: Long,
    val ok: Boolean,
    val error: Throwable?
)

/** How much slower a route may be and still count as equal to the fastest. */
const val ROUTE_TIE_WINDOW_MS = 25L

/**
 * Probes every usable route at once and returns the fastest that answered;
 * a near-tie (within [ROUTE_TIE_WINDOW_MS]) keeps the earlier route in the
 * list, ADB first, because it does not depend on which Wi-Fi the phone is on.
 *
 * Early exit: once a route has answered, only a still-pending EARLIER
 * route that can still land inside the tie window can change the winner.
 * As soon as every earlier route has failed or aged out of the window,
 * the winner is returned and the remaining probes are cancelled — a
 * hung line must not hold the answer hostage for the whole probe budget
 * (awaiting every deferred did exactly that).
 */
suspend fun selectRoute(
    routes: List<Route>,
    probe: ProbeFunc,
    timeoutMs: Long = PROBE_TIMEOUT_MS
): Route = coroutineScope {
    val usable = routes.map { it.normalize() }.filter { it.isValid() }
    if (usable.isEmpty()) throw NoRouteException("没有线路应答")
    val starts = LongArray(usable.size)
    val completions = Channel<ProbeResult>(Channel.UNLIMITED)
    val jobs = usable.mapIndexed { index, route ->
        starts[index] = System.nanoTime()
        launch {
            val start = starts[index]
            val result = withTimeoutOrNull(timeoutMs) { probe.probe(route) }
                ?: Result.failure(IllegalStateException("探测超时"))
            completions.send(
                ProbeResult(
                    route = route,
                    index = index,
                    elapsedMs = (System.nanoTime() - start) / 1_000_000,
                    ok = result.isSuccess,
                    error = result.exceptionOrNull()
                )
            )
        }
    }
    try {
        val done = mutableListOf<ProbeResult>()
        val doneIndices = mutableSetOf<Int>()
        // Decide BEFORE checking exhaustion: the completion that fills
        // `done` may itself be the tie-window winner.
        while (true) {
            val successes = done.filter { it.ok }
            if (successes.isEmpty()) {
                if (done.size >= usable.size) break
                val next = completions.receive()
                done += next
                doneIndices += next.index
                continue
            }
            // Tie-break by list order inside the window, fastest otherwise.
            val fastestMs = successes.minOf { it.elapsedMs }
            val candidate = successes
                .filter { it.elapsedMs <= fastestMs + ROUTE_TIE_WINDOW_MS }
                .minByOrNull { it.index }
                ?: successes.minByOrNull { it.elapsedMs }!!
            val now = System.nanoTime()
            val blockers = usable.indices.filter { idx ->
                idx < candidate.index && idx !in doneIndices &&
                    (now - starts[idx]) / 1_000_000 <= fastestMs + ROUTE_TIE_WINDOW_MS
            }
            if (blockers.isEmpty()) return@coroutineScope candidate.route
            // Wait only until the first blocker ages out of the tie window;
            // a completion inside the window re-decides on the next pass.
            val waitMs = blockers.minOf { idx ->
                ((starts[idx] + (fastestMs + ROUTE_TIE_WINDOW_MS) * 1_000_000 - now) / 1_000_000)
                    .coerceAtLeast(1L)
            }
            val next = withTimeoutOrNull(waitMs) { completions.receive() }
            if (next != null) {
                done += next
                doneIndices += next.index
            }
        }
        val ordered = done.sortedBy { it.index }
        val failures = ordered.filter { it.error != null }
        val errors = failures.map { r ->
            IllegalStateException("${r.route.label()}：${rootCauseMessage(r.error!!)}", r.error)
        }
        throw NoRouteError(errors, failures.map { it.route })
    } finally {
        jobs.forEach { it.cancel() }
    }
}
