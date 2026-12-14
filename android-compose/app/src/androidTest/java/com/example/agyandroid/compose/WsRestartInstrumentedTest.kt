package com.example.agyandroid.compose

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.example.agyandroid.compose.data.BridgeApi
import com.example.agyandroid.compose.data.BridgeWs
import com.example.agyandroid.compose.data.Signer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A16 round 3: starting an already-running BridgeWs must explicitly
 * end the old connection loop (identity switch), never silently keep
 * reading the stale socket under the new identity.
 */
@RunWith(AndroidJUnit4::class)
class WsRestartInstrumentedTest {

    private fun jobOf(ws: BridgeWs): Job? {
        val field = BridgeWs::class.java.getDeclaredField("job").apply { isAccessible = true }
        return field.get(ws) as Job?
    }

    @Test
    fun startWhileRunningRestartsTheLoop() {
        val signer = Signer()
        val ws = BridgeWs(BridgeApi(signer), signer, CoroutineScope(SupervisorJob() + Dispatchers.IO))
        InstrumentationRegistry.getInstrumentation().targetContext
        try {
            ws.start()
            val first = jobOf(ws)
            assertNotNull(first)

            val genBefore = ws.connectionGeneration()
            ws.start()
            val second = jobOf(ws)
            assertNotNull(second)
            assertNotSame("second start() must replace the loop, not no-op", first, second)
            assertTrue(
                "restart must advance the connection generation",
                ws.connectionGeneration() > genBefore
            )

            val deadline = System.currentTimeMillis() + 3000
            while (first?.isCancelled != true && System.currentTimeMillis() < deadline) {
                Thread.sleep(50)
            }
            assertTrue("old loop must be cancelled by the restart", first?.isCancelled == true)
        } finally {
            ws.stop()
        }
    }
}
