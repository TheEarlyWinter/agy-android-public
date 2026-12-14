package com.example.agyandroid.compose

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.example.agyandroid.compose.data.BridgeApi
import com.example.agyandroid.compose.data.CredentialVault
import com.example.agyandroid.compose.data.AppController
import com.example.agyandroid.compose.data.PERMISSION_UNDELIVERED
import com.example.agyandroid.compose.data.PermissionAction
import com.example.agyandroid.compose.data.PermissionActionBridge
import com.example.agyandroid.compose.data.PermissionActionOutcome
import com.example.agyandroid.compose.data.PermissionRequest
import com.example.agyandroid.compose.data.PrefsStore
import com.example.agyandroid.compose.data.Signer
import com.example.agyandroid.compose.data.Source
import com.example.agyandroid.compose.data.ACTION_PERMISSION_ALLOW
import com.example.agyandroid.compose.data.ACTION_PERMISSION_DENY
import com.example.agyandroid.compose.data.EXTRA_NOTIF_ID
import com.example.agyandroid.compose.data.EXTRA_NOTIF_TITLE
import com.example.agyandroid.compose.data.EXTRA_OPTION_ID
import com.example.agyandroid.compose.data.EXTRA_REQUEST_ID
import com.example.agyandroid.compose.data.approvalButtons
import com.example.agyandroid.compose.data.effectiveRoutes
import com.example.agyandroid.compose.data.permissionActionFor
import com.example.agyandroid.compose.data.permissionActionOutcome
import com.example.agyandroid.compose.data.permissionActionRequestCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Answers an approval straight from the notification (v1.5.0 F6) without
 * starting the UI.
 *
 * The receiver is registered `exported="false"`, so only this app's own
 * PendingIntents can reach it; every parameter arrives as an explicit extra
 * built at notification time, never from anything a third party supplies.
 * The work runs on a 9-second budget inside [goAsync], and on any failure
 * the notification survives with a "not delivered, tap to retry" body rather
 * than silently swallowing the tap.
 */
class PermissionActionReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // EXTRA_NOTIF_ID travels as a String from [action] below, but a
        // notification already in the shade from an older build carries it
        // as an Int — Bundle.getStringExtra returns null for that shape, so
        // the Int read is passed as the fallback channel (see
        // permissionActionFor). Reading either shape alone breaks the other.
        val action = permissionActionFor(
            intent.action,
            intExtra = { name ->
                if (intent.hasExtra(name)) {
                    intent.getIntExtra(name, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }
                } else {
                    null
                }
            },
            extra = { name -> intent.getStringExtra(name) }
        ) ?: return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            var outcome = PermissionActionOutcome.Failed
            try {
                val resolved = withTimeoutOrNull(RESOLVE_TIMEOUT_MS) { resolve(app, action) }
                outcome = permissionActionOutcome(resolved)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                outcome = PermissionActionOutcome.Failed
            } finally {
                runCatching {
                    if (outcome.shouldClearNotification) {
                        NotificationManagerCompat.from(app).cancel(action.notifId)
                        PermissionActionBridge.onResolved?.invoke(action.sourceWire, action.cid)
                    } else {
                        repostUndelivered(app, action)
                    }
                }
                pending.finish()
            }
        }
    }

    /** One signed resolve call with this device's saved credentials. */
    private suspend fun resolve(app: Context, action: PermissionAction): Int? {
        val credentials = CredentialVault(app).load() ?: return null
        val signer = Signer()
        signer.deviceId = credentials.deviceId
        signer.setKeyBytes(credentials.keyBytes())
        val api = BridgeApi(signer)
        api.replaceRoutes(effectiveRoutes(PrefsStore(app).load()))
        return api.resolvePermission(
            sourceWire = action.sourceWire,
            cid = action.cid,
            requestId = action.requestId,
            optionId = action.optionId
        )
    }

    /**
     * Keeps the card with a "not delivered" body: the answer never reached
     * the host, so the user must either tap the notification (opens the app,
     * where the card is still answerable) or the buttons again.
     */
    private fun repostUndelivered(app: Context, action: PermissionAction) {
        ensureChannel(app)
        val open = Intent(app, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(AppController.EXTRA_SOURCE, action.sourceWire)
            putExtra(AppController.EXTRA_CID, action.cid)
        }
        val content = PendingIntent.getActivity(
            app, action.notifId, open,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(app, AppController.NOTIF_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle(action.title.ifEmpty { "待审批" })
            .setContentText(PERMISSION_UNDELIVERED)
            .setStyle(NotificationCompat.BigTextStyle().bigText(PERMISSION_UNDELIVERED))
            .setContentIntent(content)
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .build()
        NotificationManagerCompat.from(app).notify(action.notifId, notification)
    }

    private fun ensureChannel(app: Context) {
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(AppController.NOTIF_CHANNEL) != null) return
        runCatching {
            manager.createNotificationChannel(
                NotificationChannel(
                    AppController.NOTIF_CHANNEL, "回复与审批", NotificationManager.IMPORTANCE_HIGH
                ).apply {
                    description = "待审批与回复完成时的提醒"
                    enableVibration(true)
                }
            )
        }
    }

    companion object {
        /**
         * Hard ceiling for one in-place answer. Android gives a background
         * broadcast ~10s before it is treated as an ANR, so the network work
         * is capped just below that and the notification is always finished.
         */
        const val RESOLVE_TIMEOUT_MS = 9_000L

        /**
         * Builds the "allow" / "deny" actions for one pending card.
         *
         * Request codes are unique per (session, card, button) — two
         * PendingIntents that differ only in extras are the same
         * PendingIntent, so the action string and the request code both
         * separate them. Question cards return an empty list: they are
         * answered in the app, never from the shade.
         */
        fun actionsFor(
            context: Context,
            source: Source,
            cid: String,
            notifId: Int,
            permission: PermissionRequest,
            title: String
        ): List<NotificationCompat.Action> {
            val buttons = approvalButtons(permission) ?: return emptyList()
            val out = mutableListOf<NotificationCompat.Action>()
            if (buttons.denyOptionId != null) {
                out += action(
                    context, source, cid, notifId, permission,
                    buttons.denyOptionId, ACTION_PERMISSION_DENY, allow = false,
                    label = buttons.denyLabel, title = title
                )
            }
            if (buttons.allowOptionId != null) {
                out += action(
                    context, source, cid, notifId, permission,
                    buttons.allowOptionId, ACTION_PERMISSION_ALLOW, allow = true,
                    label = buttons.allowLabel, title = title
                )
            }
            return out
        }

        private fun action(
            context: Context,
            source: Source,
            cid: String,
            notifId: Int,
            permission: PermissionRequest,
            optionId: String,
            actionName: String,
            allow: Boolean,
            label: String,
            title: String
        ): NotificationCompat.Action {
            val intent = Intent(context, PermissionActionReceiver::class.java).apply {
                action = actionName
                putExtra(AppController.EXTRA_SOURCE, source.wire)
                putExtra(AppController.EXTRA_CID, cid)
                putExtra(EXTRA_REQUEST_ID, permission.id)
                putExtra(EXTRA_OPTION_ID, optionId)
                // Written as a String, matching the receiver's getStringExtra
                // read (an Int extra read back as String is null on device).
                // The receiver also accepts the legacy Int shape.
                putExtra(EXTRA_NOTIF_ID, notifId.toString())
                putExtra(EXTRA_NOTIF_TITLE, title)
            }
            val pending = PendingIntent.getBroadcast(
                context,
                permissionActionRequestCode(cid, permission.id, allow),
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val icon = if (allow) android.R.drawable.ic_menu_send else android.R.drawable.ic_menu_close_clear_cancel
            return NotificationCompat.Action.Builder(icon, label, pending).build()
        }
    }
}
