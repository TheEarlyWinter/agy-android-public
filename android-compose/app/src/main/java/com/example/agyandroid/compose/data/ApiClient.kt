package com.example.agyandroid.compose.data

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.Buffer
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * The deepest useful sentence in a failure chain: TLS handshake wrappers
 * often carry a null message while the pinned-certificate rejection sits
 * one cause down, so prefer a fingerprint sentence, then the deepest
 * non-empty message, instead of ever surfacing "null".
 */
fun rootCauseMessage(error: Throwable): String {
    var cursor: Throwable? = error
    var deepest = ""
    while (cursor != null) {
        val message = cursor.message
        if (!message.isNullOrEmpty()) {
            if (message.contains("TLS 指纹不匹配")) return message
            deepest = message
        }
        cursor = cursor.cause
    }
    return deepest.ifEmpty { error.javaClass.simpleName }
}

/**
 * Runs one health-probe call as a cancellable async request (audit
 * A05): enqueue instead of a blocking execute(), so no dispatcher
 * thread is held for the whole callTimeout, and coroutine cancellation
 * reaches OkHttp immediately through invokeOnCancellation ->
 * call.cancel(). Late callbacks (response after cancel) just close
 * quietly; the continuation is resumed at most once.
 */
internal suspend fun executeProbeCall(call: Call): Result<Unit> {
    try {
        suspendCancellableCoroutine<Unit> { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resumeWith(Result.failure(e))
                }

                override fun onResponse(call: Call, response: Response) {
                    val outcome = try {
                        response.use { resp ->
                            check(resp.isSuccessful) { "health ${resp.code}" }
                            check(resp.body?.string().orEmpty().contains("\"ok\"")) { "health 没有返回 ok" }
                        }
                        Result.success(Unit)
                    } catch (e: Exception) {
                        Result.failure<Unit>(e)
                    }
                    if (cont.isActive) cont.resumeWith(outcome)
                }
            })
        }
        return Result.success(Unit)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        return Result.failure(e)
    }
}

/**
 * Reads [input] fully but never past [maxBytes]: as soon as the stream
 * passes the budget it aborts with IllegalStateException instead of
 * allocating the whole body first and checking afterwards (A14). A
 * stream that ends mid-way surfaces as the read's IOException, never as
 * a short "success".
 */
fun readLimited(input: InputStream, maxBytes: Long, what: String = "文件"): ByteArray {
    require(maxBytes >= 0)
    val out = java.io.ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    var total = 0L
    while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        total += n
        if (total > maxBytes) {
            throw IllegalStateException("$what 超过 ${maxBytes shr 20} MiB 上限，已停止下载")
        }
        out.write(buffer, 0, n)
    }
    return out.toByteArray()
}

/** 401: the device is not paired, or the bridge revoked it. */
class UnauthorizedException(message: String = "未配对或凭据已被吊销") : Exception(message)

/** 404 from the bridge. */
class NotFoundException(message: String = "找不到这个会话或文件") : Exception(message)

/** A non-2xx bridge answer, with the bridge's own sentence when it sent one. */
class ApiException(message: String, val code: Int = 0) : Exception(message)

/**
 * Signs every authenticated request at one choke point (the Go client's
 * SignRequest, applied per request): the headers, the health check and the
 * pairing window stay unsigned. API calls, the WebSocket handshake (signed
 * explicitly there, same signer) and Coil's artifact loads all pass through
 * clients carrying this interceptor, so the signature can never be forgotten
 * on one of the three paths.
 */
class SigningInterceptor(private val signer: Signer) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
        val request = chain.request()
        val url = request.url
        val path = requestPathOf(url.encodedPath, url.encodedQuery)
        if (path.startsWith("/api/v1/health") || path.startsWith("/api/v1/pair")) {
            return chain.proceed(request)
        }
        val bodyBytes: ByteArray? = request.body?.let { body ->
            val sink = Buffer()
            body.writeTo(sink)
            sink.readByteArray()
        }
        val headers = signer.headers(request.method, path, bodyBytes)
        val signed = request.newBuilder().apply {
            headers.forEach { (name, value) -> header(name, value) }
        }.build()
        return chain.proceed(signed)
    }
}

