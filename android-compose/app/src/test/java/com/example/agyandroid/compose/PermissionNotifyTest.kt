package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.ACTION_PERMISSION_ALLOW
import com.example.agyandroid.compose.data.ACTION_PERMISSION_DENY
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.EXTRA_NOTIF_ID
import com.example.agyandroid.compose.data.EXTRA_OPTION_ID
import com.example.agyandroid.compose.data.EXTRA_REQUEST_ID
import com.example.agyandroid.compose.data.PermissionActionOutcome
import com.example.agyandroid.compose.data.PermissionOption
import com.example.agyandroid.compose.data.PermissionRequest
import com.example.agyandroid.compose.data.approvalButtons
import com.example.agyandroid.compose.data.isCidShape
import com.example.agyandroid.compose.data.permissionActionFor
import com.example.agyandroid.compose.data.permissionActionOutcome
import com.example.agyandroid.compose.data.permissionActionRequestCode
import com.example.agyandroid.compose.data.permissionResolveBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.5.0 F6 locks: the in-place approval's notification plumbing.
 *
 * Three things must hold without a device: the two buttons carry the right
 * option ids (and a question card carries none), the broadcast's extras are
 * read back strictly, and the receiver cannot be reached from outside the
 * app. The request-code rules matter because two PendingIntents that differ
 * only in extras are the same PendingIntent — the bug this test pins.
 */
class PermissionNotifyTest {

    private val cid = "11111111-2222-4333-8444-555555555555"

    private fun permission(options: List<PermissionOption>) = PermissionRequest(
        id = "req-1", source = "desktop", sessionId = cid, toolName = "run_shell",
        title = "要执行命令", command = "dir", options = options
    )

    private val allowDeny = listOf(
        PermissionOption("allow_once", "允许一次", "allow_once"),
        PermissionOption("allow_always", "总是允许", "allow_always"),
        PermissionOption("reject_once", "拒绝", "reject_once")
    )

    // ---- option matching ------------------------------------------------

    @Test
    fun allowAndDenyComeFromTheCardsOwnKinds() {
        val buttons = approvalButtons(permission(allowDeny))!!
        // First allow-kind option wins; the first non-allow is the deny side.
        assertEquals("allow_once", buttons.allowOptionId)
        assertEquals("reject_once", buttons.denyOptionId)
        assertEquals("允许一次", buttons.allowLabel)
        assertEquals("拒绝", buttons.denyLabel)
    }

    @Test
    fun nameOnlyOptionsStillClassify() {
        val buttons = approvalButtons(
            permission(
                listOf(
                    PermissionOption("o1", "Allow", ""),
                    PermissionOption("o2", "Deny", "")
                )
            )
        )!!
        assertEquals("o1", buttons.allowOptionId)
        assertEquals("o2", buttons.denyOptionId)
    }

    @Test
    fun aMissingSideRendersOnlyTheOtherButton() {
        val onlyAllow = approvalButtons(permission(listOf(PermissionOption("a", "允许", "allow_once"))))!!
        assertEquals("a", onlyAllow.allowOptionId)
        assertNull(onlyAllow.denyOptionId)

        val onlyDeny = approvalButtons(permission(listOf(PermissionOption("d", "拒绝", "reject_once"))))!!
        assertNull(onlyDeny.allowOptionId)
        assertEquals("d", onlyDeny.denyOptionId)
    }

    @Test
    fun labelsFallBackWhenTheCardHasNoName() {
        val buttons = approvalButtons(
            permission(
                listOf(
                    PermissionOption("a", "", "allow_once"),
                    PermissionOption("d", " ", "reject_once")
                )
            )
        )!!
        assertEquals("允许", buttons.allowLabel)
        assertEquals("拒绝", buttons.denyLabel)
    }

    @Test
    fun anUnclassifiableCardGetsNoButtons() {
        // No options at all, or options whose ids are blank: nothing to post.
        assertNull(approvalButtons(permission(emptyList())))
        assertNull(approvalButtons(permission(listOf(PermissionOption(" ", "允许", "allow_once")))))
        // A card with no id cannot be resolved, so it keeps tap-to-open only.
        assertNull(approvalButtons(permission(allowDeny).copy(id = "")))
    }

    @Test
    fun questionCardsAreNeverAnsweredFromTheShade() {
        // QuestionOption / Question is a different type and never reaches
        // approvalButtons; the guard is the API shape itself.
        val questionish = PermissionRequest(id = "q1", options = emptyList())
        assertNull(approvalButtons(questionish))
    }

    // ---- extras parsing --------------------------------------------------

