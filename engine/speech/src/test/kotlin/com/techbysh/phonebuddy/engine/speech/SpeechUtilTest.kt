package com.techbysh.phonebuddy.engine.speech

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class SpeechUtilTest {
    @Test fun ttsChunksRespectLimitAndKeepText() {
        val text = (1..200).joinToString(" ") { "Sentence $it." }
        val chunks = PlatformSpeech.chunkForTts(text, 300)
        chunks.forEach { assertTrue(it.length <= 300) }
        assertEquals(text.replace(" ", ""), chunks.joinToString("").replace(" ", ""))
    }

    @Test fun shortTextIsSingleChunk() = assertEquals(listOf("Hi."), PlatformSpeech.chunkForTts("Hi.", 4000))

    @Test fun wavHeaderIsValid() {
        val wav = WavRecorder.wav(ByteArray(3200))
        val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals("RIFF", String(wav, 0, 4))
        assertEquals("WAVE", String(wav, 8, 4))
        assertEquals(36 + 3200, b.getInt(4))
        assertEquals(16000, b.getInt(24))
        assertEquals(3200, b.getInt(40))
        assertEquals(44 + 3200, wav.size)
    }
}
