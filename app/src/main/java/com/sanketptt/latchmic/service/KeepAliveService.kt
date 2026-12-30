package com.sanketptt.latchmic.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.app.KeyguardManager
import android.os.Build
import android.os.PowerManager
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.sanketptt.latchmic.R
import com.sanketptt.latchmic.diagnostics.DiagnosticsLog
import com.sanketptt.latchmic.power.KeepAliveLocks
import com.sanketptt.latchmic.protocol.LatchState
import com.sanketptt.latchmic.ui.DiagnosticsActivity
import com.sanketptt.latchmic.ui.MainActivity
import com.sanketptt.latchmic.web.AuthSnapshot
import com.sanketptt.latchmic.web.PageState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Foreground service (microphone|mediaPlayback) that:
 *  1) keeps the app process, wake lock, and wifi lock alive while the phone is locked,
 *  2) watches ACTION_SCREEN_OFF / activity stop and seamlessly hands off an active Latch
 *     session from the WebView to NativeBackgroundEngine (which holds its own Socket.IO
 *     connection and records WebM/Opus via MediaRecorder),
 *  3) hands back to the WebView when MainActivity resumes after unlock.
 */
class KeepAliveService : Service() {
    private lateinit var locks: KeepAliveLocks
    private lateinit var nativeEngine: NativeBackgroundEngine
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var inForeground = false
    @Volatile private var nativeStatus = NativeBackgroundStatus()
    @Volatile private var resumePageLatchOnUnlock = false
    @Volatile private var handoffInProgress = false
    @Volatile private var handbackGeneration = 0
    /** Last time the page reported latched=true (elapsedRealtime). Used when the lock-screen report races the watcher. */
    @Volatile private var lastPageLatchedAtMs = 0L
    @Volatile private var lastPageLatchMode = ""
    @Volatile private var activityResumed = false
    /** Hard session ownership: "page" or "native". While native, the page must not latch or take the floor. */
    @Volatile private var owner = OWNER_PAGE
    private var handbackJob: kotlinx.coroutines.Job? = null
    private var ownerWatchJob: kotlinx.coroutines.Job? = null
    /** Set when the user explicitly released the latch; cleared when the page reports a new latch. */
    @Volatile private var userReleased = false
    @Volatile private var sawUnlatchedAfterRelease = false

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    handbackJob?.cancel()
                    DiagnosticsLog.log(TAG, "ACTION_SCREEN_OFF received (pageLatched=${state.latched} mode=${state.mode} nativeActive=${nativeEngine.isActive})")
                    maybeTakeoverNative("screen-off")
                }
                Intent.ACTION_SCREEN_ON -> {
                    DiagnosticsLog.log(TAG, "ACTION_SCREEN_ON received (nativeActive=${nativeEngine.isActive} activityResumed=$activityResumed keyguardLocked=${isKeyguardLocked()})")
                    // Screen on is NOT user present (lock screen / AOD / notification shade). Only re-check.
                    scheduleHandbackCheck("screen-on")
                }
                Intent.ACTION_USER_PRESENT -> {
                    DiagnosticsLog.log(TAG, "ACTION_USER_PRESENT received (nativeActive=${nativeEngine.isActive} owner=$owner)")
                    scheduleHandbackCheck("user-present")
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        DiagnosticsLog.init(this)
        locks = KeepAliveLocks(this)
        nativeEngine = NativeBackgroundEngine(this) { st ->
            nativeStatus = st
            refreshNotification()
        }
        createChannel()
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        instance = this
        DiagnosticsLog.log(TAG, "KeepAliveService created (sdk=${Build.VERSION.SDK_INT})")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                DiagnosticsLog.log(TAG, "notification Stop tapped")
                setOwner(OWNER_PAGE, "notification-stop")
                MainActivity.setPageOwnerPage()
                userReleased = true
                lastPageLatchedAtMs = 0L
                resumePageLatchOnUnlock = false
                handbackGeneration += 1
                serviceScope.launch {
                    if (nativeEngine.isActive) {
                        nativeEngine.stop("notification-stop")
                    }
                    MainActivity.stopLatchInPage()
                    refreshNotification()
                }
                if (!inForeground) startInForeground()
                return START_STICKY
            }
            ACTION_SHUTDOWN -> {
                DiagnosticsLog.log(TAG, "shutdown requested")
                resumePageLatchOnUnlock = false
                serviceScope.launch {
                    if (nativeEngine.isActive) nativeEngine.stop("shutdown")
                    ServiceCompat.stopForeground(this@KeepAliveService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    locks.release()
                    running = false
                    stopSelf()
                }
                return START_NOT_STICKY
            }
            ACTION_ACTIVITY_STOPPED -> {
                activityResumed = false
                DiagnosticsLog.log(TAG, "activity stopped (pageLatched=${state.latched} mode=${state.mode} nativeActive=${nativeEngine.isActive} interactive=${isScreenInteractive()})")
                maybeTakeoverNative("activity-stopped")
                if (!inForeground) startInForeground()
                return START_STICKY
            }
            ACTION_ACTIVITY_RESUMED -> {
                activityResumed = true
                DiagnosticsLog.log(TAG, "activity resumed (nativeActive=${nativeEngine.isActive} resumePageLatch=$resumePageLatchOnUnlock interactive=${isScreenInteractive()})")
                startInForeground()
                locks.acquire()
                running = true
                // Real phones can resume the activity while the screen is still off (lock-screen
                // transitions). Handing back then would stop native and re-latch a frozen page.
                scheduleHandbackCheck("activity-resumed")
                return START_STICKY
            }
        }
        startInForeground()
        locks.acquire()
        running = true
        return START_STICKY
    }

    private fun isScreenInteractive(): Boolean {
        return try {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).isInteractive
        } catch (_: Exception) {
            true
        }
    }

    private fun isKeyguardLocked(): Boolean {
        return try {
            (getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked
        } catch (_: Exception) {
            false
        }
    }

    /**
     * User-present state: the activity is resumed, the screen is interactive AND the keyguard is gone.
     * A real phone can resume the activity or turn the screen on while the keyguard is still showing
     * (lock screen, AOD, raise-to-wake, notification shade); that must not hand the latch back.
     */
    private fun isUserPresent(): Boolean = activityResumed && isScreenInteractive() && !isKeyguardLocked()

    private fun setOwner(newOwner: String, why: String) {
        if (owner != newOwner) DiagnosticsLog.log(TAG, "session owner $owner -> $newOwner ($why)")
        owner = newOwner
        if (newOwner == OWNER_NATIVE) {
            MainActivity.setPageOwnerNative()
            startOwnerWatch()
        } else {
            ownerWatchJob?.cancel()
            ownerWatchJob = null
        }
    }

    /** While native owns the session, keep re-asserting owner=native in the page (covers page reloads). */
    private fun startOwnerWatch() {
        if (ownerWatchJob?.isActive == true) return
        ownerWatchJob = serviceScope.launch {
            while (owner == OWNER_NATIVE) {
                delay(2000L)
                // Only re-assert when the page drifted (e.g. reloaded and lost the flag), so a periodic
                // re-assert can never race the unlock handback and re-block the page.
                if (owner == OWNER_NATIVE && state.latched) {
                    DiagnosticsLog.log(TAG, "page reports latched while owner=native; re-asserting owner=native")
                    MainActivity.setPageOwnerNative()
                }
            }
        }
    }

    /** Debounced handback: user-present conditions must hold continuously for HANDBACK_DEBOUNCE_MS. */
    private fun scheduleHandbackCheck(trigger: String) {
        if (owner != OWNER_NATIVE && !nativeEngine.isActive && !resumePageLatchOnUnlock) return
        handbackJob?.cancel()
        handbackJob = serviceScope.launch {
            delay(HANDBACK_DEBOUNCE_MS)
            if (!isUserPresent()) {
                DiagnosticsLog.log(TAG, "handback deferred ($trigger): resumed=$activityResumed interactive=${isScreenInteractive()} keyguardLocked=${isKeyguardLocked()} owner=$owner")
                return@launch
            }
            DiagnosticsLog.log(TAG, "user present ($trigger): resumed, interactive, keyguard unlocked; handing back")
            maybeHandbackToWebView()
        }
    }

    private fun maybeTakeoverNative(trigger: String) {
        if (nativeEngine.isActive || handoffInProgress) return
        val s = state
        val a = auth
        val now = android.os.SystemClock.elapsedRealtime()
        // A user release is final until the page reports a new latch.
        if (userReleased) {
            DiagnosticsLog.log(TAG, "skip native takeover ($trigger): user released the latch")
            return
        }
        val latchedNow = s.latched && s.mode == "latch"
        // The page may already have released for the handoff (or the watcher report may lag);
        // trust a recent latched report.
        val latchedRecently = !s.latched && lastPageLatchMode == "latch" && now - lastPageLatchedAtMs < 3000L
        if (!latchedNow && !latchedRecently) {
            DiagnosticsLog.log(TAG, "skip native takeover ($trigger): latched=${s.latched} mode=${s.mode} lastLatchAgeMs=${if (lastPageLatchedAtMs > 0) now - lastPageLatchedAtMs else -1}")
            return
        }
        if (a.token.isBlank()) {
            DiagnosticsLog.log(TAG, "cannot takeover ($trigger): missing auth token")
            return
        }
        handoffInProgress = true
        resumePageLatchOnUnlock = true
        handbackJob?.cancel()
        setOwner(OWNER_NATIVE, "takeover $trigger")
        DiagnosticsLog.log(TAG, "starting WebView -> Native handoff ($trigger) room=${a.roomName} (${a.roomId}) latchedNow=$latchedNow")
        // Best effort: the page may be frozen. Native takeover does not depend on the page answering.
        MainActivity.handoffToNativeInPage()
        serviceScope.launch {
            try {
                // Give the WebView time to stop its recorder, release the floor and CLOSE ITS MIC.
                // Many phones give silence (or an error) to a second recorder while the WebView mic is open.
                delay(300L)
                val deadline = android.os.SystemClock.elapsedRealtime() + 2500L
                var micState = kotlinx.coroutines.withTimeoutOrNull(700L) { MainActivity.pageMicState() } ?: "unknown"
                while (micState == "live" && android.os.SystemClock.elapsedRealtime() < deadline) {
                    delay(150L)
                    micState = kotlinx.coroutines.withTimeoutOrNull(700L) { MainActivity.pageMicState() } ?: "unknown"
                }
                DiagnosticsLog.log(TAG, "page mic before native start: $micState")
                if (!resumePageLatchOnUnlock || userReleased) {
                    DiagnosticsLog.log(TAG, "handoff aborted before native start (user released)")
                    return@launch
                }
                val cfg = NativeBackgroundConfig(
                    token = a.token,
                    userId = a.userId,
                    roomId = a.roomId,
                    roomName = a.roomName.ifBlank { s.channel },
                    maxPttSeconds = a.maxPttSeconds,
                    maxLatchMinutes = a.maxLatchMinutes
                )
                nativeEngine.start(cfg)
            } finally {
                handoffInProgress = false
            }
        }
    }

    /** The user released the latch / tapped UNLATCH in the page: stop native background latch and never resume it. */
    private fun onUserStopped() {
        DiagnosticsLog.log(TAG, "user stopped from page (nativeActive=${nativeEngine.isActive} resumePageLatch=$resumePageLatchOnUnlock handoff=$handoffInProgress)")
        handbackJob?.cancel()
        setOwner(OWNER_PAGE, "user-stopped-in-page")
        MainActivity.setPageOwnerPage()
        userReleased = true
        sawUnlatchedAfterRelease = false
        lastPageLatchedAtMs = 0L
        resumePageLatchOnUnlock = false
        handbackGeneration += 1
        // Do not wait for the page's next status report: locking the phone right now must not
        // start a new native takeover from the previously reported latched state.
        state = state.copy(latched = false, mode = "", state = "releasing")
        if (nativeEngine.isActive) {
            serviceScope.launch {
                nativeEngine.stop("user-stopped-in-page")
                refreshNotification()
            }
        }
        refreshNotification()
    }

    private fun maybeHandbackToWebView() {
        if (!nativeEngine.isActive && !resumePageLatchOnUnlock) return
        if (!isScreenInteractive()) {
            DiagnosticsLog.log(TAG, "handback deferred: screen is off")
            return
        }
        if (!isUserPresent()) {
            DiagnosticsLog.log(TAG, "handback deferred: keyguard locked or activity not resumed (resumed=$activityResumed keyguardLocked=${isKeyguardLocked()})")
            return
        }
        val shouldResume = resumePageLatchOnUnlock
        resumePageLatchOnUnlock = false
        val gen = ++handbackGeneration
        DiagnosticsLog.log(TAG, "starting Native -> WebView handback (shouldResume=$shouldResume)")
        serviceScope.launch {
            if (nativeEngine.isActive) {
                nativeEngine.stop("unlock-handback")
            }
            setOwner(OWNER_PAGE, "unlock-handback")
            if (shouldResume) {
                delay(300L)
                if (gen != handbackGeneration) {
                    DiagnosticsLog.log(TAG, "handback cancelled: user stopped the latch")
                } else {
                    MainActivity.resumeLatchInPage()
                }
            }
            refreshNotification()
        }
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
            DiagnosticsLog.log(TAG, "startForeground OK: type=$type micGranted=$micGranted sdk=${Build.VERSION.SDK_INT}")
        } catch (e: Exception) {
            DiagnosticsLog.log(TAG, "startForeground FAILED: ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun refreshNotification() {
        if (!inForeground) return
        try {
            (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).notify(NOTIF_ID, buildNotification())
        } catch (_: Exception) {
        }
    }

    private fun formatElapsed(startedAtMs: Long): String {
        if (startedAtMs <= 0L) return "00:00"
        val sec = ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
        val m = sec / 60
        val s = sec % 60
        return String.format(java.util.Locale.US, "%02d:%02d", m, s)
    }

    private fun buildNotification(): Notification {
        val s = state
        val ns = nativeStatus
        val ch = s.channel.ifBlank { auth.roomName.ifBlank { "channel" } }
        val text = when {
            ns.active -> {
                val mmss = formatElapsed(ns.startedAtMs)
                val suffix = when {
                    !ns.connected -> " · Reconnecting…"
                    ns.state == LatchState.BUSY -> " · Busy"
                    else -> ""
                }
                "Latched (background) · $mmss · clips ${ns.clipsSaved}$suffix"
            }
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
        val logs = PendingIntent.getActivity(
            this, 2, Intent(this, DiagnosticsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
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
        if (ns.active || s.latched) b.addAction(0, "Stop", stop)
        b.addAction(0, "Logs", logs)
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
        try { unregisterReceiver(screenReceiver) } catch (_: Exception) {}
        serviceScope.cancel()
        locks.release()
        running = false
        if (instance === this) instance = null
        DiagnosticsLog.log(TAG, "KeepAliveService destroyed")
        super.onDestroy()
    }

    companion object {
        private const val TAG = "KeepAliveService"
        private const val CHANNEL_ID = "latch_keepalive"
        private const val NOTIF_ID = 2001
        const val ACTION_STOP = "com.sanketptt.latchmic.STOP_LATCH"
        const val ACTION_SHUTDOWN = "com.sanketptt.latchmic.SHUTDOWN"
        const val ACTION_ACTIVITY_STOPPED = "com.sanketptt.latchmic.ACTIVITY_STOPPED"
        const val ACTION_ACTIVITY_RESUMED = "com.sanketptt.latchmic.ACTIVITY_RESUMED"
        const val OWNER_PAGE = "page"
        const val OWNER_NATIVE = "native"
        const val HANDBACK_DEBOUNCE_MS = 1500L

        @Volatile private var state = PageState()
        @Volatile private var auth = AuthSnapshot()
        @Volatile private var instance: KeepAliveService? = null
        @Volatile var running = false
            private set

        /** Start from the foreground (activity visible) so microphone while-in-use access is kept when locked. */
        fun start(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, KeepAliveService::class.java))
            } catch (e: Exception) {
                DiagnosticsLog.log(TAG, "startForegroundService failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        fun notifyActivityStopped(ctx: Context) {
            if (!running) return
            try {
                ctx.startService(Intent(ctx, KeepAliveService::class.java).setAction(ACTION_ACTIVITY_STOPPED))
            } catch (e: Exception) {
                DiagnosticsLog.log(TAG, "notifyActivityStopped failed: ${e.message}")
            }
        }

        fun notifyActivityResumed(ctx: Context) {
            try {
                ContextCompat.startForegroundService(ctx, Intent(ctx, KeepAliveService::class.java).setAction(ACTION_ACTIVITY_RESUMED))
            } catch (e: Exception) {
                DiagnosticsLog.log(TAG, "notifyActivityResumed failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        fun updateState(s: PageState) {
            val svc = instance
            if (s.latched) {
                svc?.lastPageLatchedAtMs = android.os.SystemClock.elapsedRealtime()
                svc?.lastPageLatchMode = s.mode
                // A new latch reported after a user release clears the release (unless it is a stale
                // report that raced the release itself).
                if (svc != null && svc.userReleased && svc.sawUnlatchedAfterRelease) {
                    svc.userReleased = false
                    DiagnosticsLog.log(TAG, "page latched again; user release cleared")
                }
            } else if (svc != null && svc.userReleased) {
                svc.sawUnlatchedAfterRelease = true
            }
            val changed = s.latched != state.latched || s.joined != state.joined || s.mode != state.mode || s.channel != state.channel
            state = s
            if (changed) instance?.refreshNotification()
        }

        fun userStoppedFromPage() {
            instance?.onUserStopped()
        }

        fun updateAuth(a: AuthSnapshot) {
            auth = a
        }

        fun shutdown(ctx: Context) {
            try { ctx.startService(Intent(ctx, KeepAliveService::class.java).setAction(ACTION_SHUTDOWN)) } catch (_: Exception) {}
        }
    }
}
