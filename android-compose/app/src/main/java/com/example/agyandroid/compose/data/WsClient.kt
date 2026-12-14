package com.example.agyandroid.compose.data

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener

/** How the live channel is doing, which the chat header and banner show. */
enum class ConnState(val label: String) {
    Offline("未连接"),
    Connecting("连接中"),
    Online("已连接"),
    Reconnecting("重连中")
}

/**
 * Merges consecutive text/thought deltas of one message into single
 * deliveries every 16 ms (or 4 KiB sooner). Everything else flushes pending
 * deltas first and goes out immediately, in order — streamed words never
 * repaint more than once per frame budget.
 */
class DeltaCoalescer(
    private val flush: (ServerFrame) -> Unit,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val windowMs: Long = 16,
    private val maxBytes: Int = 4096
) {
    private data class Accum(var frame: ServerFrame, var delta: String = "", var bytes: Int = 0, var sinceMs: Long = 0)

    private val lock = Any()
    private val batch = LinkedHashMap<String, Accum>()

    private fun keyOf(f: ServerFrame): String = "${f.source}|${f.cid}|${f.messageId}|${f.type}"

    private fun isDelta(type: String): Boolean =
        type == SERVER_TEXT_DELTA || type == SERVER_THOUGHT_DELTA

    fun deliver(frame: ServerFrame) {
        synchronized(lock) {
            if (!isDelta(frame.type)) {
                flushAllLocked()
                flush(frame)
                return
            }
            val key = keyOf(frame)
            val accum = batch.getOrPut(key) { Accum(frame, sinceMs = nowMs()) }
            accum.delta += frame.delta
            accum.bytes += frame.delta.toByteArray(Charsets.UTF_8).size
            if (accum.bytes >= maxBytes) {
                flushKeyLocked(key)
            }
        }
    }

    fun tick() {
        synchronized(lock) {
            val now = nowMs()
            val due = batch.entries.filter { now - it.value.sinceMs >= windowMs }.map { it.key }
            due.forEach { flushKeyLocked(it) }
        }
    }

    fun flushAll() {
        synchronized(lock) { flushAllLocked() }
    }

    private fun flushAllLocked() {
        batch.keys.toList().forEach { flushKeyLocked(it) }
    }

    private fun flushKeyLocked(key: String) {
        val accum = batch.remove(key) ?: return
        flush(accum.frame.copy(delta = accum.delta))
    }
}

/**
 * The live channel to the bridge: signed handshake through the same pinned
 * client as REST, exponential-backoff reconnect (500 ms doubling to 30 s),
 * re-subscribe after every connect, and 16 ms delta coalescing into the
 * store. A dropped connection flushes pending deltas before unwinding so
 * the last window of words is never eaten.
 */
