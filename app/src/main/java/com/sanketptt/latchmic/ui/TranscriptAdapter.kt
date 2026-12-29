package com.sanketptt.latchmic.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.sanketptt.latchmic.R
import com.sanketptt.latchmic.protocol.Clip
import com.sanketptt.latchmic.protocol.RelayConfig
import com.sanketptt.latchmic.protocol.TranscriptFilter
import java.text.SimpleDateFormat
import java.time.Instant
import java.util.Date
import java.util.Locale

class TranscriptAdapter : RecyclerView.Adapter<TranscriptAdapter.VH>() {

    private var items: List<Clip> = emptyList()
    private val localTimeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun submitList(newItems: List<Clip>) {
        items = newItems
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_transcript, parent, false)
        return VH(v)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val c = items[position]
        holder.user.text = c.username
        holder.time.text = formatTime(c.startedAt)

        val text = c.transcript.trim()
        val status = c.transcriptionStatus.lowercase()
        val startedMs = parseIsoMs(c.startedAt)
        val tooOld = startedMs > 0 && (System.currentTimeMillis() - startedMs) > RelayConfig.PENDING_TRANSCRIPT_GIVEUP_MS

        when {
            c.transcriptHidden -> {
                holder.text.text = "(transcript hidden)"
                holder.text.alpha = 0.6f
            }
            text.isNotEmpty() -> {
                holder.text.text = text
                holder.text.alpha = 1.0f
            }
            status == "failed" || status == "error" || tooOld -> {
                holder.text.text = "(no transcript)"
                holder.text.alpha = 0.6f
            }
            else -> {
                holder.text.text = "transcribing…"
                holder.text.alpha = 0.75f
            }
        }

        val trans = TranscriptFilter.visibleTranslation(text, c.translation)
        if (trans.isNotEmpty()) {
            holder.translation.visibility = View.VISIBLE
            holder.translation.text = trans
        } else {
            holder.translation.visibility = View.GONE
        }
    }

    private fun parseIsoMs(iso: String): Long {
        if (iso.isBlank()) return 0L
        return try {
            Instant.parse(iso).toEpochMilli()
        } catch (_: Exception) {
            0L
        }
    }

    private fun formatTime(iso: String): String {
        val ms = parseIsoMs(iso)
        return if (ms > 0L) localTimeFmt.format(Date(ms)) else ""
    }

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val user: TextView = v.findViewById(R.id.tvClipUser)
        val time: TextView = v.findViewById(R.id.tvClipTime)
        val text: TextView = v.findViewById(R.id.tvClipText)
        val translation: TextView = v.findViewById(R.id.tvClipTranslation)
    }
}
