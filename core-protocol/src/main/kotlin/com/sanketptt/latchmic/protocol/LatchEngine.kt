package com.sanketptt.latchmic.protocol

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import kotlin.random.Random

/**
 * Platform audio capture abstraction so LatchEngine can be unit-tested on JVM
 * and backed by Android MediaRecorder in :app.
 */
interface AudioCaptureController {
    suspend fun openMic(plainMic: Boolean, voiceGate: Boolean)
    fun startSegment()
    suspend fun stopSegment(): RecordedAudio?
    fun closeMic()
}

/**
 * Transmit state machine faithfully ported from web latch.js.
 * Handles PTT (hold) and Latch (toggle) modes, 57s auto-resegmentation,
 * configurable auto-release timeout, busy retry backoff, and clip save + transcription.
 */
class LatchEngine(
    private val scope: CoroutineScope,
    private val api: RelayApiClient,
    private val socket: RelaySocketClient,
    private val audio: AudioCaptureController,
    private val token: String,
    @Volatile var room: Room,
    @Volatile var selfUserId: String,
    private val logger: (String) -> Unit = {}
) : RelaySocketListener {

    @Volatile var latchPlainMic: Boolean = true
    @Volatile var voiceGate: Boolean = false
    @Volatile var maxLatchMinutes: Int = RelayConfig.DEFAULT_MAX_MINUTES

    private val _snapshot = MutableStateFlow(LatchSnapshot())
    val snapshot: StateFlow<LatchSnapshot> = _snapshot.asStateFlow()

    private data class ActiveSegment(
        val transmissionId: String,
        val floorToken: String,
        val startedAtMs: Long,
        var segmentTimerJob: Job? = null
    )

    private val stateMutex = Mutex()
    private val endSegmentMutex = Mutex()

    @Volatile private var latched: Boolean = false
    @Volatile private var mode: TransmitMode? = null
    @Volatile private var state: LatchState = LatchState.IDLE
    @Volatile private var message: String = "Ready. Hold PTT to talk, or tap Latch Mic."
    @Volatile private var latchedAtMs: Long = 0L
    @Volatile private var activeSegment: ActiveSegment? = null
    @Volatile private var clipsSaved: Int = 0
    @Volatile private var clipsFailed: Int = 0
    @Volatile private var segmentsCount: Int = 0
    @Volatile private var requesting: Boolean = false

    private var retryJob: Job? = null
    private var autoReleaseJob: Job? = null
    private val pendingSaves = java.util.Collections.synchronizedList(mutableListOf<Job>())

    init {
        socket.addListener(this)
    }

    /** Suspends until clip uploads started by this engine have finished (used after a non-waiting stop). */
    suspend fun awaitPendingSaves() {
        val jobs = synchronized(pendingSaves) { pendingSaves.toList() }
        jobs.forEach { runCatching { it.join() } }
    }

    fun destroy() {
        socket.removeListener(this)
        retryJob?.cancel()
        autoReleaseJob?.cancel()
        activeSegment?.segmentTimerJob?.cancel()
    }

    private fun emitSnapshot() {
        _snapshot.value = LatchSnapshot(
            latched = latched,
            mode = mode,
            state = state,
            message = message,
            latchedAtMs = latchedAtMs,
            segmentStartedAtMs = activeSegment?.startedAtMs ?: 0L,
            clipsSaved = clipsSaved,
            clipsFailed = clipsFailed,
            segments = segmentsCount
        )
    }

    private fun setState(newState: LatchState, newMessage: String? = null) {
        state = newState
        if (newMessage != null) message = newMessage
        emitSnapshot()
    }

    suspend fun start(transmitMode: TransmitMode) {
        stateMutex.withLock {
            if (latched) return
            latched = true
            mode = transmitMode
            latchedAtMs = System.currentTimeMillis()
            setState(LatchState.REQUESTING, "Opening microphone…")
        }

        try {
            val plain = (transmitMode == TransmitMode.LATCH && latchPlainMic)
            val gate = (transmitMode == TransmitMode.LATCH && voiceGate)
            audio.openMic(plainMic = plain, voiceGate = gate)
        } catch (e: Exception) {
            logger("mic error: ${e.message}")
            latched = false
            mode = null
            setState(LatchState.IDLE, "Could not open microphone: ${e.message ?: "error"}")
            return
        }

        if (!latched) {
            audio.closeMic()
            return
        }

        if (transmitMode == TransmitMode.LATCH && maxLatchMinutes > 0) {
            startAutoReleaseTimer(maxLatchMinutes)
        }

        requestFloor()
    }

    private fun startAutoReleaseTimer(minutes: Int) {
        autoReleaseJob?.cancel()
        autoReleaseJob = scope.launch {
            delay(minutes * 60_000L)
            if (latched && mode == TransmitMode.LATCH) {
                logger("auto-releasing latch after $minutes min")
                stop("auto")
            }
        }
    }

    suspend fun stop(reason: String = "unlatched", waitForSaves: Boolean = true) {
        if (!latched && activeSegment == null) return
        val prevMode = mode
        latched = false
        retryJob?.cancel()
        retryJob = null
        autoReleaseJob?.cancel()
        autoReleaseJob = null
        setState(LatchState.RELEASING, "Stopping…")

        endSegment(reason)
        audio.closeMic()

        if (waitForSaves) {
            val jobs = synchronized(pendingSaves) { pendingSaves.toList() }
            jobs.forEach { runCatching { it.join() } }
        }

        mode = null
        val msg = when {
            reason == "auto" -> "Latch auto-released after the time limit."
            prevMode == TransmitMode.PTT -> "Ready. Hold PTT to talk, or tap Latch Mic."
            else -> "Stopped."
        }
        setState(LatchState.IDLE, msg)
    }

    fun onReconnected() {
        if (latched && activeSegment == null) {
            scope.launch { requestFloor() }
        }
    }

    override fun onPttRevoked(payload: JSONObject) {
        if (state != LatchState.LISTENING) return
        scope.launch {
            endSegment("revoked")
            if (latched) requestFloor()
        }
    }

    override fun onSpeakerChanged(speaker: Speaker?) {
        if (state != LatchState.LISTENING) return
        if (speaker != null && speaker.userId != selfUserId) {
            logger("floor taken by ${speaker.username}")
            scope.launch {
                endSegment("lost")
                if (latched) scheduleRetry("Channel busy (${speaker.username})")
            }
        } else if (speaker == null) {
            scope.launch {
                endSegment("ended")
                if (latched) requestFloor()
            }
        }
    }

    override fun onDisconnected(reason: String) {
        if (activeSegment != null) {
            scope.launch { endSegment("disconnect") }
        }
    }

    private fun scheduleRetry(msg: String) {
        if (!latched) return
        retryJob?.cancel()
        setState(LatchState.BUSY, msg)
        val waitMs = Random.nextLong(RelayConfig.BUSY_RETRY_MIN_MS, RelayConfig.BUSY_RETRY_MAX_MS + 1)
        retryJob = scope.launch {
            delay(waitMs)
            requestFloor()
        }
    }

    suspend fun requestFloor() {
        if (!latched || activeSegment != null || requesting) return
        requesting = true
        try {
            requestFloorInternal()
        } finally {
            requesting = false
        }
    }

    private suspend fun requestFloorInternal() {
        if (!latched || activeSegment != null) return
        if (!socket.isConnected) {
            scheduleRetry("Reconnecting…")
            return
        }
        setState(LatchState.REQUESTING, "Requesting the channel…")

        val result = try {
            socket.requestPtt(room.roomId)
        } catch (e: Exception) {
            logger("ptt:request error: ${e.message}")
            scheduleRetry("Could not reach server, retrying…")
            return
        }

        if (!latched) {
            if (result.ok && result.token.isNotBlank()) {
                socket.releasePtt(room.roomId, result.token)
            }
            return
        }

        if (!result.ok) {
            val reason = result.reason.ifBlank { "unknown" }
            logger("ptt denied: $reason ${result.message}")
            val msg = if (reason == "busy") {
                "Channel busy"
            } else {
                result.message.ifBlank { "Not granted ($reason), retrying…" }
            }
            scheduleRetry(msg)
            return
        }

        try {
            audio.startSegment()
        } catch (e: Exception) {
            logger("audio.startSegment failed: ${e.javaClass.simpleName}: ${e.message}")
            if (result.token.isNotBlank()) {
                socket.releasePtt(room.roomId, result.token)
            }
            scheduleRetry("Mic busy, retrying…")
            return
        }

        val maxS = room.maxPttSeconds.takeIf { it > 0 } ?: RelayConfig.DEFAULT_MAX_PTT_SECONDS
        val segMs = maxOf(5, maxS - RelayConfig.SEGMENT_MARGIN_SECONDS) * 1000L
        val seg = ActiveSegment(
            transmissionId = result.transmissionId,
            floorToken = result.token,
            startedAtMs = System.currentTimeMillis()
        )
        activeSegment = seg
        segmentsCount += 1
        setState(LatchState.LISTENING, if (mode == TransmitMode.PTT) "Transmitting" else "Listening")
        logger("floor granted (${mode?.name?.lowercase()}), tx=${seg.transmissionId}, peers=${result.peers.size}, segMax=${maxS}s")

        seg.segmentTimerJob = scope.launch {
            delay(segMs)
            if (activeSegment === seg) {
                // Launch in parent scope so endSegment cancelling seg.segmentTimerJob cannot cancel itself
                scope.launch {
                    endSegment("segment-limit")
                    if (latched) requestFloor()
                }
            }
        }
    }

    private suspend fun endSegment(reason: String) {
        endSegmentMutex.withLock {
            val seg = activeSegment ?: return
            activeSegment = null
            seg.segmentTimerJob?.cancel()

            val recorded = runCatching { audio.stopSegment() }.getOrNull()
            if (reason != "revoked" && reason != "lost" && reason != "ended") {
                socket.releasePtt(room.roomId, seg.floorToken)
            }
            logger("segment end: $reason")

            val durationMs = maxOf(100L, System.currentTimeMillis() - seg.startedAtMs)
            if (seg.transmissionId.isNotBlank() && recorded != null && recorded.bytes.isNotEmpty()) {
                val saveJob = scope.launch {
                    saveSegment(seg.transmissionId, recorded, durationMs)
                }
                pendingSaves.add(saveJob)
                saveJob.invokeOnCompletion { pendingSaves.remove(saveJob) }
            } else {
                logger("nothing recorded for ${seg.transmissionId}")
            }
        }
    }

    private suspend fun saveSegment(transmissionId: String, recorded: RecordedAudio, durationMs: Long) {
        try {
            val audioBase64 = WavEncoder.toBase64(recorded.bytes)
            val spoken = api.transcribeClip(token, audioBase64, recorded.mimeType)
            api.saveClip(
                token = token,
                roomId = room.roomId,
                transmissionId = transmissionId,
                audioBase64 = audioBase64,
                mimeType = recorded.mimeType,
                transcript = spoken.transcript,
                transcriptLang = spoken.transcriptLang,
                durationMs = durationMs
            )
            clipsSaved += 1
            val preview = if (spoken.transcript.isNotBlank()) "“${spoken.transcript.take(80)}”" else "(no transcript)"
            logger("clip saved tx=$transmissionId mime=${recorded.mimeType} bytes=${recorded.bytes.size} $preview")
        } catch (e: Exception) {
            clipsFailed += 1
            logger("clip save failed: ${e.message}")
        }
        emitSnapshot()
    }
}
