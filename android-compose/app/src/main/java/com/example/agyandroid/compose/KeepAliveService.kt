package com.example.agyandroid.compose

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Actual keep-alive service state, distinct from the user's preference. */
enum class KeepAliveState {
    Stopped,
    Running,
    /** The system quota called onTimeout; the service stopped itself. */
    TimedOut,
    /** The system refused to start the service (quota / background limits). */
    StartRefused
}

/**
 * The foreground-service anchor that keeps the process (and with it the
 * WebSocket) alive in the background while the keep-alive switch is on.
 * dataSync type, per the platform contract; stopping it never kills the
 * socket by itself — unpairing does that explicitly.
 *
 * Android 15+ caps dataSync foreground time (6h per 24h at targetSdk
 * 35+): when the quota is exhausted the system calls [onTimeout] and
 * the service must stop itself promptly. The service is NOT sticky:
 * relaunching against an exhausted quota throws, so instead the app
 * re-applies keep-alive when it next comes to the foreground (which
 * resets the budget) and the settings row shows the real state.
 */
class KeepAliveService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        manager?.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID, "连接保活", NotificationManager.IMPORTANCE_LOW
            ).apply { description = "后台保持与宿主机的连接" }
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("AGY")
            .setContentText("正在后台保持连接")
            .setOngoing(true)
            .setSilent(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        _state.value = KeepAliveState.Running
        return START_NOT_STICKY
    }

    /**
     * The system calls this (Android 15+) when the dataSync quota is
     * exhausted; the service must stop itself within seconds or the
     * system kills it with a RemoteServiceException. The two-arg form
     * is the one the platform invokes — the legacy one-arg callback is
     * not the FGS-timeout entry point. The user's keep-alive preference
     * is deliberately left untouched: foregrounding resets the quota
     * and the app re-applies the preference then.
     */
    @androidx.annotation.RequiresApi(Build.VERSION_CODES.VANILLA_ICE_CREAM)
    override fun onTimeout(startId: Int, fgsType: Int) {
        if (fgsType and ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC == 0) {
            return
        }
        android.util.Log.w(
            "KeepAliveService",
            "dataSync FGS timeout (type=$fgsType startId=$startId): stopping self, keeping user preference"
        )
        _state.value = KeepAliveState.TimedOut
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    override fun onDestroy() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        if (_state.value == KeepAliveState.Running) {
            _state.value = KeepAliveState.Stopped
        }
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "agy-keepalive"
        private const val NOTIFICATION_ID = 4207

        private val _state = MutableStateFlow(KeepAliveState.Stopped)
        val state: StateFlow<KeepAliveState> = _state.asStateFlow()

        /** Records a refused start (quota/background restriction). */
        fun reportStartRefused() {
            _state.value = KeepAliveState.StartRefused
        }
    }
}
