package com.example.agyandroid.compose.data

// Phase 10, step 10.2.2: the companion avatar's four frames and the pure
// state machine that picks one. Kept free of Android so the priority order
// and the blink cadence are pinned by plain JVM tests — the composable only
// draws whatever frame this returns.

/** The four built-in companion frames (transparent, zero-drift art). */
enum class CompanionFrame { Idle, Blink, Thinking, Alert }

/**
 * Alert (something waits for the user, anywhere) outranks Thinking (the home
 * conversation is streaming), which outranks Blink (the idle animation),
 * which outranks Idle. A pending card therefore always wins over a running
 * turn: the user is the bottleneck, and the avatar should say so.
 */
fun resolveCompanionAvatarFrame(
    hasPending: Boolean,
    streaming: Boolean,
    blinking: Boolean
): CompanionFrame = when {
    hasPending -> CompanionFrame.Alert
    streaming -> CompanionFrame.Thinking
    blinking -> CompanionFrame.Blink
    else -> CompanionFrame.Idle
}

/**
 * Whether the idle blink timer should even be armed: only in the foreground,
 * and only while nothing else owns the frame. A backgrounded home screen or
 * a streaming turn keeps the timer stopped, so the avatar costs no redraws.
 */
fun shouldBlink(foreground: Boolean, hasPending: Boolean, streaming: Boolean): Boolean =
    foreground && !hasPending && !streaming

/** Random blink interval bounds: the avatar blinks every 4.2s–5.4s. */
const val BLINK_MIN_MS = 4200L
const val BLINK_MAX_MS = 5400L

/** How long the blink frame is held before returning to Idle. */
const val BLINK_HOLD_MS = 140L

/**
 * The next blink delay for one seed, always inside
 * [BLINK_MIN_MS]..[BLINK_MAX_MS]. Deterministic for a given seed so the
 * cadence can be asserted; callers pass something like
 * System.nanoTime() to get an uneven, natural rhythm.
 */
fun nextBlinkDelayMs(seed: Long): Long {
    val span = BLINK_MAX_MS - BLINK_MIN_MS + 1
    // Floor-mod keeps a negative seed inside the range instead of
    // collapsing it to the minimum.
    return BLINK_MIN_MS + Math.floorMod(seed, span)
}
