package com.sanketptt.latchmic.power

import android.content.Context
import android.net.wifi.WifiManager
import android.os.PowerManager
import android.util.Log

/** Holds a PARTIAL_WAKE_LOCK and a WifiLock while the keep-alive service runs. */
class KeepAliveLocks(context: Context) {
    private val app = context.applicationContext
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    @Suppress("DEPRECATION")
    fun acquire() {
        try {
            if (wakeLock == null) {
                val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "SanketLatchMic:keepalive").apply { setReferenceCounted(false) }
            }
            wakeLock?.let { if (!it.isHeld) it.acquire(12 * 60 * 60 * 1000L) }
        } catch (e: Exception) { Log.w(TAG, "wake lock failed", e) }
        try {
            if (wifiLock == null) {
                val wm = app.getSystemService(Context.WIFI_SERVICE) as WifiManager
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "SanketLatchMic:wifi").apply { setReferenceCounted(false) }
            }
            wifiLock?.let { if (!it.isHeld) it.acquire() }
        } catch (e: Exception) { Log.w(TAG, "wifi lock failed", e) }
        Log.i(TAG, "locks held: wake=${wakeLock?.isHeld} wifi=${wifiLock?.isHeld}")
    }

    fun release() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (e: Exception) {}
        try { wifiLock?.let { if (it.isHeld) it.release() } } catch (e: Exception) {}
        Log.i(TAG, "locks released")
    }

    companion object { private const val TAG = "KeepAliveLocks" }
}
