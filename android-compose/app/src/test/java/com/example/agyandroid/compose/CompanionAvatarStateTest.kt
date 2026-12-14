package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.BLINK_HOLD_MS
import com.example.agyandroid.compose.data.BLINK_MAX_MS
import com.example.agyandroid.compose.data.BLINK_MIN_MS
import com.example.agyandroid.compose.data.CompanionFrame
import com.example.agyandroid.compose.data.nextBlinkDelayMs
import com.example.agyandroid.compose.data.resolveCompanionAvatarFrame
import com.example.agyandroid.compose.data.shouldBlink
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

// Phase 10, step 10.2.2: the four-frame companion avatar state machine.
class CompanionAvatarStateTest {

    @Test
    fun pendingCardsOutrankEverything() {
        assertEquals(CompanionFrame.Alert, resolveCompanionAvatarFrame(true, true, true))
        assertEquals(CompanionFrame.Alert, resolveCompanionAvatarFrame(true, false, false))
        assertEquals(
            "a waiting card must win over a running turn",
            CompanionFrame.Alert, resolveCompanionAvatarFrame(hasPending = true, streaming = true, blinking = false)
        )
    }

    @Test
    fun streamingBeatsTheIdleBlink() {
        assertEquals(CompanionFrame.Thinking, resolveCompanionAvatarFrame(false, true, true))
        assertEquals(CompanionFrame.Thinking, resolveCompanionAvatarFrame(false, true, false))
    }

    @Test
    fun blinkingOnlyShowsInTheIdleFrame() {
        assertEquals(CompanionFrame.Blink, resolveCompanionAvatarFrame(false, false, true))
        assertEquals(CompanionFrame.Idle, resolveCompanionAvatarFrame(false, false, false))
    }

    @Test
    fun blinkTimerStopsInBackgroundAndDuringOtherFrames() {
        assertTrue(shouldBlink(foreground = true, hasPending = false, streaming = false))
        assertFalse(
            "a backgrounded home screen never blinks",
            shouldBlink(foreground = false, hasPending = false, streaming = false)
        )
        assertFalse(shouldBlink(foreground = true, hasPending = true, streaming = false))
        assertFalse(shouldBlink(foreground = true, hasPending = false, streaming = true))
    }

    @Test
    fun blinkDelayStaysInsideTheWindowAndIsDeterministic() {
        val seeds = listOf(0L, 1L, 7L, 1_000L, 12_345L, 999_999_999L, -1L, -424_242L, Long.MIN_VALUE, Long.MAX_VALUE)
        for (seed in seeds) {
            val first = nextBlinkDelayMs(seed)
            assertEquals("the same seed must give the same delay", first, nextBlinkDelayMs(seed))
            assertTrue("$seed -> $first below the window", first >= BLINK_MIN_MS)
            assertTrue("$seed -> $first above the window", first <= BLINK_MAX_MS)
        }
    }

    @Test
    fun blinkDelayCoversTheWholeWindow() {
        // A flat seed sweep must reach both ends, otherwise the rhythm is a
        // constant instead of the 4.2s-5.4s wobble the design asks for.
        val delays = (0L until 2_000L).map { nextBlinkDelayMs(it) }
        assertEquals("the minimum must be reachable", BLINK_MIN_MS, delays.minOrNull())
        assertTrue(
            "the top of the window must be reachable",
            (delays.maxOrNull() ?: 0L) >= BLINK_MAX_MS - 10
        )
        assertTrue("every delay fits the window", delays.all { it in BLINK_MIN_MS..BLINK_MAX_MS })
    }

    @Test
    fun blinkCadenceConstantsMatchTheDesign() {
        assertEquals(4200L, BLINK_MIN_MS)
        assertEquals(5400L, BLINK_MAX_MS)
        assertEquals(140L, BLINK_HOLD_MS)
        assertTrue(BLINK_MIN_MS < BLINK_MAX_MS)
    }
}
