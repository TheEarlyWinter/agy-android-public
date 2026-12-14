package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File

/**
 * v1.4.0 ghost bubble regression suite (long session 11111111):
 *
 * - user bubble ("please verify in a new session") pinned under the LAST row of
 *   the chat, still there after `am force-stop` + cold start, read-only open;
 * - bridge side clean (`state/pending.json` == `{}`, zero hits for the text);
 * - `transcript.jsonl` holds it at L1865 of 2553, followed by MODEL records.
 *
 * So it is a client-side seq-0 echo whose pending record nothing retires.
 * These tests pin the three candidate landing points and the fixes:
 *   1) a seq<=0 row in LocalCache — impossible to write (every writer filters
 *      `seq > 0`); still excluded from reads and swept if an old build left one;
 *   2) prefs.pendingSends — THE hit: a legacy record (`createdAtMs == 0`,
 *      `baseSeq == 0`) whose only legal proof used to be the 80-row tail page,
 *      which can never contain seq 1865;
 *   3) recoveredSends/queuedSends — rendering paths that are cards/rows, not a
 *      bottom bubble.
 */
class GhostEchoTest {

    private val cid = "11111111"
    private val zombieText = "please verify in a new session"

    // ---- The pure predicates -------------------------------------------------

    @Test
    fun onlySeqZeroUserEchoRowsCarryAClientMessageId() {
        val echo = Message(id = "local:cm-1", role = Role.User, text = "hi", seq = 0)
        assertEquals("cm-1", localEchoClientMessageId(echo))
        assertTrue(isLocalEcho(echo))

        // Real history is never an echo, whatever its id looks like.
        assertEquals("", localEchoClientMessageId(echo.copy(seq = 1865)))
        // Assistant/thought rows are not the user's echoed line.
        assertEquals("", localEchoClientMessageId(echo.copy(role = Role.Assistant)))
        assertEquals("", localEchoClientMessageId(echo.copy(role = Role.Thought)))
        // A plain history id is not an echo.
        assertEquals("", localEchoClientMessageId(echo.copy(id = "m-1865")))
        assertFalse(isLocalEcho(Message(id = "m-1865", role = Role.User, seq = 1865)))
    }

    @Test
    fun unownedLocalEchoesDropsExactlyTheRowsNoRecordOwns() {
        val rows = listOf(
            Message(id = "m-1865", role = Role.User, text = zombieText, seq = 1865),
            Message(id = "m-1866", role = Role.Assistant, text = "收到，我这就开", seq = 1866),
            Message(id = "local:cm-zombie", role = Role.User, text = zombieText, seq = 0),
            Message(id = "local:cm-live", role = Role.User, text = "还在发", seq = 0),
        )
        val orphans = unownedLocalEchoes(rows, ownedClientMessageIds = setOf("cm-live"))
        assertEquals(listOf("local:cm-zombie"), orphans.map { it.id })
        // The counterexample from the earlier review: an OWNED echo must never
        // be swept just because its text also appears in history ("继续"
        // sent twice) — that would delete a live send's bubble.
        assertTrue(unownedLocalEchoes(rows, setOf("cm-live", "cm-zombie")).isEmpty())
        // Nothing is decided by text here: an owned echo is kept whatever it
        // says, and both echoes go only when neither has a record.
        assertTrue(unownedLocalEchoes(rows.filter { it.seq == 0L }, setOf("cm-zombie", "cm-live")).isEmpty())
        assertEquals(
            listOf("local:cm-zombie", "local:cm-live"),
            unownedLocalEchoes(rows.filter { it.seq == 0L }, emptySet()).map { it.id }
        )
    }

