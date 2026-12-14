package com.example.agyandroid.compose.ui

/**
 * The chat stream's strict end-of-list rule and follow policy (v1.1.1).
 *
 * The list is reverse-laid-out, so index 0 is the newest row. A reader is
 * truly at the end only when that row is fully showing: first visible item
 * is index 0 AND its scroll offset is within [AT_END_MAX_OFFSET] px. Any
 * looser test (for example "within a few rows of the tail") misjudges a
 * single long reply that fills several screens, steals the reader's place
 * mid-scroll, and clears the new-messages pill too early.
 *
 * Pure and Compose-free so JVM unit tests can lock every branch.
 */
object ChatScrollFollowPolicy {

    /** Largest first-item scroll offset (px) that still counts as at the end. */
    const val AT_END_MAX_OFFSET: Int = 48

    fun isAtEnd(firstVisibleItemIndex: Int, firstVisibleItemScrollOffset: Int): Boolean =
        firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset <= AT_END_MAX_OFFSET

    /** A new-content signal arriving while the reader is in the chat. */
    enum class Signal {
        /** Server maxSeq advanced (history_sync, onResume, fresh tail). */
        MaxSeqAdvanced,

        /** Streamed text or thought grew. */
        StreamGrew,

        /** Tail message changed under the same seq (tool state, more text). */
        TailUpdated,

        /**
         * The same tail row changed in place but only its tool outcome
         * (running -> completed/failed) or tool output, with no new
         * readable text — the v1.3.1 same-seq update frame. It is real
         * progress, but it is not content the reader has to be shown: the
         * row is already on screen, possibly the one they are reading, so
         * this signal never moves the viewport and never lights the pill.
         */
        TailStatusOnly,

        /** Older messages prepended above: never a below-the-fold signal. */
        PrependOlder,

        /** Optimistic send rolled back: never a below-the-fold signal. */
        ExternalBusyRollback
    }

    enum class Action {
        /** Glide (or, mid-stream, jump) to the newest row. */
        FollowToBottom,

        /** Hold position; latch the floating new-messages pill. */
        ShowNewBelow,

        /** Do nothing; keep the pill state as it was. */
        None
    }

    data class Decision(val action: Action, val hasNewBelow: Boolean)

    /**
     * The follow rule: a genuine new-content signal follows only when the
     * reader was at the true end **before the rows landed** AND is not
     * mid-drag. In every other position the signal latches [hasNewBelow]
     * so the pill appears at once and stays until tapped or the reader
     * returns to the true end. Prepend and rollback signals never move
     * the reader nor the pill.
     *
     * [stickyAtEnd] is the pre-insertion position from [ChatFollowTracker],
     * not the live `atEnd`: a reverse LazyColumn keyed by stable ids
     * shifts `firstVisibleItemIndex` the moment a row is inserted at index
     * 0, so the live value reads "not at end" for a reader who never
     * moved (v1.2.0, bug 2).
     *
     * [atEnd] is the live position this frame, and it decides one case
     * [stickyAtEnd] cannot: a pinned reader whose list still reports the
     * true end while a scroll is nominally in progress is the reverse
     * list's own rubber band. There is nothing below them to be new, so the
     * answer is [Action.None] — not the "有新消息" pill flashing at someone
     * already looking at the newest row (v1.5.0).
     */
    fun decide(
        signal: Signal,
        stickyAtEnd: Boolean,
        isScrollInProgress: Boolean,
        hasNewBelow: Boolean,
        atEnd: Boolean = stickyAtEnd
    ): Decision = when (signal) {
        Signal.PrependOlder, Signal.ExternalBusyRollback, Signal.TailStatusOnly ->
            Decision(Action.None, hasNewBelow)

        Signal.MaxSeqAdvanced, Signal.StreamGrew, Signal.TailUpdated -> when {
            !stickyAtEnd -> Decision(Action.ShowNewBelow, hasNewBelow = true)
            // Pinned and at the end: either follow now, or (rubber band)
            // do nothing at all — never a pill for content already on screen.
            atEnd && isScrollInProgress -> Decision(Action.None, hasNewBelow)
            atEnd -> Decision(Action.FollowToBottom, hasNewBelow = false)
            // Pinned but the live sample says away: same as before, the
            // sample-based tracker is mid-drag.
            isScrollInProgress -> Decision(Action.ShowNewBelow, hasNewBelow = true)
            else -> Decision(Action.FollowToBottom, hasNewBelow = false)
        }
    }

