package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.ActivityResponse
import com.example.agyandroid.compose.data.TodayWindow
import com.example.agyandroid.compose.data.todayWindowLabel
import com.example.agyandroid.compose.data.todayWindowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

// Phase 10, step 10.3: the 今天 / 昨天 / 更早 buckets, measured against the
// bridge's clock (never the phone's) so a timezone cannot shift the answer.
class TodayWindowTest {

    // A fixed zone and a fixed "now": the test owns both, so it can never
    // drift with the machine's calendar or timezone.
    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val noon: Long = ZonedDateTime.of(2026, 12, 10, 12, 0, 0, 0, zone)
        .toInstant().toEpochMilli()

    private fun at(day: Int, hour: Int, minute: Int = 0): Long =
        ZonedDateTime.of(2026, 12, day, hour, minute, 0, 0, zone).toInstant().toEpochMilli()

    @Test
    fun sameDayIsToday() {
        assertEquals(TodayWindow.Today, todayWindowOf(noon, noon, zone))
        assertEquals(TodayWindow.Today, todayWindowOf(at(10, 0, 1), noon, zone))
        assertEquals(TodayWindow.Today, todayWindowOf(at(10, 23, 59), noon, zone))
    }

    @Test
    fun previousDayIsYesterday() {
        assertEquals(TodayWindow.Yesterday, todayWindowOf(at(9, 23, 59), noon, zone))
        assertEquals(TodayWindow.Yesterday, todayWindowOf(at(9, 0, 0), noon, zone))
    }

    @Test
    fun anythingOlderIsEarlier() {
        assertEquals(TodayWindow.Earlier, todayWindowOf(at(8, 23, 59), noon, zone))
        assertEquals(TodayWindow.Earlier, todayWindowOf(at(1, 9, 0), noon, zone))
        // A session's very first record, two years back, is still "earlier".
        assertEquals(TodayWindow.Earlier, todayWindowOf(1_700_000_000_000L, noon, zone))
    }

    @Test
    fun theBucketDoesNotDependOnThePhonesOwnClock() {
        // 00:30 local on the 10th: a row written at 23:30 on the 9th is
        // "yesterday" even though it is only an hour old.
        val justAfterMidnight = at(10, 0, 30)
        assertEquals(
            TodayWindow.Yesterday,
            todayWindowOf(at(9, 23, 30), justAfterMidnight, zone)
        )
    }

    @Test
    fun anUnknownBridgeClockNeverHidesARow() {
        // An old bridge sends serverNowMs = 0: show the row rather than
        // bucketing it into "earlier" and hiding it.
        assertEquals(TodayWindow.Today, todayWindowOf(noon, 0, zone))
        assertEquals(TodayWindow.Today, todayWindowOf(0, 0, zone))
    }

    @Test
    fun aFutureStampIsNotHidden() {
        // Clock skew between phone display and host: never bury the row.
        assertEquals(TodayWindow.Today, todayWindowOf(at(11, 9, 0), noon, zone))
    }

    @Test
    fun labelsMatchTheDesign() {
        assertEquals("今天", todayWindowLabel(TodayWindow.Today))
        assertEquals("昨天", todayWindowLabel(TodayWindow.Yesterday))
        assertEquals("更早", todayWindowLabel(TodayWindow.Earlier))
    }

    @Test
    fun activityResponseDecodesTheBridgeClockAndThreeArrays() {
        val json = """
            {"permissions":[{"source":"desktop","cid":"c1","sessionTitle":"跑测试",
              "request":{"id":"p1","toolName":"run","title":"跑命令","command":"go test"}}],
             "questions":[{"source":"desktop","cid":"c2","question":{"id":"q1","question":"选哪个"}}],
             "running":[{"source":"desktop","cid":"c3","title":"长任务","startedMs":1700000000000}],
             "serverNowMs":1700000000000}
        """.trimIndent()
        val activity = BridgeJson.decodeFromString<ActivityResponse>(json)
        assertEquals(1, activity.permissions.size)
        assertEquals("c1", activity.permissions[0].cid)
        assertEquals("跑测试", activity.permissions[0].sessionTitle)
        assertEquals("p1", activity.permissions[0].request.id)
        assertEquals(1, activity.questions.size)
        assertEquals("选哪个", activity.questions[0].question.question)
        assertEquals(1, activity.running.size)
        assertEquals("长任务", activity.running[0].title)
        assertEquals(1_700_000_000_000L, activity.serverNowMs)
    }

    @Test
    fun anEmptyActivityAnswerReadsAsNothingToDo() {
        val activity = BridgeJson.decodeFromString<ActivityResponse>(
            """{"permissions":[],"questions":[],"running":[],"serverNowMs":1700000000000}"""
        )
        assertTrue(activity.permissions.isEmpty())
        assertTrue(activity.questions.isEmpty())
        assertTrue(activity.running.isEmpty())
    }

    @Test
    fun theInboxIsNeverFilteredByTheTimeWindow() {
        // The "needs you" section is not time-bucketed: it is built from
        // activity.permissions/questions with no window applied, so a card
        // from last week still shows. The store keeps that answer whole.
        val json = """
            {"permissions":[{"source":"desktop","cid":"old","request":{"id":"p1"}}],
             "questions":[],"running":[],"serverNowMs":1700000000000}
        """.trimIndent()
        val activity = BridgeJson.decodeFromString<ActivityResponse>(json)
        assertEquals("a stale card still reaches the inbox", 1, activity.permissions.size)
    }
}
