package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.CompanionFrame
import com.example.agyandroid.compose.data.HOME_LAUNCH_DEDICATED
import com.example.agyandroid.compose.data.HOME_LAUNCH_FRESH
import com.example.agyandroid.compose.data.HOME_LAUNCH_MODES
import com.example.agyandroid.compose.data.HOME_LAUNCH_RESUME
import com.example.agyandroid.compose.data.HOME_TABS
import com.example.agyandroid.compose.data.HomeTab
import com.example.agyandroid.compose.data.Screen
import com.example.agyandroid.compose.data.homeLaunchModeLabel
import com.example.agyandroid.compose.data.homeTabLabel
import com.example.agyandroid.compose.data.initialScreen
import com.example.agyandroid.compose.ui.companionFrameDrawableName
import com.example.agyandroid.compose.ui.companionFrameResId
import com.example.agyandroid.compose.ui.customAvatarFileName
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Phase 10, steps 10.2.1 / 10.2.2: the companion home's router, its three
// tabs and the four-frame avatar. The two rules that must never drift (the
// cold-start root and "switching tabs never rebinds the home conversation")
// are pinned here as pure values and as source assertions, because both are
// invisible to a rendering test and expensive to notice on a phone.
class HomeShellTest {

    private companion object {
        /** A member function's closing line: newline, four spaces, brace. */
        const val CLOSING_BRACE = "\n    }"
    }

    private fun mainSource(relPath: String): String =
        File("src/main/java/com/example/agyandroid/compose/$relPath").readText()

    private fun requireSource(relPath: String): File {
        val file = File("src/main/java/com/example/agyandroid/compose/$relPath")
        assertTrue("expected $relPath to exist", file.isFile)
        return file
    }

