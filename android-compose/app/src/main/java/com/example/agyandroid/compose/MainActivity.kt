package com.example.agyandroid.compose

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Display
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.Screen
import com.example.agyandroid.compose.data.ShareIntakeIo
import com.example.agyandroid.compose.data.isShareAction
import com.example.agyandroid.compose.data.shareSignature
import com.example.agyandroid.compose.data.shouldConsumeShare
import com.example.agyandroid.compose.ui.ChatScreen
import com.example.agyandroid.compose.ui.HomeScreen
import com.example.agyandroid.compose.ui.LocalPalette
import com.example.agyandroid.compose.ui.Palette
import com.example.agyandroid.compose.ui.ScanScreen
import com.example.agyandroid.compose.ui.SessionsScreen
import com.example.agyandroid.compose.ui.SettingsScreen
import com.example.agyandroid.compose.ui.ShareTargetSheet
import com.example.agyandroid.compose.ui.isDarkMode
import com.example.agyandroid.compose.ui.paletteFor

/** Saved-state key for the share already consumed by this instance. */
private const val STATE_HANDLED_SHARE = "agy.handled_share"

/**
 * The one activity: Edge-to-Edge Compose over a single screen stack, locked
 * to the panel's highest same-resolution refresh mode (90 Hz on this phone)
 * so the hardware RenderThread can run full-tilt. The theme's instant
 * palette swap also drives the system bars' light/dark appearance in the
 * same frame.
 */
class MainActivity : ComponentActivity() {

    private val controller: AppController by viewModels()
    private var backCallback: OnBackPressedCallback? = null

    /** Fingerprint of the share this instance already handed over (v1.5.0). */
    private var handledShare: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        applyHighestRefreshMode()
        controller.seedFromCache()
        handledShare = savedInstanceState?.getString(STATE_HANDLED_SHARE).orEmpty()
        // A restored fingerprint means this is the very launch intent that
        // was already consumed before the process died: only a genuinely new
        // share is taken, or the draft would grow a second copy of it.
        handleShareIntent(intent, restored = handledShare.isNotEmpty())
        handleNotificationIntent(intent)
        setContent {
            AppRoot(controller)
        }
        backCallback = onBackPressedDispatcher.addCallback(this) {
            if (!controller.popScreen()) {
                isEnabled = false
                onBackPressedDispatcher.onBackPressed()
                isEnabled = true
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
        // A delivery that reaches a live instance is always new, even when it
        // shares the text of the previous one.
        handleShareIntent(intent, restored = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_HANDLED_SHARE, handledShare)
        super.onSaveInstanceState(outState)
    }

    /**
     * 系统分享入口 (v1.5.0): ACTION_SEND / ACTION_SEND_MULTIPLE arrive here,
     * the extras are unpacked once, and the action is cleared so neither a
     * rebuild nor a repeated delivery can consume the same Intent twice.
     */
    private fun handleShareIntent(intent: Intent?, restored: Boolean) {
        if (intent == null) return
        val request = ShareIntakeIo.read(intent)
        if (!isShareAction(request.action)) return
        intent.action = null
        if (restored && !shouldConsumeShare(handledShare, request)) return
        handledShare = shareSignature(request)
        controller.beginShare(request)
    }

    override fun onResume() {
        super.onResume()
        backCallback?.isEnabled = true
        controller.appForeground = true
        // Phase 8: silent incremental calibration (2s-debounced inside).
        controller.onForegroundResumed()
        applyHighestRefreshMode()
    }

    override fun onStop() {
        controller.appForeground = false
        super.onStop()
    }

    private fun handleNotificationIntent(intent: Intent?) {
        val source = intent?.getStringExtra(AppController.EXTRA_SOURCE)
        val cid = intent?.getStringExtra(AppController.EXTRA_CID)
        if (!source.isNullOrEmpty() && !cid.isNullOrEmpty()) {
            controller.openChatFromNotification(source, cid)
        }
    }

    /**
     * Picks the highest-refresh supported mode at the current resolution
     * and asks the window for it (preferred mode + preferred rate), so the
     * composition runs at the panel's ceiling instead of the 60 Hz default.
     */
    private fun applyHighestRefreshMode() {
        val targetDisplay: Display? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display
        } else {
            @Suppress("DEPRECATION")
            (getSystemService(WINDOW_SERVICE) as? WindowManager)?.defaultDisplay
        }
        val modes = targetDisplay?.supportedModes ?: return
        val current = targetDisplay.mode
        val best = modes
            .filter { it.physicalWidth == current.physicalWidth && it.physicalHeight == current.physicalHeight }
            .maxByOrNull { it.refreshRate }
            ?: return
        val attributes = window.attributes
        runCatching {
            attributes.preferredDisplayModeId = best.modeId
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                attributes.preferredRefreshRate = best.refreshRate
            }
        }
        window.attributes = attributes
    }
}

/** Pops one screen; returns false at the root so the system back finishes. */
fun AppController.popScreen(): Boolean {
    val stack = screens.value
    if (stack.size <= 1) return false
    pop()
    return true
}

@Composable
private fun AppRoot(controller: AppController) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    val screens by controller.screens.collectAsStateWithLifecycle()
    val systemDark = isSystemInDarkTheme()
    val palette: Palette = remember(prefs.mode, systemDark) {
        paletteFor(prefs.mode, systemDark)
    }
    val dark = isDarkMode(prefs.mode, systemDark)
    val context = LocalContext.current
    val view = LocalView.current

    SideEffect {
        val activity = context as? ComponentActivity
        if (activity != null) {
            val insets = WindowInsetsControllerCompat(activity.window, view)
            insets.isAppearanceLightStatusBars = !dark
            insets.isAppearanceLightNavigationBars = !dark
        }
    }

    LaunchedEffect(flags.toastSeq) {
        if (flags.toastSeq > 0 && flags.toast.isNotEmpty()) {
            Toast.makeText(context, flags.toast, Toast.LENGTH_SHORT).show()
        }
    }

    val colorScheme = if (palette.dark) {
        darkColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentFG,
            background = palette.canvas,
            onBackground = palette.text,
            surface = palette.elevated,
            onSurface = palette.text,
            surfaceVariant = palette.subtle,
            onSurfaceVariant = palette.secondary,
            error = palette.danger
        )
    } else {
        lightColorScheme(
            primary = palette.accent,
            onPrimary = palette.accentFG,
            background = palette.canvas,
            onBackground = palette.text,
            surface = palette.elevated,
            onSurface = palette.text,
            surfaceVariant = palette.subtle,
            onSurfaceVariant = palette.secondary,
            error = palette.danger
        )
    }

    CompositionLocalProvider(
        LocalPalette provides palette
    ) {
        MaterialTheme(colorScheme = colorScheme) {
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .background(palette.canvas),
                color = Color.Transparent
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    when (val top = screens.lastOrNull() ?: Screen.Settings) {
                        is Screen.Home -> HomeScreen(controller, palette)
                        is Screen.Sessions -> SessionsScreen(controller, palette)
                        is Screen.Chat -> ChatScreen(controller, top.source, top.cid, palette)
                        is Screen.Settings -> SettingsScreen(controller, palette)
                        is Screen.Scan -> ScanScreen(controller, palette)
                    }
                    // 系统分享 (v1.5.0): the target picker floats over whatever
                    // page the share landed on; dismissing it drops the copies.
                    val pendingShare by controller.pendingShare.collectAsStateWithLifecycle()
                    pendingShare?.let { pending ->
                        ShareTargetSheet(controller, palette, pending)
                    }
                }
            }
        }
    }
}
