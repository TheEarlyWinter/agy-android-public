package com.example.agyandroid.compose

import com.example.agyandroid.compose.data.ActivityResponse
import com.example.agyandroid.compose.data.BridgeJson
import com.example.agyandroid.compose.data.ChatStore
import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.HistoryResponse
import com.example.agyandroid.compose.data.HistorySyncAction
import com.example.agyandroid.compose.data.Message
import com.example.agyandroid.compose.data.PendingPermissionItem
import com.example.agyandroid.compose.data.PermissionRequest
import com.example.agyandroid.compose.data.Role
import com.example.agyandroid.compose.data.RunningSessionItem
import com.example.agyandroid.compose.data.SERVER_HISTORY_SYNC
import com.example.agyandroid.compose.data.SERVER_PERMISSION_REQUEST
import com.example.agyandroid.compose.data.SERVER_PERMISSION_RESOLVED
import com.example.agyandroid.compose.data.SERVER_TURN_DONE
import com.example.agyandroid.compose.data.ServerFrame
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.TIMELINE_ALTER_SQL
import com.example.agyandroid.compose.data.TIMELINE_VERSION_TRANSCRIPT
import com.example.agyandroid.compose.data.TimelineAction
import com.example.agyandroid.compose.data.TimelineRebuildGuard
import com.example.agyandroid.compose.data.ToolCall
import com.example.agyandroid.compose.data.backoffDelay
import com.example.agyandroid.compose.data.fetchIncrementalInterval
import com.example.agyandroid.compose.data.historySyncIncompatibleWithCache
import com.example.agyandroid.compose.data.planHistorySync
import com.example.agyandroid.compose.data.tailPageRequiresTimelineRebuild
import com.example.agyandroid.compose.data.timelineVersionAction
import com.example.agyandroid.compose.data.timelineVersionAlterSql
import com.example.agyandroid.compose.ui.ChatScrollFollowPolicy
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Phase 11 (v1.3.1) Android side, clauses 11.3.1 / 11.3.2 / 11.3.3 / 11.3.4
 * and the JVM half of 11.4.2.
 *
 * Everything here runs on the JVM: wire format through the real
 * [BridgeJson], the sync policy as pure decisions, and the store's
 * in-place upsert. The "fake bridge" is a lambda standing in for
 * `historyPage`, so no socket, no Android SQLite and no host are involved.
 */
class TimelineVersionSyncTest {

    // -- 11.3.1 wire format ------------------------------------------------

