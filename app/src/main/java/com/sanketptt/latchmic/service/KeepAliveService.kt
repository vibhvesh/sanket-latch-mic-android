package com.sanketptt.latchmic.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.sanketptt.latchmic.R
import com.sanketptt.latchmic.power.KeepAliveLocks
import com.sanketptt.latchmic.ui.MainActivity
import com.sanketptt.latchmic.web.PageState

/**
 * Foreground service (microphone|mediaPlayback) that keeps the app process, the WebView
 * page, its microphone capture and channel playback alive while the phone is locked.
 * It does not capture audio itself: the web page inside the WebView does everything.
 */
class KeepAliveService : Service() {
    private lateinit var locks: KeepAliveLocks
    private var inForeground = false

    override fun onCreate() {
        super.onCreate()
        locks = KeepAliveLocks(this)
        createChannel()
        instance = this
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                Log.i(TAG, "notification Stop tapped")
                MainActivity.stopLatchInPage()
                if (!inForeground) startInForeground()
                return START_STICKY
            }
            ACTION_SHUTDOWN -> {
                Log.i(TAG, "shutdown")
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                locks.release()
                running = false
                stopSelf()
                return START_NOT_STICKY
            }
        }
        startInForeground()
        locks.acquire()
        running = true
        return START_STICKY
    }

    private fun startInForeground() {
        val micGranted = ContextCompat.checkSelfPermission(this, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var t = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
            if (micGranted) t = t or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            t
        } else 0
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, buildNotification(), type)
            inForeground = true
            Log.i(TAG, "foreground started, type=$type micGranted=$micGranted")
        } catch (e: Exception) {
            Log.e(TAG, "startForeground failed", e)
        }
    }

    fun refreshNotification() {
        if (!inForeground) return
        try { (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification()) } catch (e: Exception) {}
    }

    private fun buildNotification(): Notification {
        val s = state
        val ch = s.channel.ifBlank { "channel" }
        val text = when {
            s.latched && s.mode == "latch" -> "Latch Mic on: listening on $ch"
            s.latched -> "Transmitting on $ch"
            s.joined -> "On $ch: keeps running when the phone is locked"
            else -> "Keeps running when the phone is locked"
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, 1, Intent(this, KeepAliveService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val b = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_mic)
            .setContentTitle("Sanket Latch Mic")
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
        if (s.latched) b.addAction(0, "Stop", stop)
        return b.build()
    }

    private fun createChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "Latch Mic running", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while Sanket Latch Mic keeps listening in the background"
                setShowBadge(false)
            })
        }
    }

    override fun onDestroy() {
        locks.release()
        running = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    companion object {
        private const val TAG = "KeepAliveService"
        private const val CHANNEL_ID = "latch_keepalive"
        private const val NOTIF_ID = 2001
        const val ACTION_STOP = "com.sanketptt.latchmic.STOP_LATCH"
        const val ACTION_SHUTDOWN = "com.sanketptt.latchmic.SHUTDOWN"

        @Volatile private var state = PageState()
        @Volatile private var instance: KeepAliveService? = null
        @Volatile var running = false
            private set

        /** Start from the foreground (activity visible) so microphone while-in-use access is kept when locked. */
        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, KeepAliveService::class.java))
            } catch (e: Exception) { Log.e(TAG, "start failed", e) }
        }

        /** Re-promote after mic permission is granted so the microphone type is included. */
        fun restartIfRunning(ctx: Context) {
            if (running) start(ctx)
        }

        fun updateState(s: PageState) {
            val changed = s.latched != state.latched || s.joined != state.joined || s.mode != state.mode || s.channel != state.channel
            state = s
            if (changed) instance?.refreshNotification()
        }

        fun shutdown(ctx: Context) {
            try { ctx.startService(Intent(ctx, KeepAliveService::class.java).setAction(ACTION_SHUTDOWN)) } catch (e: Exception) {}
        }
    }
}
