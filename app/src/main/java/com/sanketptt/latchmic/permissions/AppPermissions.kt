package com.sanketptt.latchmic.permissions

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat

/** Runtime permissions and the battery-optimisation exemption request. */
object AppPermissions {
    private const val TAG = "AppPermissions"
    const val REQ_RUNTIME = 41

    fun micGranted(ctx: Context) =
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun missingRuntime(ctx: Context): Array<String> {
        val want = mutableListOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.MODIFY_AUDIO_SETTINGS)
        if (Build.VERSION.SDK_INT >= 33) want.add(Manifest.permission.POST_NOTIFICATIONS)
        return want.filter { it != Manifest.permission.MODIFY_AUDIO_SETTINGS && ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }.toTypedArray()
    }

    fun requestMissing(activity: Activity) {
        val missing = missingRuntime(activity)
        if (missing.isNotEmpty()) activity.requestPermissions(missing, REQ_RUNTIME)
    }

    fun isBatteryExempt(ctx: Context): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /** Ask once per install for the battery optimisation exemption. */
    @Suppress("BatteryLife")
    fun requestBatteryExemptionOnce(activity: Activity) {
        val prefs = activity.getSharedPreferences("latchmic_app", Context.MODE_PRIVATE)
        if (isBatteryExempt(activity) || prefs.getBoolean("batteryAsked", false)) return
        prefs.edit().putBoolean("batteryAsked", true).apply()
        try {
            activity.startActivity(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + activity.packageName))
            )
            Log.i(TAG, "battery exemption requested")
        } catch (e: Exception) {
            Log.w(TAG, "battery exemption request failed", e)
        }
    }
}
