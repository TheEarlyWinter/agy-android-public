package com.example.agyandroid.compose

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Shape gates for the assistant turn layout: ONE nameplate per reply turn,
 * the thought line under it, the prose in the same 30dp column — in the
 * history list and in the live stream alike, so the transition from
 * streaming to a landed row cannot shift a line.
 */
class TurnNameplateLayoutTest {

    private fun sourceOf(relPath: String): String {
        val file = File("src/main/java/com/example/agyandroid/compose/$relPath")
        assertTrue("missing source file $relPath", file.isFile)
        // CRLF checkouts must not flip these gates (house rule).
        return file.readText().normalizeNewlines()
    }

    private fun region(text: String, from: String, to: String): String {
        val start = text.indexOf(from)
        assertTrue("marker not found: $from", start >= 0)
        val end = text.indexOf(to, start + from.length)
        assertTrue("closing marker not found: $to", end > start)
        return text.substring(start, end)
    }

    @Test
    fun historyProseNoLongerDrawsItsOwnNameplate() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val turn = region(chat, "private fun AssistantTurnView(", "private fun ThoughtGroupView(")
        assertFalse("the turn header owns the nameplate", turn.contains("Nameplate("))
        assertTrue("prose keeps the 30dp text column", turn.contains("Modifier.padding(start = 30.dp)"))
    }

    @Test
    fun turnHeaderIsNameplateLeftSwitchRight() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val header = region(chat, "private fun TurnAllHeaderView(", "private fun ProcessGroupView(")
        assertTrue(header.contains("Nameplate(controller, palette, conv)"))
        assertTrue(header.contains("horizontalArrangement = Arrangement.SpaceBetween"))
        assertTrue(header.contains("verticalAlignment = Alignment.CenterVertically"))
        // The switch is gated, not always painted.
        assertTrue(header.contains("if (showExpandAll) Row("))
        // A27 anchor compensation is untouched.
        assertTrue(header.contains("captureAnchorTop(listState, anchorKey)"))
        assertTrue(header.contains("restoreAnchorAfterToggle("))
        // No vertical nudge: streamed and landed rows must sit identically.
        assertFalse("the header must not be offset", header.contains("offset("))
    }

    @Test
    fun streamingBlockOrdersNameplateThoughtProse() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val stream = region(chat, "private fun StreamingBlock(", "private fun ThinkingRow(")
        val nameAt = stream.indexOf("Nameplate(controller, palette, conv)")
        val thoughtAt = stream.indexOf("ThoughtGroupContent(")
        val proseAt = stream.indexOf("AssistantBlock(")
        assertTrue("nameplate must be drawn", nameAt >= 0)
        assertTrue("thought line sits under the nameplate", thoughtAt > nameAt)
        assertTrue("prose sits under the thought line", proseAt > thoughtAt)
        assertTrue("a turn that already owns a header draws no second nameplate",
            stream.contains("if (!turnAlreadyHasHeader)"))
        // P1: the live block keeps the LazyColumn's own 16dp item gap.
        assertTrue(stream.contains("Arrangement.spacedBy(16.dp)"))
        assertTrue("the live thought line uses the landed 30dp column",
            stream.contains("Column(modifier = Modifier.padding(start = 30.dp))"))
    }

    @Test
    fun liveThoughtLineReusesTheLandedThoughtShape() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val landed = region(chat, "private fun ThoughtGroupView(", "private fun ThoughtGroupContent(")
        val stream = region(chat, "private fun StreamingBlock(", "private fun ThinkingRow(")
        // One shared composable paints the merged line in both states, so
        // the pill/row/card shape cannot drift apart.
        assertTrue(landed.contains("ThoughtGroupContent("))
        assertTrue(stream.contains("ThoughtGroupContent("))
        assertFalse("no pill-shaped strip in the live block", stream.contains("ThoughtStrip("))
    }

    @Test
    fun waitingRowDoesNotRepeatTheHeaderNameplate() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val block = region(chat, "private fun ThinkingBlock(", "private fun IndentedSpinner(")
        assertTrue(block.contains("if (turnAlreadyHasHeader)"))
        assertTrue(block.contains("IndentedSpinner(palette)"))
        assertTrue(block.contains("ThinkingRow(controller, palette)"))
        // The pre-first-event item goes through the same decision.
        assertTrue(chat.contains("ThinkingBlock(controller, palette, liveTurnHasHeader)"))
    }

    @Test
    fun assistantBlockNeverDrawsANameplate() {
        val chat = sourceOf("ui/ChatScreen.kt")
        val block = region(chat, "private fun AssistantBlock(", "private fun Nameplate(")
        assertFalse("the header owns the only nameplate", block.contains("Nameplate("))
        assertTrue(block.contains("Modifier.padding(start = 30.dp)"))
    }

    @Test
    fun loneThoughtStripSharesTheTextColumn() {
        val chat = sourceOf("ui/ChatScreen.kt")
        assertTrue(
            "a SingleChatRow(Role.Thought) strip must be indented like every other content row",
            chat.contains("Role.Thought -> Box(modifier = Modifier.padding(start = 30.dp))")
        )
    }
}
