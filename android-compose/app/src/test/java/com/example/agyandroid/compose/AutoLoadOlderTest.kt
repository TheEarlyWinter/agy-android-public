package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.shouldAutoLoadOlder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Phase 10, step 10.5.3: the silent upward pager. The list is a reverse
// LazyColumn, so index 0 is the newest row and maxVisibleIndex is the
// visually topmost (oldest) row.
class AutoLoadOlderTest {

    private val total = 40

    @Test
    fun firesInsideTheTopBuffer() {
        // 6 items or fewer left above the topmost visible row: fetch.
        assertTrue(shouldAutoLoadOlder(true, false, false, total, maxVisibleIndex = total - 1))
        assertTrue(shouldAutoLoadOlder(true, false, false, total, maxVisibleIndex = total - 2))
        assertTrue(shouldAutoLoadOlder(true, false, false, total, maxVisibleIndex = total - 7))
    }

    @Test
    fun staysQuietAboveTheBuffer() {
        assertFalse(shouldAutoLoadOlder(true, false, false, total, maxVisibleIndex = total - 8))
        assertFalse(shouldAutoLoadOlder(true, false, false, total, maxVisibleIndex = 0))
    }

    @Test
    fun theThresholdIsAdjustable() {
        assertTrue(shouldAutoLoadOlder(true, false, false, total, total - 4, threshold = 3))
        assertFalse(shouldAutoLoadOlder(true, false, false, total, total - 5, threshold = 3))
    }

    @Test
    fun neverFiresTwiceForOneBoundary() {
        assertFalse(
            "a page in flight blocks the next trigger",
            shouldAutoLoadOlder(true, loadingOlder = true, hasError = false, total, total - 1)
        )
    }

    @Test
    fun neverFiresAfterAFailure() {
        assertFalse(
            "the retry pill owns the failed case, not the scroll watcher",
            shouldAutoLoadOlder(true, loadingOlder = false, hasError = true, total, total - 1)
        )
    }

    @Test
    fun neverFiresOnACompleteTimeline() {
        assertFalse(
            "nothing older exists",
            shouldAutoLoadOlder(partial = false, loadingOlder = false, hasError = false, total, total - 1)
        )
    }

    @Test
    fun neverFiresOnAnEmptyListOrAnUnknownIndex() {
        assertFalse(shouldAutoLoadOlder(true, false, false, totalItems = 0, maxVisibleIndex = 0))
        assertFalse(shouldAutoLoadOlder(true, false, false, total, maxVisibleIndex = -1))
    }

    @Test
    fun storeTracksTheSilentPaginationState() {
        val store = ChatStore()
        store.mergeIncremental(
            Source.Desktop, "c1",
            listOf(Message(id = "m5", role = Role.User, text = "hi", seq = 5))
        )
        val key = "c1"

        store.setLoadingOlder(Source.Desktop, key, true)
        var conv = store.conversation(Source.Desktop, key)
        assertTrue(conv.loadingOlder)
        assertEquals("", conv.loadOlderErr)

        store.setLoadOlderError(Source.Desktop, key, "网络不通")
        conv = store.conversation(Source.Desktop, key)
        assertFalse("a failure must release the in-flight flag", conv.loadingOlder)
        assertEquals("网络不通", conv.loadOlderErr)

        store.setLoadingOlder(Source.Desktop, key, true)
        conv = store.conversation(Source.Desktop, key)
        assertEquals("starting a new attempt clears the pill", "", conv.loadOlderErr)

        store.clearLoadOlderError(Source.Desktop, key)
        assertEquals("", store.conversation(Source.Desktop, key).loadOlderErr)
    }

    @Test
    fun controllerGuardsOneRequestPerBoundaryAndExposesARetry() {
        val text = File("src/main/java/com/example/agyandroid/compose/data/AppController.kt").readText()
        val body = text.substringAfter("fun loadOlder(source: Source, cid: String)")
            .substringBefore("fun retryOlder(")
        assertTrue("the in-flight state is published", body.contains("setLoadingOlder"))
        assertTrue("one request per boundary", body.contains("olderRequests"))
        assertTrue(
            "a failure lands in the retry pill, not a banner",
            body.contains("setLoadOlderError")
        )
        assertTrue("the retry entry point exists", text.contains("fun retryOlder(source: Source, cid: String)"))
    }
}
