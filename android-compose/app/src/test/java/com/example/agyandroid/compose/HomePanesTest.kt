package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.ContextStats
import com.example.agyandroid.compose.data.QuotaWindow
import com.example.agyandroid.compose.data.RunningSessionItem
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.TodayWindow
import com.example.agyandroid.compose.data.todayWindowOf
import com.example.agyandroid.compose.ui.activityRowSubtitle
import com.example.agyandroid.compose.ui.commandPreviewTruncated
import com.example.agyandroid.compose.ui.contextLimitOf
import com.example.agyandroid.compose.ui.contextUsageFraction
import com.example.agyandroid.compose.ui.contextUsageLabel
import com.example.agyandroid.compose.ui.hitRateLabel
import com.example.agyandroid.compose.ui.hostStateLabel
import com.example.agyandroid.compose.ui.keepAliveLabel
import com.example.agyandroid.compose.ui.monitorTargetTag
import com.example.agyandroid.compose.ui.pendingBadgeLabel
import com.example.agyandroid.compose.ui.permissionCardTitle
import com.example.agyandroid.compose.ui.questionCardTitle
import com.example.agyandroid.compose.ui.quotaResetLabel
import com.example.agyandroid.compose.ui.runningSubtitle
import com.example.agyandroid.compose.ui.todayDateLabel
import com.example.agyandroid.compose.ui.todaySubtitle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

