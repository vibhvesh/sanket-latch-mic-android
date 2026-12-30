package com.sanketptt.latchmic.audio

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import com.sanketptt.latchmic.diagnostics.DiagnosticsLog
import com.sanketptt.latchmic.protocol.AudioCaptureController
import com.sanketptt.latchmic.protocol.RecordedAudio
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Captures background segments via Android MediaRecorder in WebM/Opus (API 29+),
 * with fallbacks to OGG/Opus (API 29+) and MP4/AAC (API 26-28 or OEM fallback),
 * matching the MIME types accepted and transcribed by the Sanket PTT relay.
 */
class MediaRecorderCapture(context: Context) : AudioCaptureController {
    private val appContext = context.applicationContext
    private var plainMic: Boolean = true
    private var recorder: MediaRecorder? = null
    private var currentFile: File? = null
    private var currentMime: String = "audio/webm"
    /** Index into the source preference list to start from (advanced when a source delivers silence). */
    @Volatile private var sourceOffset = 0
    @Volatile private var currentSourceName = ""
    private var levelThread: Thread? = null
    @Volatile private var levelRun = false
    private val switchLock = Any()

    private data class FormatSpec(
        val outputFormat: Int,
        val encoder: Int,
        val sampleRate: Int,
        val bitRate: Int,
        val mimeType: String,
        val ext: String,
        val label: String
    )

