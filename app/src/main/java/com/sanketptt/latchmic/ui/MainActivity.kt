package com.sanketptt.latchmic.ui

import android.annotation.SuppressLint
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
import com.sanketptt.latchmic.permissions.AppPermissions
import com.sanketptt.latchmic.service.KeepAliveService
import com.sanketptt.latchmic.web.NativeBridge
import com.sanketptt.latchmic.web.PageScripts
import com.sanketptt.latchmic.web.PageState
import com.sanketptt.latchmic.web.WebConfig
import com.sanketptt.latchmic.web.WebViewSetup

/**
 * Hosts the Latch Mic web page full-screen. The page is never paused when the app goes
 * to the background or the screen locks; KeepAliveService keeps the process alive.
 */
class MainActivity : AppCompatActivity() {
    private lateinit var webView: WebView
    private var askedRuntime = false
    private var askedBattery = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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

        val bridge = NativeBridge { s -> onPageState(s) }
        WebViewSetup.configure(webView, bridge) { AppPermissions.requestMissing(this) }
        instance = this

        if (savedInstanceState != null) webView.restoreState(savedInstanceState) else webView.loadUrl(WebConfig.PAGE_URL)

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

    override fun onResume() {
        super.onResume()
        // Deliberately NOT calling webView.onResume(): harmless either way, but we never pause it.
        webView.onResume()
        webView.resumeTimers()
        // Start the keep-alive service while visible so mic access survives the lock screen.
        if (AppPermissions.micGranted(this)) KeepAliveService.start(this)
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
        // Do NOT pause the WebView: the page must keep capturing and playing while locked.
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        // Do NOT call webView.onPause() or pauseTimers() here.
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
            Log.i(TAG, "runtime permissions result, mic granted=$mic")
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
                a.webView.evaluateJavascript(PageScripts.STOP) { r -> Log.i(TAG, "stop in page -> $r") }
            }
        }
    }
}
