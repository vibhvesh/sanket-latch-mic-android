package com.sanketptt.latchmic.audio

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.AutomaticGainControl
import android.media.audiofx.NoiseSuppressor
import com.sanketptt.latchmic.protocol.AudioCaptureController
import com.sanketptt.latchmic.protocol.RecordedAudio
import com.sanketptt.latchmic.protocol.RelayConfig
import com.sanketptt.latchmic.protocol.WavEncoder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt

/**
 * Native Android AudioRecord capture engine designed to keep recording reliably
 * inside a microphone Foreground Service while the phone screen is LOCKED.
 *
 * In plainMic mode (Latch), uses UNPROCESSED -> VOICE_RECOGNITION -> MIC and
 * explicitly disables AEC / NS / AGC so audio playing from the phone's own
 * speaker (e.g. YouTube Premium) is captured cleanly.
 */
class AudioCaptureEngine(
    private val onLevel: (Float) -> Unit,
    private val logger: (String) -> Unit
) : AudioCaptureController {

    private var audioRecord: AudioRecord? = null
    private var readerThread: Thread? = null
    private val running = AtomicBoolean(false)
    private val recordingSegment = AtomicBoolean(false)

    private val segmentLock = Any()
    private var segmentPcm = ByteArrayOutputStream()

    @Volatile private var voiceGateEnabled: Boolean = false
    @Volatile private var lastLoudAtMs: Long = 0L

    private var aec: AcousticEchoCanceler? = null
    private var ns: NoiseSuppressor? = null
    private var agc: AutomaticGainControl? = null

    @SuppressLint("MissingPermission")
    override suspend fun openMic(plainMic: Boolean, voiceGate: Boolean) = withContext(Dispatchers.IO) {
        closeMic()
        voiceGateEnabled = voiceGate
        lastLoudAtMs = System.currentTimeMillis()

        val sampleRate = RelayConfig.SAMPLE_RATE_HZ
        val channelConfig = AudioFormat.CHANNEL_IN_MONO
        val encoding = AudioFormat.ENCODING_PCM_16BIT
        val minBuf = AudioRecord.getMinBufferSize(sampleRate, channelConfig, encoding)
        if (minBuf <= 0) {
            throw IllegalStateException("AudioRecord.getMinBufferSize failed: $minBuf")
        }
        val bufferBytes = maxOf(minBuf * 2, sampleRate * 2 / 5) // >= 200ms buffer

        val sources = if (plainMic) {
            listOf(
                MediaRecorder.AudioSource.UNPROCESSED to "UNPROCESSED",
                MediaRecorder.AudioSource.VOICE_RECOGNITION to "VOICE_RECOGNITION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
        } else {
            listOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION to "VOICE_COMMUNICATION",
                MediaRecorder.AudioSource.MIC to "MIC"
            )
        }

        var chosen: AudioRecord? = null
        var chosenName = ""
        for ((src, name) in sources) {
            try {
                val rec = AudioRecord(src, sampleRate, channelConfig, encoding, bufferBytes)
                if (rec.state == AudioRecord.STATE_INITIALIZED) {
                    chosen = rec
                    chosenName = name
                    break
                } else {
                    rec.release()
                }
            } catch (_: Exception) {
            }
        }

        val rec = chosen ?: throw IllegalStateException("Could not initialize AudioRecord")
        audioRecord = rec

        if (plainMic) {
            disableAudioEffects(rec.audioSessionId)
        }

        rec.startRecording()
        if (rec.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            closeMic()
            throw IllegalStateException("AudioRecord failed to start recording")
        }

        logger("mic open: source=$chosenName, plainMic=$plainMic, gate=$voiceGate, rate=${sampleRate}Hz")
        running.set(true)

        val thread = Thread({ readLoop(rec, bufferBytes) }, "LatchAudioReader")
        thread.priority = Thread.MAX_PRIORITY
        readerThread = thread
        thread.start()
    }

    private fun disableAudioEffects(sessionId: Int) {
        try {
            if (AcousticEchoCanceler.isAvailable()) {
                aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = false }
            }
        } catch (_: Exception) {}
        try {
            if (NoiseSuppressor.isAvailable()) {
                ns = NoiseSuppressor.create(sessionId)?.apply { enabled = false }
            }
        } catch (_: Exception) {}
        try {
            if (AutomaticGainControl.isAvailable()) {
                agc = AutomaticGainControl.create(sessionId)?.apply { enabled = false }
            }
        } catch (_: Exception) {}
    }

    private fun releaseAudioEffects() {
        runCatching { aec?.release() }; aec = null
        runCatching { ns?.release() }; ns = null
        runCatching { agc?.release() }; agc = null
    }

    private fun readLoop(rec: AudioRecord, bufferBytes: Int) {
        val buf = ByteArray(minOf(bufferBytes, 3200)) // ~100ms chunks at 16kHz 16-bit mono
        val silenceBuf = ByteArray(buf.size)
        while (running.get()) {
            val read = try {
                rec.read(buf, 0, buf.size)
            } catch (_: Exception) {
                break
            }
            if (read <= 0) continue

            val level = computeRmsLevel(buf, read)
            onLevel(level)

            if (recordingSegment.get()) {
                val now = System.currentTimeMillis()
                if (level >= GATE_OPEN_THRESHOLD) lastLoudAtMs = now
                val gateOpen = !voiceGateEnabled || (now - lastLoudAtMs < GATE_HANGOVER_MS)

                synchronized(segmentLock) {
                    if (segmentPcm.size() < MAX_SEGMENT_PCM_BYTES) {
                        if (gateOpen) {
                            segmentPcm.write(buf, 0, read)
                        } else {
                            segmentPcm.write(silenceBuf, 0, read)
                        }
                    }
                }
            }
        }
        onLevel(0f)
    }

    private fun computeRmsLevel(pcm: ByteArray, length: Int): Float {
        val samples = length / 2
        if (samples <= 0) return 0f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble() / 32768.0
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / samples)
        // Boost gently so normal speech fills 20%..90% of the VU bar
        return (rms * 3.5).toFloat().coerceIn(0f, 1f)
    }

    override fun startSegment() {
        synchronized(segmentLock) {
            segmentPcm = ByteArrayOutputStream(64 * 1024)
        }
        recordingSegment.set(true)
    }

    override suspend fun stopSegment(): RecordedAudio? = withContext(Dispatchers.IO) {
        recordingSegment.set(false)
        val pcmBytes = synchronized(segmentLock) {
            val out = segmentPcm.toByteArray()
            segmentPcm = ByteArrayOutputStream()
            out
        }
        if (pcmBytes.isEmpty()) return@withContext null
        val wav = WavEncoder.encodePcm16Mono(pcmBytes, RelayConfig.SAMPLE_RATE_HZ)
        RecordedAudio(wav, WavEncoder.MIME_WAV)
    }

    override fun closeMic() {
        running.set(false)
        recordingSegment.set(false)
        val rec = audioRecord
        audioRecord = null
        if (rec != null) {
            runCatching { rec.stop() }
            runCatching { rec.release() }
        }
        readerThread?.let { t ->
            runCatching { t.join(500) }
        }
        readerThread = null
        releaseAudioEffects()
        onLevel(0f)
    }

    companion object {
        private const val GATE_OPEN_THRESHOLD = 0.06f
        private const val GATE_HANGOVER_MS = 700L
        // 65 seconds at 16kHz 16-bit mono = ~2.08 MB safety cap
        private const val MAX_SEGMENT_PCM_BYTES = 65 * RelayConfig.SAMPLE_RATE_HZ * 2
    }
}