    @Test
    fun cachedTextProofNeedsARowAboveTheBaselineAndAStepAfterIt() {
        // The real shape: text at 1865, an assistant step at 1866.
        assertTrue(cachedTextProvesDelivery(CachedTextProof(1865, 1866), sinceSeq = 0))
        // Same text, nothing after it: the turn may still be running.
        assertFalse(cachedTextProvesDelivery(CachedTextProof(1865, 0), sinceSeq = 0))
        // The step must be ABOVE the match (5 < 10 must not count as "a step
        // after it" — the whole point of the relative second query).
        assertFalse(cachedTextProvesDelivery(CachedTextProof(10, 5), sinceSeq = 0))
        // The "继续 sent twice" trap: a matching row at or below the send's
        // own baseline predates this send and proves nothing.
        assertFalse(cachedTextProvesDelivery(CachedTextProof(1865, 1866), sinceSeq = 1865))
        assertFalse(cachedTextProvesDelivery(CachedTextProof(100, 101), sinceSeq = 2553))
        // No match / no proof at all.
        assertFalse(cachedTextProvesDelivery(null, sinceSeq = 0))
        assertFalse(cachedTextProvesDelivery(CachedTextProof(0, 0), sinceSeq = 0))
    }

    @Test
    fun theProofQueriesBindTheWinnowedIdentityNotRawText() {
        val (matchSql, matchArgs) = cachedTextMatchQuery("desktop", cid, zombieText, sinceSeq = 0)
        // A match can only be durable history: user role, exact trimmed text,
        // and strictly above the baseline. `seq>?` binds as text and is
        // converted by the INTEGER column's affinity (the trap
        // messagesPageQuery documents).
        assertTrue(matchSql.contains("role='user'"))
        assertTrue(matchSql.contains("TRIM(text)=TRIM(?)"))
        assertTrue(matchSql.contains("seq>?"))
        assertArrayEquals(arrayOf("desktop", cid, zombieText, "0"), matchArgs)
        // An empty cmid/text never produces a wildcard match.
        assertFalse(matchSql.contains("LIKE"))

        val (stepSql, stepArgs) = cachedStepAfterQuery("desktop", cid, matchedSeq = 1865)
        assertTrue(stepSql.contains("role<>'user'"))
        assertTrue(stepSql.contains("seq>?"))
        assertArrayEquals(arrayOf("desktop", cid, "1865"), stepArgs)
    }

    @Test
    fun aLegacyRecordRetiresOnDurableTextProofEvenWithoutAnIdleReport() {
        val now = 1_700_000_100_000L
        fun decide(running: Boolean?, legacy: Boolean) = pendingRetireAction(
            accepted = true, snapshotValid = true, echoStillLocal = true,
            cmidInQueue = false, hostRunning = running,
            createdAtMs = if (legacy) 0L else now - 120_000,
            baseSeq = if (legacy) 0L else 1865L,
            historyMaxSeq = 2553, lastAssistantAt = 0,
            textFollowedByStep = true, nowMs = now
        )
        // The legacy ghost shape: a pre-upgrade record with no clock, durable proof
        // in hand. It cannot be the turn the host runs NOW, so the idle gate
        // must not keep it (that gate is why the zombie survived).
        assertEquals(PendingRetire.StaleAccepted, decide(running = false, legacy = true))
        assertEquals(PendingRetire.StaleAccepted, decide(running = null, legacy = true))
        assertEquals(PendingRetire.StaleAccepted, decide(running = true, legacy = true))
        // A record written in THIS run keeps every guard: while the host may
        // still be running our turn, the proof is not enough.
        assertEquals(PendingRetire.None, decide(running = true, legacy = false))
        assertEquals(PendingRetire.None, decide(running = null, legacy = false))
        assertEquals(PendingRetire.StaleAccepted, decide(running = false, legacy = false))
    }