    @Test
    fun aBridgeThatOmitsTheFieldDecodesToZeroOnBothFrameTypes() {
        val history = BridgeJson.decodeFromString<HistoryResponse>(
            """{"source":"desktop","cid":"c1","messages":[],"total_seq":7}"""
        )
        assertEquals(0, history.timelineVersion)
        assertEquals(7L, history.totalSeq)

        val frame = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"history_sync","source":"desktop","cid":"c1","totalSeq":7,"messages":[]}"""
        )
        assertEquals(0, frame.timelineVersion)
    }

    @Test
    fun theTranscriptVersionAndAClipFallbackVersionBothRoundTrip() {
        val history = BridgeJson.decodeFromString<HistoryResponse>(
            """{"source":"desktop","cid":"c1","messages":[],"total_seq":7,"timeline_version":2}"""
        )
        assertEquals(TIMELINE_VERSION_TRANSCRIPT, history.timelineVersion)

        val frameJson = "{" +
            "\"type\":\"history_sync\",\"source\":\"desktop\",\"cid\":\"c1\"," +
            "\"totalSeq\":7,\"messages\":[],\"timeline_version\":2}"
        val frame = BridgeJson.decodeFromString<ServerFrame>(frameJson)
        assertEquals(2, frame.timelineVersion)

        // A host that fell back to the older ACP numbering names it too.
        val older = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"history_sync","source":"desktop","cid":"c1","timeline_version":1}"""
        )
        assertEquals(1, older.timelineVersion)

        // And the field survives a re-encode (the phone never re-sends a
        // frame, but a default-skipping encoder must not drop it silently).
        val encoded = BridgeJson.encodeToString(ServerFrame.serializer(), frame)
        assertTrue(encoded, encoded.contains("\"timeline_version\":2"))
    }

    // -- 11.3.1 migration decision ----------------------------------------

    @Test
    fun theVersionMigrationAlterIsTheSpecSqlAndNeverRunsTwice() {
        assertEquals(
            "ALTER TABLE sync_cursors ADD COLUMN timeline_version INTEGER NOT NULL DEFAULT 0",
            TIMELINE_ALTER_SQL
        )
        assertEquals(TIMELINE_ALTER_SQL, timelineVersionAlterSql(emptySet()))
        assertEquals(
            "a table without the column must be upgraded",
            TIMELINE_ALTER_SQL,
            timelineVersionAlterSql(setOf("source", "cid"))
        )
        assertNull(
            "re-running the migration must be a no-op, not a duplicate-column error",
            timelineVersionAlterSql(setOf("source", "cid", "timeline_version"))
        )
    }

    @Test
    fun anUnversionedCacheRebuildsExactlyOnceAndThenSyncsIncrementally() {
        // The v1.3.0 cache: rows on disk, no recorded numbering.
        assertEquals(TimelineAction.Rebuild, timelineVersionAction(2, null))
        // After the rebuild records 2, the same host keeps the timeline.
        assertEquals(TimelineAction.None, timelineVersionAction(2, 2))
        // A host that names no numbering never forces a rebuild: an old
        // bridge (0) or the session/load fallback must not repaint a
        // perfectly good cache on every poll.
        assertEquals(TimelineAction.None, timelineVersionAction(0, 2))
        assertEquals(TimelineAction.None, timelineVersionAction(0, null))
        // A genuine flip between two numberings does.
        assertEquals(TimelineAction.Rebuild, timelineVersionAction(2, 1))
        assertEquals(TimelineAction.Rebuild, timelineVersionAction(1, 2))
    }

    /** Stands in for the bridge's history endpoint: no socket, no host. */
    private class FakeBridge(
        private val total: Long,
        private val version: Int,
        private val toolStatus: String
    ) {
        var fullFetches = 0
        var sinceFetches = 0

        private fun messages(): List<Message> = listOf(
            Message(id = "m1", role = Role.User, text = "问", seq = 1),
            Message(
                id = "m2", role = Role.Tool, seq = 2,
                tool = ToolCall(id = "t1", title = "run", status = toolStatus, atMs = 100)
            ),
            Message(id = "m3", role = Role.Assistant, text = "答", seq = 3)
        ).takeWhile { it.seq <= total }

        /** fetchHistoryTail(rebuild = true): the whole conversation. */
        fun fullHistory(): HistoryResponse = HistoryResponse(
            source = "desktop", cid = "c1", messages = messages(),
            running = false, totalSeq = total, timelineVersion = version
        ).also { fullFetches++ }

        /** fetchHistoryTail()/historyPage(): the newest page. */
        suspend fun page(sinceSeq: Long, beforeSeq: Long): HistoryResponse {
            if (sinceSeq > 0) sinceFetches++
            return HistoryResponse(
                source = "desktop", cid = "c1",
                messages = messages().filter { it.seq > sinceSeq && (beforeSeq <= 0 || it.seq < beforeSeq) },
                running = false, totalSeq = total, timelineVersion = version
            )
        }
    }

    /**
     * Drives the controller's decision sequence against the fake bridge:
     * the first sync after an upgrade rebuilds once, every later sync takes
     * the incremental path. [timelineVersionAction] is the exact rule the
     * controller applies at both sites (fillIncremental and
     * onHistorySyncFrame).
     */
    private class FakeSyncDriver(private val bridge: FakeBridge) {
        var recordedVersion: Int? = null

        /** The v1.3.0 cache: three rows verified under the old numbering. */
        var boundary = 3L
        var rebuilds = 0

        suspend fun sync(): List<String> {
            val trace = mutableListOf<String>()
            val interval = fetchIncrementalInterval(boundary) { since, before ->
                bridge.page(since, before)
            }
            if (timelineVersionAction(interval.timelineVersion, recordedVersion) == TimelineAction.Rebuild) {
                val page = bridge.fullHistory()
                rebuilds++
                recordedVersion = page.timelineVersion.takeIf { it > 0 }
                boundary = page.totalSeq ?: boundary
                trace += "rebuild:${page.messages.size}"
                return trace
            }
            if (interval.messages.isNotEmpty()) trace += "incremental:${interval.messages.size}"
            return trace
        }
    }

    @Test
    fun theUpgradeDoesOneSilentRebuildThenIncrementsOnEveryLaterSync() = runBlocking {
        val bridge = FakeBridge(total = 3, version = 2, toolStatus = "completed")
        val driver = FakeSyncDriver(bridge)

        val first = driver.sync()
        assertEquals(1, first.size)
        assertEquals("rebuild:3", first.first())
        assertEquals(2, driver.recordedVersion)
        assertEquals(1, driver.rebuilds)

        val sinceBefore = bridge.sinceFetches
        val second = driver.sync()
        assertEquals("a settled timeline must never rebuild again", 1, bridge.fullFetches)
        assertEquals(1, driver.rebuilds)
        assertEquals(
            "second sync must take the incremental path: $second",
            1,
            bridge.sinceFetches - sinceBefore
        )
        assertTrue("nothing new past the boundary: $second", second.isEmpty())
    }

    @Test
    fun aFailedRebuildBacksOffInsteadOfHammering() {
        var now = 1_000L
        val guard = TimelineRebuildGuard(
            nowMs = { now },
            baseDelayMs = 2_000,
            maxDelayMs = 60_000,
            maxAttempts = 3,
            cooldownMs = 600_000
        )
        val key = ConvKey(Source.Desktop, "c1")

        assertTrue("first rebuild is immediate", guard.allows(key))
        guard.onStarted(key)
        assertFalse("the same second must not retry", guard.allows(key))
        now += 2_001
        assertTrue("after the first backoff it may try again", guard.allows(key))
        guard.onStarted(key)
        now += 2_001
        assertFalse("the second attempt waits 4s, not 2s", guard.allows(key))
        now += 2_000
        assertTrue(guard.allows(key))
        guard.onStarted(key)
        assertFalse("the third attempt parks the conversation", guard.allows(key))
        now += 60_000
        assertFalse("the park outlasts a plain backoff", guard.allows(key))
        now += 600_000
        assertTrue("once the cooldown expires one fresh attempt is allowed", guard.allows(key))

        guard.onSuccess(key)
        assertTrue(guard.allows(key))
        assertEquals(2_000L, backoffDelay(1, 2_000, 60_000))
        assertEquals(8_000L, backoffDelay(3, 2_000, 60_000))
        assertEquals(60_000L, backoffDelay(9, 2_000, 60_000))
    }

    // -- 11.3.2 in-place frames -------------------------------------------

    @Test
    fun anInPlaceToolUpdateIsNeverAGapAndNeverAnotherFetch() {
        // Same seq, no growth: the tail tool turned green. Nothing to fill.
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 20, minSeq = 20, maxSeq = 20, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // …even when the row that changed sits far below the boundary (an
        // older tool in the same burst finally finishing).
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 20, minSeq = 12, maxSeq = 12, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // …and the frame is still a legal, empty-message keep-in-place frame.
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 20, minSeq = null, maxSeq = null, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
    }

    @Test
    fun realGrowthStillCommitsAndRealHolesStillFill() {
        // One new row, tiling from the boundary: commit the cursor.
        assertEquals(
            HistorySyncAction.CommitCursor,
            planHistorySync(
                totalSeq = 21, minSeq = 21, maxSeq = 21, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // New row plus an in-place update of an older one: still tiles.
        assertEquals(
            HistorySyncAction.CommitCursor,
            planHistorySync(
                totalSeq = 21, minSeq = 15, maxSeq = 21, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // A hole above the boundary: fill it.
        assertEquals(
            HistorySyncAction.FillIncremental,
            planHistorySync(
                totalSeq = 30, minSeq = 25, maxSeq = 30, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // Truncated tail: always fill from the frozen boundary.
        assertEquals(
            HistorySyncAction.FillIncremental,
            planHistorySync(
                totalSeq = 60, minSeq = 20, maxSeq = 60, truncated = true,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // A frame that carries only in-place rows while the host is still
        // ahead of our boundary (a stale cursor): fill, do not sit behind.
        assertEquals(
            HistorySyncAction.FillIncremental,
            planHistorySync(
                totalSeq = 30, minSeq = 12, maxSeq = 12, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
    }

    @Test
    fun aRenumberedHostRebuildsAndAThrottledOneDoesNothing() {
        assertEquals(
            HistorySyncAction.QuietRebuild,
            planHistorySync(
                totalSeq = 20, minSeq = 20, maxSeq = 20, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = null,
                rebuildAllowed = true
            )
        )
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 20, minSeq = 20, maxSeq = 20, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = null,
                rebuildAllowed = false
            )
        )
        // A bridge that omits the field is never a renumbering.
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 20, minSeq = 20, maxSeq = 20, truncated = false,
                boundary = 20, incomingTimelineVersion = 0, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
    }

    @Test
    fun aBrandNewConversationIsStampedInsteadOfRebuilt() {
        // Boundary 0: nothing cached, so there is nothing to repair. The
        // first sync commits (and stamps the numbering with) its own rows
        // rather than fetching the same conversation twice.
        assertEquals(
            HistorySyncAction.CommitCursor,
            planHistorySync(
                totalSeq = 5, minSeq = 1, maxSeq = 5, truncated = false,
                boundary = 0, incomingTimelineVersion = 2, storedTimelineVersion = null,
                rebuildAllowed = true
            )
        )
    }

    // -- phase 11 rework: stale_baseline ----------------------------------

    @Test
    fun aStaleBaselineRebuildsEvenWhenTheRowsLookInPlace() {
        // 100 rows cached, and the host rewrote the file down to 3. Every row
        // of that frame sits at or below the boundary, which used to read as
        // "in place, nothing to do" — and left rows 4..100 of the deleted
        // file sitting under the new 1..3.
        assertEquals(
            HistorySyncAction.QuietRebuild,
            planHistorySync(
                totalSeq = 3, minSeq = 1, maxSeq = 3, truncated = false,
                boundary = 100, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true, staleBaseline = true
            )
        )
        // The file was cut to nothing at all: still news, still a rebuild.
        assertEquals(
            HistorySyncAction.QuietRebuild,
            planHistorySync(
                totalSeq = 0, minSeq = null, maxSeq = null, truncated = false,
                boundary = 100, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true, staleBaseline = true
            )
        )
        // Backoff still applies: a host that keeps rewriting must not turn
        // this into a fetch loop.
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 3, minSeq = 1, maxSeq = 3, truncated = false,
                boundary = 100, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = false, staleBaseline = true
            )
        )
        // Absent means false: an ordinary in-place frame is untouched.
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 20, minSeq = 20, maxSeq = 20, truncated = false,
                boundary = 20, incomingTimelineVersion = 2, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
    }

    @Test
    fun theStaleBaselineBitRidesTheWireAndDefaultsToFalse() {
        val stale = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"history_sync","source":"desktop","cid":"c1","totalSeq":3,"messages":[],"stale_baseline":true}"""
        )
        assertTrue(stale.staleBaseline)
        val plain = BridgeJson.decodeFromString<ServerFrame>(
            """{"type":"history_sync","source":"desktop","cid":"c1","totalSeq":3,"messages":[]}"""
        )
        assertFalse(plain.staleBaseline)
    }

    @Test
    fun aHostThatLosesItsTranscriptVersionAndShrinksIsRebuiltOnce() {
        // The host fell back to session/load (version 0) for a conversation
        // the cache holds as transcript-numbered (version 2), and the replay
        // reports fewer messages than we hold: no increment explains that.
        assertEquals(
            HistorySyncAction.QuietRebuild,
            planHistorySync(
                totalSeq = 40, minSeq = 1, maxSeq = 40, truncated = false,
                boundary = 60, incomingTimelineVersion = 0, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // Same fallback but the replay is at least as long as our cache: the
        // ordinary tiling arithmetic decides, not a rebuild.
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 60, minSeq = 60, maxSeq = 60, truncated = false,
                boundary = 60, incomingTimelineVersion = 0, storedTimelineVersion = 2,
                rebuildAllowed = true
            )
        )
        // The retry cap holds here too.
        assertEquals(
            HistorySyncAction.Nothing,
            planHistorySync(
                totalSeq = 40, minSeq = 1, maxSeq = 40, truncated = false,
                boundary = 60, incomingTimelineVersion = 0, storedTimelineVersion = 2,
                rebuildAllowed = false
            )
        )
    }

    @Test
    fun aSameSeqToolUpdateUpsertsInPlaceWithoutDuplicatingOrRestamping() {
        val store = ChatStore()
        store.setHistory(
            Source.Desktop, "c1",
            listOf(
                Message(id = "m1", role = Role.User, text = "跑个命令", seq = 1),
                Message(
                    id = "m2", role = Role.Tool, seq = 2,
                    tool = ToolCall(id = "t1", title = "run_command", status = "running", atMs = 900)
                )
            )
        )
        val before = store.conversation(Source.Desktop, "c1")
        assertEquals(2, before.messages.size)

        // The bridge's in-place update: identical seq, identical id, only
        // the outcome changed — exactly what a transcript-file rev pushes.
        store.applyFrame(
            ServerFrame(
                type = SERVER_HISTORY_SYNC, source = "desktop", cid = "c1",
                messages = listOf(
                    Message(
                        id = "m2", role = Role.Tool, seq = 2,
                        tool = ToolCall(
                            id = "t1", title = "run_command", status = "completed",
                            output = "ok", atMs = 900
                        )
                    )
                ),
                totalSeq = 2, timelineVersion = 2
            )
        )

        val after = store.conversation(Source.Desktop, "c1")
        assertEquals("an in-place update must not add a row", 2, after.messages.size)
        assertEquals(
            "the tool row must have been replaced, not appended",
            listOf(1L, 2L),
            after.messages.map { it.seq }
        )
        assertEquals("completed", after.messages[1].tool?.status)
        assertEquals("ok", after.messages[1].tool?.output)
        // Nothing new arrived, so the session row is untouched by this frame.
        assertTrue(after.messages.none { it.role == Role.Assistant })
    }

    @Test
    fun aToolOnlyTailChangeDoesNotMoveTheReaderNorLightThePill() {
        // At the end: no jump (there is nothing new to follow to).
        assertEquals(
            ChatScrollFollowPolicy.Action.None,
            ChatScrollFollowPolicy.decide(
                ChatScrollFollowPolicy.Signal.TailStatusOnly,
                stickyAtEnd = true,
                isScrollInProgress = false,
                hasNewBelow = false
            ).action
        )
        // Reading history: the viewport stays exactly where it is, and the
        // "new messages" pill stays down — a tool turning green is not news.
        val away = ChatScrollFollowPolicy.decide(
            ChatScrollFollowPolicy.Signal.TailStatusOnly,
            stickyAtEnd = false,
            isScrollInProgress = false,
            hasNewBelow = false
        )
        assertEquals(ChatScrollFollowPolicy.Action.None, away.action)
        assertFalse(away.hasNewBelow)
        // …and an existing pill is not swallowed by it either.
        assertTrue(
            ChatScrollFollowPolicy.decide(
                ChatScrollFollowPolicy.Signal.TailStatusOnly,
                stickyAtEnd = false,
                isScrollInProgress = false,
                hasNewBelow = true
            ).hasNewBelow
        )
        // Content that really grew still follows / still lights the pill.
        assertEquals(
            ChatScrollFollowPolicy.Action.FollowToBottom,
            ChatScrollFollowPolicy.decide(
                ChatScrollFollowPolicy.Signal.TailUpdated,
                stickyAtEnd = true,
                isScrollInProgress = false,
                hasNewBelow = false
            ).action
        )
        assertEquals(
            ChatScrollFollowPolicy.Action.ShowNewBelow,
            ChatScrollFollowPolicy.decide(
                ChatScrollFollowPolicy.Signal.TailUpdated,
                stickyAtEnd = false,
                isScrollInProgress = false,
                hasNewBelow = false
            ).action
        )
    }

    @Test
    fun incompatibleHistorySyncBlocksMergeEvenDuringBackoff() {
        // Stale baseline is always incompatible with the cache, even on an
        // empty/short rewrite and regardless of rebuild backoff.
        assertTrue(
            historySyncIncompatibleWithCache(
                totalSeq = 3,
                boundary = 100,
                incomingTimelineVersion = 2,
                storedTimelineVersion = 2,
                staleBaseline = true
            )
        )
        // v1.3.0 -> v1.3.1 upgrade (stored null, incoming 2) with cached rows
        // must not merge before replacement.
        assertTrue(
            historySyncIncompatibleWithCache(
                totalSeq = 100,
                boundary = 100,
                incomingTimelineVersion = 2,
                storedTimelineVersion = null,
                staleBaseline = false
            )
        )
        // Host fell back to replay (0) with a shorter timeline than cached v2.
        assertTrue(
            historySyncIncompatibleWithCache(
                totalSeq = 40,
                boundary = 100,
                incomingTimelineVersion = 0,
                storedTimelineVersion = 2,
                staleBaseline = false
            )
        )
        // Matching version on normal increment or in-place update is safe to merge.
        assertFalse(
            historySyncIncompatibleWithCache(
                totalSeq = 101,
                boundary = 100,
                incomingTimelineVersion = 2,
                storedTimelineVersion = 2,
                staleBaseline = false
            )
        )
        // Empty local cache (boundary 0) has nothing to clash with.
        assertFalse(
            historySyncIncompatibleWithCache(
                totalSeq = 5,
                boundary = 0,
                incomingTimelineVersion = 2,
                storedTimelineVersion = null,
                staleBaseline = false
            )
        )
    }

    @Test
    fun tailPageRequiresTimelineRebuildOnUpgradeEvenWhenTotalSeqEqualsCursor() {
        // Real v1.3.0 -> v1.3.1 cold open: cached cursor=100, stored version=null,
        // v1.3.1 host returns totalSeq=100 with timelineVersion=2. Must rebuild
        // atomically rather than mixing v2 rows into v1 cache and skipping fill.
        assertTrue(
            tailPageRequiresTimelineRebuild(
                existingCursor = 100,
                pageTotalSeq = 100,
                incomingTimelineVersion = 2,
                storedTimelineVersion = null
            )
        )
        // Same numbering: normal tail keep-and-fill.
        assertFalse(
            tailPageRequiresTimelineRebuild(
                existingCursor = 100,
                pageTotalSeq = 105,
                incomingTimelineVersion = 2,
                storedTimelineVersion = 2
            )
        )
        // Fresh conversation (no cursor yet): fresh baseline, not a rebuild.
        assertFalse(
            tailPageRequiresTimelineRebuild(
                existingCursor = null,
                pageTotalSeq = 50,
                incomingTimelineVersion = 2,
                storedTimelineVersion = null
            )
        )
        // Fallback replay (0) shorter than cached v2 cursor: must rebuild.
        assertTrue(
            tailPageRequiresTimelineRebuild(
                existingCursor = 100,
                pageTotalSeq = 80,
                incomingTimelineVersion = 0,
                storedTimelineVersion = 2
            )
        )
        // Legacy host (0) with legacy cache (null): never force rebuild.
        assertFalse(
            tailPageRequiresTimelineRebuild(
                existingCursor = 100,
                pageTotalSeq = 100,
                incomingTimelineVersion = 0,
                storedTimelineVersion = null
            )
        )
    }

    @Test
    fun wsPendingAndTurnDoneFramesKeepActivityInboxInSync() {
        val store = ChatStore()
        val perm = PermissionRequest(
            id = "req-1", source = "desktop", sessionId = "c1",
            toolName = "run_command", title = "echo ok", command = "echo ok"
        )
        store.setActivity(
            ActivityResponse(
                permissions = listOf(
                    PendingPermissionItem(source = "desktop", cid = "c1", sessionTitle = "Desktop Task", request = perm)
                ),
                questions = emptyList(),
                running = listOf(
                    RunningSessionItem(source = "desktop", cid = "c1", title = "Desktop Task", startedMs = 1000L)
                ),
                serverNowMs = 2000L
            )
        )
        assertEquals(1, store.pendingFromActivity())

        // In-place approval resolved on WS must clear Today inbox immediately.
        store.applyFrame(
            ServerFrame(
                type = SERVER_PERMISSION_RESOLVED,
                source = "desktop", cid = "c1", messageId = "req-1"
            )
        )
        assertEquals(0, store.pendingFromActivity())
        assertTrue(store.current().activity?.permissions.orEmpty().isEmpty())

        // A new WS permission request must surface immediately inside activity.
        val perm2 = perm.copy(id = "req-2", command = "echo two")
        store.applyFrame(
            ServerFrame(
                type = SERVER_PERMISSION_REQUEST,
                source = "desktop", cid = "c1", permission = perm2
            )
        )
        assertEquals(1, store.pendingFromActivity())
        assertEquals("req-2", store.current().activity?.permissions?.single()?.request?.id)

        // turn_done must also clear the finished session from activity.running.
        store.applyFrame(
            ServerFrame(type = SERVER_TURN_DONE, source = "desktop", cid = "c1")
        )
        assertTrue(store.current().activity?.running.orEmpty().isEmpty())
    }
}
