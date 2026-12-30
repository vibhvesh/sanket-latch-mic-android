package com.sanketptt.latchmic.protocol

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.sin

/**
 * Live integration test against https://relay.canberravision.com.
 * Only runs when TEST_RELAY_EMAIL and TEST_RELAY_PASSWORD env vars are provided.
 * Credentials are NEVER stored in the repository.
 */
class LiveRelayIntegrationTest {

    @Test
    fun loginJoinTakeFloorSendAudioAndVerifySavedClip() = runBlocking {
        val email = System.getenv("TEST_RELAY_EMAIL").orEmpty()
        val password = System.getenv("TEST_RELAY_PASSWORD").orEmpty()
        assumeTrue("Skipping live relay test (no TEST_RELAY_EMAIL/PASSWORD)", email.isNotBlank() && password.isNotBlank())

        val logs = mutableListOf<String>()
        val log: (String) -> Unit = { msg ->
            logs.add(msg)
            println("[LIVE-TEST] $msg")
        }

        val api = RelayApiClient(logger = log)
        val login = api.login(email, password)
        log("Logged in as ${login.user.username} (${login.user.userId})")
        assertTrue(login.token.isNotBlank())

        val room = api.findRoom(login.token, RelayConfig.DEFAULT_CHANNEL)
            ?: api.resolveChannel(login.token, RelayConfig.DEFAULT_CHANNEL)
        assertNotNull("Expected VIRTUAL room to exist", room)
        log("Found room: ${room!!.roomName} (${room.roomId}), maxPtt=${room.maxPttSeconds}s")

        api.joinRoom(login.token, room.roomId)

        val socket = RelaySocketClient(logger = log)
        val connected = CompletableDeferred<Unit>()
        socket.addListener(object : RelaySocketListener {
            override fun onConnected() {
                if (!connected.isCompleted) connected.complete(Unit)
            }
        })
        socket.connect(login.token)
        withTimeout(15_000) { connected.await() }

        val joinAck = socket.joinRoom(room.roomId)
        assertTrue("room:join failed: ${joinAck.message}", joinAck.ok)
        val effectiveRoom = room.copy(maxPttSeconds = joinAck.maxPttSeconds ?: room.maxPttSeconds)
        val selfId = joinAck.selfUserId ?: login.user.userId
        log("Joined room via socket. selfId=$selfId, maxPtt=${effectiveRoom.maxPttSeconds}s")

        // Prefer real WebM/Opus speech file (TEST_WEBM_PATH), else TEST_WAV_PATH, else synthesized WAV tone
        val (audioBytes, mimeType, expectTranscript) = run {
            val webmPath = System.getenv("TEST_WEBM_PATH").orEmpty()
            val webmFile = if (webmPath.isNotBlank()) File(webmPath) else null
            val wavPath = System.getenv("TEST_WAV_PATH").orEmpty()
            val wavFile = if (wavPath.isNotBlank()) File(wavPath) else null
            when {
                webmFile != null && webmFile.exists() && webmFile.length() > 100 -> {
                    log("Using speech WebM/Opus file: ${webmFile.name} (${webmFile.length()} bytes)")
                    Triple(webmFile.readBytes(), "audio/webm", true)
                }
                wavFile != null && wavFile.exists() && wavFile.length() > 100 -> {
                    log("Using speech WAV file: ${wavFile.name} (${wavFile.length()} bytes)")
                    Triple(wavFile.readBytes(), WavEncoder.MIME_WAV, false)
                }
                else -> {
                    log("Synthesizing 1.5s 440Hz WAV tone")
                    val sampleRate = 16000
                    val samples = (sampleRate * 1.5).toInt()
                    val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (i in 0 until samples) {
                        val v = (sin(2.0 * PI * 440.0 * i / sampleRate) * 12000.0).toInt().toShort()
                        buf.putShort(v)
                    }
                    Triple(WavEncoder.encodePcm16Mono(buf.array(), sampleRate), WavEncoder.MIME_WAV, false)
                }
            }
        }

        val fakeAudio = object : AudioCaptureController {
            override suspend fun openMic(plainMic: Boolean, voiceGate: Boolean) {
                log("fakeAudio.openMic(plainMic=$plainMic, voiceGate=$voiceGate)")
            }
            override fun startSegment() {
                log("fakeAudio.startSegment()")
            }
            override suspend fun stopSegment(): RecordedAudio {
                log("fakeAudio.stopSegment() -> ${audioBytes.size} bytes ($mimeType)")
                return RecordedAudio(audioBytes, mimeType)
            }
            override fun closeMic() {
                log("fakeAudio.closeMic()")
            }
        }

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val engine = LatchEngine(
            scope = scope,
            api = api,
            socket = socket,
            audio = fakeAudio,
            token = login.token,
            room = effectiveRoom,
            selfUserId = selfId,
            logger = log
        )

        engine.start(TransmitMode.LATCH)
        // Wait up to 3 minutes for the floor in case VIRTUAL is currently busy
        withTimeout(180_000) {
            while (engine.snapshot.value.state != LatchState.LISTENING) {
                delay(200)
            }
        }
        log("Floor granted! Holding for 2.0s…")
        delay(2000)
        engine.stop("test-done")

        val snap = engine.snapshot.value
        log("Final snapshot: clipsSaved=${snap.clipsSaved}, clipsFailed=${snap.clipsFailed}, segments=${snap.segments}")
        assertEquals("Expected 1 saved clip", 1, snap.clipsSaved)
        assertEquals("Expected 0 failed clips", 0, snap.clipsFailed)

        // Verify clip appears in GET /api/rooms/{id}/clips
        delay(2000)
        val clips = api.listClips(login.token, room.roomId)
        assertTrue("Expected at least 1 clip in room", clips.isNotEmpty())
        val latest = clips.firstOrNull { it.username.equals(login.user.username, ignoreCase = true) }
            ?: clips.maxByOrNull { it.startedAt }!!
        log("Latest clip in room: id=${latest.clipId}, user=${latest.username}, status=${latest.transcriptionStatus}, transcript='${latest.transcript}'")

        if (expectTranscript) {
            assertEquals("Expected completed transcription for WebM/Opus speech", "completed", latest.transcriptionStatus)
            assertTrue("Expected non-empty transcript", latest.transcript.isNotBlank())
        }

        engine.destroy()
        socket.disconnect()
    }
}
