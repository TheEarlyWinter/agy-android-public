package com.example.agyandroid.compose.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.APP_MODES
import com.example.agyandroid.compose.BuildConfig
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.ConnState
import com.example.agyandroid.compose.data.HOME_LAUNCH_DEDICATED
import com.example.agyandroid.compose.data.HOME_LAUNCH_MODES
import com.example.agyandroid.compose.data.HomeTab
import com.example.agyandroid.compose.data.homeLaunchModeLabel
import com.example.agyandroid.compose.data.DiagRoute
import com.example.agyandroid.compose.data.DiagnosticsInput
import com.example.agyandroid.compose.data.DiagnosticsRecorder
import com.example.agyandroid.compose.data.Route
import com.example.agyandroid.compose.data.RouteKind
import com.example.agyandroid.compose.data.buildDiagnosticsReport
import com.example.agyandroid.compose.data.effectiveRoutes
import com.example.agyandroid.compose.data.formatBytes
import com.example.agyandroid.compose.data.modeLabel
import com.example.agyandroid.compose.data.parsePairText
import com.example.agyandroid.compose.data.tlsStatus
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 设置与连接：canvas ground, centered title with the 完成 pill, and
 * borderless 20dp white group cards. Everything operational (ADB port, the
 * saved lines, pairing by hand) lives in the sheets the rows open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(controller: AppController, palette: Palette) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    val storeState by controller.store.state.collectAsStateWithLifecycle()
    var pairSheet by remember { mutableStateOf(false) }
    var routeSheet by remember { mutableStateOf(false) }
    var themeSheet by remember { mutableStateOf(false) }
    var launchSheet by remember { mutableStateOf(false) }
    // v1.5.0 F8: the same management sheet the composer opens.
    var phrasesSheet by remember { mutableStateOf(false) }
    var remarkOpen by remember { mutableStateOf(false) }
    var remarkDraft by remember { mutableStateOf(prefs.hostRemark) }

    val notifyContext = LocalContext.current

    // Phase 10 (10.2.2): pick a picture for the companion avatar. The copy
    // and cleanup run in controller.viewModelScope so leaving Settings mid-
    // save cannot cancel the write or leave orphaned files behind.
    val avatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) controller.pickAvatar(uri)
    }
    // The chat-row avatar's own picker: same viewModelScope + atomic pattern,
    // isolated under chat_avatar.* so it never touches the home slot.
    val chatAvatarPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri ->
        if (uri != null) controller.pickChatAvatar(uri)
    }
    fun notificationsGrantedNow(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
            ContextCompat.checkSelfPermission(
                notifyContext, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
    var notifGranted by remember { mutableStateOf(notificationsGrantedNow()) }

    // P2.2: a long connection survives the background only when the system's
    // battery optimiser has been told to leave this app alone. The system
    // owns that switch, so the value is re-read on every resume.
    fun batteryWhitelistedNow(): Boolean = runCatching {
        (notifyContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
            ?.isIgnoringBatteryOptimizations(notifyContext.packageName) == true
    }.getOrDefault(false)

    var batteryWhitelisted by remember { mutableStateOf(batteryWhitelistedNow()) }
    val notifyLifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(notifyLifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifGranted = notificationsGrantedNow()
                batteryWhitelisted = batteryWhitelistedNow()
            }
        }
        notifyLifecycleOwner.lifecycle.addObserver(observer)
        onDispose { notifyLifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val metrics = notifyContext.resources.displayMetrics

    // Assembled on demand so both buttons report the moment they were tapped;
    // nothing here is cached, and the builder masks what must not travel.
    fun currentDiagnosticsReport(): String {
        val active = controller.api.activeRoute()
        return buildDiagnosticsReport(
            DiagnosticsInput(
                versionName = appVersionName(notifyContext),
                versionCode = appVersionCode(notifyContext),
                apiLevel = Build.VERSION.SDK_INT,
                manufacturer = Build.MANUFACTURER ?: "-",
                model = Build.MODEL ?: "-",
                screenWidthPx = metrics.widthPixels,
                screenHeightPx = metrics.heightPixels,
                screenDpi = metrics.densityDpi,
                paired = controller.paired(),
                deviceId = controller.signer.deviceId.takeIf { it.isNotEmpty() },
                activeRoute = active?.let { "${it.label()} ${hostPortOf(it.baseUrl)}" }
                    ?: "自动探测中",
                routes = effectiveRoutes(controller.prefs.value).map { route ->
                    DiagRoute(
                        kind = route.kind.wire,
                        label = route.label(),
                        hostPort = hostPortOf(route.baseUrl),
                        fingerprint = route.tlsFingerprint.takeIf { it.isNotBlank() }
                    )
                },
                wsState = storeState.conn.label,
                connectionGeneration = controller.ws.connectionGeneration(),
                cacheBytes = controller.localCache.sizeBytesNow(),
                keepAliveRunning = controller.flags.value.keepAliveRunning,
                notificationsGranted = notificationsGrantedNow(),
                batteryWhitelisted = batteryWhitelisted,
                events = controller.diagnostics.snapshot()
            )
        )
    }

    fun shareDiagnosticsReport(report: String) {
        runCatching {
            val dir = File(notifyContext.cacheDir, "shared").apply { mkdirs() }
            val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
            val file = File(dir, "agy-diagnostics-$stamp.txt")
            file.writeText(report)
            val uri = FileProvider.getUriForFile(
                notifyContext, "${notifyContext.packageName}.fileprovider", file
            )
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            notifyContext.startActivity(
                Intent.createChooser(intent, "分享诊断报告")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }.onFailure {
            controller.showToast("导出失败")
        }
    }

    val notifyPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifGranted = granted
        if (granted) {
            controller.updatePrefs { it.copy(notifyReplies = true) }
        } else {
            // Denied: the preference falls back to off instead of showing
            // a switch that silently does nothing (A18).
            controller.updatePrefs { it.copy(notifyReplies = false) }
            controller.showToast("通知权限被拒绝，可在系统设置中开启")
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.canvas)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Spacer(modifier = Modifier.size(width = 44.dp, height = 36.dp))
            Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.Center) {
                Text(
                    text = "设置",
                    fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold, color = palette.text
                )
            }
            PillButton(label = "完成", height = 36.dp, bg = palette.elevated, fg = palette.text) {
                controller.haptic()
                controller.pop()
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            // 你的设备
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("你的设备", palette)
                GroupCard(palette) {
                    Column {
                        val connected = storeState.conn == ConnState.Online
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = AppIcons.Desktop, contentDescription = null,
                                tint = palette.text, modifier = Modifier.size(20.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = controller.hostDisplayName(),
                                    fontSize = 15.sp, color = palette.text
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp)
                                ) {
                                    Dot(
                                        size = 6.5.dp,
                                        color = if (connected) palette.success else palette.muted
                                    )
                                    val sub = if (connected) {
                                        "已连接" + controller.api.activeRoute()?.label()
                                            ?.let { " · $it" }.orEmpty()
                                    } else {
                                        storeState.conn.label
                                    }
                                    Text(text = sub, fontSize = 12.5.sp, color = palette.muted)
                                }
                            }
                            if (connected) {
                                Icon(
                                    imageVector = AppIcons.Check, contentDescription = null,
                                    tint = palette.text, modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Hairline(palette, startIndent = 16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    controller.haptic()
                                    pairSheet = true
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = AppIcons.QrScan, contentDescription = null,
                                tint = palette.text, modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "扫码添加或配对设备",
                                fontSize = 15.sp, color = palette.text,
                                modifier = Modifier.weight(1f)
                            )
                            Icon(
                                imageVector = AppIcons.ChevronRight, contentDescription = null,
                                tint = palette.muted, modifier = Modifier.size(16.dp)
                            )
                        }
                        Hairline(palette, startIndent = 16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    controller.haptic()
                                    remarkDraft = prefs.hostRemark
                                    remarkOpen = !remarkOpen
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = "备注名", fontSize = 15.sp, color = palette.text,
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = controller.hostDisplayName(),
                                fontSize = 14.5.sp, color = palette.muted, maxLines = 1
                            )
                            Icon(
                                imageVector = AppIcons.ChevronRight, contentDescription = null,
                                tint = palette.muted, modifier = Modifier.size(16.dp)
                            )
                        }
                        if (remarkOpen) {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                PaletteTextField(
                                    value = remarkDraft,
                                    onValueChange = { remarkDraft = it },
                                    placeholder = "留空则展示宿主机名",
                                    palette = palette
                                )
                                PillButton(label = "保存备注", height = 40.dp, bg = palette.accent, fg = palette.accentFG) {
                                    controller.haptic()
                                    controller.updatePrefs { it.copy(hostRemark = remarkDraft.trim()) }
                                    remarkOpen = false
                                }
                            }
                        }
                    }
                }
            }

            // 连接
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("连接", palette)
                val active = controller.api.activeRoute()
                val addr = active?.baseUrl ?: "自动探测中"
                val crypto = if (!active?.tlsFingerprint.isNullOrEmpty()) "HMAC · 证书锁定" else "HMAC 签名"
                val savedCount = "${controller.api.routes.size} 条" +
                    if (controller.api.routes.any { it.kind == RouteKind.Tailscale }) "（含 Tailscale 口子）" else ""
                val adbValue = prefs.adb().substringAfterLast(":")
                GroupCard(palette) {
                    Column {
                        KvLabelValue("当前地址", addr, palette, strong = true)
                        Hairline(palette, startIndent = 16.dp)
                        KvLabelValue("加密校验", crypto, palette, strong = true)
                        Hairline(palette, startIndent = 16.dp)
                        NavRow("ADB 端口", adbValue, palette) {
                            controller.haptic()
                            routeSheet = true
                        }
                        Hairline(palette, startIndent = 16.dp)
                        NavRow("已存线路", savedCount, palette) {
                            controller.haptic()
                            routeSheet = true
                        }
                        Hairline(palette, startIndent = 16.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    controller.haptic()
                                    controller.unpair()
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp)
                        ) {
                            Text(text = "忘记此设备", fontSize = 15.sp, color = palette.danger)
                        }
                    }
                }
            }

            // 连接线路
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("连接线路", palette)
                GroupCard(palette) {
                    Box(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        val policyIdx = when {
                            flags.lockedLabel.isEmpty() -> 0
                            controller.api.routes.firstOrNull {
                                it.label() == flags.lockedLabel || it.baseUrl == flags.lockedLabel
                            }?.kind == RouteKind.Public -> 2
                            else -> 1
                        }
                        SegFull(
                            items = listOf(
                                SegItem("自动"),
                                SegItem("仅局域/ADB"),
                                SegItem("仅公网")
                            ),
                            selected = policyIdx,
                            palette = palette
                        ) { picked ->
                            if (picked != policyIdx) {
                                controller.haptic()
                                controller.lockRoute(policyLockLabel(picked, controller.api.routes))
                            }
                        }
                    }
                }
            }

            // 通知与后台保活
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("通知与后台保活", palette)
                GroupCard(palette) {
                    Column {
                        SwitchKvRow(
                            title = "回复与审批通知",
                            sub = when {
                                prefs.notifyReplies && !notifGranted ->
                                    "系统通知权限未授予，通知不会送达"
                                else -> "待审批与回复完成时响铃提醒"
                            },
                            checked = prefs.notifyReplies,
                            palette = palette
                        ) { on ->
                            controller.haptic()
                            if (!on) {
                                controller.updatePrefs { it.copy(notifyReplies = false) }
                            } else if (notificationsGrantedNow()) {
                                notifGranted = true
                                controller.updatePrefs { it.copy(notifyReplies = true) }
                            } else {
                                notifyPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
                        if (prefs.notifyReplies && !notifGranted) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        runCatching {
                                            notifyContext.startActivity(
                                                Intent(
                                                    Settings.ACTION_APP_NOTIFICATION_SETTINGS
                                                ).putExtra(
                                                    Settings.EXTRA_APP_PACKAGE,
                                                    notifyContext.packageName
                                                )
                                            )
                                        }.onFailure {
                                            runCatching {
                                                notifyContext.startActivity(
                                                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                                                        .setData(Uri.parse("package:${notifyContext.packageName}"))
                                                )
                                            }
                                        }
                                    }
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "去系统设置开启通知",
                                    fontSize = 13.sp, color = palette.accent
                                )
                            }
                        }
                        Hairline(palette, startIndent = 16.dp)
                        SwitchKvRow(
                            title = "后台保持连接",
                            sub = when {
                                !prefs.keepAlive -> "切后台时保持 WebSocket 长连"
                                flags.keepAliveRunning -> "运行中 · 切后台时保持 WebSocket 长连"
                                flags.keepAliveNote.isNotEmpty() -> flags.keepAliveNote
                                else -> "切后台时保持 WebSocket 长连"
                            },
                            checked = prefs.keepAlive,
                            palette = palette
                        ) { on ->
                            controller.haptic()
                            controller.setKeepAlive(on)
                        }
                        Hairline(palette, startIndent = 16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "电池优化", fontSize = 15.sp, color = palette.text)
                                Text(
                                    text = if (batteryWhitelisted) {
                                        "电池优化已放行，后台长连更稳定"
                                    } else {
                                        "系统电池优化可能中断后台长连"
                                    },
                                    fontSize = 12.5.sp, color = palette.muted
                                )
                            }
                            if (batteryWhitelisted) {
                                Text(text = "已放行", fontSize = 13.sp, color = palette.muted)
                            }
                        }
                        if (!batteryWhitelisted) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        controller.haptic()
                                        openBatteryOptimizationSettings(notifyContext)
                                    }
                                    .padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "去系统设置放行电池优化",
                                    fontSize = 13.sp, color = palette.accent
                                )
                            }
                        }
                    }
                }
            }

            // 本地缓存
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("本地缓存", palette)
                GroupCard(palette) {
                    Column {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "本地缓存", fontSize = 15.sp, color = palette.text)
                                Text(
                                    text = "会话与消息的离线副本，秒开时先用它铺底",
                                    fontSize = 12.5.sp, color = palette.muted
                                )
                            }
                            Text(
                                text = formatBytes(flags.cacheBytes),
                                fontSize = 13.sp, color = palette.muted
                            )
                        }
                        Hairline(palette, startIndent = 16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "清空本地缓存", fontSize = 15.sp, color = palette.text)
                                Text(
                                    text = "只删本机副本，不动宿主机上的会话",
                                    fontSize = 12.5.sp, color = palette.muted
                                )
                            }
                            PillButton(label = "清空", height = 36.dp, bg = palette.subtle, fg = palette.text) {
                                controller.haptic()
                                controller.clearLocalCache()
                            }
                        }
                    }
                }
            }

            // 诊断与排障
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("诊断与排障", palette)
                GroupCard(palette) {
                    Column {
                        NavRow("复制诊断摘要", "脱敏", palette) {
                            controller.haptic()
                            val report = currentDiagnosticsReport()
                            val clipboard = notifyContext
                                .getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                            val copied = clipboard?.let {
                                runCatching {
                                    it.setPrimaryClip(
                                        ClipData.newPlainText("AGY 诊断摘要", report)
                                    )
                                }.isSuccess
                            } ?: false
                            controller.showToast(if (copied) "诊断摘要已复制" else "复制失败")
                        }
                        Hairline(palette, startIndent = 16.dp)
                        NavRow("导出诊断文件", "txt", palette) {
                            controller.haptic()
                            shareDiagnosticsReport(currentDiagnosticsReport())
                        }
                    }
                }
            }

            // 外观与偏好
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("外观与偏好", palette)
                GroupCard(palette) {
                    Column {
                        NavRow("主题风格", modeLabel(prefs.mode), palette) {
                            controller.haptic()
                            themeSheet = true
                        }
                        Hairline(palette, startIndent = 16.dp)
                        // Phase 10 (10.2.3): which conversation the companion
                        // home opens on. Three choices, one preference.
                        NavRow("启动默认进入", homeLaunchModeLabel(prefs.homeLaunchMode), palette) {
                            controller.haptic()
                            launchSheet = true
                        }
                        if (prefs.homeLaunchMode == HOME_LAUNCH_DEDICATED) {
                            Hairline(palette, startIndent = 16.dp)
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        controller.haptic()
                                        // Archives the old binding only: the
                                        // host's own session data is untouched.
                                        controller.resetHomeSession()
                                        controller.setHomeTab(HomeTab.Chat)
                                        controller.showToast("已解除主对话绑定，下次发消息会新建")
                                    }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = "更换新主对话",
                                        fontSize = 15.sp, color = palette.text
                                    )
                                    Text(
                                        text = if (prefs.homeSessionCid.isEmpty()) {
                                            "当前还没绑定，发出第一条消息时自动新建"
                                        } else {
                                            "解除当前绑定，电脑端旧会话不会被删除"
                                        },
                                        fontSize = 12.5.sp, color = palette.muted, maxLines = 2
                                    )
                                }
                                Icon(
                                    imageVector = AppIcons.Refresh,
                                    contentDescription = null,
                                    tint = palette.muted,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Hairline(palette, startIndent = 16.dp)
                        // Custom avatars: the home picture and the chat-row
                        // picture are separate slots with separate files
                        // (companion_avatar.* vs chat_avatar.*); neither
                        // picker nor reset touches the other slot. A still
                        // picture, a GIF or an animated WebP is copied into
                        // private storage so no content:// URI outlives the
                        // picker session.
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CompanionAvatarView(
                                palette = palette,
                                hasPending = false,
                                streaming = false,
                                foreground = false,
                                avatarPath = prefs.avatarPath,
                                size = 40.dp
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "首页大头照", fontSize = 15.sp, color = palette.text)
                                Text(
                                    text = if (prefs.avatarPath.isNotEmpty()) {
                                        "正在用你自己的图片"
                                    } else {
                                        "默认 4 帧动态头像，支持动图和 GIF"
                                    },
                                    fontSize = 12.5.sp, color = palette.muted, maxLines = 2
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            PillButton(
                                label = "选择头像图片",
                                height = 36.dp,
                                bg = palette.subtle,
                                fg = palette.text,
                                modifier = Modifier.weight(1f)
                            ) {
                                controller.haptic()
                                avatarPicker.launch("image/*")
                            }
                            PillButton(
                                label = "恢复默认动态头像",
                                height = 36.dp,
                                bg = palette.subtle,
                                fg = palette.text,
                                modifier = Modifier.weight(1f),
                                enabled = prefs.avatarPath.isNotEmpty()
                            ) {
                                controller.haptic()
                                controller.clearAvatar()
                            }
                        }
                        Hairline(palette, startIndent = 16.dp)
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Box(
                                modifier = Modifier.size(40.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                AvatarView(
                                    palette = palette,
                                    aiName = prefs.name(),
                                    avatarPath = prefs.effectiveChatAvatarPath(),
                                    size = 22.dp
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(text = "对话头像", fontSize = 15.sp, color = palette.text)
                                Text(
                                    text = if (prefs.chatAvatarPath.isNotEmpty()) {
                                        "独立图片，仅用于对话里的助手小头像"
                                    } else {
                                        "跟随首页大头照（未单独选择时）"
                                    },
                                    fontSize = 12.5.sp, color = palette.muted, maxLines = 2
                                )
                            }
                        }
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            PillButton(
                                label = "选择对话头像",
                                height = 36.dp,
                                bg = palette.subtle,
                                fg = palette.text,
                                modifier = Modifier.weight(1f)
                            ) {
                                controller.haptic()
                                chatAvatarPicker.launch("image/*")
                            }
                            PillButton(
                                label = "恢复跟随首页",
                                height = 36.dp,
                                bg = palette.subtle,
                                fg = palette.text,
                                modifier = Modifier.weight(1f),
                                enabled = prefs.chatAvatarPath.isNotEmpty()
                            ) {
                                controller.haptic()
                                controller.clearChatAvatar()
                            }
                        }
                        // No "default source" picker: the desktop host is the
                        // only source this build connects to.
                    }
                }
            }

            // 快捷短语 (v1.5.0 F8)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                SectionLabel("快捷短语", palette)
                GroupCard(palette) {
                    Column {
                        NavRow("管理短语", "${prefs.quickPhrases.size} 条", palette) {
                            controller.haptic()
                            phrasesSheet = true
                        }
                        Hairline(palette, startIndent = 16.dp)
                        Text(
                            text = "输入框的「…」菜单、长按「…」都能直接点选；默认只写进草稿，不自动发送。",
                            fontSize = 12.5.sp, color = palette.muted,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp)
                        )
                    }
                }
            }
        }
    }

    if (pairSheet) {
        PairSheet(
            controller = controller, palette = palette,
            onDismiss = { pairSheet = false },
            onOpenScan = {
                pairSheet = false
                controller.openScan()
            }
        )
    }
    if (routeSheet) {
        RoutesSheet(
            controller = controller, palette = palette,
            onDismiss = { routeSheet = false }
        )
    }
    if (themeSheet) {
        ThemeSheet(
            controller = controller, palette = palette,
            onDismiss = { themeSheet = false }
        )
    }
    if (launchSheet) {
        HomeLaunchSheet(
            controller = controller, palette = palette,
            onDismiss = { launchSheet = false }
        )
    }
    if (phrasesSheet) {
        QuickPhrasesSheet(
            controller = controller, palette = palette,
            onDismiss = { phrasesSheet = false }
        )
    }
}