    /**
     * Position bookkeeping: returning to the true end clears the pill;
     * merely being away from the end never sets it (the round down button
     * covers plain scrolling with nothing new below).
     */
    fun hasNewBelowAfterPositionChange(atEnd: Boolean, hasNewBelow: Boolean): Boolean =
        if (atEnd) false else hasNewBelow

    /** Tapping the pill follows to the bottom and clears it. */
    fun onPillTapped(): Decision = Decision(Action.FollowToBottom, hasNewBelow = false)

    /**
     * Where a nested-scroll delta came from (v1.5.0). The real Compose
     * enum lives in compose-ui; this mirror keeps the decision pure so JVM
     * tests can lock it without an Android runtime.
     */
    enum class GestureSource { UserInput, Fling, SideEffect }

    /**
     * First-pixel intent (v1.5.0). The transcript is reverse-laid-out and
     * the reader's finger dragging **down** the screen reveals older
     * messages, which the nested-scroll system reports as a positive
     * `available.y` for `UserInput`. That gesture is the reader saying
     * "stop following me" on the very first pixel — it must not wait for
     * the 48 px at-end threshold, which a streaming reply can re-cross
     * before a single frame renders.
     */
    fun isDragTowardHistory(source: GestureSource, availableY: Float): Boolean =
        source == GestureSource.UserInput && availableY > 0f

    /**
     * The gate every programmatic follow must clear immediately before it
     * touches the viewport (v1.5.0, second check). A follow coroutine is
     * launched off a state change and may start one or more frames late;
     * by then the reader may have grabbed the list, or a drag may have
     * cleared the pinned state. Both are reasons to abandon the scroll
     * rather than fight the hand. `userScrollInProgress` is only passed
     * true for a **non-programmatic** scroll, so our own in-flight glide
     * does not veto the follow that replaced it.
     */
    fun canTakeOverFollow(
        stickyAtEnd: Boolean,
        userPointerDragging: Boolean,
        userScrollInProgress: Boolean
    ): Boolean = stickyAtEnd && !userPointerDragging && !userScrollInProgress
}

/**
 * Stable-position memory for the follow policy (v1.2.0, bug 2).
 *
 * The chat list is a reverse [androidx.compose.foundation.lazy.LazyColumn]
 * bound to stable item keys. When a new row arrives it is inserted at
 * index 0, and Compose first anchors the previously visible key — which
 * pushes `firstVisibleItemIndex` from 0 to 1 (or 2 when the row is tall)
 * before any scroll-to-bottom runs. A reader who was genuinely at the end
 * therefore looks like a reader who scrolled up, and the "new messages"
 * pill flashed on every incoming message.
 *
 * This tracker keeps the position the reader chose, not the position the
 * insertion left them in:
 *
 *  - reaching the true end (`atEnd && !isScrollInProgress`) always pins
 *    [stickyAtEnd] back to true;
 *  - while a drag is in progress, leaving the end is a deliberate read-up
 *    and clears it;
 *  - once the list settles away from the end, it clears only when the
 *    deviation was NOT caused by a tail insertion this frame;
 *  - a local send re-pins it (the reader just became the author).
 *
 * Call [noteTailInsert] BEFORE sampling the position for a signal that
 * adds rows, and sample afterwards, so ordering inside one frame cannot
 * let the insertion's index jump be mistaken for a read-up.
 */
class ChatFollowTracker(initiallyAtEnd: Boolean = true) {
    var stickyAtEnd: Boolean = initiallyAtEnd
        private set

    /**
     * The reader left the tail by their own gesture (v1.4.1, fix 6.2) and
     * has not deliberately returned since. While set, a passive layout
     * frame that momentarily samples "at end" (a row resize, a key swap
     * at flushStream) must NOT re-pin the follow or clear the pill — that
     * silent re-pin was what yanked scrolled-up readers back to the
     * bottom when their turn finished. Cleared only by a deliberate
     * return: the reader's own scroll reaching the end, the pill/FAB
     * ([onLocalSend] covers both), or sending a message.
     */
    var detachedByUser: Boolean = false
        private set

