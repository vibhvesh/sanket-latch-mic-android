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

        val api = RelayApiClient()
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
        withTimeout(10_000) { connected.await() }

        val joinAck = socket.joinRoom(room.roomId)
        assertTrue("room:join failed: ${joinAck.message}", joinAck.ok)
        val effectiveRoom = room.copy(maxPttSeconds = joinAck.maxPttSeconds ?: room.maxPttSeconds)
        val selfId = joinAck.selfUserId ?: login.user.userId
        log("Joined room via socket. selfId=$selfId, maxPtt=${effectiveRoom.maxPttSeconds}s")

        // Use real speech WAV if TEST_WAV_PATH is set, else synthesize a 1.5s 440Hz tone
        val wavBytes: ByteArray = run {
            val wavPath = System.getenv("TEST_WAV_PATH").orEmpty()
            val f = if (wavPath.isNotBlank()) File(wavPath) else null
            if (f != null && f.exists() && f.length() > 100) {
                log("Using speech WAV file: ${f.name} (${f.length()} bytes)")
                f.readBytes()
            } else {
                log("Synthesizing 1.5s 440Hz WAV tone")
                val sampleRate = 16000
                val samples = (sampleRate * 1.5).toInt()
                val buf = ByteBuffer.allocate(samples * 2).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 0 until samples) {
                    val v = (sin(2.0 * PI * 440.0 * i / sampleRate) * 12000.0).toInt().toShort()
                    buf.putShort(v)
                }
                WavEncoder.encodePcm16Mono(buf.array(), sampleRate)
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
                log("fakeAudio.stopSegment() -> ${wavBytes.size} bytes")
                return RecordedAudio(wavBytes, WavEncoder.MIME_WAV)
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
        // Wait until listening (floor granted)
        withTimeout(10_000) {
            while (engine.snapshot.value.state != LatchState.LISTENING) {
                delay(100)
            }
        }
        log("Floor granted! Holding for 1.5s…")
        delay(1500)
        engine.stop("test-done")

        val snap = engine.snapshot.value
        log("Final snapshot: clipsSaved=${snap.clipsSaved}, clipsFailed=${snap.clipsFailed}, segments=${snap.segments}")
        assertEquals("Expected 1 saved clip", 1, snap.clipsSaved)
        assertEquals("Expected 0 failed clips", 0, snap.clipsFailed)

        // Verify clip appears in GET /api/rooms/{id}/clips
        delay(1500)
        val clips = api.listClips(login.token, room.roomId)
        assertTrue("Expected at least 1 clip in room", clips.isNotEmpty())
        val latest = clips.maxByOrNull { it.startedAt }!!
        log("Latest clip in room: id=${latest.clipId}, user=${latest.username}, status=${latest.transcriptionStatus}, transcript='${latest.transcript}'")

        engine.destroy()
        socket.disconnect()
    }
}
