package com.example.agyandroid.compose.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast

// F1: the only place a tapped markdown link touches the platform. The
// verdict comes from classifyMarkdownLink, so no scheme can slip past it
// here; this function just performs the three actions.

/** Carries out [classifyMarkdownLink] for a tap on [raw]. */
fun openMarkdownLink(context: Context, raw: String) {
    when (val action = classifyMarkdownLink(raw)) {
        is MarkdownLinkAction.Open -> {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(action.uri))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            // No browser, no mail client: say so instead of crashing.
            val launched = runCatching { context.startActivity(intent) }.isSuccess
            if (!launched) toast(context, "没有能打开这个链接的应用")
        }
        is MarkdownLinkAction.CopyPath -> {
            val clipboard = context.getSystemService(ClipboardManager::class.java)
            clipboard?.setPrimaryClip(ClipData.newPlainText("电脑端路径", action.path))
            toast(context, LINK_COPIED_PREFIX + action.basename)
        }
        is MarkdownLinkAction.Refuse -> toast(context, action.note)
    }
}

private fun toast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
}