    @Test
    fun aLegacyRecordWithoutProofStillNeverRetires() {
        // F3 counterexample (kept from review round 5): with baseSeq 0
        // "history advanced" is trivially true, so only text evidence may
        // decide — and an old identical line that our own send never matched
        // is exactly what proof=false means.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = 0, baseSeq = 0,
                historyMaxSeq = 2553, lastAssistantAt = 1_700_000_000_000L,
                textFollowedByStep = false, nowMs = 1_700_000_100_000L
            )
        )
    }

    // ---- Send baseline: the store is not the only source of truth -----------

    @Test
    fun sendBaselineTakesTheHigherOfStoreAndCache() {
        // The reviewed hole: a sync is durable but has not been merged into
        // the store yet, so the store says 2400 while the cache already holds
        // 2553. The baseline must be the cache's (higher) number.
        assertEquals(2553L, echoBaseSeq(storeMaxSeq = 2400L, cacheMaxSeq = 2553L))
        // A cache behind the store never lowers it.
        assertEquals(2553L, echoBaseSeq(storeMaxSeq = 2553L, cacheMaxSeq = 2400L))
        // Nothing known on either side (a brand-new session).
        assertEquals(0L, echoBaseSeq(storeMaxSeq = 0L, cacheMaxSeq = 0L))
        // A seq-0 echo in the store must not drag the baseline down / negative
        // garbage from an empty MAX must not leak through.
        assertEquals(7L, echoBaseSeq(storeMaxSeq = 0L, cacheMaxSeq = 7L))
        assertEquals(7L, echoBaseSeq(storeMaxSeq = 7L, cacheMaxSeq = -1L))
    }

    @Test
    fun aHigherCacheBaselineBlocksTheOlderIdenticalLine() {
        // The duplicate's real copy landed at 2450 (step at 2451) while the
        // store still shows 2400 — i.e. it is ABOVE the stale store view and
        // BELOW the true baseline (the cache's 2553). With the old baseline
        // the proof fires; with the reviewed one it cannot.
        val proof = CachedTextProof(matchedSeq = 2450, stepSeq = 2451)
        val oldBaseline = 2400L
        val newBaseline = echoBaseSeq(storeMaxSeq = 2400L, cacheMaxSeq = 2553L)
        assertEquals(2553L, newBaseline)
        assertFalse("an old identical line must not prove a fresh duplicate", cachedTextProvesDelivery(proof, newBaseline))
        // Sanity: the same numbers with the low baseline would have retired it.
        assertTrue(cachedTextProvesDelivery(proof, oldBaseline))
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false, createdAtMs = 0, baseSeq = newBaseline,
                historyMaxSeq = 2553, lastAssistantAt = 0,
                textFollowedByStep = cachedTextProvesDelivery(proof, newBaseline),
                nowMs = 1_700_000_100_000L
            )
        )
    }

    // ---- The real data shape, end to end ------------------------------------

    @Test
    fun coldStartSeedPlusOneValidSnapshotDropsTheLegacyGhostButKeepsTheHistoryRow() {
        val store = ChatStore()

        // What LocalCache holds for this conversation: the whole timeline,
        // including the real copy at seq 1865 with NO cmid stamp (the bridge
        // dropped the stamp when it restarted — that is why the cmid table
        // alone could never complete this record) and an assistant step 1866.
        val durable = buildList {
            add(Message(id = "m-1865", role = Role.User, text = zombieText, seq = 1865))
            add(Message(id = "m-1866", role = Role.Assistant, text = "收到，我这就开", seq = 1866))
            // The rest of the real 2553-row timeline, so the cache's 160-row
            // seed window and the 80-row tail page both stop far above 1865 —
            // the geometric reason the tail page could never prove anything.
            for (s in 1867..2553) {
                add(
                    Message(
                        id = "m-$s",
                        role = if (s % 2 == 0) Role.User else Role.Assistant,
                        text = "后续 $s",
                        seq = s.toLong()
                    )
                )
            }
        }
        // One leftover seq-0 echo row, the shape an older build could have
        // written before the writers learned to filter `seq > 0`.
        val cacheRows = durable.toMutableList()
        cacheRows += Message(id = "local:cm-zombie", role = Role.User, text = zombieText, seq = 0)

        // (1) Cold start: prefs still hold the legacy pending record, so the
        // echo is rebuilt as a seq-0 row.
        val stored = StoredPendingSend(clientMessageId = "cm-zombie", text = zombieText, accepted = true)
        assertEquals("legacy record has no clock", 0L, stored.createdAtMs)
        assertEquals("and no baseline", 0L, stored.baseSeq)
        store.appendLocalUser(Source.Desktop, cid, zombieText, emptyList(), "cm-zombie")

        // (2) Cache seed paints the newest 160 rows — 2394..2553, so the real
        //     copy at 1865 is NOT among them (exactly the device's situation).
        val seed = cacheRows.filter { it.seq > 0 }.sortedBy { it.seq }.takeLast(160)
        assertEquals(2394L, seed.first().seq)
        store.seedConversation(Source.Desktop, cid, seed, partial = true)

        // (3) Opening the chat fetches the 80-row tail: every row is already
        // known, so nothing consumes the echo — the pre-fix state.
        val page = durable.filter { it.seq >= 2474 }
        store.setHistory(Source.Desktop, cid, page)
        val before = store.conversation(Source.Desktop, cid).messages
        assertTrue(
            "premise: the zombie echo is still there and sorted to the bottom",
            before.any { it.id == "local:cm-zombie" } && before.last().id == "local:cm-zombie"
        )

        // (4) The durable proof, exactly as the controller computes it.
        //     The tail page alone still proves nothing — that was the bug.
        assertFalse(historyTextFollowedByStep(page, zombieText, sinceSeq = 0L))
        val proof = CachedTextProof(matchedSeq = 1865, stepSeq = 1866)
        assertTrue(cachedTextProvesDelivery(proof, sinceSeq = 0L))

        // (5) Reconcile with a still-valid snapshot: legacy record (no clock),
        //     explicit host-idle page. It retires on the durable evidence.
        val decision = pendingRetireAction(
            accepted = true, snapshotValid = true, echoStillLocal = true,
            cmidInQueue = false, hostRunning = false,
            createdAtMs = 0, baseSeq = 0,
            historyMaxSeq = page.maxOf { it.seq }, lastAssistantAt = 0,
            textFollowedByStep = cachedTextProvesDelivery(proof, 0),
            nowMs = 1_700_000_100_000L
        )
        assertEquals(PendingRetire.StaleAccepted, decision)
        assertFalse("durable proof ⇒ the words are in history ⇒ no tray card", retiredSendNeedsTray(true))

        // (6) The controller's retire arm, verbatim: echo gone, cache row gone
        //     by the DELETE predicate, record gone (so owned set is empty).
        assertTrue(store.rollbackLocalEcho(Source.Desktop, cid, "cm-zombie", clearSending = false))
        cacheRows.removeAll { it.seq <= 0L && it.id == "local:cm-zombie" }
        store.dropUnownedLocalEchoes(Source.Desktop, cid, emptySet())

        // Store: no seq-0 row left, and no tail row was damaged.
        val after = store.conversation(Source.Desktop, cid).messages
        assertTrue("no seq-0 echo may survive", after.none { it.seq <= 0L })
        assertFalse(after.any { it.id == "local:cm-zombie" })
        assertFalse(store.conversation(Source.Desktop, cid).unconfirmedEchoIds.contains("cm-zombie"))
        // The seeded prefix that tiles onto the page (2394..2473) and the page
        // itself all survive; only the phantom row is gone.
        assertEquals(160, after.size)
        assertEquals("m-2553", after.last().id)
        assertTrue(after.all { it.seq > 0L })

        // Cache: the echo row is gone, the REAL message is untouched, and the
        // whole durable timeline survives byte for byte otherwise.
        assertTrue("cache must hold no seq<=0 row", cacheRows.none { it.seq <= 0L })
        assertTrue("the delivered copy must stay", cacheRows.any { it.id == "m-1865" && it.seq == 1865L })
        assertEquals(durable.size, cacheRows.size)
        assertEquals(durable, cacheRows)

        // A second cold start cannot seed the ghost back: no seq-0 row exists
        // on either side any more.
        assertTrue(unownedLocalEchoes(cacheRows, emptySet()).isEmpty())
        assertEquals(listOf("m-1865"), cacheRows.filter { it.text == zombieText }.map { it.id })
    }

    @Test
    fun anOrphanEchoWithoutAnyRecordIsDroppedAtSeed() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, cid, "没人认领的回显", emptyList(), "cm-lost")
        assertEquals(1, store.conversation(Source.Desktop, cid).messages.size)

        // No pending record owns it (prefs lost, or it was retired without
        // the echo being cleared) ⇒ the sweep deletes it.
        val removed = store.dropUnownedLocalEchoes(Source.Desktop, cid, emptySet())
        assertEquals(listOf("cm-lost"), removed)
        assertTrue(store.conversation(Source.Desktop, cid).messages.isEmpty())
        assertTrue(store.conversation(Source.Desktop, cid).unconfirmedEchoIds.isEmpty())
    }

    @Test
    fun anOwnedEchoSurvivesEverySweep() {
        val store = ChatStore()
        store.appendLocalUser(Source.Desktop, cid, "正在发", emptyList(), "cm-keep")
        assertTrue(store.dropUnownedLocalEchoes(Source.Desktop, cid, setOf("cm-keep")).isEmpty())
        assertEquals(
            listOf("cm-keep"),
            store.conversation(Source.Desktop, cid).messages.map { localEchoClientMessageId(it) }
        )
    }

    // ---- Wiring: the fixes are actually reachable ---------------------------

    private fun mainSource(rel: String): String {
        val f = File("src/main/java/com/example/agyandroid/compose/$rel")
        assertTrue("missing $rel", f.isFile)
        // Same CRLF trap as Phase9RegressionTest: a Windows checkout writes
        // these files with \r\n, so match on normalized text.
        return f.readText().normalizeNewlines()
    }

    /** Occurrences of a literal needle (regex would choke on `{ … }`). */
    private fun count(haystack: String, needle: String): Int =
        haystack.split(needle).size - 1

    @Test
    fun windowsNeverStoreASeqZeroRowAndReadsSkipLegacyOnes() {
        val cache = mainSource("data/LocalCache.kt")
        // Every writer filters: saveMessages, saveMessagesAndCursor and
        // replaceConversation all go through `filter { it.seq > 0 }`.
        assertTrue(cache.contains("val sequenced = msgs.filter { it.seq > 0 }"))
        assertTrue(cache.contains("insertMessages(db, source, cid, msgs.filter { it.seq > 0 })"))
        assertTrue(
            "all three writers must filter, found " +
                count(cache, "msgs.filter { it.seq > 0 }"),
            count(cache, "msgs.filter { it.seq > 0 }") >= 3
        )
        // Reads exclude a legacy seq-0 row instead of seeding it.
        assertTrue(cache.contains("if (message.seq <= 0L) continue"))
        // The delete is scoped to seq<=0 and matched by the exact echo id.
        assertTrue(cache.contains("\"source=? AND cid=? AND seq<=0 AND id=?\""))
        assertTrue(cache.contains("\"source=? AND cid=? AND seq<=0\""))
    }

    @Test
    fun theControllerUsesTheDurableProofAndSweepsEveryMergePoint() {
        val controller = mainSource("data/AppController.kt")

        // (a) evidence computed before every reconcile and handed in.
        assertTrue(controller.contains("private suspend fun echoEvidence(key: ConvKey): EchoEvidence"))
        assertTrue(controller.contains("localCache.cachedTextProof("))
        assertEquals(
            "the incremental reconcile must pass the evidence",
            1,
            count(controller, "history = result.messages, evidence = evidence")
        )
        assertEquals(
            "the tail-page reconcile must pass the evidence",
            1,
            count(controller, "history = page.messages, evidence = evidence")
        )
        assertTrue(controller.contains("cmid in evidence.proven ||"))
        assertTrue(controller.contains("textAbsentLegacy = cmid in evidence.absent"))

        // (b) the retire/complete arms clear the durable echo by cmid.
        val retireArm = controller.substringAfter("if (retire == PendingRetire.StaleAccepted) {")
            .substringBefore("continue")
        assertTrue(
            "the retired echo must also leave the cache",
            retireArm.contains("localCache.deleteLocalEcho(key.source, key.cid, cmid)")
        )
        val completeArm = controller.substringAfter("PendingReconcile.Complete -> {")
            .substringBefore("PendingReconcile.Keep")
        assertTrue(
            "Complete must not leave the echo behind",
            completeArm.contains("store.rollbackLocalEcho(key.source, key.cid, cmid, clearSending = false)")
        )
        assertTrue(
            "Complete must delete the durable copy too",
            completeArm.contains("localCache.deleteLocalEcho(key.source, key.cid, cmid)")
        )

        // (b2) the send baseline consults the durable side, and the contract
        //      that keeps pruneUnownedEchoes safe is spelled out in submit().
        assertTrue(controller.contains("baseSeq = echoBaseSeq("))
        assertTrue(controller.contains("cacheMaxSeq = knownMaxSeq[key] ?: 0L"))
        assertTrue("the mirror must be refreshed from the cache at open",
            controller.contains("noteMaxSeq(key, localCache.maxSeqForConversation(source, cid))"))
        assertTrue("and from every page that is about to become durable",
            count(controller, "noteMaxSeq(key, page.messages)") >= 1 &&
                count(controller, "noteMaxSeq(key, result.messages)") >= 1 &&
                count(controller, "noteMaxSeq(key, result.lockedUpper)") >= 1)
        assertTrue(
            "submit() must document the no-suspension contract",
            controller.contains("CONTRACT (do not insert a suspension point here)")
        )
        val cache = mainSource("data/LocalCache.kt")
        assertTrue(cache.contains("suspend fun maxSeqForConversation(source: Source, cid: String)"))
        assertTrue(cache.contains("SELECT COALESCE(MAX(seq),0) FROM messages WHERE source=? AND cid=?"))

        // (c) the sweep runs at seed, after the tail page, after each
        //     incremental merge and inside reconcile (whose early returns
        //     would otherwise skip it on the ghost's path).
        assertTrue(controller.contains("private fun pruneUnownedEchoes(key: ConvKey)"))
        assertTrue(controller.contains("localCache.deleteLocalEchoes(key.source, key.cid, owned)"))
        assertTrue(controller.contains("store.dropUnownedLocalEchoes(key.source, key.cid, owned)"))
        val sweeps = count(controller, "pruneUnownedEchoes(key)")
        assertTrue("expected the sweep at every merge/seed point, found $sweeps", sweeps >= 5)
        assertTrue(controller.contains("if (identityGuard.isCurrent(identityAtStart)) pruneUnownedEchoes(key)"))
    }

    // ---- Round 2: evidence that actually exists on the device ---------------

    /**
     * The device, once the fix was built: LocalCache held 398 rows for this
     * session, seq 1945..2342, and the zombie's text appeared in NONE of them
     * (`select count(*) … where cid=? and text like '%verify in a new%'` → 0). The
     * old unit test seeded a fake 1865 row into the cache and went green while
     * the phone stayed broken. These tests pin the rule that replaces it.
     */
    @Test
    fun aCacheWindowThatStartsAboveTheGhostIsWhyTheCacheProofCanNeverFire() {
        val cacheRows = (1945..2342L).map { seq ->
            Message(id = "m-$seq", role = if (seq % 3L == 0L) Role.User else Role.Assistant, text = "行 $seq", seq = seq)
        }
        // The device's own geometry: the seed takes the newest 160, so the
        // 1865 row is not even on screen, let alone in the table.
        val seed = cacheRows.takeLast(160)
        assertEquals(2183L, seed.first().seq)
        assertNull(historyTextProof(cacheRows, zombieText))
        assertNull(historyTextProof(seed, zombieText))
        // Sending anything now would record a baseline of 2342 — far above
        // the ghost, so "text above the baseline" can never describe it.
        assertEquals(2342L, cacheRows.maxOf { it.seq })
    }

    @Test
    fun historyTextProofNeedsTheTextAboveTheBaselineAndAStepAfterIt() {
        val rows = listOf(
            Message(id = "m-100", role = Role.User, text = zombieText, seq = 100),
            Message(id = "m-101", role = Role.Assistant, text = "收到", seq = 101),
            Message(id = "m-1865", role = Role.User, text = zombieText, seq = 1865),
            Message(id = "m-1866", role = Role.Assistant, text = "好的", seq = 1866),
            Message(id = "m-2000", role = Role.User, text = "另一句", seq = 2000),
        )
        // Newest matching copy is the real one, and 1866 follows it.
        assertEquals(CachedTextProof(matchedSeq = 1865, stepSeq = 1866), historyTextProof(rows, zombieText))
        assertTrue(cachedTextProvesDelivery(historyTextProof(rows, zombieText), sinceSeq = 0L))
        // Above a baseline that already covered 1865, the 1865 copy proves
        // nothing (that is the duplicate-send protection) …
        assertEquals(CachedTextProof(matchedSeq = 1865, stepSeq = 1866), historyTextProof(rows, zombieText, 1800L))
        // … and above 1865 there is only a user row, no step: no proof.
        assertNull(historyTextProof(rows, zombieText, 1865L))
        // The words with nothing newer after them are not proof either.
        val tailOnly = rows.take(3)
        assertNull(historyTextProof(tailOnly, zombieText))
        // Whitespace-only needles never match.
        assertNull(historyTextProof(rows, "   "))
    }

    @Test
    fun theWalkStopsAtTheFirstRowOrAtItsPageCapButOnlyTheFirstRowProvesAbsence() {
        fun page(from: Long, to: Long) = (from..to).map {
            Message(id = "m-$it", role = Role.Assistant, text = "x", seq = it)
        }
        // A full page with older rows below: keep walking from its oldest row.
        assertEquals(HistoryScanStop(complete = false, nextBefore = 2000L), historyScanNext(page(2000, 2399), pagesFetched = 1))
        // A page that carries the conversation's first row ends the walk, and
        // that stop is COMPLETE: absence there is real evidence.
        assertEquals(HistoryScanStop(complete = true, nextBefore = 0L), historyScanNext(page(1, 400), pagesFetched = 3))
        // An empty page also ends it (nothing older exists).
        assertEquals(HistoryScanStop(complete = true, nextBefore = 0L), historyScanNext(emptyList(), pagesFetched = 2))
        // The page cap stops the walk WITHOUT claiming completeness — rows
        // below were never read, so no record may be retired on that.
        assertEquals(
            HistoryScanStop(complete = false, nextBefore = 0L),
            historyScanNext(page(50_000, 50_399), pagesFetched = HISTORY_SCAN_MAX_PAGES)
        )
        assertTrue(HISTORY_SCAN_PAGE in 1..5000) // bridge clamps limit to 5000
    }

    @Test
    fun theWalkFindsTheDeviceGhostFromTheTailOfTheRealConversation() {
        // 2342 real rows (the bridge's numbering, not the transcript's 2553
        // lines), the ghost far below the cache window, walked in pages of 400
        // newest-first exactly as walkHistoryForText does it.
        val all = buildList {
            add(Message(id = "m-1865", role = Role.User, text = zombieText, seq = 1865))
            add(Message(id = "m-1866", role = Role.Assistant, text = "收到，我这就开", seq = 1866))
            for (s in 1867..2342L) {
                add(Message(id = "m-$s", role = if (s % 4L == 0L) Role.User else Role.Assistant, text = "后续 $s", seq = s))
            }
        }
        val acc = mutableListOf<Message>()
        var before = 0L
        var pages = 0
        var proof: CachedTextProof? = null
        var complete = false
        while (true) {
            val rows = all.filter { before <= 0L || it.seq < before }.takeLast(HISTORY_SCAN_PAGE)
            pages++
            acc += rows
            proof = historyTextProof(acc, zombieText, sinceSeq = 0L)
            if (proof != null) break
            val next = historyScanNext(rows, pages)
            complete = next.complete
            if (next.nextBefore <= 0L) break
            before = next.nextBefore
        }
        assertEquals("cached 398 rows end at 2342; the ghost is ~500 rows lower", 2, pages)
        assertEquals(CachedTextProof(matchedSeq = 1865, stepSeq = 1866), proof)
        assertFalse(complete)
        // And the pre-fix sources really could not see it.
        assertNull(historyTextProof(all.takeLast(80), zombieText, 0L))
        assertNull(historyTextProof(all.filter { it.seq >= 1945L }, zombieText, 0L))
    }

    @Test
    fun aLegacyRecordRetiresWhenItsTextIsNowhereInTheWholeHistory() {
        // Round 2 fallback: the complete walk found nothing, so the send never
        // reached the host. Same shape as the ghost, but the text is absent.
        val decision = pendingRetireAction(
            accepted = true, snapshotValid = true, echoStillLocal = true,
            cmidInQueue = false, hostRunning = false,
            createdAtMs = 0, baseSeq = 0,
            historyMaxSeq = 2342, lastAssistantAt = 0,
            textFollowedByStep = false,
            nowMs = 1_700_000_100_000L,
            textAbsentLegacy = true
        )
        assertEquals(PendingRetire.StaleAccepted, decision)
        assertTrue("no text proof ⇒ the words go to the tray, not to /dev/null", retiredSendNeedsTray(false))

        // A FRESH send is untouched by the flag: its text may legitimately not
        // be in history yet, so absence must never retire it.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = true,
                createdAtMs = 1_700_000_000_000L, baseSeq = 2342,
                historyMaxSeq = 2342, lastAssistantAt = 0,
                textFollowedByStep = false,
                nowMs = 1_700_000_100_000L,
                textAbsentLegacy = true
            )
        )
        // An unaccepted record is never retired this way either (A06).
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = false, snapshotValid = true, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false,
                createdAtMs = 0, baseSeq = 0,
                historyMaxSeq = 2342, lastAssistantAt = 0,
                textFollowedByStep = false,
                nowMs = 1_700_000_100_000L,
                textAbsentLegacy = true
            )
        )
        // And an invalid snapshot decides nothing at all.
        assertEquals(
            PendingRetire.None,
            pendingRetireAction(
                accepted = true, snapshotValid = false, echoStillLocal = true,
                cmidInQueue = false, hostRunning = false,
                createdAtMs = 0, baseSeq = 0,
                historyMaxSeq = 2342, lastAssistantAt = 0,
                textFollowedByStep = false,
                nowMs = 1_700_000_100_000L,
                textAbsentLegacy = true
            )
        )
    }

    @Test
    fun theDeepScanIsBoundedAndOnlyEverRunsForLegacyRecords() {
        val controller = mainSource("data/AppController.kt")
        // The scan reads the bridge's authoritative pages, newest first.
        assertTrue(controller.contains("private suspend fun walkHistoryForText("))
        assertTrue(controller.contains("beforeSeq = before, limit = HISTORY_SCAN_PAGE"))
        assertTrue(controller.contains("if (next.complete) return HistoryWalk(null, complete = true)"))
        assertTrue(controller.contains("if (System.currentTimeMillis() > deadline) return HistoryWalk(null, complete = false)"))
        // Only a legacy record (no clock) may trigger it.
        assertTrue(controller.contains("if (pending.createdAtMs > 0L) continue"))
        assertTrue(controller.contains("when (scanLegacyHistory(key, pending))"))
        // Final verdicts are remembered; unknown ones are retried next sync.
        assertTrue(controller.contains("if (verdict != LegacyScan.Unknown) legacyScanMemo[memoKey] = verdict"))
        // A transport error can never be read as "absent", and a torn-down
        // coroutine is not a verdict either (cancellation must escape).
        assertTrue(controller.contains("catch (e: kotlinx.coroutines.CancellationException)"))
        assertTrue(
            "a failed walk must resolve to Unknown, not Absent",
            count(controller, "return LegacyScan.Unknown") >= 2
        )
    }
}