/**
 * The signed HTTP client. One instance is shared by the whole app, so the
 * route it picked is the route the whole app uses. Only idempotent methods
 * are retried through another route: a POST whose answer was lost on a weak
 * network must not be sent twice (creating a session twice from one tap is
 * exactly that failure), so sends keep their draft and offer a retry bar.
 */
class BridgeApi(private val signer: Signer) {

    @Volatile
    var routes: List<Route> = defaultRoutes()

    /** The pinned route's label or URL; "" goes back to automatic. */
    @Volatile
    var lockedLabel: String = ""

    @Volatile
    private var active: Route? = null

    /**
     * Bumped whenever the active endpoint changes (A15). Image URL
     * remember-keys include it, so a same-label route swap rebuilds the
     * URL instead of serving the stale host forever.
     */
    @Volatile
    var routeEpoch: Long = 0
        private set

    private fun setActiveInternal(route: Route) {
        val normalized = route.normalize()
        if (active?.baseUrl != normalized.baseUrl) routeEpoch++
        active = normalized
    }

    private val signingInterceptor = SigningInterceptor(signer)

    private fun configure(builder: okhttp3.OkHttpClient.Builder): okhttp3.OkHttpClient.Builder =
        builder.addInterceptor(signingInterceptor)

    // Derived signed clients are cached per fingerprint policy (the signer
    // instance never changes), so requests and the WebSocket handshake
    // share one dispatcher/pinned pool instead of minting clients per call.
    private val clientCache = mutableMapOf<String, OkHttpClient>()
    private val clientCacheLock = Any()

    /** The client for one route: pinned or system-rooted, always signing. */
    fun clientFor(route: Route): OkHttpClient {
        val fingerprint = route.normalize().tlsFingerprint
        val key = fingerprint.trim().ifEmpty { "" }
        synchronized(clientCacheLock) {
            clientCache[key]?.let { return it }
            val client = PinnedClients.clientFor(fingerprint) { configure(it) }
            clientCache[key] = client
            return client
        }
    }

    fun activeRoute(): Route? = active

    fun hasActiveRoute(): Boolean = active != null

    fun invalidate() {
        if (active != null) routeEpoch++
        active = null
    }

    fun setActive(route: Route) {
        setActiveInternal(route)
    }

    /** Drops the active route when it is no longer among the saved lines. */
    fun replaceRoutes(newRoutes: List<Route>) {
        routes = newRoutes
        val current = active
        if (current != null && newRoutes.none { it.normalize().baseUrl == current.baseUrl }) {
            invalidate()
        }
    }

