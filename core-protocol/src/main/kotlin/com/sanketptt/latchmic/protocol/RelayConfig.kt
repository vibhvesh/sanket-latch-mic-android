package com.sanketptt.latchmic.protocol

object RelayConfig {
    const val RELAY_URL = "https://relay.canberravision.com"
    const val DEFAULT_CHANNEL = "VIRTUAL"
    const val DEFAULT_ROOM_ID = "RM-HLQW"
    const val DEFAULT_MAX_MINUTES = 10
    const val DEFAULT_MAX_PTT_SECONDS = 60
    const val SEGMENT_MARGIN_SECONDS = 3
    const val BUSY_RETRY_MIN_MS = 1000L
    const val BUSY_RETRY_MAX_MS = 2500L
    const val TRANSCRIPT_POLL_MS = 4000L
    const val MAX_TRANSCRIPT_ITEMS = 50
    const val PENDING_TRANSCRIPT_GIVEUP_MS = 3 * 60 * 1000L
    const val SAMPLE_RATE_HZ = 16000
}
