package com.sanketptt.latchmic.protocol

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolUnitTest {

    @Test
    fun wavEncoderProducesValidRiffHeader() {
        val pcm = ByteArray(3200) // 0.1s at 16kHz 16-bit mono
        val wav = WavEncoder.encodePcm16Mono(pcm, 16000)
        assertEquals(44 + 3200, wav.size)
        assertEquals("RIFF", String(wav, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(wav, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(wav, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(wav, 36, 4, Charsets.US_ASCII))
    }

    @Test
    fun transcriptFilterHidesDuplicateHindiTranslation() {
        assertTrue(TranscriptFilter.isSameContent("नमस्ते दुनिया", "नमस्ते दुनिया"))
        assertTrue(TranscriptFilter.isSameContent("आज मौसम बहुत अच्छा है", "आज मौसम बहुत बढ़िया है"))
        assertEquals("", TranscriptFilter.visibleTranslation("नमस्ते दुनिया", "नमस्ते संसार"))
        assertFalse(TranscriptFilter.isSameContent("Hello world", "नमस्ते दुनिया"))
        assertEquals("नमस्ते दुनिया", TranscriptFilter.visibleTranslation("Hello world", "नमस्ते दुनिया"))
    }
}
