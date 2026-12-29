package com.sanketptt.latchmic.protocol

import io.socket.client.Ack
import io.socket.client.IO
import io.socket.client.Socket
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import kotlin.coroutines.resume

interface RelaySocketListener {
    fun onConnected() {}
    fun onDisconnected(reason: String) {}
    fun onConnectError(message: String) {}
    fun onSpeakerChanged(speaker: Speaker?) {}
    fun onPttRevoked(payload: JSONObject) {}
    fun onAddListener(userId: String) {}
    fun onDropListener(userId: String) {}
    fun onClipSaved() {}
    fun onClipDeleted(clipId: String) {}
}

/**
 * Socket.IO client wrapper for Sanket PTT relay.
 */
class RelaySocketClient(
    private val baseUrl: String = RelayConfig.RELAY_URL,
    private val logger: (String) -> Unit = {}
) {
    @Volatile
    private var socket: Socket? = null
    private val listeners = java.util.concurrent.CopyOnWriteArrayList<RelaySocketListener>()

    val isConnected: Boolean
        get() = socket?.connected() == true

    fun addListener(listener: RelaySocketListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: RelaySocketListener) {
        listeners.remove(listener)
    }

    fun connect(token: String) {
        disconnect()
        val opts = IO.Options.builder()
            .setAuth(mapOf("token" to token))
            .setReconnection(true)
            .setReconnectionAttempts(Int.MAX_VALUE)
            .setReconnectionDelay(1000)
            .setReconnectionDelayMax(5000)
            .setTransports(arrayOf("websocket", "polling"))
            .build()

        val s = IO.socket(URI.create(baseUrl), opts)
        socket = s

        s.on(Socket.EVENT_CONNECT) {
            logger("socket connected")
            listeners.forEach { it.onConnected() }
        }
        s.on(Socket.EVENT_DISCONNECT) { args ->
            val reason = args.firstOrNull()?.toString() ?: "unknown"
            logger("socket disconnect: $reason")
            listeners.forEach { it.onDisconnected(reason) }
        }
        s.on(Socket.EVENT_CONNECT_ERROR) { args ->
            val msg = args.firstOrNull()?.toString() ?: "connect_error"
            logger("socket connect_error: $msg")
            listeners.forEach { it.onConnectError(msg) }
        }
        s.on("speaker:changed") { args ->
            val obj = args.firstOrNull() as? JSONObject
            val sp = parseSpeaker(obj?.optJSONObject("speaker"))
            listeners.forEach { it.onSpeakerChanged(sp) }
        }
        s.on("room:participants") { args ->
            val obj = args.firstOrNull() as? JSONObject
            if (obj != null && obj.has("speaker")) {
                val sp = parseSpeaker(obj.optJSONObject("speaker"))
                listeners.forEach { it.onSpeakerChanged(sp) }
            }
        }
        s.on("ptt:revoked") { args ->
            val obj = args.firstOrNull() as? JSONObject ?: JSONObject()
            logger("ptt:revoked $obj")
            listeners.forEach { it.onPttRevoked(obj) }
        }
        s.on("ptt:add-listener") { args ->
            val uid = (args.firstOrNull() as? JSONObject)?.optString("userId", "").orEmpty()
            if (uid.isNotBlank()) listeners.forEach { it.onAddListener(uid) }
        }
        s.on("ptt:drop-listener") { args ->
            val uid = (args.firstOrNull() as? JSONObject)?.optString("userId", "").orEmpty()
            if (uid.isNotBlank()) listeners.forEach { it.onDropListener(uid) }
        }
        s.on("clip:saved") {
            listeners.forEach { it.onClipSaved() }
        }
        s.on("clip:deleted") { args ->
            val clipId = (args.firstOrNull() as? JSONObject)?.optString("clipId", "").orEmpty()
            if (clipId.isNotBlank()) listeners.forEach { it.onClipDeleted(clipId) }
        }

        s.connect()
    }

    fun disconnect() {
        val s = socket
        socket = null
        if (s != null) {
            try {
                s.off()
                s.disconnect()
            } catch (_: Exception) {
            }
        }
    }

    suspend fun emitWithAck(event: String, payload: JSONObject, timeoutMs: Long = 5000L): JSONObject {
        val s = socket ?: throw IllegalStateException("Socket not initialized")
        if (!s.connected()) throw IllegalStateException("Socket not connected")
        return withTimeout(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                s.emit(event, payload, Ack { args ->
                    if (cont.isActive) {
                        val resp = args.firstOrNull() as? JSONObject ?: JSONObject()
                        cont.resume(resp)
                    }
                })
            }
        }
    }

    fun emitNoAck(event: String, payload: JSONObject) {
        try {
            socket?.emit(event, payload)
        } catch (_: Exception) {
        }
    }

    suspend fun joinRoom(roomId: String): RoomJoinAck {
        val ack = emitWithAck("room:join", JSONObject().put("roomId", roomId), timeoutMs = 5000L)
        val selfObj = ack.optJSONObject("self")
        val roomObj = ack.optJSONObject("room")
        val maxS = roomObj?.optInt("maxPttSeconds", 0)?.takeIf { it > 0 }
        return RoomJoinAck(
            ok = ack.optBoolean("ok", false),
            message = ack.optString("message", ""),
            reason = ack.optString("reason", ""),
            selfUserId = selfObj?.optString("userId", "")?.ifBlank { null },
            maxPttSeconds = maxS,
            speaker = parseSpeaker(ack.optJSONObject("speaker"))
        )
    }

    suspend fun requestPtt(roomId: String): PttRequestAck {
        val ack = emitWithAck("ptt:request", JSONObject().put("roomId", roomId), timeoutMs = 5000L)
        val peersArr = ack.optJSONArray("peers") ?: JSONArray()
        val peers = (0 until peersArr.length()).mapNotNull { i ->
            peersArr.optJSONObject(i)?.let { p ->
                val uid = p.optString("userId", "")
                if (uid.isBlank()) null else Peer(uid, p.optString("username", ""))
            }
        }
        return PttRequestAck(
            ok = ack.optBoolean("ok", false),
            token = ack.optString("token", ""),
            transmissionId = ack.optString("transmissionId", ""),
            peers = peers,
            reason = ack.optString("reason", ""),
            message = ack.optString("message", "")
        )
    }

    suspend fun releasePtt(roomId: String, floorToken: String): Boolean {
        if (floorToken.isBlank()) return true
        val payload = JSONObject().put("roomId", roomId).put("token", floorToken)
        return try {
            val ack = emitWithAck("ptt:release", payload, timeoutMs = 4000L)
            logger("ptt:release $ack")
            true
        } catch (_: Exception) {
            emitNoAck("ptt:release", payload)
            logger("ptt:release ack timeout, re-sent")
            false
        }
    }

    private fun parseSpeaker(o: JSONObject?): Speaker? {
        if (o == null) return null
        val uid = o.optString("userId", "")
        if (uid.isBlank()) return null
        return Speaker(uid, o.optString("username", uid))
    }
}
