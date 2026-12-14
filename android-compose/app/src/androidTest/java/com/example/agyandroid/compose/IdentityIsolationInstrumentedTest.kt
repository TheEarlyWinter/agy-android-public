package com.example.agyandroid.compose

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.LocalCache
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A16 round 3 end-to-end (isolated emulator data): identity A writes
 * sessions/messages/cursor, unpair wipes everything, identity B writes
 * under the SAME cid — a fresh cache instance over the same database
 * file ("restart") must see only B's rows and B's cursor.
 */
@RunWith(AndroidJUnit4::class)
class IdentityIsolationInstrumentedTest {

    private fun msg(seq: Long, text: String) =
        Message(id = "m-$seq", role = Role.Assistant, text = text, seq = seq)

    private fun invokeOnCleared(controller: AppController) {
        runCatching {
            val method = AppController::class.java.getDeclaredMethod("onCleared")
            method.isAccessible = true
            method.invoke(controller)
        }
    }

    @Test
    fun unpairThenRebindSeesOnlyCurrentIdentityAfterRestart() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val app = ApplicationProvider.getApplicationContext<Application>()
        val controller = AppController(app)
        val cid = "33333333-4444-5555-6666-777777777777"
        try {
            // --- identity A writes ---
            controller.signer.setFromPair("device-A", "secret-A-0123456789")
            controller.identityGuard.rotate("device-A")
            controller.localCache.bindOwner("device-A")
            check(
                controller.localCache.saveMessagesAndCursor(
                    Source.Desktop, cid,
                    (1L..3L).map { msg(it, "A消息$it") }, cursorSeq = 3
                )
            )
            controller.store.seedConversation(
                Source.Desktop, cid, (1L..3L).map { msg(it, "A消息$it") }, partial = false
            )
            controller.store.seedSessions(
                Source.Desktop,
                listOf(SessionSummary(cid = cid, source = "desktop", title = "A会话"))
            )
            val epochUnderA = controller.localCache.currentWriteEpoch()
            assertEquals(3, controller.localCache.loadMessages(Source.Desktop, cid, 0, 10).second)
            assertEquals(3L, controller.localCache.syncCursor(Source.Desktop, cid))

            // --- unpair: wipe must complete asynchronously ---
            controller.unpair()
            assertFalse(controller.signer.ready())
            var wiped = false
            var waited = 0L
            while (waited < 10000) {
                val convEmpty = controller.store.conversation(Source.Desktop, cid).messages.isEmpty()
                val cacheTotal = controller.localCache.loadMessages(Source.Desktop, cid, 0, 10).second
                val cursor = controller.localCache.syncCursor(Source.Desktop, cid)
                if (convEmpty && cacheTotal == 0 && cursor == null) {
                    wiped = true
                    break
                }
                delay(100)
                waited += 100
            }
            assertTrue("identity wipe never completed (store/cache/cursor)", wiped)

            // --- identity B writes under the same cid (pair-path order) ---
            controller.ws.stop()
            controller.identityGuard.rotate("device-B")
            controller.localCache.bindOwner("device-B")
            controller.signer.setFromPair("device-B", "secret-B-0123456789")
            controller.localCache.setOwnerDeviceId("device-B")
            check(
                controller.localCache.saveMessagesAndCursor(
                    Source.Desktop, cid,
                    (1L..2L).map { msg(it, "B消息$it") }, cursorSeq = 2
                )
            )

            // --- restart: fresh cache instance over the same file ---
            val reopened = LocalCache(context)
            val (msgs, total) = reopened.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 50)
            assertEquals(2, total)
            assertEquals(listOf("B消息1", "B消息2"), msgs.map { it.text })
            assertEquals(2L, reopened.syncCursor(Source.Desktop, cid))
            assertEquals("device-B", reopened.ownerDeviceId())

            // A write captured under A's fence must be rejected whole
            // (A16 round 4): no row, no cursor movement — the queue
            // executing it later cannot resurrect A under B.
            val staleAccepted = reopened.saveMessagesAndCursor(
                Source.Desktop, cid, listOf(msg(99, "幽灵A消息")), cursorSeq = 99,
                ownerAtCall = "device-A", epochAtCall = epochUnderA
            )
            assertFalse("write under a stale identity fence must be refused", staleAccepted)
            val (afterStale, totalAfterStale) = reopened.loadMessages(Source.Desktop, cid, beforeSeq = 0, limit = 50)
            assertEquals(2, totalAfterStale)
            assertEquals(listOf("B消息1", "B消息2"), afterStale.map { it.text })
            assertEquals(2L, reopened.syncCursor(Source.Desktop, cid))

            // A late sync with an older expectation cannot regress the cursor
            // or commit any of its rows after another sync has advanced it.
            val staleCursorAccepted = reopened.saveMessagesAndCursor(
                Source.Desktop, cid, listOf(msg(99, "stale")), cursorSeq = 1,
                expectedCursor = LocalCache.CursorExpectation(1)
            )
            assertFalse(staleCursorAccepted)
            assertEquals(2L, reopened.syncCursor(Source.Desktop, cid))
            assertEquals(2, reopened.loadMessages(Source.Desktop, cid, 0, 50).second)
        } finally {
            invokeOnCleared(controller)
        }
    }
}