class BridgeWs(
    private val api: BridgeApi,
    private val signer: Signer,
    private val scope: CoroutineScope
) {
    private val _state = MutableStateFlow(ConnState.Offline)
    val state: StateFlow<ConnState> = _state.asStateFlow()

    @Volatile
    var lastError: Throwable? = null
        private set

    /**
     * Delivered on the socket reader coroutine; the store is thread-safe.
     * The [Long] is the connection generation the frame was received
     * under (A16 round 3): frames flushed by a dying socket after an
     * identity switch carry the OLD generation and must be dropped by
     * the receiver, never applied to the new identity.
     */
    @Volatile
    var onFrame: ((Long, ServerFrame) -> Unit)? = null

    /**
     * Per-connection context (A16 round 4): generation and identity are
     * fixed in THIS object at socket creation. A dying old connection's
     * flush/failure paths capture their own context instance — they can
     * never read a shared field a newer connection has since stamped,
     * and they only clear shared state when they still own it.
     */
    private class SessionCtx {
        @Volatile
        var generation: Long = 0
    }

    @Volatile
    private var activeSession: SessionCtx? = null

    private val lifecycleLock = Any()
    private var loopGeneration = 0L

    /** The conversation to re-subscribe after every (re)connect. */
    @Volatile
    var subscribeSource: Source? = null

    @Volatile
    var subscribeCid: String = ""

    private var job: Job? = null

    @Volatile
    private var socket: WebSocket? = null

    @Volatile
    private var closing = false

    fun connected(): Boolean = socket != null && _state.value == ConnState.Online

    /**
     * Bumped on every successful handshake. A history response fetched
     * under an older generation must not overwrite state that arrived
     * over a newer connection (A04).
     */
    @Volatile
    private var connGeneration = 0L

    fun connectionGeneration(): Long = connGeneration

    fun start() = synchronized(lifecycleLock) {
        stopLocked()
        closing = false
        val generation = loopGeneration
        job = scope.launch(Dispatchers.IO) { runLoop(generation) }
    }

    /** Forgets the reconnect re-subscribe target (identity wipe). */
    fun clearSubscribeTarget() {
        subscribeSource = null
        subscribeCid = ""
    }

    fun stop() = synchronized(lifecycleLock) { stopLocked() }

    private fun stopLocked() {
        loopGeneration++
        activeSession = null
        closing = true
        connGeneration++
        val s = socket
        socket = null
        s?.close(1000, "收到取消")
        job?.cancel()
        job = null
        setState(ConnState.Offline)
    }

    /** Drops the live connection (network change); the loop reconnects. */
    fun disconnect() = synchronized(lifecycleLock) {
        val s = socket
        socket = null
        connGeneration++
        s?.cancel()
        if (!closing) setState(ConnState.Reconnecting)
    }

    private fun setState(newState: ConnState) {
        _state.value = newState
    }

    private fun backoffMs(attempt: Int): Long {
        var delayMs = 500L
        repeat((attempt - 1).coerceAtLeast(0)) {
            delayMs = (delayMs * 2).coerceAtMost(30_000L)
        }
        return delayMs.coerceAtMost(30_000L)
    }

    private suspend fun runLoop(generation: Long) {
        var attempt = 0
        while (true) {
            val ctx = synchronized(lifecycleLock) {
                if (closing || generation != loopGeneration) return
                SessionCtx().also {
                    activeSession = it
                    setState(if (attempt == 0) ConnState.Connecting else ConnState.Reconnecting)
                }
            }
            try {
                session(ctx)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                synchronized(lifecycleLock) {
                    if (generation == loopGeneration && !closing) lastError = e
                }
            }
            synchronized(lifecycleLock) {
                if (closing || generation != loopGeneration) return
                setState(ConnState.Reconnecting)
            }
            delay(backoffMs(++attempt))
        }
    }

    private sealed interface SocketEvent {
        data object Open : SocketEvent
        data class Text(val text: String) : SocketEvent
        data class Failed(val error: Throwable) : SocketEvent
    }

    private suspend fun session(ctx: SessionCtx) {
        val route = api.select()
        val endpoint = wsUrl(route.baseUrl)
        val headers = signer.headers("GET", "/api/v1/ws", ByteArray(0))
        val requestBuilder = Request.Builder().url(endpoint)
        headers.forEach { (name, value) -> requestBuilder.header(name, value) }
        val events = Channel<SocketEvent>(Channel.UNLIMITED)
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                events.trySend(SocketEvent.Open)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                events.trySend(SocketEvent.Text(text))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                events.trySend(SocketEvent.Failed(t))
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                events.trySend(SocketEvent.Failed(IllegalStateException("连接已关闭 ($code)")))
            }
        }
        val client = api.clientFor(route)
        val ws = client.newWebSocket(requestBuilder.build(), listener)
        synchronized(lifecycleLock) {
            if (activeSession !== ctx || closing) {
                ws.cancel()
                events.close()
                return
            }
            socket = ws
        }

        val coalescer = DeltaCoalescer(flush = { frame -> onFrame?.invoke(ctx.generation, frame) })
        val ticker = scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(8)
                coalescer.tick()
            }
        }
        try {
            for (event in events) {
                when (event) {
                    SocketEvent.Open -> synchronized(lifecycleLock) {
                        if (activeSession !== ctx || socket !== ws || closing) return
                        connGeneration++
                        ctx.generation = connGeneration
                        setState(ConnState.Online)
                        val src = subscribeSource
                        val cid = subscribeCid
                        if (src != null && cid.isNotEmpty()) {
                            runCatching { sendFrame(ClientFrame(type = CLIENT_SUBSCRIBE, source = src.wire, cid = cid)) }
                        }
                    }
                    is SocketEvent.Text -> {
                        val frame = runCatching {
                            BridgeJson.decodeFromString<ServerFrame>(event.text)
                        }.getOrNull() ?: continue
                        coalescer.deliver(frame)
                    }
                    is SocketEvent.Failed -> {
                        coalescer.flushAll()
                        throw event.error
                    }
                }
            }
        } finally {
            ticker.cancel()
            coalescer.flushAll()
            synchronized(lifecycleLock) {
                if (socket === ws) socket = null
                if (activeSession === ctx) activeSession = null
            }
            events.close()
            ws.cancel()
        }
    }

    /**
     * Writes one frame now; fails loudly when the connection is down,
     * the handshake has not completed, or OkHttp refuses the frame
     * (send() == false). Callers must not treat a failed write as sent:
     * drafts, attachments and optimistic echoes depend on it (A06).
     * Returns true only when the frame was queued by the transport.
     */
    fun sendFrame(frame: ClientFrame): Boolean {
        val ws = socket ?: throw IllegalStateException("未连接")
        checkCanSend(_state.value)
        val text = BridgeJson.encodeToString(ClientFrame.serializer(), frame)
        if (!ws.send(text)) throw IllegalStateException("发送队列已满或连接正在关闭")
        return true
    }

    fun sendPrompt(
        source: Source, cid: String, text: String, images: List<String>?,
        force: Boolean = false, clientMessageId: String = ""
    ): Boolean = sendFrame(
        ClientFrame(
            type = CLIENT_PROMPT, source = source.wire, cid = cid, text = text,
            images = images, force = force, clientMessageId = clientMessageId
        )
    )

    fun sendSteer(
        source: Source, cid: String, text: String,
        force: Boolean = false, clientMessageId: String = ""
    ): Boolean = sendFrame(
        ClientFrame(
            type = CLIENT_STEER, source = source.wire, cid = cid, text = text,
            force = force, clientMessageId = clientMessageId
        )
    )

    fun cancel(source: Source, cid: String): Boolean =
        sendFrame(ClientFrame(type = CLIENT_CANCEL, source = source.wire, cid = cid))

    fun subscribe(source: Source, cid: String) {
        subscribeSource = source
        subscribeCid = cid
        if (connected()) {
            sendFrame(ClientFrame(type = CLIENT_SUBSCRIBE, source = source.wire, cid = cid))
        }
    }

    /**
     * Phase 8: leaving the chat page unsubscribes, so the bridge drops its
     * 1.5s watcher for this session instead of leaking pollers per visit.
     * Also forgets the reconnect target when it was this conversation.
     */
    fun unsubscribe(source: Source, cid: String) {
        if (subscribeSource == source && subscribeCid == cid) {
            subscribeSource = null
            subscribeCid = ""
        }
        if (connected()) {
            sendFrame(ClientFrame(type = CLIENT_UNSUBSCRIBE, source = source.wire, cid = cid))
        }
    }

    fun sendPermission(source: Source, cid: String, requestId: String, optionId: String, allowed: Boolean): Boolean =
        sendFrame(
            ClientFrame(
                type = CLIENT_PERMISSION_REPLY, source = source.wire, cid = cid,
                requestId = requestId, optionId = optionId, allowed = allowed
            )
        )

    fun sendQuestion(
        source: Source, cid: String, requestId: String,
        answers: List<String>, itemAnswers: Map<String, List<String>>? = null
    ): Boolean =
        sendFrame(
            ClientFrame(
                type = CLIENT_QUESTION_REPLY, source = source.wire, cid = cid,
                requestId = requestId, answers = answers, itemAnswers = itemAnswers
            )
        )
}

/** A send is legal only after the handshake completed (state Online). */
fun checkCanSend(state: ConnState) {
    check(state == ConnState.Online) {
        if (state == ConnState.Connecting) "连接尚未完成握手" else "未连接"
    }
}
