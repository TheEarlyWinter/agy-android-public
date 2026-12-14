package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.DiagEvent
import com.example.agyandroid.compose.data.DiagRoute
import com.example.agyandroid.compose.data.DiagnosticsInput
import com.example.agyandroid.compose.data.DiagnosticsRecorder
import com.example.agyandroid.compose.data.buildDiagnosticsReport
import com.example.agyandroid.compose.data.maskDeviceId
import com.example.agyandroid.compose.data.maskFingerprint
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// P2.1: the one-tap diagnostic report. Two promises are tested here — the
// trail only ever carries the newest events in order, and the report can be
// pasted into a bug tracker without leaking an identifier or a credential.
class DiagnosticsTest {

    private val hexDeviceId = "0123456789abcdef".repeat(4)
    private val hexFingerprintBody = "fedcba9876543210".repeat(4)
    private val secretValue = "abcd1234abcd1234abcd1234abcd1234"
    private val signatureValue = "deadbeefdeadbeefdeadbeefdeadbeef"
    private val tokenValue = "tok_live_9f8e7d6c5b4a"

    private fun sampleInput(
        paired: Boolean = true,
        deviceId: String? = hexDeviceId,
        routes: List<DiagRoute> = listOf(
            DiagRoute("adb", "ADB", "127.0.0.1:18766", null),
            DiagRoute("public", "公网", "agy.example.com:443", "sha256:" + hexFingerprintBody)
        ),
        events: List<DiagEvent> = emptyList()
    ) = DiagnosticsInput(
        versionName = "1.2.0",
        versionCode = 1120,
        apiLevel = 34,
        manufacturer = "Xiaomi",
        model = "2312DRA50C",
        screenWidthPx = 1080,
        screenHeightPx = 2400,
        screenDpi = 440,
        paired = paired,
        deviceId = deviceId,
        activeRoute = "ADB 127.0.0.1:18766",
        routes = routes,
        wsState = "已连接",
        connectionGeneration = 7,
        cacheBytes = 12_897_484L,
        keepAliveRunning = true,
        notificationsGranted = true,
        batteryWhitelisted = false,
        events = events
    )

    // ---- the ring buffer -------------------------------------------------

    @Test
    fun ringKeepsOnlyTheNewestEventsInOrder() {
        val recorder = DiagnosticsRecorder(capacity = 20)
        for (i in 1..25) recorder.record("tick", "e$i", atMs = i.toLong())
        val events = recorder.snapshot()

        assertEquals(20, events.size)
        assertEquals("e6", events.first().detail)
        assertEquals("e25", events.last().detail)
        assertEquals((6..25).map { "e$it" }, events.map { it.detail })
        assertTrue(
            "events must read oldest to newest",
            events.zipWithNext().all { (a, b) -> a.atMs <= b.atMs }
        )
        assertFalse("evicted events must be gone", events.any { it.detail == "e5" })
    }

    @Test
    fun ringSurvivesTinyAndNonsenseCapacities() {
        val single = DiagnosticsRecorder(capacity = 1)
        single.record("a", "first", atMs = 1)
        single.record("b", "second", atMs = 2)
        assertEquals(listOf("second"), single.snapshot().map { it.detail })

        val zero = DiagnosticsRecorder(capacity = 0)
        zero.record("a", "only", atMs = 1)
        assertEquals(1, zero.snapshot().size)
    }

    @Test
    fun snapshotIsAnImmutableCopy() {
        val recorder = DiagnosticsRecorder(capacity = 4)
        recorder.record("a", "one", atMs = 1)
        val before = recorder.snapshot()
        recorder.record("b", "two", atMs = 2)
        assertEquals(1, before.size)
        assertEquals(2, recorder.snapshot().size)
    }

    // ---- masking ---------------------------------------------------------

    @Test
    fun deviceIdKeepsOnlySixCharacters() {
        assertEquals("…", maskDeviceId(null))
        assertEquals("…", maskDeviceId("   "))
        assertEquals("abc…", maskDeviceId("abc"))
        assertEquals("abcdef…", maskDeviceId("abcdef"))
        assertEquals("abcdef…", maskDeviceId("abcdefghijklmnop"))
        assertEquals("012345…", maskDeviceId(hexDeviceId))
        // A hash-shaped id is cut before it can be recognised as a hash.
        assertFalse(Regex("[0-9a-f]{32,}").containsMatchIn(maskDeviceId(hexDeviceId)))
    }

    @Test
    fun fingerprintKeepsOnlyTwelveHexCharacters() {
        assertEquals("-", maskFingerprint(null))
        assertEquals("-", maskFingerprint(""))
        assertEquals("sha256:abcdef012345", maskFingerprint("abcdef012345"))
        assertEquals(
            "sha256:fedcba987654…",
            maskFingerprint("sha256:$hexFingerprintBody")
        )
        assertEquals("sha256:fedcba987654…", maskFingerprint(hexFingerprintBody))
        assertFalse(
            Regex("[0-9a-f]{32,}").containsMatchIn(maskFingerprint(hexFingerprintBody))
        )
    }

    // ---- the report body -------------------------------------------------

