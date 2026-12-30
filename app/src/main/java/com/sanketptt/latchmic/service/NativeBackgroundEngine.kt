package com.sanketptt.latchmic.service

import android.content.Context
import com.sanketptt.latchmic.audio.MediaRecorderCapture
import com.sanketptt.latchmic.diagnostics.DiagnosticsLog
import com.sanketptt.latchmic.protocol.LatchEngine
import com.sanketptt.latchmic.protocol.LatchState
import com.sanketptt.latchmic.protocol.RelayApiClient
import com.sanketptt.latchmic.protocol.RelayConfig
import com.sanketptt.latchmic.protocol.RelaySocketClient
import com.sanketptt.latchmic.protocol.RelaySocketListener
import com.sanketptt.latchmic.protocol.Room
import com.sanketptt.latchmic.protocol.TransmitMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

data class NativeBackgroundConfig(
    val token: String,
    val userId: String,
    val roomId: String,
    val roomName: String,
    val maxPttSeconds: Int,
    val maxLatchMinutes: Int
)

data class NativeBackgroundStatus(
    val active: Boolean = false,
    val connected: Boolean = false,
    val state: LatchState = LatchState.IDLE,
    val startedAtMs: Long = 0L,
    val clipsSaved: Int = 0,
    val clipsFailed: Int = 0,
    val message: String = ""
)

/**
 * Native background latch engine that takes over when the screen locks or MainActivity stops.
 * Holds its own Socket.IO connection, requests/renews the floor, records WebM/Opus via MediaRecorder,
 * and uploads + transcribes clips via the same REST endpoints as the web page.
 */
