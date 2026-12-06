package dev.veridroid.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.PowerManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * `specialUse` Foreground Service that keeps the local LLM process alive while driving
 * third-party apps, exposes a persistent 1-tap Stop action, and polls
 * `PowerManager.getThermalHeadroom()` every 10 seconds to throttle threads above 0.85.
 */
class AgentForegroundService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var thermalJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_AGENT) {
            AgentAccessibilityService.instance?.activeController?.pause("notification_stop_button")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        ensureChannel()
        val notification = buildNotification("VeriDroid offline agent active")
        startForeground(
            NOTIFICATION_ID,
            notification,
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
        )
        startThermalMonitor()
        return START_NOT_STICKY
    }

    private fun startThermalMonitor() {
        thermalJob?.cancel()
        thermalJob = scope.launch {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            while (isActive) {
                val headroom = runCatching { pm.getThermalHeadroom(10) }.getOrDefault(0f)
                recommendedThreads = when {
                    headroom > 0.92f -> 2
                    headroom > 0.85f -> 3
                    else -> DEFAULT_BIG_CORE_THREADS
                }
                delay(10_000L) // Spec rule: poll no more than once per 10s
            }
        }
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "VeriDroid Agent Session",
            NotificationManager.IMPORTANCE_LOW
        )
        nm.createNotificationChannel(channel)
    }

    private fun buildNotification(statusText: String): Notification {
        val stopIntent = Intent(this, AgentForegroundService::class.java).apply {
            action = ACTION_STOP_AGENT
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("VeriDroid (Offline)")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_menu_manage)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "STOP AGENT",
                    stopPending
                ).build()
            )
            .build()
    }

    override fun onDestroy() {
        thermalJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val CHANNEL_ID = "veridroid_agent_fgs"
        const val NOTIFICATION_ID = 4201
        const val ACTION_STOP_AGENT = "dev.veridroid.app.STOP_AGENT"
        const val DEFAULT_BIG_CORE_THREADS = 4

        @Volatile
        var recommendedThreads: Int = DEFAULT_BIG_CORE_THREADS
            private set
    }
}