// Phase 10, steps 10.3 / 10.4: the wording and the arithmetic behind 今日
// and 监控. Everything here is a pure function of the host's own numbers, so
// a formatting change can be reviewed instead of eyeballed on a phone.
class HomePanesTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    private fun ctx(
        lastCtx: Int = 164_100,
        limit: Int = 512_000,
        usagePct: Double = 32.0,
        cacheSharePct: Double = 24.0
    ) = ContextStats(
        lastCtx = lastCtx,
        limit = limit,
        usagePct = usagePct,
        cacheSharePct = cacheSharePct,
        // The host reports the hop's hit rate already as a percentage.
        lastHitRate = 97.9
    )

    private fun mainSource(relPath: String): String =
        File("src/main/java/com/example/agyandroid/compose/$relPath").readText()

    // -- 今日 header (10.3) --------------------------------------------------

    @Test
    fun theHeadlineCountsEveryWaitingCardAndEveryRunningTurn() {
        assertEquals("1 件等你处理 · 1 个进行中 · 3 个今日活跃", todaySubtitle(1, 1, 3))
        assertEquals("0 件等你处理 · 0 个进行中 · 0 个今日活跃", todaySubtitle(0, 0, 0))
        assertEquals("12 件等你处理 · 4 个进行中 · 7 个今日活跃", todaySubtitle(12, 4, 7))
    }

    @Test
    fun theDateComesFromTheHostsClock() {
        // 2026-12-10 is a Thursday.
        assertEquals("12月10日 周四", todayDateLabel(at(10, 9), zone))
        assertEquals("12月11日 周五", todayDateLabel(at(11, 23, 59), zone))
        assertEquals("1月1日 周四", todayDateLabel(ZonedDateTime.of(2026, 1, 1, 0, 0, 0, 0, zone)
            .toInstant().toEpochMilli(), zone))
    }

    @Test
    fun aMissingHostClockFallsBackToThePhonesOwn() {
        val fallback = at(10, 12)
        assertEquals("12月10日 周四", todayDateLabel(serverNowMs = 0, zone = zone, fallbackNowMs = fallback))
    }

    @Test
    fun pendingCardsAreNeverFilteredByTheTimeWindow() {
        // 需要你处理 is pinned above the range filter: the pending lists must
        // never be passed through the window predicate, or picking 昨天
        // would silently hide a card that still blocks the host.
        val pane = mainSource("ui/HomeTodayPane.kt")
        assertFalse("pending permissions must not be time-filtered", pane.contains("permissions.filter"))
        assertFalse("pending questions must not be time-filtered", pane.contains("questions.filter"))
        assertTrue("the activity list is the filtered one", pane.contains("visibleRows"))
        assertTrue("the pending section is unconditional", pane.contains("if (pendingCount > 0)"))
    }

    @Test
    fun theInboxStandsInForABridgeWithoutTheAggregate() {
        // Until /api/v1/activity answers, the cards the subscribed sessions
        // already pushed are what the inbox shows, so it can never be
        // emptier than the 今日 badge.
        val pane = mainSource("ui/HomeTodayPane.kt")
        assertTrue("pending permissions fall back to the store", pane.contains("state.perms.values"))
        assertTrue("pending questions fall back to the store", pane.contains("state.quests.values"))
        val home = mainSource("ui/HomeScreen.kt")
        assertTrue("the badge counts every source", home.contains("controller.pendingCount()"))
    }

    @Test
    fun theThreeTimeWindowsMatchTheSharedBuckets() {
        val noon = at(10, 12)
        assertEquals(TodayWindow.Today, todayWindowOf(at(10, 8), noon, zone))
        assertEquals(TodayWindow.Yesterday, todayWindowOf(at(9, 23), noon, zone))
        assertEquals(TodayWindow.Earlier, todayWindowOf(at(1, 8), noon, zone))
    }

    // -- pending cards (10.3) ----------------------------------------------

    @Test
    fun theBadgeStaysTightWhateverTheBacklog() {
        assertEquals("", pendingBadgeLabel(0))
        assertEquals("", pendingBadgeLabel(-3))
        assertEquals("1", pendingBadgeLabel(1))
        assertEquals("99", pendingBadgeLabel(99))
        assertEquals("99+", pendingBadgeLabel(100))
    }

    @Test
    fun theCardTitlesNameTheToolWhenThereIsOne() {
        assertEquals("允许执行命令 · run_command", permissionCardTitle("run_command"))
        assertEquals("允许执行命令", permissionCardTitle(""))
        assertEquals("选一个目录", questionCardTitle("选一个目录"))
        assertEquals("需要你回答", questionCardTitle("   "))
    }

    @Test
    fun aLongCommandSaysSoInsteadOfPretendingItIsWhole() {
        assertFalse(commandPreviewTruncated(""))
        assertFalse(commandPreviewTruncated("go test ./..."))
        assertFalse(commandPreviewTruncated((1..5).joinToString("\n") { "line $it" }))
        assertTrue("six short lines overflow five", commandPreviewTruncated((1..6).joinToString("\n") { "l$it" }))
        assertTrue(
            "one very long line wraps past five rows",
            commandPreviewTruncated("x".repeat(40 * 6))
        )
    }

    @Test
    fun aRowSubtitleNamesTheSourceAndTheDirectory() {
        val noon = at(10, 12)
        val sub = activityRowSubtitle(
            updatedMs = at(10, 11, 55),
            serverNowMs = noon,
            source = Source.Desktop,
            cwd = "C:\\work\\agy-android",
            running = false
        )
        assertTrue("the age comes first: $sub", sub.startsWith("5 分钟前"))
        assertTrue("the source is named: $sub", sub.contains("桌面端"))
        assertTrue("the folder is named: $sub", sub.endsWith("agy-android"))

        val running = activityRowSubtitle(
            updatedMs = at(10, 11, 55),
            serverNowMs = noon,
            source = Source.Desktop,
            cwd = "",
            running = true
        )
        assertTrue("a running row says so: $running", running.startsWith("工作中…"))
        assertFalse("a running row has no age: $running", running.contains("分钟前"))
    }

    // -- 监控 (10.4) -------------------------------------------------------

    @Test
    fun theContextBarFallsBackToThe512kWindow() {
        assertEquals(512_000, contextLimitOf(ctx(limit = 0)))
        assertEquals(1_000_000, contextLimitOf(ctx(limit = 1_000_000)))
        assertEquals(0.32f, contextUsageFraction(ctx()), 0.001f)
        assertEquals(1f, contextUsageFraction(ctx(usagePct = 140.0)), 0.001f)
        assertEquals("164.1K / 512.0K 参考线", contextUsageLabel(ctx()))
        assertEquals("164.1K / 1.00M 参考线", contextUsageLabel(ctx(limit = 1_000_000)))
    }

    @Test
    fun theHitBadgeSaysWarmupBeforeItSaysANumber() {
        assertEquals("预热中", hitRateLabel(ctx().copy(warmup = true)))
        assertEquals("97.9%", hitRateLabel(ctx()))
    }

    @Test
    fun theContextCardSaysWhichConversationItDescribes() {
        assertEquals("desktop · 11111111", monitorTargetTag("desktop", "11111111-aaaa-bbbb"))
        assertEquals("desktop · abc", monitorTargetTag("desktop", "abc"))
        assertEquals("", monitorTargetTag("", ""))
    }

    @Test
    fun theHostCardReportsBothBackgroundGates() {
        assertEquals("已连接 · 公网", hostStateLabel(online = true, route = "公网"))
        assertEquals("已连接", hostStateLabel(online = true, route = ""))
        assertEquals("未连接", hostStateLabel(online = false, route = "公网"))
        assertEquals("后台保活运行中", keepAliveLabel(keepAliveRunning = true, batteryExempt = true))
        assertEquals("保活运行中 · 电池未放行", keepAliveLabel(true, false))
        assertEquals("保活未运行 · 电池已放行", keepAliveLabel(false, true))
        assertEquals("保活未运行 · 电池未放行", keepAliveLabel(false, false))
    }

    @Test
    fun quotaResetsReadAsTimeLeft() {
        val now = at(10, 12)
        assertEquals("4 小时后重置", quotaResetLabel(QuotaWindow(resetAtMs = now + 4 * 3_600_000L), now))
        assertEquals("即将重置", quotaResetLabel(QuotaWindow(resetAtMs = now - 1), now))
        assertEquals("重置 明天", quotaResetLabel(QuotaWindow(resetAt = "明天"), now))
        assertEquals("3 天后重置", quotaResetLabel(QuotaWindow(resetAt = "3 天后"), now))
        assertEquals("", quotaResetLabel(null, now))
    }

    @Test
    fun aRunningTurnShowsTheElapsedTimeTheHostStamped() {
        val now = at(10, 12)
        val item = RunningSessionItem(
            source = "desktop",
            cid = "c1",
            title = "Agy CLI And Environment Setup",
            startedMs = now - 42_000
        )
        assertEquals("桌面端 · 已运行 42 秒", runningSubtitle(item, now))
        assertEquals("桌面端", runningSubtitle(item.copy(startedMs = 0), now))
        // A row carrying a stale wire source must still read 桌面端: the
        // retired value can never leak its label into the UI.
        assertEquals("桌面端 · 已运行 42 秒", runningSubtitle(item.copy(source = "cli"), now))
    }

    @Test
    fun theRunningSheetStopsThroughTheExistingCancel() {
        val sheet = mainSource("ui/RunningTasksSheet.kt")
        assertTrue("stop must use the existing cancel path", sheet.contains("controller.cancelTurn("))
        assertTrue("the empty state is spelled out", sheet.contains("没有在运行的任务"))
        assertTrue("the sheet is a 26dp sheet", sheet.contains("26.dp"))
        assertTrue("the sheet shows the host's running list", sheet.contains("activity?.running"))
    }

    @Test
    fun theMonitorPaneSharesTheCardsAndThrottles() {
        val pane = mainSource("ui/HomeMonitorPane.kt")
        assertTrue("the tab reuses the shared cards", pane.contains("MonitorContextCard("))
        assertTrue("the tab reuses the shared chart", pane.contains("MonitorTurnChartCard("))
        assertTrue("the tab reuses the shared quota card", pane.contains("MonitorQuotaCard("))
        assertTrue("the host card is shared too", pane.contains("MonitorHostCard("))
        assertTrue("the ten-second throttle is enforced", pane.contains("MONITOR_THROTTLE_MS"))
        assertTrue("a blank home falls back to the newest session", pane.contains("mostRecentSession("))
    }

    @Test
    fun theTodayPaneSubmitsThroughTheExistingApprovalPath() {
        val pane = mainSource("ui/HomeTodayPane.kt")
        assertTrue("approvals use the A07 permission reply", pane.contains("controller.replyPermission("))
        assertTrue("questions use the A07 question reply", pane.contains("controller.replyQuestion("))
        assertTrue("a queued reply shows 处理中", pane.contains("处理中…"))
        assertTrue("the card body opens the conversation", pane.contains("controller.openChat("))
        assertTrue("the preview is capped at five lines", pane.contains("maxLines = 5"))
        assertTrue("long previews point at the full command", pane.contains("点卡片看完整命令"))
    }
}
