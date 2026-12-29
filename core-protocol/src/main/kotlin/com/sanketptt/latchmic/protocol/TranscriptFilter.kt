package com.sanketptt.latchmic.protocol

/**
 * Port of isSameContent() from web transcripts.js:
 * hides the relay translation when it just repeats the original
 * (identical, same non-Latin script, or >=60% word overlap).
 */
object TranscriptFilter {
    private val nonWordRegex = Regex("[^\\p{L}\\p{N}\\s]")
    private val wsRegex = Regex("\\s+")

    private fun scriptOf(str: String): String {
        var deva = 0
        var latin = 0
        var other = 0
        for (ch in str) {
            when {
                ch in '\u0900'..'\u097F' -> deva++
                ch in 'A'..'Z' || ch in 'a'..'z' -> latin++
                Character.isLetter(ch) -> other++
            }
        }
        return when {
            deva == 0 && latin == 0 && other == 0 -> "none"
            deva >= latin && deva >= other -> "deva"
            latin >= deva && latin >= other -> "latin"
            else -> "other"
        }
    }

    private fun words(str: String): Set<String> =
        str.lowercase()
            .replace(nonWordRegex, " ")
            .split(wsRegex)
            .filter { it.isNotBlank() }
            .toSet()

    fun isSameContent(a: String?, b: String?): Boolean {
        val sa = a?.trim().orEmpty()
        val sb = b?.trim().orEmpty()
        if (sa.isEmpty() || sb.isEmpty()) return false
        if (sa == sb) return true
        val scriptA = scriptOf(sa)
        val scriptB = scriptOf(sb)
        if (scriptA == scriptB && scriptA != "latin" && scriptA != "none") return true
        val wa = words(sa)
        val wb = words(sb)
        if (wa.isEmpty() || wb.isEmpty()) return false
        val common = wa.count { it in wb }
        return common.toDouble() / minOf(wa.size, wb.size).toDouble() >= 0.6
    }

    fun visibleTranslation(transcript: String?, translation: String?): String {
        val tr = translation?.trim().orEmpty()
        if (tr.isEmpty()) return ""
        return if (isSameContent(transcript, tr)) "" else tr
    }
}
