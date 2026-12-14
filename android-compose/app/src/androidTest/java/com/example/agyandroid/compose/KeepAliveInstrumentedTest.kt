package com.example.agyandroid.compose

import android.content.Intent
import androidx.core.content.ContextCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith

/**
 * A09 round 2 on a real emulator: the keep-alive service starts as a
 * dataSync foreground service and publishes Running on its state flow.
 * (The quota-driven onTimeout itself is platform timing — shortened
 * via device_config in manual verification; the two-arg callback and
 * its self-stop are covered by the static gate.)
 */
@RunWith(AndroidJUnit4::class)
class KeepAliveInstrumentedTest {

    @Test
    fun keepAliveServiceStartsAndPublishesRunning() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        // Bring the app forward so the FGS start is foreground-eligible.
        instrumentation.startActivitySync(
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        try {
            ContextCompat.startForegroundService(
                context, Intent(context, KeepAliveService::class.java)
            )
            var state = KeepAliveService.state.value
            var waitedMs = 0L
            while (state != KeepAliveState.Running && waitedMs < 8000) {
                Thread.sleep(100)
                waitedMs += 100
                state = KeepAliveService.state.value
            }
            assertEquals(KeepAliveState.Running, state)
        } finally {
            context.stopService(Intent(context, KeepAliveService::class.java))
        }
    }

    /**
     * Real quota behaviour (A09 round 2), opt-in via instrumentation
     * arg quotaTest=true with the host-side setup:
     *   adb shell am compat enable FGS_INTRODUCE_TIME_LIMITS <pkg>
     *   adb shell device_config put activity_manager data_sync_fgs_timeout_duration 5000
     * The service must stop itself via the two-arg onTimeout while
     * backgrounded (state TimedOut, process alive), and a foreground
     * relaunch must be able to start it again (quota reset).
     */
    @Test
    fun dataSyncTimeoutStopsServiceAndForegroundRestarts() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        Assume.assumeTrue(
            InstrumentationRegistry.getArguments().getString("quotaTest") == "true"
        )
        val context = instrumentation.targetContext
        // Host setup (required, before instrumentation starts — enabling
        // the compat change kills the target process, so it cannot be
        // done from inside a running test):
        //   adb shell am compat enable FGS_INTRODUCE_TIME_LIMITS <pkg>
        //   adb shell device_config put activity_manager data_sync_fgs_timeout_duration 5000
        fun shell(cmd: String) {
            instrumentation.uiAutomation.executeShellCommand(cmd).close()
        }
        var state = KeepAliveService.state.value
        var waited = 0L
        // Ensure a clean slate (a prior test may have left it Running).
        context.stopService(Intent(context, KeepAliveService::class.java))
        while (state == KeepAliveState.Running && waited < 5000) {
            Thread.sleep(100); waited += 100; state = KeepAliveService.state.value
        }

        fun launchAndStartService() {
            // Async launch + condition retry: startActivitySync's idle
            // wait is flaky on software-rendered emulators, and the FGS
            // start may briefly race the activity reaching RESUMED.
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            instrumentation.runOnMainSync {}
            val startDeadline = System.currentTimeMillis() + 10000
            var started = false
            while (!started && System.currentTimeMillis() < startDeadline) {
                try {
                    ContextCompat.startForegroundService(
                        context, Intent(context, KeepAliveService::class.java)
                    )
                    started = true
                } catch (e: android.app.ForegroundServiceStartNotAllowedException) {
                    Thread.sleep(200)
                }
            }
            check(started) { "FGS start never admitted" }
            var waitedMs = 0L
            while (KeepAliveService.state.value != KeepAliveState.Running && waitedMs < 8000) {
                Thread.sleep(100); waitedMs += 100
            }
            assertEquals(KeepAliveState.Running, KeepAliveService.state.value)
        }

        launchAndStartService()

        shell("input keyevent 3")
        waited = 0
        while (KeepAliveService.state.value != KeepAliveState.TimedOut && waited < 25000) {
            Thread.sleep(200); waited += 200
        }
        assertEquals(KeepAliveState.TimedOut, KeepAliveService.state.value)

        // Foreground resets the quota window: relaunch + restart works.
        launchAndStartService()
        context.stopService(Intent(context, KeepAliveService::class.java))
    }
}
