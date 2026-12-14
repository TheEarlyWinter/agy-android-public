package com.example.agyandroid.compose

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import com.example.agyandroid.compose.ui.SlashPanelMode
import com.example.agyandroid.compose.ui.SlashPanelState
import com.example.agyandroid.compose.ui.SlashTouchAction
import com.example.agyandroid.compose.ui.classifySlashTouch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression locks for the composer "..." / "/" floating panel dismiss flow:
 * re-tapping "..." toggles the overflow menu closed, outside taps dismiss and
 * consume without firing underlying controls, system Back dismisses before
 * leaving chat, and dismissing a "/" draft keeps typing paths unbothered.
 */
class SlashPopupDismissTest {

    @Test
    fun dotsButtonTogglesOverflowMenuOpenAndClosed() {
        val opened = SlashPanelState().toggleMenu()
        assertEquals(SlashPanelMode.Menu, opened.mode)
        assertTrue(opened.isOpen)
        assertTrue(opened.fromMenu)

        val closed = opened.toggleMenu()
        assertEquals(SlashPanelMode.Closed, closed.mode)
        assertFalse(closed.isOpen)
        assertFalse(closed.fromMenu)
    }

    @Test
    fun dotsButtonFromSlashSwitchesToMenuThenClosesOnSecondTap() {
        val slash = SlashPanelState().onDraftChanged("/")
        assertEquals(SlashPanelMode.Slash, slash.mode)
        assertFalse(slash.fromMenu)

        val menu = slash.toggleMenu()
        assertEquals(SlashPanelMode.Menu, menu.mode)
        assertTrue(menu.fromMenu)

        val closed = menu.toggleMenu()
        assertEquals(SlashPanelMode.Closed, closed.mode)
        assertFalse(closed.isOpen)
    }

    @Test
    fun dismissClosesOverflowMenuAndLeavesSlashAvailable() {
        val opened = SlashPanelState().toggleMenu()
        val dismissed = opened.dismiss(draft = "")
        assertEquals(SlashPanelMode.Closed, dismissed.mode)
        assertFalse(dismissed.slashDismissed)

        val typedSlash = dismissed.onDraftChanged("/")
        assertEquals(SlashPanelMode.Slash, typedSlash.mode)
    }

    @Test
    fun dismissingSlashPanelSuppressesReopenWhileTypingSamePath() {
        val opened = SlashPanelState().onDraftChanged("/")
        assertEquals(SlashPanelMode.Slash, opened.mode)

        val dismissed = opened.dismiss(draft = "/")
        assertEquals(SlashPanelMode.Closed, dismissed.mode)
        assertTrue(dismissed.slashDismissed)

        // Continuing to type a path like "/sdcard/a.txt" must not pop open again.
        val typingPath = dismissed.onDraftChanged("/s").onDraftChanged("/sdcard/a.txt")
        assertEquals(SlashPanelMode.Closed, typingPath.mode)
        assertTrue(typingPath.slashDismissed)

        // Once the draft leaves leading-slash-token form (cleared or space),
        // suppression resets and a fresh "/" opens the panel again.
        val cleared = typingPath.onDraftChanged("")
        assertEquals(SlashPanelMode.Closed, cleared.mode)
        assertFalse(cleared.slashDismissed)

        val reopened = cleared.onDraftChanged("/")
        assertEquals(SlashPanelMode.Slash, reopened.mode)
    }

    @Test
    fun slashPanelFiltersUntilSpaceOrClear() {
        val s1 = SlashPanelState().onDraftChanged("/")
        assertEquals(SlashPanelMode.Slash, s1.mode)

        val s2 = s1.onDraftChanged("/pl")
        assertEquals(SlashPanelMode.Slash, s2.mode)

        val afterSpace = s2.onDraftChanged("/plan ")
        assertEquals(SlashPanelMode.Closed, afterSpace.mode)
        assertFalse(afterSpace.slashDismissed)
    }

    @Test
    fun typingNonSlashTextClosesOverflowMenu() {
        val menu = SlashPanelState().toggleMenu()
        val afterTyping = menu.onDraftChanged("hello")
        assertEquals(SlashPanelMode.Closed, afterTyping.mode)
        assertFalse(afterTyping.isOpen)
    }

    @Test
    fun closeForActionClosesBothModes() {
        assertEquals(SlashPanelMode.Closed, SlashPanelState().toggleMenu().closeForAction().mode)
        assertEquals(SlashPanelMode.Closed, SlashPanelState().onDraftChanged("/").closeForAction().mode)
    }