    private fun candidateFormats(): List<FormatSpec> {
        val list = mutableListOf<FormatSpec>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            list.add(
                FormatSpec(
                    outputFormat = MediaRecorder.OutputFormat.WEBM,
                    encoder = MediaRecorder.AudioEncoder.OPUS,
                    sampleRate = 48_000,
                    bitRate = 32_000,
                    mimeType = "audio/webm",
                    ext = "webm",
                    label = "WEBM/OPUS"
                )
            )
            list.add(
                FormatSpec(
                    outputFormat = MediaRecorder.OutputFormat.OGG,
                    encoder = MediaRecorder.AudioEncoder.OPUS,
                    sampleRate = 48_000,
                    bitRate = 32_000,
                    mimeType = "audio/ogg",
                    ext = "ogg",
                    label = "OGG/OPUS"
                )
            )
        }
        list.add(
            FormatSpec(
                outputFormat = MediaRecorder.OutputFormat.MPEG_4,
                encoder = MediaRecorder.AudioEncoder.AAC,
                sampleRate = 44_100,
                bitRate = 64_000,
                mimeType = "audio/mp4",
                ext = "m4a",
                label = "MP4/AAC"
            )
        )
        return list
    }

    private fun candidateSources(): List<Pair<Int, String>> {
        return if (plainMic) {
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
    }

    override suspend fun openMic(plainMic: Boolean, voiceGate: Boolean) {
        this.plainMic = plainMic
        DiagnosticsLog.log(TAG, "openMic plainMic=$plainMic sdk=${Build.VERSION.SDK_INT}")
    }

    override fun startSegment() {
        releaseRecorder()
        startWithFallbackOrder()
        startLevelMonitor()
    }

    /** Starts MediaRecorder trying sources in preference order, beginning at [sourceOffset]. */
    private fun startWithFallbackOrder() {
        val formats = candidateFormats()
        val all = candidateSources()
        val off = sourceOffset.coerceIn(0, all.size - 1)
        val sources = all.drop(off) + all.take(off)
        var lastError: Exception? = null

        for (fmt in formats) {
            for ((src, srcName) in sources) {
                val outFile = File(appContext.cacheDir, "latch_seg_${System.currentTimeMillis()}.${fmt.ext}")
                val mr = createMediaRecorder()
                try {
                    mr.setAudioSource(src)
                    mr.setOutputFormat(fmt.outputFormat)
                    mr.setAudioEncoder(fmt.encoder)
                    mr.setAudioChannels(1)
                    mr.setAudioSamplingRate(fmt.sampleRate)
                    mr.setAudioEncodingBitRate(fmt.bitRate)
                    mr.setOutputFile(outFile.absolutePath)
                    mr.prepare()
                    mr.start()
                    recorder = mr
                    currentFile = outFile
                    currentMime = fmt.mimeType
                    currentSourceName = srcName
                    DiagnosticsLog.log(TAG, "MediaRecorder started: ${fmt.label} (${fmt.mimeType}) source=$srcName")
                    return
                } catch (e: Exception) {
                    lastError = e
                    DiagnosticsLog.log(TAG, "MediaRecorder try failed [${fmt.label}/$srcName]: ${e.javaClass.simpleName}: ${e.message}")
                    try { mr.reset() } catch (_: Exception) {}
                    try { mr.release() } catch (_: Exception) {}
                    try { outFile.delete() } catch (_: Exception) {}
                }
            }
        }
        throw IllegalStateException("All MediaRecorder configurations failed", lastError)
    }

    /**
     * Logs the mic level every ~2 s and, if the current source delivers (near) digital silence for 2 s,
     * switches to the next audio source. Some phones hand a background recorder silence from one source
     * (e.g. UNPROCESSED) while another source (MIC / VOICE_RECOGNITION) works.
     */
    private fun startLevelMonitor() {
        stopLevelMonitor()
        levelRun = true
        val t = Thread({
            var silentMs = 0L
            var sinceLog = 0L
            var peakWindow = 0
            var switches = 0
            try { recorder?.maxAmplitude } catch (_: Exception) {}
            while (levelRun) {
                try { Thread.sleep(250) } catch (_: InterruptedException) { break }
                if (!levelRun) break
                val mr = recorder ?: continue
                val amp = try { mr.maxAmplitude } catch (_: Exception) { continue }
                if (amp > peakWindow) peakWindow = amp
                silentMs = if (amp <= SILENCE_AMPLITUDE) silentMs + 250 else 0
                sinceLog += 250
                if (sinceLog >= 2000) {
                    val db = if (peakWindow > 0) 20.0 * Math.log10(peakWindow / 32767.0) else -120.0
                    DiagnosticsLog.log(TAG, String.format(java.util.Locale.US, "mic level: peak=%d (%.1f dBFS) source=%s%s", peakWindow, db, currentSourceName, if (peakWindow <= SILENCE_AMPLITUDE) " SILENT" else ""))
                    logSilencedState()
                    sinceLog = 0
                    peakWindow = 0
                }
                if (silentMs >= 2000 && switches < 2) {
                    switches++
                    silentMs = 0
                    switchSource()
                }
            }
        }, "latch-mic-level")
        t.isDaemon = true
        levelThread = t
        t.start()
    }

    private fun stopLevelMonitor() {
        levelRun = false
        levelThread?.interrupt()
        levelThread = null
    }

    private fun switchSource() {
        synchronized(switchLock) {
            if (!levelRun || recorder == null) return
            val n = candidateSources().size
            val next = (sourceOffset + 1) % n
            DiagnosticsLog.log(TAG, "mic silent for 2 s on source=$currentSourceName; switching to next source (offset $next)")
            sourceOffset = next
            val old = recorder
            recorder = null
            if (old != null) {
                try { old.stop() } catch (_: Exception) {}
                try { old.reset() } catch (_: Exception) {}
                try { old.release() } catch (_: Exception) {}
            }
            currentFile?.let { try { it.delete() } catch (_: Exception) {} }
            currentFile = null
            try {
                startWithFallbackOrder()
            } catch (e: Exception) {
                DiagnosticsLog.log(TAG, "source switch failed: ${e.javaClass.simpleName}: ${e.message}")
            }
        }
    }

    /** Logs whether Android reports our recording as silenced (concurrent capture / background policy). */
    private fun logSilencedState() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        try {
            val am = appContext.getSystemService(Context.AUDIO_SERVICE) as android.media.AudioManager
            val cfgs = am.activeRecordingConfigurations
            val desc = cfgs.joinToString("; ") { c ->
                val silenced = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) c.isClientSilenced else false
                "src=${c.clientAudioSource} silenced=$silenced"
            }
            if (cfgs.any { it.isClientSilenced }) DiagnosticsLog.log(TAG, "active recordings: $desc")
        } catch (_: Exception) {
        }
    }

    override suspend fun stopSegment(): RecordedAudio? = withContext(Dispatchers.IO) {
        stopLevelMonitor()
        val mr: MediaRecorder?
        val file: File?
        val mime: String
        synchronized(switchLock) {
            mr = recorder
            file = currentFile
            mime = currentMime
            recorder = null
            currentFile = null
        }

        if (mr != null) {
            try {
                mr.stop()
            } catch (e: Exception) {
                DiagnosticsLog.log(TAG, "MediaRecorder.stop warning: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                try { mr.reset() } catch (_: Exception) {}
                try { mr.release() } catch (_: Exception) {}
            }
        }

        if (file == null || !file.exists()) {
            DiagnosticsLog.log(TAG, "stopSegment: no file produced")
            return@withContext null
        }

        val bytes = try {
            file.readBytes()
        } catch (e: Exception) {
            DiagnosticsLog.log(TAG, "stopSegment read failed: ${e.message}")
            ByteArray(0)
        } finally {
            try { file.delete() } catch (_: Exception) {}
        }

        DiagnosticsLog.log(TAG, "stopSegment: ${bytes.size} bytes ($mime)")
        if (bytes.isEmpty()) null else RecordedAudio(bytes, mime)
    }

    override fun closeMic() {
        stopLevelMonitor()
        releaseRecorder()
    }

    private fun releaseRecorder() {
        synchronized(switchLock) { releaseRecorderLocked() }
    }

    private fun releaseRecorderLocked() {
        val mr = recorder
        recorder = null
        if (mr != null) {
            try { mr.stop() } catch (_: Exception) {}
            try { mr.reset() } catch (_: Exception) {}
            try { mr.release() } catch (_: Exception) {}
        }
        val f = currentFile
        currentFile = null
        if (f != null) {
            try { f.delete() } catch (_: Exception) {}
        }
    }

    @Suppress("DEPRECATION")
    private fun createMediaRecorder(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            MediaRecorder(appContext)
        } else {
            MediaRecorder()
        }
    }

    companion object {
        private const val TAG = "MediaRecorderCapture"
        /** maxAmplitude at or below this is treated as digital silence (~ -84 dBFS). */
        private const val SILENCE_AMPLITUDE = 2
    }
}
