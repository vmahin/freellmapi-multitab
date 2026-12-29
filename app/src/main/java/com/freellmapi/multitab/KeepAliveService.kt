package com.freellmapi.multitab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat

/**
 * Opt-in foreground service that keeps the process (and its WebViews' JS timers,
 * WebSockets and SSE streams) alive while the app is in the background.
 *
 * OFF by default; toggled from the Notification Settings dialog. Uses the
 * `specialUse` foreground service type (Android 14+/targetSdk 36) so it is not
 * subject to the 6-hour `dataSync` timeout. The service never holds an Activity
 * reference — only the application context.
 */
class KeepAliveService : Service() {

    companion object {
        private const val TAG = "FreeLLMKeepAlive"
        const val ACTION_STOP = "com.freellmapi.multitab.KEEP_ALIVE_STOP"
        private const val CHANNEL_ID = WebNotificationHelper.CHANNEL_KEEP_ALIVE
        private const val NOTIFICATION_ID = WebNotificationHelper.KEEP_ALIVE_NOTIFICATION_ID

        /** Start (or keep) the foreground service. Safe to call when already running. */
        fun start(context: Context) {
            val app = context.applicationContext
            try {
                val intent = Intent(app, KeepAliveService::class.java)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    app.startForegroundService(intent)
                } else {
                    app.startService(intent)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "start failed", t)
            }
        }

        fun stop(context: Context) {
            val app = context.applicationContext
            try {
                app.stopService(Intent(app, KeepAliveService::class.java))
            } catch (t: Throwable) {
                Log.w(TAG, "stop failed", t)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            NotificationPermissionStore(applicationContext).setKeepAliveEnabled(false)
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        ensureChannel()
        try {
            startForeground(NOTIFICATION_ID, buildNotification())
        } catch (t: Throwable) {
            Log.w(TAG, "startForeground failed", t)
            stopSelf()
            return START_NOT_STICKY
        }
        // If the user turned keep-alive off while the service was alive, stop.
        if (!NotificationPermissionStore(applicationContext).isKeepAliveEnabled()) {
            stopForegroundCompat()
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    private fun stopForegroundCompat() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                stopForeground(STOP_FOREGROUND_REMOVE)
            } else {
                @Suppress("DEPRECATION")
                stopForeground(true)
            }
        } catch (_: Throwable) {
        }
    }

    private fun ensureChannel() {
        val manager = getSystemService(NotificationManager::class.java) ?: return
        if (manager.getNotificationChannel(CHANNEL_ID) != null) return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Background Connection",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Keeps open AI/CLI tabs connected for live notifications"
            setShowBadge(false)
        }
        try { manager.createNotificationChannel(channel) } catch (_: Throwable) {}
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        val piFlags = PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        val contentIntent = PendingIntent.getActivity(this, NOTIFICATION_ID, openIntent, piFlags)
        val stopIntent = Intent(this, KeepAliveService::class.java).apply { action = ACTION_STOP }
        val stopPending = PendingIntent.getService(this, NOTIFICATION_ID + 1, stopIntent, piFlags)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Background connection active")
            .setContentText("Open tabs stay connected for live notifications")
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentIntent)
            .addAction(0, "Stop", stopPending)
            .build()
    }
}
