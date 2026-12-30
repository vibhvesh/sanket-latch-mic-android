package com.sanketptt.latchmic.web

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import com.sanketptt.latchmic.diagnostics.DiagnosticsLog
import org.json.JSONObject

/** Snapshot of what the web page is doing, as reported by the injected watcher. */
data class PageState(
    val loggedIn: Boolean = false,
    val joined: Boolean = false,
    val channel: String = "",
    val roomId: String = "",
    val channelState: String = "",
    val latched: Boolean = false,
    val mode: String = "",
    val state: String = "",
    val status: String = "",
)

/** Auth & room info captured from the page for native background takeover. Never log token. */
data class AuthSnapshot(
    val token: String = "",
    val userId: String = "",
    val roomId: String = "",
    val roomName: String = "",
    val maxPttSeconds: Int = 60,
    val maxLatchMinutes: Int = 10,
)

/**
 * JavaScript interface exposed as window.SanketNative.
 * Called from the WebView's JS thread; callbacks are forwarded to the main thread.
 */
class NativeBridge(
    private val onState: (PageState) -> Unit,
    private val onAuth: (AuthSnapshot) -> Unit,
    private val onOpenLogs: () -> Unit = {},
    private val onUserStopped: () -> Unit = {}
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var latched = false

    @JavascriptInterface
    fun latchState(value: Boolean) {
        latched = value
    }

    @JavascriptInterface
    fun setAuth(
        token: String?,
        userId: String?,
        roomId: String?,
        roomName: String?,
        maxPttSeconds: Int,
        maxLatchMinutes: Int
    ) {
        val snap = AuthSnapshot(
            token = token.orEmpty(),
            userId = userId.orEmpty(),
            roomId = roomId.orEmpty(),
            roomName = roomName.orEmpty(),
            maxPttSeconds = if (maxPttSeconds > 0) maxPttSeconds else 60,
            maxLatchMinutes = if (maxLatchMinutes >= 0) maxLatchMinutes else 10
        )
        DiagnosticsLog.log(TAG, "auth updated: hasToken=${snap.token.isNotBlank()} room=${snap.roomName} (${snap.roomId}) maxPtt=${snap.maxPttSeconds}s maxMin=${snap.maxLatchMinutes}")
        main.post { onAuth(snap) }
    }

    /** Called by the web page when the user releases the latch or taps UNLATCH. */
    @JavascriptInterface
    fun userStopped() {
        DiagnosticsLog.log(TAG, "page reports user stopped (latch released / UNLATCH)")
        main.post { onUserStopped() }
    }

    @JavascriptInterface
    fun openLogs() {
        main.post { onOpenLogs() }
    }

    @JavascriptInterface
    fun status(json: String?) {
        val s = try {
            val o = JSONObject(json ?: "{}")
            PageState(
                loggedIn = o.optBoolean("loggedIn"),
                joined = o.optBoolean("joined"),
                channel = o.optString("channel"),
                roomId = o.optString("roomId"),
                channelState = o.optString("channelState"),
                latched = o.optBoolean("latched", latched),
                mode = o.optString("mode"),
                state = o.optString("state"),
                status = o.optString("status"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "bad status json", e); return
        }
        DiagnosticsLog.log(TAG, "page state: joined=${s.joined} channel=${s.channel} (${s.channelState}) latched=${s.latched} mode=${s.mode} state=${s.state}")
        main.post { onState(s) }
    }

    companion object { private const val TAG = "SanketNative" }
}
