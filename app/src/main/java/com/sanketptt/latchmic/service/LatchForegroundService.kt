package com.sanketptt.latchmic.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.sanketptt.latchmic.R
import com.sanketptt.latchmic.audio.AudioCaptureEngine
import com.sanketptt.latchmic.protocol.Clip
import com.sanketptt.latchmic.protocol.LatchEngine
import com.sanketptt.latchmic.protocol.LatchSnapshot
import com.sanketptt.latchmic.protocol.LatchState
import com.sanketptt.latchmic.protocol.RelayApiClient
import com.sanketptt.latchmic.protocol.RelayConfig
import com.sanketptt.latchmic.protocol.RelaySocketClient
import com.sanketptt.latchmic.protocol.RelaySocketListener
import com.sanketptt.latchmic.protocol.Room
import com.sanketptt.latchmic.protocol.Speaker
import com.sanketptt.latchmic.protocol.TransmitMode
import com.sanketptt.latchmic.protocol.User
import com.sanketptt.latchmic.storage.AuthStore
import com.sanketptt.latchmic.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class ServiceUiState(
    val loggedIn: Boolean = false,
    val user: User? = null,
    val rooms: List<Room> = emptyList(),
    val currentRoom: Room? = null,
    val connected: Boolean = false,
    val joined: Boolean = false,
    val connectionLabel: String = "Disconnected",
    val speaker: Speaker? = null,
    val latch: LatchSnapshot = LatchSnapshot(),
    val vuLevel: Float = 0f,
    val clips: List<Clip> = emptyList(),
    val transcriptError: String? = null,
    val logs: List<String> = emptyList()
)

/**
 * Foreground service (foregroundServiceType="microphone") that owns the relay
 * REST/Socket.IO connection, AudioRecord capture, LatchEngine, wake lock, and
 * persistent notification so mic capture continues uninterrupted when the
 * phone screen is LOCKED.
 */
class LatchForegroundService : Service(), RelaySocketListener {

    inner class LocalBinder : Binder() {
        fun getService(): LatchForegroundService = this@LatchForegroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private lateinit var store: AuthStore
    private val api = RelayApiClient()
    private lateinit var socket: RelaySocketClient
    private lateinit var audio: AudioCaptureEngine
    private lateinit var transcripts: TranscriptPoller
    private var latchEngine: LatchEngine? = null

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var notifTickerJob: Job? = null
    private var isForeground: Boolean = false

    private val logLines = ArrayDeque<String>(250)
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.US)

    private val _uiState = MutableStateFlow(ServiceUiState())
    val uiState: StateFlow<ServiceUiState> = _uiState.asStateFlow()