    @Test
    fun extrasRoundTripForBothButtons() {
        val extras = mapOf(
            AppController.EXTRA_SOURCE to "desktop",
            AppController.EXTRA_CID to cid,
            EXTRA_REQUEST_ID to "req-1",
            EXTRA_OPTION_ID to "allow_once",
            EXTRA_NOTIF_ID to "123456",
            com.example.agyandroid.compose.data.EXTRA_NOTIF_TITLE to "待审批 · run_shell"
        )
        val allow = permissionActionFor(ACTION_PERMISSION_ALLOW) { extras[it] }!!
        assertTrue(allow.allow)
        assertEquals(cid, allow.cid)
        assertEquals("req-1", allow.requestId)
        assertEquals("allow_once", allow.optionId)
        assertEquals(123456, allow.notifId)
        assertEquals("desktop", allow.sourceWire)
        assertEquals("待审批 · run_shell", allow.title)

        val deny = permissionActionFor(ACTION_PERMISSION_DENY) { extras[it] }!!
        assertFalse(deny.allow)
        assertEquals("allow_once", deny.optionId)
    }

    @Test
    fun notifIdAlsoArrivesAsAnIntExtra() {
        // The on-device shape that broke F6: the notification id travelled
        // as a real Int extra, where getStringExtra returns null and the old
        // string-only reader silently dropped every tap. The Int channel
        // must carry it when no String extra is present.
        val strings = mapOf(
            AppController.EXTRA_SOURCE to "desktop",
            AppController.EXTRA_CID to cid,
            EXTRA_REQUEST_ID to "req-1",
            EXTRA_OPTION_ID to "allow_once"
            // no EXTRA_NOTIF_ID string
        )
        val action = permissionActionFor(
            ACTION_PERMISSION_ALLOW,
            intExtra = { name -> if (name == EXTRA_NOTIF_ID) 424242 else null },
            extra = { strings[it] }
        )!!
        assertEquals(424242, action.notifId)
        // And with neither channel carrying it, the broadcast is still ignored.
        assertNull(
            permissionActionFor(ACTION_PERMISSION_ALLOW, intExtra = { null }) { strings[it] }
        )
    }

    @Test
    fun aMissingSourceDefaultsToDesktop() {
        val extras = mapOf(
            AppController.EXTRA_CID to cid,
            EXTRA_REQUEST_ID to "req-1",
            EXTRA_OPTION_ID to "reject_once",
            EXTRA_NOTIF_ID to "7"
        )
        val action = permissionActionFor(ACTION_PERMISSION_DENY) { extras[it] }!!
        assertEquals("desktop", action.sourceWire)
    }

    @Test
    fun malformedBroadcastsAreIgnored() {
        fun parse(overrides: Map<String, String?>) = permissionActionFor(ACTION_PERMISSION_ALLOW) { name ->
            overrides[name]
        }
        val good = mapOf(
            AppController.EXTRA_SOURCE to "desktop",
            AppController.EXTRA_CID to cid,
            EXTRA_REQUEST_ID to "req-1",
            EXTRA_OPTION_ID to "allow_once",
            EXTRA_NOTIF_ID to "9"
        )
        // Alien action: the app's other broadcasts must not post answers.
        assertNull(permissionActionFor("android.intent.action.SCREEN_ON") { good[it] })
        assertNull(permissionActionFor(null) { good[it] })
        // Missing or malformed pieces.
        assertNull(parse(good - EXTRA_NOTIF_ID))
        assertNull(parse(good + (EXTRA_NOTIF_ID to "not-a-number")))
        assertNull(parse(good - EXTRA_OPTION_ID))
        assertNull(parse(good - EXTRA_REQUEST_ID))
        assertNull(parse(good + (EXTRA_REQUEST_ID to "   ")))
        assertNull(parse(good + (EXTRA_OPTION_ID to " ")))
        // A cid that is not a UUID cannot name a session.
        assertNull(parse(good + (AppController.EXTRA_CID to "11111111")))
        assertNull(parse(good + (AppController.EXTRA_CID to "../../etc")))
        // An unknown source is not silently rewritten to desktop.
        assertNull(parse(good + (AppController.EXTRA_SOURCE to "cli")))
    }

    @Test
    fun cidShapeAcceptsOnlyUuids() {
        assertTrue(isCidShape(cid))
        assertTrue(isCidShape("22222222-3333-4444-8555-666666666666"))
        assertFalse(isCidShape(""))
        assertFalse(isCidShape("11111111-2222-4333-8444-55555555555"))
        assertFalse(isCidShape("11111111_2222_4333_8444_555555555555"))
        assertFalse(isCidShape("zz111111-2222-4333-8444-555555555555"))
    }

    // ---- request codes ---------------------------------------------------

    @Test
    fun allowAndDenyNeverShareARequestCode() {
        // Same extras-shape, different action: without distinct request codes
        // the two PendingIntents collapse and the last one built wins.
        val allow = permissionActionRequestCode(cid, "req-1", allow = true)
        val deny = permissionActionRequestCode(cid, "req-1", allow = false)
        assertNotEquals(allow, deny)
        assertTrue(allow >= 0 && deny >= 0)
    }