    private val probeFunc = ProbeFunc { route ->
        try {
            val url = (route.normalize().baseUrl + "/api/v1/health").toHttpUrlOrNull()
                ?: throw IllegalStateException("地址不对：${route.baseUrl}")
            val request = Request.Builder().url(url).get().build()
            // Per-call timeout (A15): the probe budget sits just above
            // PROBE_TIMEOUT_MS (2200 ms) as the backstop so OkHttp never
            // fires first on a slow public-line cold handshake; the
            // coroutine-timeout path cancels the call promptly (A05).
            val probeClient = clientFor(route).newBuilder()
                .callTimeout(PROBE_TIMEOUT_MS + 200L, TimeUnit.MILLISECONDS)
                .build()
            executeProbeCall(probeClient.newCall(request))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun select(excludeBaseUrl: String? = null): Route = withContext(Dispatchers.IO) {
        // Probes run synchronous HTTP; they must never inherit a caller's
        // Main dispatcher (OkHttp throws NetworkOnMainThreadException
        // there, which previously hid behind whichever route raced first).
        active?.let { return@withContext it }
        val lock = lockedLabel
        if (lock.isNotEmpty()) {
            val target = routes.map { it.normalize() }
                .firstOrNull { it.label() == lock || it.baseUrl == lock }
                ?: throw IllegalStateException("没有叫「$lock」的线路")
            val probed = probeFunc.probe(target)
            probed.exceptionOrNull()?.let {
                throw IllegalStateException(
                    "锁定的线路 ${target.label()} 连不上：${rootCauseMessage(it)}", it
                )
            }
            setActiveInternal(target)
            return@withContext target
        }
        try {
            // A retry passes the failed route's base URL (A15): exclude it
            // from this round so the retry really lands on another line
            // (unless it is the only line left).
            val candidates = if (excludeBaseUrl == null) {
                routes
            } else {
                val filtered = routes.filter { it.normalize().baseUrl != excludeBaseUrl }
                filtered.ifEmpty { routes }
            }
            val picked = selectRoute(candidates, probeFunc)
            setActiveInternal(picked)
            picked
        } catch (e: NoRouteError) {
            // Cause priority lives in noRouteCause: pinned-certificate
            // rejection first, then the first non-ADB line's own failure,
            // then list order — an ADB refusal must not bury the public
            // line's real error rewritten as an adb-reverse hint.
            throw explainNoRoute(routes, noRouteCause(e))
        } catch (e: NoRouteException) {
            throw explainNoRoute(routes, e)
        }
    }

    private fun urlFor(route: Route, path: String): HttpUrl {
        val base = route.normalize().baseUrl.toHttpUrlOrNull()
            ?: throw IllegalStateException("地址不对：${route.baseUrl}")
        return (base.toString().trimEnd('/') + path).toHttpUrlOrNull()
            ?: throw IllegalStateException("地址不对：${route.baseUrl}")
    }

    private fun buildUrl(
        route: Route,
        segments: List<String>,
        query: List<Pair<String, String>>
    ): HttpUrl {
        val base = route.normalize().baseUrl.toHttpUrlOrNull()
            ?: throw IllegalStateException("地址不对：${route.baseUrl}")
        val builder = base.newBuilder()
        segments.forEach { builder.addPathSegment(it) }
        query.forEach { (k, v) -> builder.addQueryParameter(k, v) }
        return builder.build()
    }

    /**
     * One signed call returning the raw 2xx body, built from a [Route]
     * (A15). Idempotent GET/HEAD retry ONCE on transport failure or 5xx:
     * the active route is invalidated and the URL is REBUILT from the
     * newly selected route (the failed endpoint excluded) — never by
     * redialing the first attempt's immutable URL. POSTs never retry, so
     * a lost answer can never duplicate a creation.
     */
    suspend fun callBuilt(
        method: String,
        build: (Route) -> HttpUrl,
        jsonBody: ByteArray?
    ): ByteArray = withContext(Dispatchers.IO) {
        val idempotent = method == "GET" || method == "HEAD"
        var lastError: Throwable? = null
        var failedBaseUrl: String? = null
        val attempts = if (idempotent) 2 else 1
        for (attempt in 0 until attempts) {
            val route = select(excludeBaseUrl = failedBaseUrl)
            val url = build(route)
            try {
                return@withContext execute(method, url, jsonBody)
            } catch (e: IOException) {
                lastError = e
                failedBaseUrl = route.normalize().baseUrl
                if (attempt + 1 < attempts) invalidate()
            } catch (e: ApiException) {
                lastError = e
                if (e.code >= 500 && attempt + 1 < attempts) {
                    failedBaseUrl = route.normalize().baseUrl
                    invalidate()
                } else {
                    throw e
                }
            }
        }
        throw lastError ?: IllegalStateException("请求失败")
    }

    /** Fixed-URL single attempt (no re-route): kept for POST-style callers. */
    suspend fun call(method: String, url: HttpUrl, jsonBody: ByteArray?): ByteArray =
        withContext(Dispatchers.IO) { execute(method, url, jsonBody) }

    /**
     * POST /api/v1/sessions/{cid}/permissions/{requestId}/resolve — the
     * notification's in-place approval (v1.5.0 F6).
     *
     * Returns the HTTP status instead of throwing for an answer the caller
     * must act on: 2xx resolved, 409 already gone. Unlike [callBuilt] a POST
     * here MAY be retried once on another line, because a duplicated answer
     * is harmless — the second attempt lands on the card's "already resolved"
     * 409 rather than resolving twice. A transport failure is thrown after
     * the retry so the notification can say the answer never arrived.
     */
    suspend fun resolvePermission(
        sourceWire: String,
        cid: String,
        requestId: String,
        optionId: String
    ): Int = withContext(Dispatchers.IO) {
        val body = permissionResolveBody(sourceWire, optionId).toByteArray(Charsets.UTF_8)
        var lastError: Throwable? = null
        var failedBaseUrl: String? = null
        for (attempt in 0 until 2) {
            val route = select(excludeBaseUrl = failedBaseUrl)
            val url = buildUrl(
                route,
                listOf("api", "v1", "sessions", cid, "permissions", requestId, "resolve"),
                emptyList()
            )
            val code = try {
                val request = Request.Builder().url(url)
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                clientFor(route).newCall(request).execute().use { resp -> resp.code }
            } catch (e: IOException) {
                lastError = e
                failedBaseUrl = route.normalize().baseUrl
                invalidate()
                continue
            }
            if (code in 200..299 || code in 400..499) return@withContext code
            // 5xx: the line is unhealthy, try the next one once.
            lastError = ApiException("POST ${url.encodedPath}: $code", code)
            failedBaseUrl = route.normalize().baseUrl
            invalidate()
        }
        throw lastError ?: IllegalStateException("请求失败")
    }

    private fun execute(method: String, url: HttpUrl, jsonBody: ByteArray?): ByteArray {
        // The route is the URL's host; the client (and its TLS policy) is
        // chosen by the fingerprint that host's route carries.
        val route = routeForHost(url)
        val builder = Request.Builder().url(url).method(
            method,
            jsonBody?.toRequestBody("application/json".toMediaType())
        )
        val request = builder.build()
        val response = clientFor(route).newCall(request).execute()
        response.use { resp ->
            val bytes = resp.body?.bytes() ?: ByteArray(0)
            if (resp.isSuccessful) return bytes
            val text = bytes.decodeToString().trim()
            val errMsg = runCatching {
                BridgeJson.decodeFromString<ErrorBody>(text).error
            }.getOrNull()?.takeIf { it.isNotEmpty() } ?: text
            when (resp.code) {
                401 -> throw UnauthorizedException()
                403 -> throw UnauthorizedException(errMsg.ifEmpty { "没有权限" })
                404 -> throw NotFoundException(errMsg.ifEmpty { "找不到这个会话或文件" })
                else -> throw ApiException("$method ${url.encodedPath}: ${resp.code} $errMsg", resp.code)
            }
        }
    }

    /**
     * The route a URL belongs to, by host and TLS-ness — the same lookup the
     * Go pinned transport does, so a request to the pinned public line is
     * checked against that line's fingerprint and every other line uses the
     * system roots.
     */
    /** The saved route a URL belongs to (host + TLS-ness + port), if any. */
    fun routeForUrl(url: HttpUrl): Route? {
        val secure = url.scheme == "https"
        for (candidate in routes) {
            val normalized = candidate.normalize()
            val base = normalized.baseUrl.toHttpUrlOrNull() ?: continue
            if (!base.host.equals(url.host, ignoreCase = true)) continue
            if ((base.scheme == "https") != secure) continue
            if (base.port != url.port) continue
            return normalized
        }
        return null
    }

    private fun routeForHost(url: HttpUrl): Route {
        val secure = url.scheme == "https"
        for (candidate in routes) {
            val normalized = candidate.normalize()
            val base = normalized.baseUrl.toHttpUrlOrNull() ?: continue
            if (!base.host.equals(url.host, ignoreCase = true)) continue
            if ((base.scheme == "https") != secure) continue
            if (base.port != url.port) continue
            return normalized
        }
        return active ?: Route(RouteKind.Public, baseUrl = url.newBuilder().scheme(url.scheme).host(url.host).port(url.port).encodedPath("/").build().toString().trimEnd('/'))
    }

    suspend fun health(): Result<Unit> = runCatching {
        val route = select()
        probeFunc.probe(route).getOrThrow()
    }

    /** The one call made before the device has credentials: unsigned. */
    suspend fun pair(code: String, deviceName: String, routeHint: Route? = null): PairResponse =
        withContext(Dispatchers.IO) {
            val route = routeHint?.normalize() ?: select()
            val url = buildUrl(route, listOf("api", "v1", "pair"), emptyList())
            val body = BridgeJson.encodeToString(
                PairRequest.serializer(), PairRequest(code = code, deviceName = deviceName)
            ).encodeToByteArray()
            val request = Request.Builder().url(url)
                .post(body.toRequestBody("application/json".toMediaType())).build()
            clientFor(route).newCall(request).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    val text = bytes.decodeToString().trim()
                    val errMsg = runCatching {
                        BridgeJson.decodeFromString<ErrorBody>(text).error
                    }.getOrNull()?.takeIf { it.isNotEmpty() } ?: text
                    if (resp.code == 401 || resp.code == 403) {
                        throw IllegalStateException("配对码无效或已过期" + errMsg.takeIf { it.isNotEmpty() }?.let { "：$it" }.orEmpty())
                    }
                    throw ApiException("POST /api/v1/pair: ${resp.code} $errMsg", resp.code)
                }
                val out = BridgeJson.decodeFromString<PairResponse>(bytes.decodeToString())
                if (out.deviceId.isEmpty() || out.deviceSecret.isEmpty()) {
                    throw IllegalStateException("配对没有返回凭据")
                }
                out
            }
        }

