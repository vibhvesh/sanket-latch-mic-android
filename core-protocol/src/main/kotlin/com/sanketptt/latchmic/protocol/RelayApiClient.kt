package com.sanketptt.latchmic.protocol

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

class ApiException(message: String, val status: Int) : Exception(message)

/**
 * REST client for the Sanket PTT relay (mirrors web api.js).
 */
class RelayApiClient(
    private val baseUrl: String = RelayConfig.RELAY_URL,
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build(),
    private val logger: (String) -> Unit = {}
) {
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()

    private suspend fun request(
        path: String,
        method: String = "GET",
        token: String? = null,
        body: JSONObject? = null,
        logStatus: Boolean = false
    ): JSONObject = withContext(Dispatchers.IO) {
        val builder = Request.Builder()
            .url(baseUrl.trimEnd('/') + path)
            .header("Accept", "application/json")
        if (!token.isNullOrBlank()) {
            builder.header("Authorization", "Bearer $token")
        }
        val reqBody = body?.toString()?.toRequestBody(jsonMediaType)
        when (method.uppercase()) {
            "GET" -> builder.get()
            "POST" -> builder.post(reqBody ?: "{}".toRequestBody(jsonMediaType))
            "PUT" -> builder.put(reqBody ?: "{}".toRequestBody(jsonMediaType))
            "DELETE" -> if (reqBody != null) builder.delete(reqBody) else builder.delete()
            else -> builder.method(method, reqBody)
        }
        http.newCall(builder.build()).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (logStatus) {
                logger("$method $path -> HTTP ${resp.code}")
            }
            val data = try {
                if (raw.isBlank()) JSONObject() else JSONObject(raw)
            } catch (_: Exception) {
                JSONObject()
            }
            if (!resp.isSuccessful) {
                val errObj = data.optJSONObject("error")
                val msg = errObj?.optString("message")?.takeIf { it.isNotBlank() }
                    ?: data.optString("message").takeIf { it.isNotBlank() }
                    ?: "Request failed (HTTP ${resp.code})"
                throw ApiException(msg, resp.code)
            }
            data
        }
    }

    suspend fun login(email: String, password: String): LoginResult {
        val body = JSONObject().put("email", email).put("password", password)
        val data = request("/api/auth/login", method = "POST", body = body)
        val token = data.optString("token", "")
        if (token.isBlank()) throw ApiException("Missing token in login response", 500)
        val u = data.optJSONObject("user") ?: JSONObject()
        val user = User(
            userId = u.optString("userId", u.optString("id", "")),
            username = u.optString("username", u.optString("name", email)),
            email = u.optString("email", email)
        )
        return LoginResult(token = token, user = user)
    }

    suspend fun me(token: String): User {
        val data = request("/api/auth/me", token = token)
        val u = data.optJSONObject("user") ?: data
        return User(
            userId = u.optString("userId", u.optString("id", "")),
            username = u.optString("username", u.optString("name", "")),
            email = u.optString("email", "")
        )
    }

    suspend fun listRooms(token: String): List<Room> {
        val data = request("/api/rooms", token = token)
        val arr = data.optJSONArray("rooms") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { idx ->
            arr.optJSONObject(idx)?.let(::parseRoom)
        }
    }

    suspend fun findRoom(token: String, nameOrId: String): Room? {
        val rooms = listRooms(token)
        val want = nameOrId.trim().uppercase()
        return rooms.firstOrNull { it.roomName.uppercase() == want }
            ?: rooms.firstOrNull { it.roomId.uppercase() == want }
    }

    suspend fun resolveChannel(token: String, key: String): Room? = try {
        val encoded = URLEncoder.encode(key, "UTF-8")
        val data = request("/api/channels/resolve?key=$encoded", token = token)
        data.optJSONObject("room")?.let(::parseRoom)
    } catch (_: Exception) {
        null
    }

    suspend fun roomDetail(token: String, roomId: String): Room? = try {
        val encoded = URLEncoder.encode(roomId, "UTF-8")
        val data = request("/api/rooms/$encoded", token = token)
        data.optJSONObject("room")?.let(::parseRoom)
    } catch (_: Exception) {
        null
    }

    suspend fun joinRoom(token: String, roomId: String): JSONObject {
        val encoded = URLEncoder.encode(roomId, "UTF-8")
        return request("/api/rooms/$encoded/join", method = "POST", token = token, body = JSONObject(), logStatus = true)
    }

    suspend fun listClips(token: String, roomId: String): List<Clip> {
        val encoded = URLEncoder.encode(roomId, "UTF-8")
        val data = request("/api/rooms/$encoded/clips", token = token)
        val arr = data.optJSONArray("clips") ?: JSONArray()
        return (0 until arr.length()).mapNotNull { idx ->
            arr.optJSONObject(idx)?.let(::parseClip)
        }
    }

    suspend fun transcribeClip(token: String, audioBase64: String, mimeType: String): TranscriptionResult {
        return try {
            val body = JSONObject()
                .put("audioBase64", audioBase64)
                .put("mimeType", mimeType)
            val data = request("/api/transcription", method = "POST", token = token, body = body, logStatus = true)
            val text = data.optString("text", "").replace(Regex("\\s+"), " ").trim()
            if (text.isEmpty()) {
                TranscriptionResult("", null)
            } else {
                val lang = data.optString("language", "")
                    .trim()
                    .lowercase()
                    .replace('_', '-')
                    .take(2)
                    .ifBlank { null }
                TranscriptionResult(text, lang)
            }
        } catch (e: Exception) {
            logger("POST /api/transcription error: ${e.message}")
            TranscriptionResult("", null)
        }
    }

    suspend fun saveClip(
        token: String,
        roomId: String,
        transmissionId: String,
        audioBase64: String,
        mimeType: String,
        transcript: String,
        transcriptLang: String?,
        durationMs: Long
    ): JSONObject {
        val encoded = URLEncoder.encode(roomId, "UTF-8")
        val body = JSONObject()
            .put("transmissionId", transmissionId)
            .put("audioBase64", audioBase64)
            .put("mimeType", mimeType)
            .put("transcript", transcript)
            .put("transcriptLang", transcriptLang ?: JSONObject.NULL)
            .put("targetLang", JSONObject.NULL)
            .put("durationMs", durationMs)
        return request("/api/rooms/$encoded/clips", method = "POST", token = token, body = body, logStatus = true)
    }

    private fun parseRoom(o: JSONObject): Room = Room(
        roomId = o.optString("roomId", o.optString("id", "")),
        roomName = o.optString("roomName", o.optString("name", "")),
        maxPttSeconds = o.optInt("maxPttSeconds", RelayConfig.DEFAULT_MAX_PTT_SECONDS)
            .takeIf { it > 0 } ?: RelayConfig.DEFAULT_MAX_PTT_SECONDS
    )

    private fun parseClip(o: JSONObject): Clip = Clip(
        clipId = o.optString("clipId", o.optString("id", "")),
        transmissionId = o.optString("transmissionId", ""),
        username = o.optString("username", "Unknown"),
        startedAt = o.optString("startedAt", o.optString("createdAt", "")),
        transcript = o.optString("transcript", ""),
        translation = o.optString("translation", o.optString("translatedText", "")),
        transcriptionStatus = o.optString("transcriptionStatus", ""),
        transcriptHidden = o.optBoolean("transcriptHidden", false),
        durationMs = o.optLong("durationMs", 0L)
    )
}
