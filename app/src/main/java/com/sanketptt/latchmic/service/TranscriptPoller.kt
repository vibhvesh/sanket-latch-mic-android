package com.sanketptt.latchmic.service

import com.sanketptt.latchmic.protocol.Clip
import com.sanketptt.latchmic.protocol.RelayApiClient
import com.sanketptt.latchmic.protocol.RelayConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Polls GET /api/rooms/{roomId}/clips every 4s and refreshes immediately on clip:saved.
 */
class TranscriptPoller(
    private val scope: CoroutineScope,
    private val api: RelayApiClient,
    private val logger: (String) -> Unit
) {
    private val items = ConcurrentHashMap<String, Clip>()
    private val busy = AtomicBoolean(false)
    private var pollJob: Job? = null

    @Volatile private var token: String = ""
    @Volatile private var roomId: String = ""

    private val _clips = MutableStateFlow<List<Clip>>(emptyList())
    val clips: StateFlow<List<Clip>> = _clips.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun start(token: String, roomId: String) {
        stop()
        this.token = token
        this.roomId = roomId
        items.clear()
        _clips.value = emptyList()
        _error.value = null

        pollJob = scope.launch {
            while (isActive) {
                refreshOnce()
                delay(RelayConfig.TRANSCRIPT_POLL_MS)
            }
        }
    }

    fun stop() {
        pollJob?.cancel()
        pollJob = null
    }

    fun refreshNow() {
        if (token.isBlank() || roomId.isBlank()) return
        scope.launch { refreshOnce() }
    }

    fun removeClip(clipId: String) {
        if (items.remove(clipId) != null) {
            emitSorted()
        }
    }

    private suspend fun refreshOnce() {
        if (token.isBlank() || roomId.isBlank()) return
        if (!busy.compareAndSet(false, true)) return
        try {
            val fetched = api.listClips(token, roomId)
            for (c in fetched) {
                if (c.clipId.isNotBlank()) items[c.clipId] = c
            }
            _error.value = null
            emitSorted()
        } catch (e: Exception) {
            _error.value = "Could not load transcripts (${e.message})"
            logger("transcript poll failed: ${e.message}")
        } finally {
            busy.set(false)
        }
    }

    private fun emitSorted() {
        _clips.value = items.values
            .sortedByDescending { it.startedAt }
            .take(RelayConfig.MAX_TRANSCRIPT_ITEMS)
    }
}