    suspend fun meta(): Meta =
        BridgeJson.decodeFromString<Meta>(
            callBuilt("GET", { route -> buildUrl(route, listOf("api", "v1", "meta"), emptyList()) }, null)
                .decodeToString()
        )

    suspend fun sessions(source: Source): List<SessionSummary> =
        BridgeJson.decodeFromString<List<SessionSummary>>(
            callBuilt(
                "GET",
                { route -> buildUrl(route, listOf("api", "v1", "sessions"), listOf("source" to source.wire)) },
                null
            ).decodeToString()
        )

    suspend fun createSession(req: CreateSessionRequest): CreateSessionResponse {
        val body = BridgeJson.encodeToString(CreateSessionRequest.serializer(), req).encodeToByteArray()
        return BridgeJson.decodeFromString<CreateSessionResponse>(
            callBuilt(
                "POST",
                { route -> buildUrl(route, listOf("api", "v1", "sessions"), emptyList()) },
                body
            ).decodeToString()
        )
    }

    /**
     * v1.5.0 (F5): pin / rename / archive one conversation. The body is the
     * three-state patch — a null field is omitted (explicitNulls = false) and
     * the bridge reads the omission as "leave it alone". PATCH is not
     * idempotent in [callBuilt]'s eyes, so it never retries and can therefore
     * never apply twice.
     */
    suspend fun patchSessionMeta(source: Source, cid: String, patch: SessionMetaPatch): SessionMeta {
        val body = BridgeJson.encodeToString(SessionMetaPatch.serializer(), patch).encodeToByteArray()
        return BridgeJson.decodeFromString<SessionMeta>(
            callBuilt(
                "PATCH",
                { route ->
                    buildUrl(route, listOf("api", "v1", "sessions", cid, "meta"), listOf("source" to source.wire))
                },
                body
            ).decodeToString()
        )
    }