    @Test
    fun requestCodesSeparateCardsAndSessions() {
        val first = permissionActionRequestCode(cid, "req-1", allow = true)
        val second = permissionActionRequestCode(cid, "req-2", allow = true)
        val otherSession = permissionActionRequestCode(
            "22222222-3333-4444-8555-666666666666", "req-1", allow = true
        )
        assertNotEquals(first, second)
        assertNotEquals(first, otherSession)
        assertNotEquals(second, otherSession)
    }

    @Test
    fun requestCodesAreStableAcrossRebuilds() {
        // A re-posted notification (same card) must update its PendingIntent
        // instead of stacking a second one.
        assertEquals(
            permissionActionRequestCode(cid, "req-1", allow = true),
            permissionActionRequestCode(cid, "req-1", allow = true)
        )
    }

    // ---- resolve outcome and body ---------------------------------------

    @Test
    fun only200And409ClearTheNotification() {
        assertEquals(PermissionActionOutcome.Resolved, permissionActionOutcome(200))
        assertEquals(PermissionActionOutcome.Resolved, permissionActionOutcome(204))
        assertEquals(PermissionActionOutcome.AlreadyResolved, permissionActionOutcome(409))
        assertEquals(PermissionActionOutcome.Failed, permissionActionOutcome(400))
        assertEquals(PermissionActionOutcome.Failed, permissionActionOutcome(401))
        assertEquals(PermissionActionOutcome.Failed, permissionActionOutcome(500))
        assertEquals(PermissionActionOutcome.Failed, permissionActionOutcome(null))
        assertTrue(permissionActionOutcome(200).shouldClearNotification)
        assertTrue(permissionActionOutcome(409).shouldClearNotification)
        assertFalse(permissionActionOutcome(503).shouldClearNotification)
    }

    @Test
    fun resolveBodyCarriesExactlyTwoEscapedFields() {
        assertEquals(
            """{"source":"desktop","optionId":"allow_once"}""",
            permissionResolveBody("desktop", "allow_once")
        )
        assertEquals(
            """{"source":"desktop","optionId":"a\"b\\c"}""",
            permissionResolveBody("desktop", "a\"b\\c")
        )
    }

    // ---- manifest gate ---------------------------------------------------

    @Test
    fun receiverIsDeclaredAndNotExported() {
        val manifest = File("src/main/AndroidManifest.xml").readText().normalizeNewlines()
        val start = manifest.indexOf("<receiver")
        assertTrue("no <receiver> node in the manifest", start >= 0)
        val tag = manifest.substring(start, manifest.indexOf('>', manifest.indexOf(".PermissionActionReceiver", start)))
        assertTrue("receiver must be declared: $tag", tag.contains("android:name=\".PermissionActionReceiver\""))
        assertTrue("receiver must be exported=false: $tag", tag.contains("android:exported=\"false\""))
        assertFalse("a permission guard would be dead weight, not a substitute: $tag", tag.contains("android:permission"))
    }

    @Test
    fun appCannotStartTheReceiverFromAnotherProcess() {
        // The receiver class itself must not be a component any other app can
        // address: nothing in app/src/main names an intent-filter for it.
        val manifest = File("src/main/AndroidManifest.xml").readText().normalizeNewlines()
        val start = manifest.indexOf(".PermissionActionReceiver")
        val end = manifest.indexOf("/>", start)
        val node = manifest.substring(start, if (end < 0) manifest.length else end)
        assertFalse("receiver must not advertise an intent filter: $node", node.contains("intent-filter"))
    }

    @Test
    fun senderAndReceiverAgreeOnTheNotifIdTypeAndTheTimeoutStaysUnderTheAnrLine() {
        // Static contract pin (the JVM cannot marshal a real Intent): the
        // sender writes EXTRA_NOTIF_ID as a String, the receiver reads both
        // the String and the legacy Int shape, and the resolve budget sits
        // below Android's ~10s background-broadcast ANR line.
        val receiver = File(
            "src/main/java/com/example/agyandroid/compose/PermissionActionReceiver.kt"
        ).readText().normalizeNewlines()
        assertTrue(
            "sender must write the notif id as a String extra",
            receiver.contains("putExtra(EXTRA_NOTIF_ID, notifId.toString())")
        )
        assertTrue(
            "receiver must read the String shape",
            receiver.contains("intent.getStringExtra(name)")
        )
        assertTrue(
            "receiver must also read the legacy Int shape",
            receiver.contains("intent.getIntExtra(name")
        )
        assertEquals(9_000L, PermissionActionReceiver.RESOLVE_TIMEOUT_MS)
    }

    @Test
    fun resolveRouteIsTheAuthenticatedOne() {
        // The client and the bridge must agree on the path the notification
        // posts to; a typo here would silently 404 every tap.
        val api = File("src/main/java/com/example/agyandroid/compose/data/ApiClient.kt")
            .readText().normalizeNewlines()
        assertTrue(
            "ApiClient must post the resolve route",
            api.contains("listOf(\"api\", \"v1\", \"sessions\", cid, \"permissions\", requestId, \"resolve\")")
        )
    }
}
