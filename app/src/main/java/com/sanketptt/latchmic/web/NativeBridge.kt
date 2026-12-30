package com.sanketptt.latchmic.web

import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import org.json.JSONObject

/** Snapshot of what the web page is doing, as reported by the injected watcher. */
data class PageState(
    val loggedIn: Boolean = false,
    val joined: Boolean = false,
    val channel: String = "",
    val channelState: String = "",
    val latched: Boolean = false,
    val mode: String = "",
    val state: String = "",
    val status: String = "",
)

/**
 * JavaScript interface exposed as window.SanketNative.
 * Called from the WebView's JS thread; callbacks are forwarded to the main thread.
 */
class NativeBridge(private val onState: (PageState) -> Unit) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var latched = false

    @JavascriptInterface
    fun latchState(value: Boolean) {
        latched = value
    }

    @JavascriptInterface
    fun status(json: String?) {
        val s = try {
            val o = JSONObject(json ?: "{}")
            PageState(
                loggedIn = o.optBoolean("loggedIn"),
                joined = o.optBoolean("joined"),
                channel = o.optString("channel"),
                channelState = o.optString("channelState"),
                latched = o.optBoolean("latched", latched),
                mode = o.optString("mode"),
                state = o.optString("state"),
                status = o.optString("status"),
            )
        } catch (e: Exception) {
            Log.w(TAG, "bad status json", e); return
        }
        Log.i(TAG, "page state: joined=${s.joined} channel=${s.channel} (${s.channelState}) latched=${s.latched} mode=${s.mode} state=${s.state}")
        main.post { onState(s) }
    }

    companion object { private const val TAG = "SanketNative" }
}