    suspend fun skills(source: Source, cid: String? = null, refresh: Boolean = false): List<ComputerSkill> {
        val query = buildList {
            add("source" to source.wire)
            if (refresh) add("refresh" to "1")
        }
        val segments = if (cid.isNullOrBlank()) {
            listOf("api", "v1", "skills")
        } else {
            listOf("api", "v1", "sessions", cid, "skills")
        }
        return BridgeJson.decodeFromString<List<ComputerSkill>>(
            callBuilt("GET", { route -> buildUrl(route, segments, query) }, null).decodeToString()
        )
    }

    suspend fun historyPage(
        source: Source,
        cid: String,
        sinceSeq: Long = 0,
        beforeSeq: Long = 0,
        limit: Int = 0
    ): HistoryResponse {
        val query = mutableListOf("source" to source.wire)
        if (sinceSeq > 0) query += "since_seq" to sinceSeq.toString()
        if (beforeSeq > 0) query += "before_seq" to beforeSeq.toString()
        if (limit > 0) query += "limit" to limit.toString()
        return BridgeJson.decodeFromString<HistoryResponse>(
            callBuilt(
                "GET",
                { route -> buildUrl(route, listOf("api", "v1", "sessions", cid, "history"), query) },
                null
            ).decodeToString()
        )
    }

