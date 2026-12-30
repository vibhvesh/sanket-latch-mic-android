package com.sanketptt.latchmic.diagnostics

import android.content.Context
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Thread-safe rolling diagnostics log stored in app-private storage and mirrored to logcat.
 * Records FGS lifecycle, screen on/off, handoffs, socket events, floor grants, and clip uploads.
 */
object DiagnosticsLog {
    private const val LOGCAT_TAG = "SanketDiag"
    private const val FILE_NAME = "diagnostics.log"
    private const val MAX_BYTES = 200 * 1024
    private const val KEEP_BYTES = 120 * 1024

    private val lock = Any()
    private val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    @Volatile private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
    }

    fun getFile(context: Context): File = File(context.applicationContext.filesDir, FILE_NAME)

    fun log(tag: String, message: String) {
        val ts = synchronized(fmt) { fmt.format(Date()) }
        val line = "$ts [$tag] $message"
        Log.i(LOGCAT_TAG, "[$tag] $message")
        val ctx = appContext ?: return
        synchronized(lock) {
            try {
                val f = getFile(ctx)
                if (f.exists() && f.length() > MAX_BYTES) {
                    val bytes = f.readBytes()
                    val start = (bytes.size - KEEP_BYTES).coerceAtLeast(0)
                    val trimmed = bytes.copyOfRange(start, bytes.size)
                    f.writeBytes(trimmed)
                }
                f.appendText(line + "\n")
            } catch (_: Exception) {
            }
        }
    }

    fun readAll(context: Context): String {
        synchronized(lock) {
            val f = getFile(context)
            return try {
                if (f.exists()) f.readText() else "(no diagnostic logs yet)"
            } catch (e: Exception) {
                "(failed to read log: ${e.message})"
            }
        }
    }

    fun clear(context: Context) {
        synchronized(lock) {
            try {
                val f = getFile(context)
                if (f.exists()) f.writeText("")
            } catch (_: Exception) {
            }
        }
        log("Diag", "log cleared")
    }
}
