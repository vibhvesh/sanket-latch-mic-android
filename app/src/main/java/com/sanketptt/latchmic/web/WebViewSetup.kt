package com.sanketptt.latchmic.web

import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import android.webkit.CookieManager
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/** Configures the WebView that hosts the Latch Mic web page. */
object WebViewSetup {
    private const val TAG = "LatchWebView"

    @SuppressLint("SetJavaScriptEnabled")
    fun configure(webView: WebView, bridge: NativeBridge, onMicPermissionNeeded: () -> Unit) {
        val s = webView.settings
        s.javaScriptEnabled = true
        s.domStorageEnabled = true
        s.databaseEnabled = true
        s.mediaPlaybackRequiresUserGesture = false
        s.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        s.cacheMode = WebSettings.LOAD_DEFAULT
        s.useWideViewPort = true
        s.loadWithOverviewMode = true
        s.setSupportZoom(false)
        s.builtInZoomControls = false
        s.javaScriptCanOpenWindowsAutomatically = false

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            // Keep the renderer alive and at normal priority even when the screen is locked.
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        }

        val debuggable = (webView.context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (debuggable) WebView.setWebContentsDebuggingEnabled(true)

        webView.addJavascriptInterface(bridge, WebConfig.BRIDGE_NAME)

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, PageScripts.DOCUMENT_START, setOf("https://vibhvesh.github.io"))
            Log.i(TAG, "document-start script registered")
        } else {
            Log.w(TAG, "DOCUMENT_START_SCRIPT not supported; will inject on page start")
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: android.graphics.Bitmap?) {
                if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                    view.evaluateJavascript(PageScripts.DOCUMENT_START, null)
                }
            }
            override fun onPageFinished(view: WebView, url: String?) {
                Log.i(TAG, "page finished: $url")
                CookieManager.getInstance().flush()
            }
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                if (uri.scheme == "https" && uri.host in WebConfig.ALLOWED_HOSTS) return false
                if (request.isForMainFrame) {
                    try { view.context.startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (e: Exception) {}
                }
                return true
            }
            override fun onRenderProcessGone(view: WebView, detail: android.webkit.RenderProcessGoneDetail): Boolean {
                Log.e(TAG, "renderer gone; reloading page")
                view.reload()
                return true
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                val wantsAudio = request.resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                val granted = ContextCompat.checkSelfPermission(webView.context, android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
                val fromPage = request.origin?.host in WebConfig.ALLOWED_HOSTS
                webView.post {
                    if (wantsAudio && granted && fromPage) {
                        request.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                        Log.i(TAG, "granted AUDIO_CAPTURE to ${request.origin}")
                    } else {
                        if (wantsAudio && !granted) onMicPermissionNeeded()
                        request.deny()
                        Log.w(TAG, "denied permission request ${request.resources.joinToString()} granted=$granted origin=${request.origin}")
                    }
                }
            }
            override fun onConsoleMessage(m: android.webkit.ConsoleMessage): Boolean {
                Log.d(TAG, "console[${m.messageLevel()}] ${m.message()} (${m.sourceId()}:${m.lineNumber()})")
                return true
            }
        }
        webView.setBackgroundColor(0xFF0B1220.toInt())
    }
}