    suspend fun setSessionConfig(source: Source, cid: String, req: SessionConfigRequest): SessionConfig {
        val body = BridgeJson.encodeToString(SessionConfigRequest.serializer(), req).encodeToByteArray()
        return BridgeJson.decodeFromString<SessionConfig>(
            callBuilt(
                "POST",
                { route ->
                    buildUrl(route, listOf("api", "v1", "sessions", cid, "config"), listOf("source" to source.wire))
                },
                body
            ).decodeToString()
        )
    }

    /** Multipart upload; the form field is "file", as the bridge reads it. */
    suspend fun upload(source: Source, cid: String, filename: String, data: ByteArray): UploadResponse =
        withContext(Dispatchers.IO) {
            val route = select()
            val url = buildUrl(route, listOf("api", "v1", "sessions", cid, "upload"), listOf("source" to source.wire))
            val mime = mimeForName(filename)
            val multipart = MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("file", filename, data.toRequestBody(mime.toMediaType()))
                .build()
            val request = Request.Builder().url(url).post(multipart).build()
            clientFor(route).newCall(request).execute().use { resp ->
                val bytes = resp.body?.bytes() ?: ByteArray(0)
                if (!resp.isSuccessful) {
                    throw ApiException("upload: ${resp.code} ${bytes.decodeToString().trim()}", resp.code)
                }
                BridgeJson.decodeFromString<UploadResponse>(bytes.decodeToString())
            }
        }

    /**
     * The all-source aggregate behind the home's inbox and badge (phase 10, 10.1):
     * every pending card of every source, every running turn, and the
     * bridge's clock. Read-only, signed, gzip and per-route retried like
     * every other GET.
     */
    suspend fun activity(): ActivityResponse =
        BridgeJson.decodeFromString<ActivityResponse>(
            callBuilt(
                "GET",
                { route -> buildUrl(route, listOf("api", "v1", "activity"), emptyList()) },
                null
            ).decodeToString()
        )

    suspend fun monitorStatus(source: Source, cid: String): MonitorStatus {
        val query = mutableListOf("source" to source.wire)
        if (cid.isNotEmpty()) query += "cid" to cid
        return BridgeJson.decodeFromString<MonitorStatus>(
            callBuilt(
                "GET",
                { route -> buildUrl(route, listOf("api", "v1", "monitor", "status"), query) },
                null
            ).decodeToString()
        )
    }

    suspend fun artifacts(source: Source, cid: String): ArtifactList =
        BridgeJson.decodeFromString<ArtifactList>(
            callBuilt(
                "GET",
                { route ->
                    buildUrl(
                        route, listOf("api", "v1", "artifacts"),
                        listOf("source" to source.wire, "cid" to cid)
                    )
                },
                null
            ).decodeToString()
        )

    /**
     * Where a thumbnail or the original streams from, on the active route.
     * Null until a probe has picked a route: a relative URL would address
     * the phone itself. The bytes themselves travel signed (the interceptor
     * signs the gallery loader's calls too).
     */
    fun artifactUrl(source: Source, cid: String, relPath: String, thumb: Int): String? {
        val route = active ?: return null
        val segments = mutableListOf("api", "v1", "artifacts", cid)
        segments += relPath.split('/').filter { it.isNotEmpty() }
        val query = mutableListOf("source" to source.wire)
        if (thumb > 0) query += "thumb" to thumb.toString()
        return try {
            buildUrl(route, segments, query).toString()
        } catch (_: Exception) {
            null
        }
    }