    override fun onCreate() {
        super.onCreate()
        store = AuthStore(this)
        createNotificationChannel()

        socket = RelaySocketClient(logger = ::appendLog)
        socket.addListener(this)

        audio = AudioCaptureEngine(
            onLevel = { lvl -> _uiState.update { it.copy(vuLevel = lvl) } },
            logger = ::appendLog
        )

        transcripts = TranscriptPoller(serviceScope, api, ::appendLog)
        serviceScope.launch {
            transcripts.clips.collect { clips ->
                _uiState.update { it.copy(clips = clips) }
            }
        }
        serviceScope.launch {
            transcripts.error.collect { err ->
                _uiState.update { it.copy(transcriptError = err) }
            }
        }

        // Restore session if already logged in
        if (store.token.isNotBlank()) {
            _uiState.update { it.copy(loggedIn = true, user = store.user) }
            serviceScope.launch { connectSavedSession() }
        }
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP_LATCH -> {
                appendLog("notification Stop action tapped")
                serviceScope.launch {
                    latchEngine?.stop("unlatched")
                    releaseLocksAndForeground()
                }
            }
            ACTION_START_FOREGROUND -> {
                ensureForeground()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceScope.launch {
            runCatching { latchEngine?.stop("service-destroy") }
        }
        latchEngine?.destroy()
        transcripts.stop()
        socket.removeListener(this)
        socket.disconnect()
        audio.closeMic()
        releaseWakeLocks()
        notifTickerJob?.cancel()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun appendLog(msg: String) {
        val line = "${timeFmt.format(Date())} $msg"
        synchronized(logLines) {
            if (logLines.size >= 200) logLines.removeFirst()
            logLines.addLast(line)
            _uiState.update { it.copy(logs = logLines.toList()) }
        }
    }

    // ---- Session & Channel API called from MainActivity ----

    suspend fun login(email: String, password: String): Result<Unit> {
        return try {
            val res = api.login(email.trim(), password)
            store.token = res.token
            store.user = res.user
            appendLog("logged in as ${res.user.username}")
            _uiState.update { it.copy(loggedIn = true, user = res.user) }
            connectSavedSession()
            Result.success(Unit)
        } catch (e: Exception) {
            appendLog("login failed: ${e.message}")
            Result.failure(e)
        }
    }

    fun logout() {
        serviceScope.launch {
            runCatching { latchEngine?.stop("logout") }
            latchEngine?.destroy()
            latchEngine = null
            transcripts.stop()
            socket.disconnect()
            store.clearSession()
            releaseLocksAndForeground()
            _uiState.value = ServiceUiState(logs = synchronized(logLines) { logLines.toList() })
            appendLog("logged out")
        }
    }

    fun selectChannel(roomNameOrId: String) {
        store.selectedChannel = roomNameOrId
        serviceScope.launch {
            runCatching { latchEngine?.stop("switch-channel") }
            connectToChannel(roomNameOrId)
        }
    }

    fun updateSettings(maxMinutes: Int, plainMic: Boolean, voiceGate: Boolean) {
        store.maxLatchMinutes = maxMinutes
        store.plainMicInLatch = plainMic
        store.voiceGateEnabled = voiceGate
        latchEngine?.let {
            it.maxLatchMinutes = maxMinutes
            it.latchPlainMic = plainMic
            it.voiceGate = voiceGate
        }
    }

    fun startTransmit(mode: TransmitMode) {
        val engine = latchEngine
        if (engine == null) {
            appendLog("cannot transmit: channel not joined yet")
            return
        }
        ensureForeground()
        acquireWakeLocks()
        startNotifTicker()
        serviceScope.launch {
            engine.start(mode)
        }
    }

    fun stopTransmit() {
        serviceScope.launch {
            latchEngine?.stop("unlatched")
            releaseLocksAndForeground()
        }
    }

    fun toggleLatch() {
        val snap = _uiState.value.latch
        if (snap.latched && snap.mode == TransmitMode.LATCH) {
            stopTransmit()
        } else if (!snap.latched) {
            startTransmit(TransmitMode.LATCH)
        }
    }

    // ---- Internal connection & room join ----

    private suspend fun connectSavedSession() {
        val token = store.token
        if (token.isBlank()) return
        try {
            val user = runCatching { api.me(token) }.getOrNull() ?: store.user
            if (user != null) {
                store.user = user
                _uiState.update { it.copy(loggedIn = true, user = user) }
            }
            val rooms = runCatching { api.listRooms(token) }.getOrDefault(emptyList())
            _uiState.update { it.copy(rooms = rooms) }
            connectToChannel(store.selectedChannel)
        } catch (e: Exception) {
            appendLog("session restore error: ${e.message}")
        }
    }

    private suspend fun connectToChannel(wanted: String) {
        val token = store.token
        if (token.isBlank()) return

        _uiState.update { it.copy(joined = false, connectionLabel = "Connecting…") }
        latchEngine?.destroy()
        latchEngine = null
        transcripts.stop()
        socket.disconnect()

        val targetName = wanted.ifBlank { RelayConfig.DEFAULT_CHANNEL }
        val rooms = runCatching { api.listRooms(token) }.getOrDefault(_uiState.value.rooms)
        val found = rooms.firstOrNull { it.roomName.equals(targetName, ignoreCase = true) }
            ?: rooms.firstOrNull { it.roomId.equals(targetName, ignoreCase = true) }
            ?: api.resolveChannel(token, targetName)
            ?: rooms.firstOrNull { it.roomName.equals(RelayConfig.DEFAULT_CHANNEL, ignoreCase = true) }
            ?: rooms.firstOrNull()

        if (found == null) {
            appendLog("channel not found: $targetName")
            _uiState.update { it.copy(connectionLabel = "Channel not found") }
            return
        }

        val detail = api.roomDetail(token, found.roomId) ?: found
        val mergedRooms = if (rooms.any { it.roomId == detail.roomId }) rooms else rooms + detail
        _uiState.update { it.copy(rooms = mergedRooms, currentRoom = detail) }

        try {
            api.joinRoom(token, detail.roomId)
        } catch (e: Exception) {
            appendLog("REST join note: ${e.message}")
        }

        appendLog("connecting socket for ${detail.roomName} (${detail.roomId})")
        socket.connect(token)
    }

    // ---- RelaySocketListener ----

    override fun onConnected() {
        val room = _uiState.value.currentRoom ?: return
        val token = store.token
        _uiState.update { it.copy(connected = true, connectionLabel = "Joining…") }

        serviceScope.launch {
            try {
                val ack = socket.joinRoom(room.roomId)
                if (!ack.ok) {
                    val msg = ack.message.ifBlank { ack.reason.ifBlank { "join refused" } }
                    appendLog("room:join failed: $msg")
                    _uiState.update { it.copy(joined = false, connectionLabel = "Join failed") }
                    return@launch
                }

                val updatedRoom = room.copy(maxPttSeconds = ack.maxPttSeconds ?: room.maxPttSeconds)
                val currentUser = _uiState.value.user
                val selfId = ack.selfUserId ?: currentUser?.userId.orEmpty()
                if (currentUser != null && selfId.isNotBlank() && currentUser.userId != selfId) {
                    val u = currentUser.copy(userId = selfId)
                    store.user = u
                    _uiState.update { it.copy(user = u) }
                }

                appendLog("room joined: ${updatedRoom.roomName} (${updatedRoom.roomId}), maxPtt=${updatedRoom.maxPttSeconds}s")
                _uiState.update {
                    it.copy(
                        currentRoom = updatedRoom,
                        joined = true,
                        connectionLabel = "Joined",
                        speaker = ack.speaker
                    )
                }

                transcripts.start(token, updatedRoom.roomId)

                val existing = latchEngine
                if (existing == null || existing.room.roomId != updatedRoom.roomId) {
                    existing?.destroy()
                    val engine = LatchEngine(
                        scope = serviceScope,
                        api = api,
                        socket = socket,
                        audio = audio,
                        token = token,
                        room = updatedRoom,
                        selfUserId = selfId,
                        logger = ::appendLog
                    ).apply {
                        latchPlainMic = store.plainMicInLatch
                        voiceGate = store.voiceGateEnabled
                        maxLatchMinutes = store.maxLatchMinutes
                    }
                    latchEngine = engine

                    serviceScope.launch {
                        engine.snapshot.collect { snap ->
                            _uiState.update { it.copy(latch = snap) }
                            if (isForeground) updateNotification(snap)
                            if (!snap.latched && snap.state == LatchState.IDLE) {
                                releaseLocksAndForeground()
                            }
                        }
                    }
                } else {
                    existing.room = updatedRoom
                    existing.selfUserId = selfId
                    existing.onReconnected()
                }
            } catch (e: Exception) {
                appendLog("room:join error: ${e.message}")
                _uiState.update { it.copy(joined = false, connectionLabel = "Join error") }
            }
        }
    }

    override fun onDisconnected(reason: String) {
        _uiState.update { it.copy(connected = false, joined = false, connectionLabel = "Reconnecting…") }
    }

    override fun onConnectError(message: String) {
        _uiState.update { it.copy(connected = false, joined = false, connectionLabel = "Offline") }
    }

    override fun onSpeakerChanged(speaker: Speaker?) {
        _uiState.update { it.copy(speaker = speaker) }
    }

    override fun onClipSaved() {
        transcripts.refreshNow()
    }

    override fun onClipDeleted(clipId: String) {
        transcripts.removeClip(clipId)
    }

    // ---- Foreground notification & WakeLocks ----

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "Latch Mic Active",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Keeps the microphone active while the phone screen is locked"
                setShowBadge(false)
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm?.createNotificationChannel(ch)
        }
    }