class NativeBackgroundEngine(
    context: Context,
    private val onStatusChanged: (NativeBackgroundStatus) -> Unit
) {
    private val appContext = context.applicationContext
    private var scope: CoroutineScope? = null
    private var socket: RelaySocketClient? = null
    private var engine: LatchEngine? = null
    private var audio: MediaRecorderCapture? = null
    private var snapshotJob: Job? = null
    private var tickJob: Job? = null

    @Volatile private var active = false
    @Volatile private var connected = false
    @Volatile private var startedAtMs = 0L
    @Volatile private var currentStatus = NativeBackgroundStatus()
    @Volatile private var sawLatched = false

    val isActive: Boolean get() = active

    fun start(config: NativeBackgroundConfig) {
        if (active) {
            DiagnosticsLog.log(TAG, "already active, ignoring duplicate start")
            return
        }
        active = true
        sawLatched = false
        connected = false
        startedAtMs = System.currentTimeMillis()
        updateStatus(NativeBackgroundStatus(active = true, connected = false, state = LatchState.REQUESTING, startedAtMs = startedAtMs, message = "Connecting…"))

        val s = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = s

        val api = RelayApiClient(logger = { DiagnosticsLog.log("RelayApi", it) })
        val sock = RelaySocketClient(logger = { DiagnosticsLog.log("RelaySocket", it) })
        val cap = MediaRecorderCapture(appContext)
        socket = sock
        audio = cap

        val initialRoom = Room(
            roomId = config.roomId.ifBlank { "RM-HLQW" },
            roomName = config.roomName.ifBlank { RelayConfig.DEFAULT_CHANNEL },
            maxPttSeconds = config.maxPttSeconds.takeIf { it > 0 } ?: RelayConfig.DEFAULT_MAX_PTT_SECONDS
        )

        val latch = LatchEngine(
            scope = s,
            api = api,
            socket = sock,
            audio = cap,
            token = config.token,
            room = initialRoom,
            selfUserId = config.userId,
            logger = { DiagnosticsLog.log("LatchEngine", it) }
        )
        latch.latchPlainMic = true
        latch.maxLatchMinutes = config.maxLatchMinutes.takeIf { it >= 0 } ?: RelayConfig.DEFAULT_MAX_MINUTES
        engine = latch

        var startedLatch = false

        sock.addListener(object : RelaySocketListener {
            override fun onConnected() {
                connected = true
                DiagnosticsLog.log(TAG, "socket connected; joining room ${initialRoom.roomId}")
                s.launch {
                    try {
                        val ack = sock.joinRoom(initialRoom.roomId)
                        DiagnosticsLog.log(TAG, "room:join ok=${ack.ok} maxPtt=${ack.maxPttSeconds} msg=${ack.message}")
                        if (ack.ok) {
                            val ackMax = ack.maxPttSeconds
                            if (ackMax != null && ackMax > 0) {
                                latch.room = latch.room.copy(maxPttSeconds = ackMax)
                            }
                            if (!ack.selfUserId.isNullOrBlank()) {
                                latch.selfUserId = ack.selfUserId!!
                            }
                            if (!startedLatch) {
                                startedLatch = true
                                latch.start(TransmitMode.LATCH)
                            } else {
                                latch.onReconnected()
                            }
                        } else {
                            DiagnosticsLog.log(TAG, "room:join rejected: ${ack.reason} ${ack.message}")
                        }
                    } catch (e: Exception) {
                        DiagnosticsLog.log(TAG, "room:join error: ${e.message}")
                    }
                    emitCurrent()
                }
            }

            override fun onDisconnected(reason: String) {
                connected = false
                DiagnosticsLog.log(TAG, "socket disconnected: $reason (auto-reconnect enabled)")
                emitCurrent()
            }

            override fun onConnectError(message: String) {
                connected = false
                DiagnosticsLog.log(TAG, "socket connect_error: $message")
                emitCurrent()
            }
        })

        snapshotJob = s.launch {
            latch.snapshot.collectLatest { snap ->
                emitCurrent(snap.state, snap.clipsSaved, snap.clipsFailed, snap.message)
                if (snap.latched) sawLatched = true
                // If auto-release timer stopped the latch while in background, clean up.
                // Only after the latch has actually been latched once: the initial IDLE snapshot
                // replayed while start() is still opening the mic must not tear the engine down.
                if (startedLatch && sawLatched && !snap.latched && snap.state == LatchState.IDLE) {
                    DiagnosticsLog.log(TAG, "latch stopped itself (${snap.message}); tearing down native engine")
                    stopInternal("engine-idle")
                }
            }
        }

        // 1-second ticker so the notification elapsed mm:ss stays live
        tickJob = s.launch {
            while (active) {
                delay(1000L)
                if (active) onStatusChanged(currentStatus)
            }
        }

        DiagnosticsLog.log(TAG, "starting native engine for room=${initialRoom.roomName} (${initialRoom.roomId}) maxPtt=${initialRoom.maxPttSeconds}s")
        sock.connect(config.token)
    }

    suspend fun stop(reason: String = "unlock") {
        stopInternal(reason)
    }

    private suspend fun stopInternal(reason: String) {
        if (!active) return
        active = false
        DiagnosticsLog.log(TAG, "stopping native engine: $reason")
        tickJob?.cancel()
        tickJob = null
        snapshotJob?.cancel()
        snapshotJob = null

        val latch = engine
        engine = null
        if (latch != null) {
            // Do not block the handback on clip upload/transcription (can take many seconds): the segment
            // is ended and the floor released first; uploads finish in the background before teardown.
            withTimeoutOrNull(8_000L) {
                runCatching { latch.stop(reason, waitForSaves = false) }
            }
        }

        val sock = socket
        socket = null
        sock?.disconnect()

        val cap = audio
        audio = null
        cap?.closeMic()

        val finishingScope = scope
        scope = null
        if (finishingScope != null) {
            finishingScope.launch {
                withTimeoutOrNull(30_000L) { runCatching { latch?.awaitPendingSaves() } }
                latch?.destroy()
                finishingScope.cancel()
            }
        } else {
            latch?.destroy()
        }
        connected = false
        updateStatus(NativeBackgroundStatus(active = false))
    }

    private fun emitCurrent(
        state: LatchState = engine?.snapshot?.value?.state ?: currentStatus.state,
        clipsSaved: Int = engine?.snapshot?.value?.clipsSaved ?: currentStatus.clipsSaved,
        clipsFailed: Int = engine?.snapshot?.value?.clipsFailed ?: currentStatus.clipsFailed,
        message: String = engine?.snapshot?.value?.message ?: currentStatus.message
    ) {
        updateStatus(
            NativeBackgroundStatus(
                active = active,
                connected = connected,
                state = state,
                startedAtMs = startedAtMs,
                clipsSaved = clipsSaved,
                clipsFailed = clipsFailed,
                message = message
            )
        )
    }

    private fun updateStatus(st: NativeBackgroundStatus) {
        currentStatus = st
        onStatusChanged(st)
    }

    companion object {
        private const val TAG = "NativeBgEngine"
    }
}
