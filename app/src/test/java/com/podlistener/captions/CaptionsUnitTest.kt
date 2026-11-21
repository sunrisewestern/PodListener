package com.podlistener.captions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class PcmDownsamplerTest {
    private fun pcm(vararg samples: Short): ByteBuffer =
        ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply {
            samples.forEach { putShort(it) }
            flip()
        }

    @Test fun `48k stereo becomes 16k mono at a third of the frames`() {
        val d = PcmDownsampler(16_000).apply { configure(48_000, 2) }
        val frames = 4_800 // 100 ms
        val out = d.process(pcm(*ShortArray(frames * 2) { 1000 }))
        assertEquals(1_600, out.size)
        assertTrue(out.all { it == 1000.toShort() })
    }

    @Test fun `channels are averaged`() {
        val d = PcmDownsampler(16_000).apply { configure(16_000, 2) }
        val out = d.process(pcm(1000, 3000, -2000, 0))
        assertEquals(listOf<Short>(2000, -1000), out.toList())
    }

    @Test fun `44_1k split across buffers matches one buffer`() {
        val input = ShortArray(44_100) { ((it % 200) * 100 - 10_000).toShort() }
        val whole = PcmDownsampler().apply { configure(44_100, 1) }.process(pcm(*input))
        val split = PcmDownsampler().apply { configure(44_100, 1) }
        val parts = listOf(0..1_000, 1_001..20_000, 20_001..44_099)
            .flatMap { r -> split.process(pcm(*input.sliceArray(r))).toList() }
        assertTrue("got ${whole.size}", whole.size in 15_999..16_000) // last window may round either way
        assertEquals(whole.toList(), parts)
    }

    @Test fun `does not move the buffer position`() {
        val d = PcmDownsampler().apply { configure(16_000, 1) }
        val buf = pcm(1, 2, 3)
        d.process(buf)
        assertEquals(0, buf.position())
    }

    @Test fun `little endian bytes`() {
        assertEquals(listOf<Byte>(0x34, 0x12, -1, -1), shortArrayOf(0x1234, -1).toLeBytes().toList())
    }
}

class CaptionTranscriptTest {
    @Test fun `utterance position comes from its first partial minus lag`() {
        val t = CaptionTranscript()
            .onPartial("hello", playerPositionMs = 10_000)
            .onPartial("hello there", playerPositionMs = 11_000)
            .onFinal("Hello there.", playerPositionMs = 12_000)
        assertEquals(listOf(CaptionLine("Hello there.", 10_000 - CaptionTranscript.RECOGNITION_LAG_MS)), t.lines)
        assertEquals("", t.partial)
    }

    @Test fun `final without partial uses its own position and never goes negative`() {
        val t = CaptionTranscript().onFinal(" Hi ", playerPositionMs = 500)
        assertEquals(listOf(CaptionLine("Hi", 0)), t.lines)
    }

    @Test fun `blank final adds nothing and ending an utterance drops the partial`() {
        val t = CaptionTranscript().onFinal("  ", 1_000).onPartial("half a sen", 2_000).endUtterance()
        assertTrue(t.lines.isEmpty())
        assertEquals("", t.partial)
        // The next utterance gets a fresh start position.
        assertEquals(8_500L, t.onFinal("Next.", 10_000).lines.single().positionMs)
    }
}
