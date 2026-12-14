package com.example.agyandroid.compose.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.PendingShare
import com.example.agyandroid.compose.data.ShareTarget
import com.example.agyandroid.compose.data.ShareTargetKind
import com.example.agyandroid.compose.data.sharePreview
import com.example.agyandroid.compose.data.shareSummary

/**
 * 分享到哪个对话 (v1.5.0): the one decision a system share needs from the
 * user before anything lands anywhere.
 *
 * The rows are computed by the controller from the session list, the chat on
 * screen and the standing home conversation; this file only draws them. No
 * row sends anything — picking one fills that conversation's draft and
 * attachment queue, and the user still writes the actual message.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ShareTargetSheet(
    controller: AppController,
    palette: Palette,
    pending: PendingShare
) {
    val state by controller.store.state.collectAsStateWithLifecycle()
    val screens by controller.screens.collectAsStateWithLifecycle()
    val targets = remember(state.sessions, screens, pending) { controller.shareTargetList() }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val preview = sharePreview(pending.text)
    val summary = shareSummary(pending.text, pending.files.size)

    ModalBottomSheet(
        onDismissRequest = { controller.cancelShare() },
        sheetState = sheetState,
        containerColor = palette.canvas,
        shape = RoundedCornerShape(topStart = 26.dp, topEnd = 26.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, bottom = 20.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "分享到哪个对话",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.text,
                    modifier = Modifier.weight(1f)
                )
                PillButton(
                    label = "取消",
                    height = 32.dp,
                    bg = palette.elevated,
                    fg = palette.text
                ) {
                    controller.haptic()
                    controller.cancelShare()
                }
            }
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "只放进草稿，不会自动发送",
                fontSize = 12.sp,
                color = palette.muted
            )
            Spacer(modifier = Modifier.height(12.dp))

            if (summary.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(palette.subtle)
                        .padding(horizontal = 12.dp, vertical = 10.dp)
                ) {
                    if (preview.isNotEmpty()) {
                        Text(
                            text = preview,
                            fontSize = 13.sp,
                            color = palette.text,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                    }
                    Text(
                        text = "将放进草稿：" + summary,
                        fontSize = 11.5.sp,
                        color = palette.muted
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 430.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                for (target in targets) {
                    ShareTargetRow(palette, target) {
                        controller.haptic()
                        controller.acceptShare(target)
                    }
                }
            }
        }
    }
}

@Composable
private fun ShareTargetRow(palette: Palette, target: ShareTarget, onClick: () -> Unit) {
    val current = target.kind == ShareTargetKind.CurrentChat
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 3.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (current) palette.accentSoft else palette.elevated)
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(
            imageVector = targetIcon(target.kind),
            contentDescription = null,
            tint = if (current) palette.accent else palette.muted,
            modifier = Modifier.size(18.dp)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = target.title,
                fontSize = 14.5.sp,
                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Medium,
                color = if (current) palette.accent else palette.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (target.subtitle.isNotBlank()) {
                Text(
                    text = target.subtitle,
                    fontSize = 11.5.sp,
                    color = palette.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

private fun targetIcon(kind: ShareTargetKind): ImageVector = when (kind) {
    ShareTargetKind.CurrentChat -> AppIcons.Bubbles
    ShareTargetKind.HomeChat -> AppIcons.Spark
    ShareTargetKind.NewChat -> AppIcons.Plus
    ShareTargetKind.Session -> AppIcons.Clock
}