    /** Cap for a downloaded original; past it the fetch fails rather than truncating. */
    val maxArtifactBytes: Long = 64L shl 20

    /** Smaller cap for in-app text previews (A14): past it, refuse early. */
    val maxArtifactTextBytes: Long = 8L shl 20

    private fun artifactSegments(cid: String, relPath: String): MutableList<String> {
        val segments = mutableListOf("api", "v1", "artifacts", cid)
        segments += relPath.split('/').filter { it.isNotEmpty() }
        return segments
    }

    private fun artifactQuery(source: Source, thumb: Int): MutableList<Pair<String, String>> {
        val query = mutableListOf("source" to source.wire)
        if (thumb > 0) query += "thumb" to thumb.toString()
        return query
    }

    /**
     * Bounded download (A14): a known Content-Length over the cap is
     * refused before reading; unknown/chunked lengths are counted as
     * they stream and aborted the moment the cap passes. The bytes are
     * never fully allocated beyond the cap first.
     */
    suspend fun fetchArtifact(
        source: Source,
        cid: String,
        relPath: String,
        thumb: Int,
        maxBytes: Long = maxArtifactBytes
    ): Pair<ByteArray, String> =
        withContext(Dispatchers.IO) {
            val route = select()
            val url = buildUrl(route, artifactSegments(cid, relPath), artifactQuery(source, thumb))
            val request = Request.Builder().url(url).get().build()
            clientFor(route).newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ApiException("artifact: ${resp.code}", resp.code)
                }
                if (resp.body == null) {
                    throw IllegalStateException("artifact 响应没有内容")
                }
                val declared = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (declared > maxBytes) {
                    throw IllegalStateException("文件超过 ${maxBytes shr 20} MiB 上限，拒绝下载不完整的文件")
                }
                val bytes = readLimited(resp.body!!.byteStream(), maxBytes, "文件")
                bytes to (resp.header("Content-Type") ?: "")
            }
        }

    /**
     * Streams an artifact straight to [target] under the same bounded
     * accounting (A14 share path). On any failure the partial target is
     * deleted by the caller-visible contract here: this function removes
     * [target] itself before rethrowing, so a partial file is never
     * mistaken for a successful share. Returns bytes written.
     */
    suspend fun fetchArtifactToFile(
        source: Source,
        cid: String,
        relPath: String,
        thumb: Int,
        target: File,
        maxBytes: Long = maxArtifactBytes
    ): Long = withContext(Dispatchers.IO) {
        val route = select()
        val url = buildUrl(route, artifactSegments(cid, relPath), artifactQuery(source, thumb))
        val request = Request.Builder().url(url).get().build()
        try {
            clientFor(route).newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) {
                    throw ApiException("artifact: ${resp.code}", resp.code)
                }
                val body = resp.body ?: throw IllegalStateException("artifact 响应没有内容")
                val declared = resp.header("Content-Length")?.toLongOrNull() ?: -1L
                if (declared > maxBytes) {
                    throw IllegalStateException("文件超过 ${maxBytes shr 20} MiB 上限，拒绝下载不完整的文件")
                }
                var total = 0L
                val buffer = ByteArray(16 * 1024)
                val input = body.byteStream()
                FileOutputStream(target).use { out ->
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) {
                            throw IllegalStateException("文件超过 ${maxBytes shr 20} MiB 上限，已停止下载")
                        }
                        out.write(buffer, 0, n)
                    }
                }
                total
            }
        } catch (e: Exception) {
            runCatching { target.delete() }
            throw e
        }
    }

    private fun mimeForName(filename: String): String {
        val lower = filename.lowercase()
        return when {
            lower.endsWith(".png") -> "image/png"
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") -> "image/jpeg"
            lower.endsWith(".webp") -> "image/webp"
            lower.endsWith(".gif") -> "image/gif"
            lower.endsWith(".md") || lower.endsWith(".markdown") -> "text/markdown"
            lower.endsWith(".html") -> "text/html"
            lower.endsWith(".txt") -> "text/plain"
            else -> "application/octet-stream"
        }
    }
}