    @Test
    fun classifySlashTouchHandlesEveryRegionAndMode() {
        val popup = Rect(left = 40f, top = 900f, right = 1040f, bottom = 1800f)
        val composer = Rect(left = 40f, top = 1830f, right = 1040f, bottom = 2120f)
        val dots = Rect(left = 150f, top = 2000f, right = 240f, bottom = 2090f)

        val insidePopup = Offset(500f, 1200f)
        val insideDots = Offset(190f, 2040f)
        val insideInput = Offset(500f, 1900f)
        val insideGap = Offset(500f, 1815f)
        val insideChat = Offset(500f, 500f)
        val sideMargin = Offset(10f, 1200f)

        // Closed: everything ignored.
        assertEquals(
            SlashTouchAction.Ignore,
            classifySlashTouch(insideChat, popup, composer, dots, SlashPanelMode.Closed)
        )

        // Menu mode: popup & "..." ignored; rest of composer dismisses pass-through;
        // gap, side margin and chat area dismiss & consume.
        assertEquals(
            SlashTouchAction.Ignore,
            classifySlashTouch(insidePopup, popup, composer, dots, SlashPanelMode.Menu)
        )
        assertEquals(
            SlashTouchAction.Ignore,
            classifySlashTouch(insideDots, popup, composer, dots, SlashPanelMode.Menu)
        )
        assertEquals(
            SlashTouchAction.DismissPassThrough,
            classifySlashTouch(insideInput, popup, composer, dots, SlashPanelMode.Menu)
        )
        assertEquals(
            SlashTouchAction.DismissAndConsume,
            classifySlashTouch(insideGap, popup, composer, dots, SlashPanelMode.Menu)
        )
        assertEquals(
            SlashTouchAction.DismissAndConsume,
            classifySlashTouch(insideChat, popup, composer, dots, SlashPanelMode.Menu)
        )
        assertEquals(
            SlashTouchAction.DismissAndConsume,
            classifySlashTouch(sideMargin, popup, composer, dots, SlashPanelMode.Menu)
        )

        // Slash mode: popup, "...", and text field inside composer stay open;
        // gap, side margin and chat area dismiss & consume.
        assertEquals(
            SlashTouchAction.Ignore,
            classifySlashTouch(insidePopup, popup, composer, dots, SlashPanelMode.Slash)
        )
        assertEquals(
            SlashTouchAction.Ignore,
            classifySlashTouch(insideDots, popup, composer, dots, SlashPanelMode.Slash)
        )
        assertEquals(
            SlashTouchAction.Ignore,
            classifySlashTouch(insideInput, popup, composer, dots, SlashPanelMode.Slash)
        )
        assertEquals(
            SlashTouchAction.DismissAndConsume,
            classifySlashTouch(insideGap, popup, composer, dots, SlashPanelMode.Slash)
        )
        assertEquals(
            SlashTouchAction.DismissAndConsume,
            classifySlashTouch(insideChat, popup, composer, dots, SlashPanelMode.Slash)
        )

        // Empty popup rect safety: outside tap still dismisses safely.
        assertEquals(
            SlashTouchAction.DismissAndConsume,
            classifySlashTouch(insideChat, Rect.Zero, composer, dots, SlashPanelMode.Menu)
        )
    }

    @Test
    fun wiringPinsBackHandlerToggleAndInitialPointerPass() {
        val root = File(System.getProperty("user.dir") ?: ".").let { cwd ->
            if (File(cwd, "src/main/java").exists()) cwd else File(cwd, "app")
        }
        val chat = File(root, "src/main/java/com/example/agyandroid/compose/ui/ChatScreen.kt").readText()
        val island = File(root, "src/main/java/com/example/agyandroid/compose/ui/ComposerIsland.kt").readText()

        assertTrue(
            "BackHandler must be composed only while panel.isOpen so it sits above MainActivity's backCallback",
            island.contains("if (panel.isOpen)") && island.contains("BackHandler")
        )
        assertTrue(
            "Outside touches must be intercepted on PointerEventPass.Initial and wired into ChatScreen",
            island.contains("PointerEventPass.Initial") &&
                island.contains("classifySlashTouch(") &&
                chat.contains(".dismissSlashOnOutsideTap(") &&
                chat.contains("SlashPanelHostEffects(")
        )
        assertTrue(
            "Composer '...' click must toggle via slashPanel.toggleMenu()",
            island.contains("onOpenSlashMenu = { onSlashPanelChange(slashPanel.toggleMenu()) }")
        )
    }
}
