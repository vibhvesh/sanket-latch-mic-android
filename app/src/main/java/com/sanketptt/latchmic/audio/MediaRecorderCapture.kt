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
        val formats = candidateFormats()
        val sources = candidateSources()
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

    override suspend fun stopSegment(): RecordedAudio? = withContext(Dispatchers.IO) {
        val mr = recorder
        val file = currentFile
        val mime = currentMime
        recorder = null
        currentFile = null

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
        releaseRecorder()
    }

    private fun releaseRecorder() {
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
    }
}