    private var tailInsertPending = false

    /** A new-content signal arrived; the list is about to gain tail rows. */
    fun noteTailInsert() {
        tailInsertPending = true
    }

    /** One observation of the list's live position. */
    fun onPositionSample(
        atEnd: Boolean,
        isScrollInProgress: Boolean,
        programmaticScroll: Boolean = false
    ) {
        if (atEnd && !isScrollInProgress) {
            // A settled frame at the end re-pins — UNLESS the reader is
            // parked up-history by their own gesture (v1.4.1): layout
            // churn samples "at end" transiently all the time, and
            // honouring it would steal the reader back to the bottom.
            if (!detachedByUser) {
                stickyAtEnd = true
                tailInsertPending = false
            }
            return
        }
        if (programmaticScroll) {
            // Our own scrollToItem/animateScrollToItem(0) is in flight;
            // never mistake it for a reader drag away from the end.
            return
        }
        if (isScrollInProgress) {
            // A live drag away from the end is the reader's own choice.
            // Still-at-the-end drags (rubber band) keep the pinned state.
            if (!atEnd) {
                stickyAtEnd = false
                detachedByUser = true
            } else if (detachedByUser) {
                // The reader's own scroll (never ours: programmatic was
                // filtered above) carried them back to the true end:
                // a deliberate return, so the detach ends here.
                detachedByUser = false
                stickyAtEnd = true
            }
            tailInsertPending = false
            return
        }
        // Settled away from the end: only a tail insertion may excuse it.
        if (tailInsertPending) {
            tailInsertPending = false
            return
        }
        stickyAtEnd = false
    }

    /**
     * The reader just sent a message: they are at the end by definition,
     * and the optimistic user row + ThinkingRow were just inserted at
     * index 0 before the scroll coroutine runs.
     */
    fun onLocalSend() {
        stickyAtEnd = true
        detachedByUser = false
        tailInsertPending = true
    }

    /**
     * The reader's finger started dragging toward history (v1.5.0).
     *
     * Unconditional, threshold-free: this is fed from the nested-scroll
     * pre-scroll hook, which sees the gesture **before** the list moves a
     * pixel. It must beat every other bookkeeping path, because the whole
     * v1.4.x "streaming grabs the screen" failure was a race between a
     * drag of a few dozen pixels and a 24 ms stream frame: the sample-based
     * tracker still read "at end" (48 px tolerance) while an in-flight
     * `scrollToItem(0)` held the scroll mutex, so the pinned state never
     * cleared and the next frame yanked the reader back to index 0.
     */
    fun onUserScrollAway() {
        stickyAtEnd = false
        detachedByUser = true
        tailInsertPending = false
    }

    /**
     * A user drag or fling toward the tail finished at the end (e.g. via
     * `NestedScrollConnection.onPostFling`): deliberate return, even when
     * Compose settled `offset = 0` and `isScrollInProgress = false` on the
     * same frame before `onPositionSample` could observe both true.
     */
    fun onUserReachedEnd() {
        detachedByUser = false
        stickyAtEnd = true
        tailInsertPending = false
    }
}

/**
 * Viewport-anchor math for expand/collapse compensation (A19/A27), pure
 * so JVM tests lock the signs: the list is reverse-laid-out, so a row's
 * visual top is measured back from the viewport's end offset. The
 * compensation scrolls by (beforeTop - nowTop) each frame until the
 * anchored row's top is stable again where the reader tapped it.
 */
object AnchorMath {
    fun visualTop(viewportEndOffset: Int, offset: Int, size: Int): Int =
        viewportEndOffset - (offset + size)

    fun scrollDelta(beforeTop: Int, nowTop: Int): Float = (beforeTop - nowTop).toFloat()

    /** A user drag always wins over compensation. */
    fun shouldAbort(userScrolling: Boolean): Boolean = userScrolling
}

/** True when an image reference is a phone-local preview, not a server path. */
internal fun userImageIsLocal(ref: String): Boolean =
    ref.startsWith("content://") || ref.startsWith("file://")
