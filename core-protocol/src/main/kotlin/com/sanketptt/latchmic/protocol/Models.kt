package com.sanketptt.latchmic.protocol

data class User(
    val userId: String,
    val username: String,
    val email: String = ""
)

data class LoginResult(
    val token: String,
    val user: User
)

data class Room(
    val roomId: String,
    val roomName: String,
    val maxPttSeconds: Int = RelayConfig.DEFAULT_MAX_PTT_SECONDS
)

data class Speaker(
    val userId: String,
    val username: String
)

data class Peer(
    val userId: String,
    val username: String = ""
)

data class RoomJoinAck(
    val ok: Boolean,
    val message: String = "",
    val reason: String = "",
    val selfUserId: String? = null,
    val maxPttSeconds: Int? = null,
    val speaker: Speaker? = null
)

data class PttRequestAck(
    val ok: Boolean,
    val token: String = "",
    val transmissionId: String = "",
    val peers: List<Peer> = emptyList(),
    val reason: String = "",
    val message: String = ""
)

data class Clip(
    val clipId: String,
    val transmissionId: String = "",
    val username: String = "Unknown",
    val startedAt: String = "",
    val transcript: String = "",
    val translation: String = "",
    val transcriptionStatus: String = "",
    val transcriptHidden: Boolean = false,
    val durationMs: Long = 0L
)

data class TranscriptionResult(
    val transcript: String,
    val transcriptLang: String?
)

data class RecordedAudio(
    val bytes: ByteArray,
    val mimeType: String
)

enum class TransmitMode {
    LATCH,
    PTT
}

enum class LatchState {
    IDLE,
    REQUESTING,
    BUSY,
    LISTENING,
    RELEASING
}

data class LatchSnapshot(
    val latched: Boolean = false,
    val mode: TransmitMode? = null,
    val state: LatchState = LatchState.IDLE,
    val message: String = "Ready. Hold PTT to talk, or tap Latch Mic.",
    val latchedAtMs: Long = 0L,
    val segmentStartedAtMs: Long = 0L,
    val clipsSaved: Int = 0,
    val clipsFailed: Int = 0,
    val segments: Int = 0
)
