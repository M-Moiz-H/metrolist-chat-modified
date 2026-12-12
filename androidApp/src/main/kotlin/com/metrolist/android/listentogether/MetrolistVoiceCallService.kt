package com.metrolist.android.listentogether

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.pm.PackageManager
import android.util.Log
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.metrolist.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Keeps the app process in a microphone foreground-service state during an active voice call. */
class MetrolistVoiceCallService : Service() {
    override fun onCreate() {
        super.onCreate()
        val manager = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "Listen Together calls", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Ongoing voice call status"
                    setShowBadge(false)
                },
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (intent?.action != ACTION_START) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.RECORD_AUDIO,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w("MetrolistVoiceCall", "Microphone permission unavailable")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        val notification = buildNotification()
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0,
            )
        } catch (error: RuntimeException) {
            Log.w(
                "MetrolistVoiceCall",
                "Foreground service startup failed: " +
                    error.javaClass.simpleName,
            )
            stopSelf(startId)
            return START_NOT_STICKY
        }
        _foregroundReady.value = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        _foregroundReady.value = false
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val launchIntent = packageManager.getLaunchIntentForPackage(packageName)
        val contentIntent = launchIntent?.let {
            PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("Listen Together voice call is active")
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(contentIntent)
            .build()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private val _foregroundReady = MutableStateFlow(false)
        val foregroundReady = _foregroundReady.asStateFlow()

        private const val CHANNEL_ID = "metrolist_listen_together_calls"
        private const val NOTIFICATION_ID = 7412
        private const val ACTION_START = "com.metrolist.android.listentogether.CALL_START"
        private const val ACTION_STOP = "com.metrolist.android.listentogether.CALL_STOP"

        fun start(context: Context) {
            val intent = Intent(context, MetrolistVoiceCallService::class.java).setAction(ACTION_START)
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            _foregroundReady.value = false
            context.stopService(Intent(context, MetrolistVoiceCallService::class.java))
        }
    }
}