    /** The body of one member function, up to its own closing brace line. */
    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("expected to find $signature", start >= 0)
        val end = source.indexOf(CLOSING_BRACE, start)
        assertTrue("expected a closing brace for $signature", end > start)
        return source.substring(start, end)
    }

    // -- routing (10.2.1) ---------------------------------------------------

    @Test
    fun pairedPhoneStartsInTheCompanionHome() {
        assertEquals(Screen.Home, initialScreen(paired = true))
    }

    @Test
    fun unpairedPhoneStartsOnThePairingGuide() {
        assertEquals(Screen.Settings, initialScreen(paired = false))
    }

    @Test
    fun appRootRendersTheHomeScreen() {
        val root = mainSource("MainActivity.kt")
        assertTrue("AppRoot must route Screen.Home", root.contains("is Screen.Home -> HomeScreen(controller, palette)"))
    }

    @Test
    fun controllerRootFollowsThePairingState() {
        val controller = mainSource("data/AppController.kt")
        assertTrue(
            "the stack's root must be resolved by the pure rule",
            controller.contains("_screens.value = listOf(initialScreen(signer.ready()))") ||
                controller.contains("listOf(initialScreen(paired = false))")
        )
        assertTrue("unpair must return to the guide", controller.contains("resetToRoot()"))
    }

    // -- tabs (10.2.1) ------------------------------------------------------

    @Test
    fun tabsAreChatTodayMonitorInThatOrder() {
        assertEquals(listOf(HomeTab.Chat, HomeTab.Today, HomeTab.Monitor), HOME_TABS)
        assertEquals(listOf("对话", "今日", "监控"), HOME_TABS.map { homeTabLabel(it) })
    }

    @Test
    fun switchingTabsCannotTouchTheHomeBinding() {
        // The whole point of keeping the tab in the controller: a tap on the
        // pill must be a pure UI move. If setHomeTab ever grows a prefs write,
        // the dedicated home conversation would be rebound by a tab switch.
        val controller = mainSource("data/AppController.kt")
        val body = functionBody(controller, "fun setHomeTab(tab: HomeTab)")
        assertFalse("setHomeTab must not write preferences: $body", body.contains("updatePrefs"))
        assertFalse("setHomeTab must not touch the home binding: $body", body.contains("homeSession"))
        assertTrue("setHomeTab must set the tab", body.contains("_homeTab.value = tab"))
    }

    @Test
    fun theChatPaneIsComposedWithTheHomeHost() {
        val home = mainSource("ui/HomeScreen.kt")
        assertTrue(
            "the 对话 tab must call ChatScreen with host = ChatHost.Home",
            home.contains("host = ChatHost.Home")
        )
        assertTrue(
            "the chat tab's scroll state must be hoisted above the tab switch",
            home.contains("remember { LazyListState() }") && home.contains("hoistedListState = hoistedListState")
        )
    }

    @Test
    fun theHomeNeverBlursTheWholeStream() {
        // A per-frame high-radius blur over a LazyColumn is the one thing the
        // 90Hz budget cannot pay for; the fog is a gradient fill instead.
        val home = mainSource("ui/HomeScreen.kt")
        assertFalse("no live blur on the home screen", home.contains("Modifier.blur"))
        assertFalse("no RenderEffect blur on the home screen", home.contains("RenderEffect"))
        assertTrue("the fog must be a multi-stop gradient", home.contains("colorStops"))
        assertTrue("the fog must reach full transparency", home.contains("alpha = 0f"))
    }

    @Test
    fun theEmptyChatTabNeverPreCreatesASession() {
        val home = mainSource("ui/HomeScreen.kt")
        // The first message is what creates the session (10.2.3), so the
        // empty state may only call ensureHomeSession — never createSession.
        assertFalse("the empty state must not create sessions eagerly", home.contains("createSession("))
        assertTrue("the first send goes through the launch policy", home.contains("ensureHomeSession {"))
    }

    @Test
    fun theSessionsPageReturnsToTheHome() {
        val sessions = mainSource("ui/SessionsScreen.kt")
        assertTrue("the list page needs the back circle", sessions.contains("AppIcons.Back"))
        assertTrue("the back circle pops to the home", sessions.contains("controller.pop()"))
        assertTrue("the list keeps the round compose button", sessions.contains("AppIcons.Compose"))
        assertTrue("the home conversation keeps its row tag", sessions.contains("HomeTag(palette)"))
    }

    // -- the four-frame avatar (10.2.2) -------------------------------------

    @Test
    fun everyFrameHasItsOwnDrawable() {
        val names = CompanionFrame.entries.map { companionFrameDrawableName(it) }
        assertEquals("one drawable per frame", CompanionFrame.entries.size, names.size)
        assertEquals(
            setOf(
                "avatar_companion_idle",
                "avatar_companion_blink",
                "avatar_companion_thinking",
                "avatar_companion_alert"
            ),
            names.toSet()
        )
        // The state machine's four answers map one-to-one, and the ids are
        // real generated resources (a rename would fail this compile).
        val ids = CompanionFrame.entries.map { companionFrameResId(it) }
        assertEquals("no two frames may share a drawable", ids.size, ids.toSet().size)
        assertFalse("every frame needs a resource id", ids.contains(0))
        assertEquals(4, ids.count { it != 0 })
    }

    @Test
    fun theFourFrameAssetsAreShipped() {
        val dir = File("src/main/res/drawable-nodpi")
        assertTrue("drawable-nodpi must exist", dir.isDirectory)
        for (frame in CompanionFrame.entries) {
            val name = companionFrameDrawableName(frame)
            val file = File(dir, "$name.webp")
            assertTrue("missing frame asset: ${file.path}", file.isFile)
            assertTrue("frame asset is suspiciously small: ${file.path}", file.length() > 4_000)
        }
    }

    @Test
    fun theAvatarDrawsTheFrameTheStateMachinePicked() {
        val view = mainSource("ui/CompanionAvatarView.kt")
        assertTrue("the frame must drive the picture", view.contains("companionFrameResId(frame)"))
        assertTrue("the blink timer must be gated on foreground", view.contains("shouldBlink("))
        assertTrue("the blink hold must come from the shared constant", view.contains("BLINK_HOLD_MS"))
        assertTrue("the blink cadence must come from the shared function", view.contains("nextBlinkDelayMs("))
        assertTrue("a custom picture must win over the frames", view.contains("AsyncImage"))
    }

    @Test
    fun aCustomAvatarIsCopiedNotLinked() {
        // A content:// URI dies with the picker session, so the preference
        // has to hold a private file path instead.
        assertEquals("companion_avatar.gif", customAvatarFileName("image/gif"))
        assertEquals("companion_avatar.webp", customAvatarFileName("image/webp"))
        assertEquals("companion_avatar.png", customAvatarFileName("image/png"))
        assertEquals("companion_avatar.jpg", customAvatarFileName("image/jpeg"))
        assertEquals("companion_avatar.img", customAvatarFileName(null))
        val view = mainSource("ui/CompanionAvatarView.kt")
        assertTrue("the picker's bytes must be copied into filesDir", view.contains("context.filesDir"))
        assertTrue("the copied file must be the saved path", view.contains("companion_avatar."))
    }

    // -- the launch policy's settings entry (10.2.3) -----------------------

    @Test
    fun theThreeLaunchModesAreAllOffered() {
        assertEquals(
            listOf(HOME_LAUNCH_DEDICATED, HOME_LAUNCH_RESUME, HOME_LAUNCH_FRESH),
            HOME_LAUNCH_MODES
        )
        assertEquals(
            listOf("专属常驻主对话", "续聊上次会话", "每次空白随手问"),
            HOME_LAUNCH_MODES.map { homeLaunchModeLabel(it) }
        )
        val settings = mainSource("ui/SettingsScreen.kt")
        assertTrue("settings must offer the picker", settings.contains("HOME_LAUNCH_MODES"))
        assertTrue("dedicated mode offers a new home", settings.contains("更换新主对话"))
        assertTrue("the reset goes through the controller", settings.contains("controller.resetHomeSession()"))
        assertTrue(
            "the picker must write only the launch mode",
            settings.contains("copy(homeLaunchMode = mode)")
        )
    }

    @Test
    fun theCompanionHomeFilesExist() {
        val files = listOf(
            "ui/HomeScreen.kt",
            "ui/CompanionAvatarView.kt",
            "ui/HomeTodayPane.kt",
            "ui/HomeMonitorPane.kt",
            "ui/MonitorCards.kt",
            "ui/RunningTasksSheet.kt"
        )
        for (path in files) {
            requireSource(path)
        }
    }
}
