package com.example.agyandroid.compose.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ConvKey
import com.example.agyandroid.compose.data.SessionSummary
import com.example.agyandroid.compose.data.Source
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 监控 (phase 10, step 10.4): the console promoted to the home's third tab.
 *
 * The four cards live in [MonitorCards] so the chat drawer can render the
 * same snapshot from the same place. Which conversation they describe is
 * the home conversation; while that one is still blank the pane falls back
 * to the most recently active session on the whole machine and the context
 * card says whose numbers those are.
 *
 * Stale-while-revalidate: the cached snapshot paints at 0 ms, the fetch runs
 * behind the frame, and a repeat visit inside ten seconds does not refetch at
 * all. Pulling down forces one.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeMonitorPane(controller: AppController, palette: Palette, homeKey: ConvKey?) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    var refreshing by remember { mutableStateOf(false) }
    var askedFor by remember { mutableStateOf("") }
    var askedAt by remember { mutableStateOf(0L) }
    val scope = rememberCoroutineScope()

    val fallback = remember(state.sessions) { mostRecentSession(state.sessions) }
    val target = homeKey ?: fallback
    val tag = target?.let { monitorTargetTag(it.source.wire, it.cid) }.orEmpty()
    val snapshot = target?.let { controller.cachedMonitor(it.source, it.cid) }

    fun ask(force: Boolean) {
        val key = target ?: return
        val now = System.currentTimeMillis()
        val stamp = "${key.source.wire}|${key.cid}"
        if (!force && stamp == askedFor && now - askedAt < MONITOR_THROTTLE_MS) return
        askedFor = stamp
        askedAt = now
        controller.loadMonitor(key.source, key.cid)
    }

    LaunchedEffect(target?.source, target?.cid) {
        ask(force = false)
    }
    // A pull ends when a fresher snapshot lands; the timeout keeps a failed
    // refresh from leaving the spinner up forever.
    LaunchedEffect(snapshot?.atMs) {
        if (refreshing) refreshing = false
    }
    LaunchedEffect(refreshing) {
        if (refreshing) {
            delay(6_000)
            refreshing = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
    ) {
        val ptrState = rememberPullToRefreshState()
        PullToRefreshBox(
            isRefreshing = refreshing,
            onRefresh = {
                refreshing = true
                ask(force = true)
                scope.launch { controller.refreshActivity() }
            },
            state = ptrState,
            modifier = Modifier.fillMaxSize()
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    // The chat tab's band: status bar plus the floating header.
                    .statusBarsPadding(),
                contentPadding = PaddingValues(
                    start = 16.dp, end = 16.dp, top = HOME_TOP_INSET, bottom = 28.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "host", contentType = "card") {
                    MonitorHostCard(
                        controller = controller,
                        palette = palette,
                        onOpenSettings = {
                            controller.haptic()
                            controller.openSettings()
                        }
                    )
                }
                item(key = "context", contentType = "card") {
                    MonitorContextCard(snapshot, tag, palette)
                }
                item(key = "turns", contentType = "card") {
                    MonitorTurnChartCard(snapshot, palette)
                }
                item(key = "quota", contentType = "card") {
                    MonitorQuotaCard(
                        snapshot = snapshot,
                        palette = palette,
                        refreshing = refreshing,
                        onRefresh = {
                            controller.haptic()
                            refreshing = true
                            ask(force = true)
                        }
                    )
                }
            }
        }
    }
}

/** How long one monitor snapshot is considered fresh enough to keep. */
const val MONITOR_THROTTLE_MS = 10_000L

/** The session the fallback card describes: newest activity on any source. */
fun mostRecentSession(sessions: Map<Source, List<SessionSummary>>): ConvKey? {
    val best = sessions.entries
        .flatMap { (source, rows) -> rows.map { source to it } }
        .filter { it.second.cid.isNotEmpty() }
        .maxByOrNull { it.second.updatedMs }
        ?: return null
    return ConvKey(best.first, best.second.cid)
}