/**
 * The three-way launch policy (phase 10, 10.2.3): which conversation the
 * companion home opens on. Picking a mode only writes the preference; the
 * home screen resolves it on its own next composition.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeLaunchSheet(
    controller: AppController,
    palette: Palette,
    onDismiss: () -> Unit
) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "启动默认进入",
                fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text,
                modifier = Modifier.padding(start = 4.dp, bottom = 6.dp)
            )
            Text(
                text = "主屏「对话」每次冷启打开什么。空白态不会提前建会话，发出第一条消息时才创建。",
                fontSize = 12.5.sp, color = palette.muted,
                modifier = Modifier.padding(start = 4.dp, bottom = 8.dp)
            )
            HOME_LAUNCH_MODES.forEach { mode ->
                ChoiceRow(
                    label = homeLaunchModeLabel(mode),
                    selected = prefs.homeLaunchMode == mode,
                    palette = palette
                ) {
                    controller.haptic()
                    controller.updatePrefs { it.copy(homeLaunchMode = mode) }
                    controller.setHomeTab(HomeTab.Chat)
                    onDismiss()
                }
            }
        }
    }
}

@Composable
private fun KvLabelValue(label: String, value: String, palette: Palette, strong: Boolean) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = label, fontSize = 15.sp, color = palette.text, modifier = Modifier.weight(1f))
        Text(
            text = value,
            fontSize = 14.5.sp,
            fontWeight = if (strong) FontWeight.SemiBold else FontWeight.Normal,
            color = if (strong) palette.text else palette.muted,
            maxLines = 1
        )
    }
}

private fun policyLockLabel(idx: Int, routes: List<Route>): String = when (idx) {
    2 -> routes.firstOrNull { it.kind == RouteKind.Public }?.label() ?: "公网"
    1 -> routes.firstOrNull { it.kind == RouteKind.Lan }?.label() ?: "ADB"
    else -> ""
}


/** "127.0.0.1:18766": a route's address without its scheme or any path. */
private fun hostPortOf(baseUrl: String): String {
    val trimmed = baseUrl.trim()
    val bare = trimmed.substringAfter("://", trimmed)
    return bare.substringBefore('/').trim().ifEmpty { "-" }
}

