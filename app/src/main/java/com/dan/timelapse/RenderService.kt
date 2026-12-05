package com.dan.timelapse

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

class RenderService : Service() {
    companion object {
        const val CHANNEL_ID = "RenderServiceChannel"
        const val NOTIFICATION_ID = 142
        const val ACTION_START = "ACTION_START_RENDER"
        const val ACTION_STOP = "ACTION_STOP_RENDER"

        /**
         * Notification action: opens MainActivity (singleTop) with this action so the
         * existing ViewModel cancel path runs. A background service cannot reach the
         * render coroutine directly, and duplicating the cancel flag here would drift.
         */
        const val ACTION_CANCEL_RENDER = "com.dan.timelapse.ACTION_CANCEL_RENDER"

        var instance: RenderService? = null
    }

    private var notificationBuilder: NotificationCompat.Builder? = null
    private var notificationManager: NotificationManager? = null

    override fun onCreate() {
        super.onCreate()
        instance = this
        notificationManager = getSystemService(NotificationManager::class.java)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_START) {
            createNotificationChannel()
            
            notificationBuilder = NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("Rendering Timelapse")
                .setContentText("Initializing engine...")
                .setSmallIcon(R.drawable.ic_movie)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, 0, true)
                .addAction(
                    R.drawable.ic_close,
                    "Cancel",
                    cancelPendingIntent()
                )

            val notification = notificationBuilder!!.build()

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIFICATION_ID, notification, android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
            } else {
                startForeground(NOTIFICATION_ID, notification)
            }
        } else if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
        return START_NOT_STICKY
    }

    fun updateProgress(progress: Int, total: Int, status: String) {
        notificationBuilder?.let { builder ->
            builder.setContentText(status)
            if (total > 0) {
                builder.setProgress(total, progress, false)
            } else {
                builder.setProgress(0, 0, true)
            }
            notificationManager?.notify(NOTIFICATION_ID, builder.build())
        }
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    private fun cancelPendingIntent(): PendingIntent {
        val intent = Intent(this, MainActivity::class.java).apply {
            action = ACTION_CANCEL_RENDER
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        return PendingIntent.getActivity(
            this,
            1,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val serviceChannel = NotificationChannel(
                CHANNEL_ID,
                "Render Progress",
                NotificationManager.IMPORTANCE_LOW
            )
            notificationManager?.createNotificationChannel(serviceChannel)
        }
    }
}