    private fun ensureForeground() {
        val notif = buildNotification(_uiState.value.latch)
        val fgType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        } else {
            0
        }
        ServiceCompat.startForeground(this, NOTIF_ID, notif, fgType)
        isForeground = true
    }

    private fun updateNotification(snap: LatchSnapshot) {
        if (!isForeground) return
        val nm = getSystemService(NotificationManager::class.java)
        nm?.notify(NOTIF_ID, buildNotification(snap))
    }

    private fun buildNotification(snap: LatchSnapshot): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, LatchForegroundService::class.java).apply {
            action = ACTION_STOP_LATCH
        }
        val stopPending = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val roomName = _uiState.value.currentRoom?.roomName ?: RelayConfig.DEFAULT_CHANNEL
        val elapsed = if (snap.latched && snap.latchedAtMs > 0L) {
            val secs = maxOf(0L, (System.currentTimeMillis() - snap.latchedAtMs) / 1000L)
            String.format(Locale.US, "%02d:%02d", secs / 60, secs % 60)
        } else {
            "00:00"
        }

        val title = when (snap.state) {
            LatchState.LISTENING -> "Latch Mic ON · $roomName"
            LatchState.BUSY -> "Channel busy · $roomName"
            LatchState.REQUESTING -> "Connecting mic · $roomName"
            else -> "Sanket Latch Mic · $roomName"
        }
        val text = "${snap.message} · $elapsed · ${snap.clipsSaved} clips saved"

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notif_mic)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(openPending)
            .addAction(0, "Stop Latch", stopPending)
            .build()
    }

    private fun startNotifTicker() {
        notifTickerJob?.cancel()
        notifTickerJob = serviceScope.launch {
            while (isActive && isForeground) {
                updateNotification(_uiState.value.latch)
                delay(1000L)
            }
        }
    }

    private fun acquireWakeLocks() {
        try {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SanketLatchMic::MicWakeLock")
                wakeLock?.setReferenceCounted(false)
            }
            if (wakeLock?.isHeld != true) {
                wakeLock?.acquire(4 * 60 * 60 * 1000L) // 4h max safety cap
            }
        } catch (e: Exception) {
            appendLog("wakeLock acquire failed: ${e.message}")
        }

        try {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "SanketLatchMic::WifiLock")
                wifiLock?.setReferenceCounted(false)
            }
            if (wifiLock?.isHeld != true) {
                wifiLock?.acquire()
            }
        } catch (_: Exception) {
        }
    }

    private fun releaseWakeLocks() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
    }

    private fun releaseLocksAndForeground() {
        notifTickerJob?.cancel()
        notifTickerJob = null
        releaseWakeLocks()
        if (isForeground) {
            isForeground = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
    }

    companion object {
        const val CHANNEL_ID = "latch_mic_channel"
        const val NOTIF_ID = 1042
        const val ACTION_START_FOREGROUND = "com.sanketptt.latchmic.ACTION_START_FOREGROUND"
        const val ACTION_STOP_LATCH = "com.sanketptt.latchmic.ACTION_STOP_LATCH"
    }
}