/**
 * Opens the system battery-optimisation list, falling back to this app's own
 * page when the ROM hides it. No permission is declared either way.
 */
private fun openBatteryOptimizationSettings(context: Context) {
    try {
        context.startActivity(
            Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    } catch (_: ActivityNotFoundException) {
        runCatching {
            context.startActivity(
                Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + context.packageName)
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }
}

/**
 * The installed version name. This module does not generate BuildConfig, so
 * the manifest — through the package manager — is the source of truth.
 */
private fun appVersionName(context: Context): String {
    // BuildConfig is the build's own constant (v1.2.0 enables it); the
    // package manager is only the fallback for a stripped build.
    val fromBuild = runCatching { BuildConfig.VERSION_NAME }.getOrDefault("")
    if (fromBuild.isNotBlank()) return fromBuild
    return runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName
    }.getOrNull().orEmpty().ifBlank { "-" }
}

/** The installed version code, same source as [appVersionName]. */
private fun appVersionCode(context: Context): Int {
    val fromBuild = runCatching { BuildConfig.VERSION_CODE }.getOrDefault(0)
    if (fromBuild != 0) return fromBuild
    return runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode.toInt()
    }.getOrDefault(0)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PairSheet(
    controller: AppController,
    palette: Palette,
    onDismiss: () -> Unit,
    onOpenScan: () -> Unit
) {
    val flags by controller.flags.collectAsStateWithLifecycle()
    var code by remember { mutableStateOf("") }
    var localErr by remember { mutableStateOf("") }
    var attempted by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    LaunchedEffect(flags.pairing) {
        if (attempted && !flags.pairing && controller.paired() && flags.pairErr.isEmpty()) {
            onDismiss()
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(text = "配对设备", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(palette.accent)
                    .clickable {
                        controller.haptic()
                        onOpenScan()
                    },
                contentAlignment = Alignment.Center
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = AppIcons.QrScan, contentDescription = null,
                        tint = palette.accentFG, modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "扫码配对", fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold, color = palette.accentFG
                    )
                }
            }
            Text(
                text = "在电脑上运行 agy-bridge pair -qr，把 6 位配对码或它打印的配对链接填到下面；窗口只有 60 秒。",
                fontSize = 13.sp, color = palette.muted
            )
            PaletteTextField(
                value = code,
                onValueChange = { code = it; localErr = "" },
                placeholder = "123456 或 agy://pair?…",
                palette = palette
            )
            val errText = localErr.ifEmpty { flags.pairErr }
            if (errText.isNotEmpty()) {
                Text(text = errText, fontSize = 12.sp, color = palette.danger, maxLines = 3)
            }
            PillButton(
                label = if (flags.pairing) "配对中…" else "配对",
                height = 48.dp, bg = palette.accent, fg = palette.accentFG,
                modifier = Modifier.fillMaxWidth(),
                enabled = !flags.pairing
            ) {
                controller.haptic()
                try {
                    val target = parsePairText(code)
                    localErr = ""
                    attempted = true
                    controller.pairWithTarget(target)
                } catch (e: Exception) {
                    localErr = e.message ?: "配对码不对"
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RoutesSheet(
    controller: AppController,
    palette: Palette,
    onDismiss: () -> Unit
) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val flags by controller.flags.collectAsStateWithLifecycle()
    var adbDraft by remember { mutableStateOf(prefs.adb().removePrefix("http://")) }
    var routeKindIdx by remember { mutableStateOf(2) }
    var routeUrl by remember { mutableStateOf("") }
    var routeFp by remember { mutableStateOf("") }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val routes = remember(prefs.routes, prefs.adbUrl) { effectiveRoutes(prefs) }
    val active = controller.api.activeRoute()

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(text = "线路管理", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            Text(text = "ADB 地址", fontSize = 12.sp, color = palette.muted)
            PaletteTextField(
                value = adbDraft,
                onValueChange = { adbDraft = it },
                placeholder = "127.0.0.1:18766",
                palette = palette
            )
            Text(
                text = "默认 18766。改了这里，电脑上也要同步修改 adb reverse 和桥接 -addr 端口。",
                fontSize = 11.sp, color = palette.muted
            )
            PillButton(label = "保存 ADB 端口", height = 40.dp, bg = palette.subtle, fg = palette.text) {
                controller.haptic()
                controller.setAdbAddress(adbDraft)
            }
            Hairline(palette)
            Text(text = "已存线路", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            for (route in routes) {
                if (!route.isValid()) continue
                RouteManageRow(
                    route = route,
                    selected = active != null && (route.label() == active.label() || route.normalize().baseUrl == active.baseUrl),
                    palette = palette,
                    onLock = {
                        controller.haptic()
                        controller.lockRoute(route.label())
                    },
                    onRemove = {
                        controller.haptic()
                        controller.removeRoute(route.baseUrl)
                    }
                )
            }
            Hairline(palette)
            Text(text = "新增线路", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            SegFull(
                items = listOf(SegItem("局域网"), SegItem("Tailscale"), SegItem("公网")),
                selected = routeKindIdx,
                palette = palette
            ) { routeKindIdx = it }
            PaletteTextField(
                value = routeUrl,
                onValueChange = { routeUrl = it },
                placeholder = "192.168.1.5:18766 或 https://agy.example.com",
                palette = palette
            )
            PaletteTextField(
                value = routeFp,
                onValueChange = { routeFp = it },
                placeholder = "sha256:…（自签证书才填）",
                palette = palette
            )
            Text(
                text = "填了指纹，这条线只认那张叶子证书，换了证书要重新填；留空就走系统 CA 校验。",
                fontSize = 11.sp, color = palette.muted
            )
            PillButton(label = "添加线路", height = 44.dp, bg = palette.accent, fg = palette.accentFG, modifier = Modifier.fillMaxWidth()) {
                val kinds = listOf(RouteKind.Lan, RouteKind.Tailscale, RouteKind.Public)
                controller.addRoute(kinds[routeKindIdx], "", routeUrl, routeFp)
                if (controller.flags.value.routeErr.isEmpty()) {
                    routeUrl = ""
                    routeFp = ""
                }
            }
            if (flags.routeErr.isNotEmpty()) {
                Text(text = flags.routeErr, fontSize = 12.sp, color = palette.danger)
            }
        }
    }
}

@Composable
private fun RouteManageRow(
    route: Route,
    selected: Boolean,
    palette: Palette,
    onLock: () -> Unit,
    onRemove: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (selected) {
            Dot(size = 8.dp, color = palette.accent)
        } else {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .clip(CircleShape)
                    .border(1.5.dp, palette.muted, CircleShape)
            )
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(text = route.label(), fontSize = 14.5.sp, color = palette.text)
            Text(text = route.baseUrl, fontSize = 12.sp, color = palette.muted, maxLines = 1)
            val status = tlsStatus(route)
            if (status.isNotEmpty()) {
                Text(text = status, fontSize = 11.sp, color = palette.accent, maxLines = 1)
            }
        }
        PillButton(label = "锁定", height = 32.dp, bg = palette.subtle, fg = palette.text, onClick = onLock)
        if (route.kind != RouteKind.Adb) {
            PillButton(label = "删除", height = 32.dp, bg = palette.subtle, fg = palette.danger, onClick = onRemove)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThemeSheet(
    controller: AppController,
    palette: Palette,
    onDismiss: () -> Unit
) {
    val prefs by controller.prefs.collectAsStateWithLifecycle()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.elevated
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 18.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Text(text = "主题风格", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = palette.text)
            for (mode in APP_MODES) {
                ChoiceRow(modeLabel(mode), prefs.mode == mode, palette) {
                    controller.haptic()
                    controller.updatePrefs { it.copy(mode = mode) }
                    onDismiss()
                }
            }
        }
    }
}
