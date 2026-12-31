package com.phonebrowse

import android.annotation.SuppressLint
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
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat

/**
 * Keeps the app running while it's shared, so an agent can go on working when you switch to
 * another app or the screen goes off. The sharing itself lives in [MainActivity].
 */
class ShareService : Service() {
    private var wakeLock: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("WakelockTimeout") // Held for as long as the user shares; released in onDestroy.
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopRequested?.invoke()
            stopSelf()
            return START_NOT_STICKY
        }
        channels(this)
        val stop = PendingIntent.getService(
            this, 0, Intent(this, ShareService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_SHARING)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle("Agents can use your browser")
            .setContentText("Anyone with your code can control PhoneBrowse.")
            .setContentIntent(openApp(this))
            .setOngoing(true)
            .addAction(0, "Stop sharing", stop)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .build()
        ServiceCompat.startForeground(this, ID_SHARING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonebrowse:sharing").apply { acquire() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        wakeLock?.release()
        super.onDestroy()
    }

    companion object {
        private const val ACTION_STOP = "stop"
        private const val CHANNEL_SHARING = "sharing"
        private const val CHANNEL_APPROVAL = "approval"
        private const val ID_SHARING = 1
        private const val ID_APPROVAL = 2

        /** What the notification's Stop button does. */
        var stopRequested: (() -> Unit)? = null

        fun start(context: Context) {
            // Sharing starts from the visible app, so a plain start is allowed. The foreground variant
            // would crash the app if sharing failed and stopped before the service came up.
            context.startService(Intent(context, ShareService::class.java))
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, ShareService::class.java))
        }

        /** Calls the user back when an agent needs a yes while the app isn't on screen. */
        fun notifyApproval(context: Context, what: String) {
            channels(context)
            val notification: Notification = NotificationCompat.Builder(context, CHANNEL_APPROVAL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle("An agent needs your OK")
                .setContentText(what)
                .setContentIntent(openApp(context))
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .build()
            context.getSystemService(NotificationManager::class.java).notify(ID_APPROVAL, notification)
        }

        fun clearApproval(context: Context) {
            context.getSystemService(NotificationManager::class.java).cancel(ID_APPROVAL)
        }

        private fun openApp(context: Context) = PendingIntent.getActivity(
            context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )

        private fun channels(context: Context) {
            context.getSystemService(NotificationManager::class.java).createNotificationChannels(
                listOf(
                    NotificationChannel(CHANNEL_SHARING, "Sharing with agents", NotificationManager.IMPORTANCE_LOW),
                    NotificationChannel(CHANNEL_APPROVAL, "Agents asking for your OK", NotificationManager.IMPORTANCE_HIGH),
                ),
            )
        }
    }
}
