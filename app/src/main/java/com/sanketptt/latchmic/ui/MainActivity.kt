package com.sanketptt.latchmic.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebView
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.sanketptt.latchmic.diagnostics.DiagnosticsLog
import com.sanketptt.latchmic.permissions.AppPermissions
import com.sanketptt.latchmic.service.KeepAliveService
import com.sanketptt.latchmic.web.AuthSnapshot
import com.sanketptt.latchmic.web.NativeBridge
import com.sanketptt.latchmic.web.PageScripts
import com.sanketptt.latchmic.web.PageState
import com.sanketptt.latchmic.web.WebConfig
import com.sanketptt.latchmic.web.WebViewSetup

/**
 * Hosts the Latch Mic web page full-screen. The page is never paused when the app goes
 * to the background or the screen locks; KeepAliveService keeps the process alive and
 * hands off active latch sessions to NativeBackgroundEngine while locked.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private var askedRuntime = false
    private var askedBattery = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticsLog.init(this)
        DiagnosticsLog.log(TAG, "MainActivity onCreate")

        val root = FrameLayout(this)
        root.setBackgroundColor(0xFF0B1220.toInt())
        webView = WebView(this)
        root.addView(webView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val bridge = NativeBridge(
            onState = { s -> onPageState(s) },
            onAuth = { a -> onAuthSnapshot(a) },
            onOpenLogs = { startActivity(Intent(this, DiagnosticsActivity::class.java)) },
            onUserStopped = { KeepAliveService.userStoppedFromPage() }
        )
        WebViewSetup.configure(webView, bridge) { AppPermissions.requestMissing(this) }
        instance = this

        // Debug builds only: allow emulator tests to use a dedicated test channel.
        val debuggable = (applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
        val debugRoom = if (debuggable) intent?.getStringExtra("debugRoom") else null
        val startUrl = if (debugRoom != null && debugRoom.matches(Regex("[A-Za-z0-9-]+"))) {
            WebConfig.PAGE_URL + "?room=" + debugRoom
        } else {
            WebConfig.PAGE_URL
        }
        if (savedInstanceState != null) webView.restoreState(savedInstanceState) else webView.loadUrl(startUrl)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) webView.goBack() else moveTaskToBack(true)
            }
        })

        if (!AppPermissions.micGranted(this) || AppPermissions.missingRuntime(this).isNotEmpty()) {
            askedRuntime = true
            AppPermissions.requestMissing(this)
        }
    }

    private fun onPageState(s: PageState) {
        KeepAliveService.updateState(s)
    }

    private fun onAuthSnapshot(a: AuthSnapshot) {
        KeepAliveService.updateAuth(a)
    }

    override fun onResume() {
        super.onResume()
        DiagnosticsLog.log(TAG, "MainActivity onResume (micGranted=${AppPermissions.micGranted(this)} batteryExempt=${AppPermissions.isBatteryExempt(this)})")
        webView.onResume()
        webView.resumeTimers()
        // Start/promote the keep-alive service while visible so mic access survives the lock screen.
        if (AppPermissions.micGranted(this)) {
            KeepAliveService.notifyActivityResumed(this)
        }
        webView.evaluateJavascript(PageScripts.RESUME_AUDIO, null)
        if (askedRuntime && !askedBattery && AppPermissions.micGranted(this)) {
            askedBattery = true
            AppPermissions.requestBatteryExemptionOnce(this)
        } else if (!askedRuntime && !askedBattery) {
            askedBattery = true
            AppPermissions.requestBatteryExemptionOnce(this)
        }
    }

    override fun onPause() {
        // Do NOT pause the WebView: the page stays live while native handoff coordinates cleanly.
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        // Do NOT call webView.onPause() or pauseTimers() here.
        DiagnosticsLog.log(TAG, "MainActivity onStop")
        KeepAliveService.notifyActivityStopped(this)
        super.onStop()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == AppPermissions.REQ_RUNTIME) {
            val mic = AppPermissions.micGranted(this)
            DiagnosticsLog.log(TAG, "runtime permissions result, micGranted=$mic")
            if (mic) KeepAliveService.start(this)
            if (!askedBattery) {
                askedBattery = true
                webView.postDelayed({ AppPermissions.requestBatteryExemptionOnce(this) }, 800)
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        if (isFinishing) {
            KeepAliveService.shutdown(this)
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.destroy()
        }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "LatchMain"
        @Volatile private var instance: MainActivity? = null

        /** Called by the notification Stop action: release latch/PTT inside the page. */
        fun stopLatchInPage() {
            val a = instance ?: return
            a.runOnUiThread {
                a.webView.evaluateJavascript(PageScripts.STOP) { r -> DiagnosticsLog.log(TAG, "stop in page -> $r") }
            }
        }

        /** Called by KeepAliveService before native background takeover: release page latch/mic. */
        fun handoffToNativeInPage() {
            val a = instance ?: return
            a.runOnUiThread {
                a.webView.evaluateJavascript(PageScripts.HANDOFF_TO_NATIVE) { r -> DiagnosticsLog.log(TAG, "handoff in page -> $r") }
            }
        }

        /** Returns "live" if the page microphone is still open, "closed" otherwise ("unknown" if no page). */
        suspend fun pageMicState(): String = kotlinx.coroutines.suspendCancellableCoroutine { cont ->
            val a = instance
            if (a == null) { cont.resume("unknown") {}; return@suspendCancellableCoroutine }
            a.runOnUiThread {
                try {
                    a.webView.evaluateJavascript(PageScripts.PAGE_MIC_STATE) { r ->
                        if (cont.isActive) cont.resume(if (r != null && r.contains("live")) "live" else "closed") {}
                    }
                } catch (e: Exception) {
                    if (cont.isActive) cont.resume("unknown") {}
                }
            }
            // If the renderer is frozen and never answers, the caller must not hang: handled by timeout below.
        }

        /** Re-assert owner=native in the page (used while the native engine owns the session). */
        fun setPageOwnerNative() {
            val a = instance ?: return
            a.runOnUiThread {
                a.webView.evaluateJavascript(PageScripts.SET_OWNER_NATIVE) { r ->
                    if (r == null || !r.contains("native")) DiagnosticsLog.log(TAG, "set owner native in page -> $r")
                }
            }
        }

        /** Give ownership back to the page without re-latching (user stopped / session ended). */
        fun setPageOwnerPage() {
            val a = instance ?: return
            a.runOnUiThread { a.webView.evaluateJavascript(PageScripts.SET_OWNER_PAGE, null) }
        }

        /** Called by KeepAliveService after unlock: re-latch the page so UI stays continuous. */
        fun resumeLatchInPage() {
            val a = instance ?: return
            a.runOnUiThread {
                a.webView.evaluateJavascript(PageScripts.RESUME_FROM_NATIVE) { r -> DiagnosticsLog.log(TAG, "resume latch in page -> $r") }
            }
        }
    }
}
