package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.AppPrefs
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.HOME_LAUNCH_DEDICATED
import com.example.agyandroid.compose.data.HOME_LAUNCH_FRESH
import com.example.agyandroid.compose.data.HOME_LAUNCH_RESUME
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.homeLaunchTarget
import com.example.agyandroid.compose.data.newTopicPlan
import com.example.agyandroid.compose.data.resolveHomeLaunch
import com.example.agyandroid.compose.data.shouldOfferNewTopic
import com.example.agyandroid.compose.data.withLastConversation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

// Phase 10, step 10.2.3: the three launch policies, resolved by one pure
// function. No device, no store, no clock.
class HomeLaunchTest {

    private fun row(cid: String, updatedMs: Long, source: String = "desktop") =
        SessionSummary(cid = cid, source = source, title = cid, updatedMs = updatedMs)

    private fun sourceOf(relPath: String): String =
        File("src/main/java/com/example/agyandroid/compose/$relPath").readText()

    // -- dedicated -----------------------------------------------------------

    @Test
    fun dedicatedBoundAndPresentBindsStraight() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "home-1",
            lastSource = "desktop",
            lastCid = "work-9",
            sessions = mapOf(Source.Desktop to listOf(row("home-1", 10), row("work-9", 99)))
        )
        assertEquals(Source.Desktop, target.source)
        assertEquals("home-1", target.cid)
        assertFalse(target.createOnFirstSend)
        assertFalse(target.staleCleared)
    }

    @Test
    fun dedicatedUnboundShowsCleanStateAndCreatesOnFirstSend() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "",
            lastSource = "desktop",
            lastCid = "work-1",
            sessions = mapOf(Source.Desktop to listOf(row("work-1", 10)))
        )
        assertNull("an unbound home shows the empty state, not a work session", target.source)
        assertEquals("", target.cid)
        assertTrue("the first message creates the real session", target.createOnFirstSend)
        assertFalse(target.staleCleared)
    }

    @Test
    fun dedicatedStaleBindingIsClearedOnceTheListIsLoaded() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "gone",
            lastSource = "desktop",
            lastCid = "work-1",
            sessions = mapOf(Source.Desktop to listOf(row("work-1", 10)))
        )
        assertNull(target.source)
        assertEquals("", target.cid)
        assertTrue("a genuinely deleted home session is reported as stale", target.staleCleared)
        assertTrue(target.createOnFirstSend)
    }

    @Test
    fun protectedNewBindingSurvivesTheListLag() {
        // v1.4.1 (fix 5): a session created by the first send is bound
        // (and grace-registered) before session/list can include it.
        // The loaded list lacking the cid must not bounce the user back
        // to the empty state.
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "just-created",
            lastSource = "desktop",
            lastCid = "work-1",
            sessions = mapOf(Source.Desktop to listOf(row("work-1", 10))),
            protectedCids = setOf("just-created")
        )
        assertEquals(Source.Desktop, target.source)
        assertEquals("just-created", target.cid)
        assertFalse("protected bindings are never stale-cleared", target.staleCleared)
        assertFalse(target.createOnFirstSend)
    }

    @Test
    fun unprotectedMissingBindingStillClearsAfterTheGraceWindow() {
        // Same shape without protection: once the grace expires (and no
        // local messages remain), a genuinely deleted binding clears.
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "just-created",
            lastSource = "desktop",
            lastCid = "work-1",
            sessions = mapOf(Source.Desktop to listOf(row("work-1", 10))),
            protectedCids = emptySet()
        )
        assertTrue(target.staleCleared)
        assertTrue(target.createOnFirstSend)
    }

    @Test
    fun dedicatedBindingSurvivesBeforeTheListArrives() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "home-1",
            lastSource = "desktop",
            lastCid = "",
            sessions = null
        )
        assertEquals(
            "a null list is 'unknown', never 'missing': the binding must survive",
            Source.Desktop, target.source
        )
        assertEquals("home-1", target.cid)
        assertFalse(target.staleCleared)
        assertFalse(target.createOnFirstSend)
    }

    @Test
    fun dedicatedBindingSurvivesWhenNoListHasArrivedAtAll() {
        // The list map exists but is still empty: "unknown", not "missing".
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "home-1",
            lastSource = "",
            lastCid = "",
            sessions = emptyMap()
        )
        assertEquals(Source.Desktop, target.source)
        assertEquals("home-1", target.cid)
        assertFalse(target.staleCleared)
    }

    @Test
    fun dedicatedBindingMatchesTheWholeCidNeverAPrefix() {
        // The list holds a *different* conversation whose id starts with the
        // bound one; that must not count as "found" or the home would bind
        // to a stranger's session.
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_DEDICATED,
            homeSource = "desktop",
            homeCid = "home-1",
            lastSource = "",
            lastCid = "",
            sessions = mapOf(Source.Desktop to listOf(row("home-10", 5)))
        )
        assertNull(target.source)
        assertEquals("", target.cid)
        assertTrue("a prefix is not the same conversation", target.staleCleared)
    }

    @Test
    fun unknownLaunchModeReadsAsDedicated() {
        val target = resolveHomeLaunch(
            mode = "something-from-a-newer-build",
            homeSource = "desktop",
            homeCid = "home-1",
            lastSource = "",
            lastCid = "",
            sessions = mapOf(Source.Desktop to listOf(row("home-1", 1)))
        )
        assertEquals(Source.Desktop, target.source)
        assertEquals("home-1", target.cid)
    }

    // -- resume --------------------------------------------------------------

    @Test
    fun resumeFollowsTheRecordedConversation() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_RESUME,
            homeSource = "desktop",
            homeCid = "home-1",
            lastSource = "desktop",
            lastCid = "work-7",
            sessions = mapOf(
                Source.Desktop to listOf(row("newest-desktop", 999), row("work-7", 12))
            )
        )
        assertEquals(Source.Desktop, target.source)
        assertEquals("work-7", target.cid)
        assertFalse(target.createOnFirstSend)
        assertFalse(target.staleCleared)
    }

    @Test
    fun resumeWithoutARecordFallsBackToTheNewestSession() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_RESUME,
            homeSource = "desktop",
            homeCid = "",
            lastSource = "",
            lastCid = "",
            sessions = mapOf(
                Source.Desktop to listOf(row("d-old", 10), row("d-new", 50), row("d-mid", 30))
            )
        )
        assertEquals(Source.Desktop, target.source)
        assertEquals("d-new", target.cid)
        assertFalse("an existing session is never re-created", target.createOnFirstSend)
    }

    @Test
    fun resumeTiePicksTheSameCidEveryRun() {
        // updatedMs is a millisecond clock: two conversations can land on the
        // same value. The pick must be stable, not list-iteration luck.
        val sessions = mapOf(
            Source.Desktop to listOf(row("d-same", 40), row("c-same", 40))
        )
        val first = resolveHomeLaunch(
            HOME_LAUNCH_RESUME, "desktop", "", "", "", sessions
        )
        val second = resolveHomeLaunch(
            HOME_LAUNCH_RESUME, "desktop", "", "", "", sessions
        )
        assertEquals(Source.Desktop, first.source)
        assertEquals("d-same", first.cid)
        assertEquals(
            "the same list must resolve to the same conversation twice",
            first.cid, second.cid
        )
    }

    @Test
    fun resumeWithNoListYetBindsNothingAndCreatesLazily() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_RESUME,
            homeSource = "desktop",
            homeCid = "",
            lastSource = "",
            lastCid = "",
            sessions = null
        )
        assertNull(target.source)
        assertEquals("", target.cid)
        assertTrue(target.createOnFirstSend)
    }

    // -- fresh ---------------------------------------------------------------

    @Test
    fun freshStartsBlankEvenWithABoundHomeSession() {
        val target = resolveHomeLaunch(
            mode = HOME_LAUNCH_FRESH,
            homeSource = "desktop",
            homeCid = "home-1",
            lastSource = "desktop",
            lastCid = "work-1",
            sessions = mapOf(Source.Desktop to listOf(row("home-1", 1), row("work-1", 2)))
        )
        assertNull("fresh never reuses a session", target.source)
        assertEquals("", target.cid)
        assertTrue("fresh creates only on the first send", target.createOnFirstSend)
        assertFalse(target.staleCleared)
    }

    // -- preferences ---------------------------------------------------------

    @Test
    fun preferencesDefaultToAFreshDesktopHome() {
        val prefs = AppPrefs()
        assertEquals(HOME_LAUNCH_FRESH, prefs.homeLaunchMode)
        assertEquals("desktop", prefs.homeSessionSource)
        assertEquals("", prefs.homeSessionCid)
    }

    // -- 新话题 (one-tap return to the blank casual-ask state) ----------------

    @Test
    fun newTopicOffersOnlyOnTheChatTabWithAConversation() {
        assertTrue(shouldOfferNewTopic(tabIsChat = true, hasConversation = true))
        assertFalse(shouldOfferNewTopic(tabIsChat = true, hasConversation = false))
        assertFalse(shouldOfferNewTopic(tabIsChat = false, hasConversation = true))
        assertFalse(shouldOfferNewTopic(tabIsChat = false, hasConversation = false))
    }

    @Test
    fun newTopicUnbindsOnlyForDedicatedMode() {
        // Dedicated: the saved home binding must go, or the next send would
        // rejoin the conversation the user just left behind.
        assertTrue(newTopicPlan(HOME_LAUNCH_DEDICATED).unbindHomeSession)
        // Fresh has nothing bound; resume re-derives on the next cold start.
        assertFalse(newTopicPlan(HOME_LAUNCH_FRESH).unbindHomeSession)
        assertFalse(newTopicPlan(HOME_LAUNCH_RESUME).unbindHomeSession)
        assertFalse(newTopicPlan("nonsense").unbindHomeSession)
    }

    @Test
    fun homeHeaderPillKeepsItsAirAndNewTopicIsWired() {
        val home = sourceOf("ui/HomeScreen.kt")
        assertTrue(
            "the pill drops 8dp below the avatar instead of covering its chin",
            home.contains("Modifier.padding(top = 8.dp)")
        )
        assertFalse(
            "the negative-offset overlap must not come back",
            home.contains("Modifier.offset(y = (-8).dp)")
        )
        assertTrue(home.contains("shouldOfferNewTopic(tab == HomeTab.Chat, homeKey != null)"))
        assertTrue(home.contains("label = \"新话题\""))
        assertTrue(home.contains("newTopicPlan(prefs.homeLaunchMode)"))
        assertTrue(home.contains("controller.resetHomeSession()"))
    }

    @Test
    fun homeTargetReadsStraightFromPreferences() {
        // The dedicated reading, pinned explicitly: the default is fresh now.
        val prefs = AppPrefs()
            .copy(homeLaunchMode = HOME_LAUNCH_DEDICATED)
            .withHomeSessionBound("desktop", "home-1")
            .withLastConversation("desktop", "work-3")
        val target = prefs.homeLaunchTarget(
            mapOf(Source.Desktop to listOf(row("home-1", 1), row("work-3", 2)))
        )
        assertEquals(Source.Desktop, target.source)
        assertEquals("home-1", target.cid)
    }

    @Test
    fun aLegacyPreferencesJsonStillDecodes() {
        // A v1.2.0 file has none of the phase-10 fields: it must load with
        // the fresh default rather than failing to parse (which would
        // silently reset everyone's settings).
        val legacy = """
            {"mode":"cream-night","aiName":"小白","avatarPath":"","catEars":true,
             "pawIcon":true,"lastSource":"cli","adbUrl":"http://127.0.0.1:18766",
             "adbPortMigrated":true,"lastCid":"work-1","routes":[],
             "notifyReplies":false,"keepAlive":true,"hostRemark":"书房",
             "lastReadAt":{"desktop|a":5},"drafts":{"cli|work-1":"草稿"},
             "pendingSends":{},"recoveredSends":{}}
        """.trimIndent()
        val prefs = BridgeJson.decodeFromString<AppPrefs>(legacy)
        assertEquals("cream-night", prefs.mode)
        assertEquals("小白", prefs.aiName)
        assertEquals("work-1", prefs.lastCid)
        assertEquals(HOME_LAUNCH_FRESH, prefs.homeLaunchMode)
        assertEquals("desktop", prefs.homeSessionSource)
        assertEquals("", prefs.homeSessionCid)
        assertFalse(prefs.notifyReplies)
    }

    @Test
    fun theHomeFieldsRoundTripThroughTheSameJson() {
        val prefs = AppPrefs()
            .withHomeSessionBound("desktop", "home-9")
            .copy(homeLaunchMode = HOME_LAUNCH_RESUME)
        val decoded = BridgeJson.decodeFromString<AppPrefs>(BridgeJson.encodeToString(prefs))
        assertEquals(HOME_LAUNCH_RESUME, decoded.homeLaunchMode)
        assertEquals("desktop", decoded.homeSessionSource)
        assertEquals("home-9", decoded.homeSessionCid)
        assertEquals(prefs, decoded)
    }

    @Test
    fun changingTheHomeSessionKeepsTheSourceAndDropsOnlyTheId() {
        val prefs = AppPrefs().withHomeSessionBound("desktop", "home-1")
        val cleared = prefs.withHomeSessionCleared()
        assertEquals("", cleared.homeSessionCid)
        assertEquals("desktop", cleared.homeSessionSource)
        // The archived host data is untouched: nothing else moves.
        assertEquals(prefs.homeLaunchMode, cleared.homeLaunchMode)
    }

    @Test
    fun unpairingClearsTheHomeSessionId() {
        val prefs = AppPrefs()
            .withHomeSessionBound("desktop", "home-1")
            .withLastConversation("desktop", "work-1")
        val wiped = prefs.withIdentityCleared()
        assertEquals("a new host must not inherit the old home conversation", "", wiped.homeSessionCid)
        assertEquals("", wiped.lastCid)
    }

    // -- opening a work session never rebinds the home -----------------------

    @Test
    fun openingAWorkSessionMovesOnlyTheLastConversation() {
        // The dedicated reading, pinned explicitly: the default is fresh now.
        val prefs = AppPrefs()
            .copy(homeLaunchMode = HOME_LAUNCH_DEDICATED)
            .withHomeSessionBound("desktop", "home-1")
            .withLastConversation("desktop", "work-1")
        val opened = prefs
            .withLastConversation("desktop", "work-2")
            .withReadMarked("desktop", "work-2", 123L)
        assertEquals("home-1", opened.homeSessionCid)
        assertEquals("desktop", opened.homeSessionSource)
        assertEquals("desktop", opened.lastSource)
        assertEquals("work-2", opened.lastCid)
        // Two conversations of the same source: the home stays bound to its
        // own cid, and reading the work session moves only that cid's cursor.
        assertEquals(0L, opened.readAt("desktop", "home-1"))
        assertEquals(123L, opened.readAt("desktop", "work-2"))
        val target = opened.homeLaunchTarget(
            mapOf(Source.Desktop to listOf(row("home-1", 1), row("work-2", 2)))
        )
        assertEquals("home-1", target.cid)
    }

    @Test
    fun openChatNeverWritesTheHomeBinding() {
        // The controller must route the opened conversation through the
        // last-conversation helper only: assigning homeSessionCid there
        // would silently rebind the home screen to a work session.
        val text = sourceOf("data/AppController.kt")
        val body = text.substringAfter("fun openChat(source: Source, cid: String)")
            .substringBefore("fun openChatAtSeq")
        assertTrue("openChat must keep lastSource/lastCid", body.contains("withLastConversation"))
        assertFalse("openChat must not touch the home binding", body.contains("homeSessionCid"))
        assertFalse("openChat must not bind a home session", body.contains("withHomeSessionBound"))
    }

    // -- the interface the UI layer calls ------------------------------------

    @Test
    fun controllerExposesTheHomeInterface() {
        val text = sourceOf("data/AppController.kt")
        listOf(
            "fun homeTarget(): HomeLaunchTarget",
            "fun ensureHomeSession(onReady: (Source, String) -> Unit)",
            "fun resetHomeSession()",
            "fun pendingCount(): Int",
            "suspend fun refreshActivity(): ActivityResponse?",
            "fun cancelQueuedSend(source: Source, cid: String, queueId: String)",
            "fun forceQueuedSend(source: Source, cid: String, queueId: String)"
        ).forEach { signature ->
            assertTrue("missing controller endpoint: $signature", text.contains(signature))
        }
    }
}
