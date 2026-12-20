package org.littlep.proxy

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import androidx.core.app.NotificationCompat

/**
 * Foreground service that keeps the tor daemon alive in the background and
 * shows a persistent status notification with the SOCKS port.
 */
class TorProxyService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    private val updateRunnable = object : Runnable {
        override fun run() {
            val phase = TorManager.state.phase
            if (phase == TorManager.Phase.STOPPED) {
                stopForegroundCompat()
                stopSelf()
                return
            }
            updateNotification()
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notif_channel),
                NotificationManager.IMPORTANCE_LOW
            )
        )
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            TorManager.stop()
            handler.removeCallbacks(updateRunnable)
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundCompat()
        TorManager.start(this)
        handler.removeCallbacks(updateRunnable)
        handler.post(updateRunnable)
        return START_STICKY
    }

    override fun onDestroy() {
        handler.removeCallbacks(updateRunnable)
        TorManager.stop()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val n = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, n,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            @Suppress("DEPRECATION")
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= 33) {
            stopForeground(Service.STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun updateNotification() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val title = when (TorManager.state.phase) {
            TorManager.Phase.STARTING -> getString(R.string.notif_starting)
            TorManager.Phase.RUNNING -> getString(R.string.notif_running)
            TorManager.Phase.STOPPING -> getString(R.string.notif_stopping)
            TorManager.Phase.STOPPED -> getString(R.string.status_stopped)
        }
        val pi = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_littlep)
            .setContentTitle(title)
            .setContentText(getString(R.string.notif_port))
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
    }

    companion object {
        const val ACTION_START = "org.littlep.proxy.action.START"
        const val ACTION_STOP = "org.littlep.proxy.action.STOP"
        private const val CHANNEL_ID = "tor_status"
        private const val NOTIFICATION_ID = 1
    }
}