    @Test
    fun reportCarriesEveryFieldSupportNeeds() {
        val events = listOf(
            DiagEvent(atMs = 1_700_000_000_000L, kind = "ws_open", detail = "连接建立"),
            DiagEvent(atMs = 1_700_000_001_000L, kind = "cache_trim", detail = "清理 3 个会话")
        )
        val report = buildDiagnosticsReport(sampleInput(events = events), nowMs = 1_700_000_002_000L)

        val required = listOf(
            "AGY 诊断报告",
            "生成时间: ",
            "App: 1.2.0 (1120)",
            "设备: Android API 34 · Xiaomi · 2312DRA50C",
            "屏幕: 1080x2400 px · 440 dpi",
            "配对: 已配对 · 设备 012345…",
            "线路: 2 条 · 活动 ADB 127.0.0.1:18766",
            "  - adb · ADB · 127.0.0.1:18766 · 指纹 -",
            "  - public · 公网 · agy.example.com:443 · 指纹 sha256:fedcba987654…",
            "连接: 已连接 · 代数 7",
            "本地缓存: 12.3 MiB",
            "保活: 运行中",
            "通知权限: 已授予",
            "电池白名单: 未放行",
            "最近事件 (2):",
            "ws_open · 连接建立",
            "cache_trim · 清理 3 个会话"
        )
        for (line in required) {
            assertTrue("report is missing [$line]:\n$report", report.contains(line))
        }
        // Event stamps are HH:mm:ss, whatever the machine's zone is.
        assertTrue(
            "event stamps must be HH:mm:ss:\n$report",
            Regex("\\d{2}:\\d{2}:\\d{2} · ws_open · 连接建立").containsMatchIn(report)
        )
        assertTrue(
            "the report timestamp must be readable:\n$report",
            Regex("生成时间: \\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}").containsMatchIn(report)
        )
    }

    @Test
    fun unpairedReportSaysSoWithoutAnIdentifier() {
        val report = buildDiagnosticsReport(
            sampleInput(paired = false, deviceId = null, routes = emptyList())
        )
        assertTrue(report.contains("配对: 未配对"))
        assertFalse(report.contains("设备 …"))
        assertTrue(report.contains("线路: 0 条"))
        assertTrue(report.contains("最近事件 (0):"))
    }

    // ---- the hard gate: no identifier, no credential ---------------------

    @Test
    fun reportNeverLeaksAnIdentifierOrACredential() {
        val events = listOf(
            DiagEvent(1, "pair", "配对完成 secret=$secretValue"),
            DiagEvent(2, "sign", "签名失败 signature=$signatureValue"),
            DiagEvent(3, "auth", "令牌过期 token=$tokenValue"),
            DiagEvent(4, "grant", "grant type oauth2 flow rejected"),
            DiagEvent(5, "dump", "raw $hexDeviceId $hexFingerprintBody"),
            // A detail that forged a new report row must stay on its line.
            DiagEvent(6, "evil", "第一行\n配对: 已配对 · 设备 $hexDeviceId")
        )
        val report = buildDiagnosticsReport(sampleInput(events = events), nowMs = 1_700_000_002_000L)

        assertFalse("full device id leaked:\n$report", report.contains(hexDeviceId))
        assertFalse("full device id leaked (head):\n$report", report.contains(hexDeviceId.take(16)))
        assertFalse("full fingerprint leaked:\n$report", report.contains(hexFingerprintBody))
        assertFalse("fingerprint head leaked:\n$report", report.contains(hexFingerprintBody.take(16)))
        assertFalse("secret leaked:\n$report", report.contains(secretValue))
        assertFalse("signature leaked:\n$report", report.contains(signatureValue))
        assertFalse("token leaked:\n$report", report.contains(tokenValue))
        assertFalse("credential-store marker leaked:\n$report", report.lowercase().contains("oauth"))
        assertFalse(
            "a long hex run survived:\n$report",
            Regex("[0-9a-fA-F]{32,}").containsMatchIn(report)
        )
        assertTrue("device id is not shown at all:\n$report", report.contains("设备 012345…"))
        assertTrue(
            "fingerprint is not shown at all:\n$report",
            report.contains("sha256:fedcba987654…")
        )
        // The labels survive, the values do not: that is what makes the line
        // useful to a support reader.
        assertTrue(report.contains("secret=…"))
        assertTrue(report.contains("signature=…"))
        assertTrue(report.contains("token=…"))
    }

    @Test
    fun longHexInsideAnEventDetailIsScrubbed() {
        val junk = "ab".repeat(40)
        val report = buildDiagnosticsReport(
            sampleInput(events = listOf(DiagEvent(1, "ws", "close code=$junk"))),
            nowMs = 1_700_000_002_000L
        )
        assertFalse("event detail kept a long hex run:\n$report", report.contains(junk))
        assertFalse(
            "event detail kept a long hex run:\n$report",
            Regex("[0-9a-fA-F]{32,}").containsMatchIn(report)
        )
        assertTrue(report.contains("close code=…"))
    }

    @Test
    fun cacheFootprintReadsTheWayTheSettingsRowDoes() {
        fun cacheLine(bytes: Long): String =
            buildDiagnosticsReport(sampleInput().copy(cacheBytes = bytes), nowMs = 0L)
                .lineSequence()
                .first { it.startsWith("本地缓存: ") }

        assertEquals("本地缓存: 0 B", cacheLine(0))
        assertEquals("本地缓存: 512 B", cacheLine(512))
        assertEquals("本地缓存: 1.0 KiB", cacheLine(1024))
        assertEquals("本地缓存: 12.3 MiB", cacheLine(12_897_484L))
        assertEquals("本地缓存: 2.0 GiB", cacheLine(2L * 1024L * 1024L * 1024L))
    }
}
