package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.executeProbeCall
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okio.Buffer
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Audit Batch 4 (A05): route health probes must propagate coroutine
 * cancellation to the underlying OkHttp call — an async enqueue whose
 * cancellation cancels the call, never a blocking execute() that holds
 * its thread until callTimeout. OkHttp 4.12's Call cannot be subclassed
 * from Kotlin tests, so these drive REAL Call objects through a gating
 * interceptor: stronger evidence, no network, no bridge involved.
 */
class ProbeCancellationTest {

    private class TrackingSource(private val delegate: Source, val broken: Boolean = false) : Source {
        @Volatile var closed = false
        override fun read(sink: Buffer, byteCount: Long): Long = if (broken) throw IOException("body") else delegate.read(sink, byteCount)
        override fun timeout(): Timeout = delegate.timeout()
        override fun close() {
            closed = true
            delegate.close()
        }
    }

    private class GateInterceptor : Interceptor {
        enum class Mode { HANG, RESPOND_OK, FAIL, BROKEN }

        @Volatile var mode: Mode = Mode.HANG
        @Volatile var callRef: Call? = null
        @Volatile var tracking: TrackingSource? = null
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun intercept(chain: Interceptor.Chain): Response {
            callRef = chain.call()
            entered.countDown()
            if (mode == Mode.HANG) {
                release.await(15, TimeUnit.SECONDS)
            }
            return when (mode) {
                Mode.FAIL -> throw IOException("boom")
                else -> {
                    val source = TrackingSource(Buffer().writeUtf8("{\"ok\":true}"), mode == Mode.BROKEN)
                    tracking = source
                    val body: ResponseBody =
                        ResponseBody.create("application/json".toMediaType(), -1L, source.buffer())
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body(body)
                        .build()
                }
            }
        }
    }

    @Test fun brokenBodyCompletesAndCloses() = runBlocking {
        val gate = GateInterceptor().apply { mode = GateInterceptor.Mode.BROKEN }
        val client = OkHttpClient.Builder().addInterceptor(gate).build()
        val result = kotlinx.coroutines.withTimeout(3000) { executeProbeCall(client.newCall(probeRequest())) }
        assertEquals("body", result.exceptionOrNull()?.message)
        assertTrue(gate.tracking?.closed == true)
    }

    private fun probeRequest() =
        Request.Builder().url("https://127.0.0.1:18766/api/v1/health").build()

    private fun awaitCondition(what: String, cond: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < deadline) {
            if (cond()) return
            Thread.sleep(5)
        }
        fail("timed out waiting for $what")
    }

    @Test
    fun probeCancellationCancelsUnderlyingCall() = runBlocking {
        val gate = GateInterceptor()
        val client = OkHttpClient.Builder().addInterceptor(gate).build()
        val call = client.newCall(probeRequest())
        val deferred = async(Dispatchers.IO) { executeProbeCall(call) }
        assertTrue("interceptor entered", gate.entered.await(5, TimeUnit.SECONDS))
        deferred.cancel()
        // Cancellation must reach the OkHttp call promptly — not after
        // any callTimeout, and without waiting for the blocked probe.
        awaitCondition("underlying call cancelled") { gate.callRef?.isCanceled() == true }
        gate.release.countDown()
        try {
            deferred.await()
            fail("cancelled probe must throw CancellationException")
        } catch (e: CancellationException) {
            // expected
        }
    }

    @Test
    fun lateResponseAfterCancellationIsClosed() = runBlocking {
        val gate = GateInterceptor()
        val client = OkHttpClient.Builder().addInterceptor(gate).build()
        val call = client.newCall(probeRequest())
        val deferred = async(Dispatchers.IO) { executeProbeCall(call) }
        assertTrue(gate.entered.await(5, TimeUnit.SECONDS))
        deferred.cancel()
        awaitCondition("underlying call cancelled") { gate.callRef?.isCanceled() == true }
        try {
            deferred.await()
            fail("cancelled probe must throw CancellationException")
        } catch (e: CancellationException) {
            // expected
        }
        // The transport now produces a perfectly good 200 response, late:
        // it must be discarded/closed, never delivered to the dead probe.
        gate.mode = GateInterceptor.Mode.RESPOND_OK
        gate.release.countDown()
        awaitCondition("late response body closed") { gate.tracking?.closed == true }
    }

    @Test
    fun probeSuccessConsumesAndClosesBody() = runBlocking {
        val gate = GateInterceptor().apply { mode = GateInterceptor.Mode.RESPOND_OK }
        val client = OkHttpClient.Builder().addInterceptor(gate).build()
        val result = executeProbeCall(client.newCall(probeRequest()))
        assertTrue(result.isSuccess)
        assertTrue("response body must be closed after reading", gate.tracking?.closed == true)
    }

    @Test
    fun probeFailureIsCapturedOnce() = runBlocking {
        val gate = GateInterceptor().apply { mode = GateInterceptor.Mode.FAIL }
        val client = OkHttpClient.Builder().addInterceptor(gate).build()
        val result = executeProbeCall(client.newCall(probeRequest()))
        assertTrue(result.isFailure)
        assertEquals("boom", result.exceptionOrNull()?.message)
    }

    @Test
    fun fastWinnerCancelsSlowProbeImmediately() = runBlocking {
        val fastGate = GateInterceptor().apply { mode = GateInterceptor.Mode.RESPOND_OK }
        val slowGate = GateInterceptor()
        val fastClient = OkHttpClient.Builder().addInterceptor(fastGate).build()
        val slowClient = OkHttpClient.Builder().addInterceptor(slowGate).build()
        val fast = async(Dispatchers.IO) { executeProbeCall(fastClient.newCall(probeRequest())) }
        val slow = async(Dispatchers.IO) { executeProbeCall(slowClient.newCall(probeRequest())) }
        assertTrue(fast.await().isSuccess)
        slow.cancel()
        awaitCondition("slow probe call cancelled") { slowGate.callRef?.isCanceled() == true }
        slowGate.release.countDown()
        try {
            slow.await()
            fail("slow probe must be cancelled")
        } catch (e: CancellationException) {
            // expected
        }
    }

    @Test
    fun lockedRouteDoesNotSilentlyFallback() {
        // The locked-line path in ApiClient.select must still probe only
        // the locked target and fail loudly (unchanged by A05), now
        // through the async executor.
        val api = File("src/main/java/com/example/agyandroid/compose/data/ApiClient.kt")
            .readText()
            .replace("\r\n", "\n")
        assertTrue(api.contains("锁定的线路"))
        assertTrue(api.contains("probeFunc.probe(target)"))
        assertTrue(api.contains("executeProbeCall("))
        val probeBody = api.substringAfter("private val probeFunc")
            .substringBefore("suspend fun select(")
        assertFalse("probe must enqueue async, never blocking execute()", probeBody.contains(".execute()"))
    }
}
