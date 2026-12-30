package com.sanketptt.latchmic.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.sanketptt.latchmic.diagnostics.DiagnosticsLog

/**
 * In-app diagnostics log viewer with Refresh, Copy, Share, and Clear actions.
 * Reachable from the persistent notification's "Logs" action.
 */
class DiagnosticsActivity : AppCompatActivity() {
    private lateinit var logText: TextView
    private lateinit var scrollView: ScrollView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DiagnosticsLog.init(this)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B1220.toInt())
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left + 24, bars.top + 16, bars.right + 24, bars.bottom + 16)
            insets
        }

        val title = TextView(this).apply {
            text = "Sanket Latch Mic — Diagnostics Log"
            setTextColor(0xFFF8FAFC.toInt())
            textSize = 18f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 8, 0, 12)
        }
        root.addView(title)

        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        fun makeBtn(label: String, onClick: () -> Unit): Button = Button(this).apply {
            text = label
            textSize = 12f
            isAllCaps = false
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(4, 0, 4, 8)
            }
            setOnClickListener { onClick() }
        }

        btnRow.addView(makeBtn("Refresh") { reload() })
        btnRow.addView(makeBtn("Copy") { copyLog() })
        btnRow.addView(makeBtn("Share") { shareLog() })
        btnRow.addView(makeBtn("Clear") {
            DiagnosticsLog.clear(this)
            reload()
        })
        root.addView(btnRow)

        scrollView = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            setBackgroundColor(0xFF111827.toInt())
        }
        logText = TextView(this).apply {
            setTextColor(0xFFE2E8F0.toInt())
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(16, 16, 16, 16)
            setTextIsSelectable(true)
        }
        scrollView.addView(logText)
        root.addView(scrollView)

        setContentView(root)
        reload()
    }

    private fun reload() {
        logText.text = DiagnosticsLog.readAll(this)
        scrollView.post { scrollView.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    private fun copyLog() {
        val text = DiagnosticsLog.readAll(this)
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Sanket Latch Mic Logs", text))
        Toast.makeText(this, "Logs copied", Toast.LENGTH_SHORT).show()
    }

    private fun shareLog() {
        val text = DiagnosticsLog.readAll(this)
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Sanket Latch Mic Diagnostics Log")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "Share diagnostics log"))
    }
}
