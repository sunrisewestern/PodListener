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

class CaptionAudioTapTest {
    private fun pcm(frames: Int): java.nio.ByteBuffer =
        java.nio.ByteBuffer.allocate(frames * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN).apply {
            repeat(frames) { putShort(500) }
            flip()
        }

    private fun CaptionAudioTap.queued(): List<CaptionAudio> = buildList {
        while (true) add(audio.tryReceive().getOrNull() ?: break)
    }

    private fun tap(position: () -> Long? = { null }) =
        CaptionAudioTap(position).apply { flush(16_000, 1, androidx.media3.common.C.ENCODING_PCM_16BIT) }

    @Test fun `nothing is copied while the player is closed`() {
        val tap = tap()
        tap.handleBuffer(pcm(1_600))
        tap.startStreaming()
        assertTrue(tap.queued().isEmpty())
    }

    @Test fun `backlog is handed over first, merged, with positions, then live audio follows`() {
        var position = 900L
        val tap = tap { position }
        tap.capturing = true
        position = 1_000L
        tap.handleBuffer(pcm(1_600))
        position = 1_100L
        tap.handleBuffer(pcm(1_600))
        assertTrue(tap.queued().isEmpty()) // kept back until the page opens

        tap.startStreaming()
        position = 1_200L
        tap.handleBuffer(pcm(1_600))
        val chunks = tap.queued().map { it as CaptionAudio.Pcm }
        assertEquals(listOf(1_000L, 1_200L), chunks.map { it.positionMs })
        assertEquals(listOf(3_200, 1_600), chunks.map { it.samples.size })
    }

    @Test fun `audio right after a seek is unstamped until the reported position moves on`() {
        var position = 5_000L
        val tap = tap { position }
        tap.startStreaming()
        tap.handleBuffer(pcm(1_600)) // the player still reports the pre-seek position
        position = 60_000L
        tap.handleBuffer(pcm(1_600))
        position = 5_000L // back to where the seek started from: a real position now
        tap.handleBuffer(pcm(1_600))
        assertEquals(listOf(null, 60_000L, 5_000L), tap.queued().map { (it as CaptionAudio.Pcm).positionMs })
    }

    @Test fun `a long backlog goes over in a few large chunks`() {
        val tap = tap()
        tap.capturing = true
        repeat(800) { tap.handleBuffer(pcm(160)) } // 8 s in 10 ms frames
        tap.startStreaming()
        assertTrue(tap.queued().size <= 40)
    }

    @Test fun `backlog keeps only the last few seconds`() {
        val tap = tap()
        tap.capturing = true
        repeat(200) { tap.handleBuffer(pcm(1_600)) } // 20 s in 100 ms buffers
        tap.startStreaming()
        val samples = tap.queued().sumOf { (it as CaptionAudio.Pcm).samples.size }
        assertEquals((CaptionAudioTap.SAMPLE_RATE * CaptionAudioTap.BACKLOG_MS / 1_000).toInt(), samples)
    }

    @Test fun `a seek clears the backlog and marks a discontinuity while streaming`() {
        val tap = tap()
        tap.capturing = true
        tap.handleBuffer(pcm(1_600))
        tap.flush(16_000, 1, androidx.media3.common.C.ENCODING_PCM_16BIT)
        tap.startStreaming()
        assertTrue(tap.queued().isEmpty())

        tap.handleBuffer(pcm(1_600))
        tap.flush(16_000, 1, androidx.media3.common.C.ENCODING_PCM_16BIT)
        val items = tap.queued()
        assertEquals(2, items.size)
        assertEquals(CaptionAudio.Discontinuity, items.last())
    }

    @Test fun `closing the player drops the backlog`() {
        val tap = tap()
        tap.capturing = true
        tap.handleBuffer(pcm(1_600))
        tap.capturing = false
        tap.startStreaming()
        assertTrue(tap.queued().isEmpty())
    }
}

class CaptionSegmenterTest {
    /** [ms] of a 200 Hz tone at [amplitude] (0..1), at 16 kHz. */
    private fun tone(ms: Int, amplitude: Double): ShortArray =
        ShortArray(16 * ms) { i -> (amplitude * 32_767 * kotlin.math.sin(2 * Math.PI * 200 * i / 16_000)).toInt().toShort() }

    /**
     * Feeds 50 ms [chunks] at real time from [startMs] (or [speed] x faster); returns the index of
     * the chunk that asked for a cut, or null.
     */
    private fun CaptionSegmenter.firstCut(chunks: List<ShortArray>, startMs: Long = 0, speed: Double = 1.0): Int? {
        chunks.forEachIndexed { i, chunk -> if (onAudio(chunk, startMs + ((i + 1) * 50 / speed).toLong())) return i }
        return null
    }

    private fun speech(chunks: Int) = List(chunks) { tone(50, 0.3) }

    @Test fun `steady speech with no final text is cut at the hard limit`() {
        val cut = CaptionSegmenter().firstCut(speech(200)) // 10 s of loud, gapless speech
        assertEquals((CaptionSegmenter.HARD_MS / 50 - 1).toInt(), cut)
    }

    @Test fun `after the soft limit the cut waits for a gap between words`() {
        val chunks = speech(100) + listOf(tone(50, 0.05)) + speech(20) // gap at 5 s
        assertEquals(100, CaptionSegmenter().firstCut(chunks))
    }

    @Test fun `a gap before the soft limit doesn't cut`() {
        assertEquals(null, CaptionSegmenter().firstCut(speech(20) + listOf(tone(50, 0.0)) + speech(20)))
    }

    @Test fun `audio fed faster than real time gets the same wall-clock time before a cut`() {
        // 3x catch-up: 8 s of audio arrives in under 3 s of wall time, so no cut yet.
        assertEquals(null, CaptionSegmenter().firstCut(speech(160), speed = 3.0))
    }

    @Test fun `silence alone is never cut`() {
        assertEquals(null, CaptionSegmenter().firstCut(List(400) { tone(50, 0.0) }))
    }

    @Test fun `a quieter guest after a loud host isn't mistaken for a gap`() {
        val segmenter = CaptionSegmenter()
        // A loud jingle, then 5 s of a guest at a quarter of its level: no cut until the hard limit.
        val chunks = List(10) { tone(50, 0.8) } + List(200) { tone(50, 0.2) }
        val cut = segmenter.firstCut(chunks)
        assertTrue("cut at chunk $cut", cut == null || cut >= (CaptionSegmenter.HARD_MS / 50 - 1).toInt())
    }

    @Test fun `final text restarts the clock`() {
        val segmenter = CaptionSegmenter()
        segmenter.firstCut(speech(140)) // 7 s
        segmenter.onFinal(nowMs = 7_000)
        assertEquals(0L, segmenter.audioSinceFinalMs)
        assertEquals(null, segmenter.firstCut(speech(100), startMs = 7_000)) // 5 s, no gap
    }

    @Test fun `once partial text has shown, segments may run longer`() {
        val segmenter = CaptionSegmenter()
        segmenter.onPartial("so what we")
        segmenter.onPartial("") // an empty hypothesis doesn't take that back
        val cut = segmenter.firstCut(speech(600)) // 30 s
        assertEquals((CaptionSegmenter.PARTIAL_HARD_MS / 50 - 1).toInt(), cut)
    }

    @Test fun `chinese with no punctuation breaks at the first pause after the shorter limit`() {
        val segmenter = CaptionSegmenter()
        segmenter.onPartial("我哋今日講下香港嘅天氣同埋交通情況其實都幾複雜㗎喎")
        val chunks = speech(110) + listOf(tone(50, 0.05)) + speech(20) // gap at 5.5 s
        assertEquals(110, segmenter.firstCut(chunks))
    }

    @Test fun `punctuated chinese keeps the longer limits`() {
        val segmenter = CaptionSegmenter()
        segmenter.onPartial("我哋今日講下香港嘅天氣，同埋交通情況其實都幾複雜㗎喎")
        val chunks = speech(110) + listOf(tone(50, 0.05)) + speech(20)
        assertEquals(null, segmenter.firstCut(chunks))
    }

    @Test fun `commas that come in a later hypothesis bring back the longer limits`() {
        val segmenter = CaptionSegmenter()
        segmenter.onPartial("今天我们主要想跟大家聊一下关于播客里面人工智能的话题")
        segmenter.onPartial("今天我们主要想跟大家聊一下关于播客里面人工智能的话题，其实我觉得")
        val chunks = speech(110) + listOf(tone(50, 0.05)) + speech(20)
        assertEquals(null, segmenter.firstCut(chunks))
    }

    @Test fun `numbers and rare characters don't change what counts as unpunctuated`() {
        assertTrue(CaptionSegmenter.isUnpunctuatedChinese("今年增長3.5%我哋今日講下香港嘅天氣同埋交通情況其實都幾複雜㗎喎"))
        assertTrue(CaptionSegmenter.isUnpunctuatedChinese("我哋搭𨋢落去講下香港嘅天氣同埋交通情況其實都幾複")) // exactly 24, with 𨋢
        assertEquals(false, CaptionSegmenter.isUnpunctuatedChinese("我哋今日講下香港嘅天氣。同埋交通情況其實都幾複雜㗎喎"))
        assertEquals(false, CaptionSegmenter.isUnpunctuatedChinese("so what we found was that the most popular episodes"))
    }

    @Test fun `a final of only punctuation adds no line`() {
        val t = CaptionTranscript(lines = listOf(CaptionLine("Hi.", 0))).onFinal(" . ", 5_000).onFinal("…", 6_000)
        assertEquals(listOf("Hi."), t.lines.map { it.text })
    }

    @Test fun `committing keeps the shown hypothesis as a line`() {
        val t = CaptionTranscript(lines = listOf(CaptionLine("Hi.", 0)))
            .onPartial("so what we found was", playerPositionMs = 10_000)
            .commitPartial()
        assertEquals(listOf("Hi.", "so what we found was"), t.lines.map { it.text })
        assertEquals(10_000 - CaptionTranscript.RECOGNITION_LAG_MS, t.lines.last().positionMs)
        assertEquals("", t.partial)
        assertEquals(t, t.commitPartial()) // nothing showing: nothing added
    }
}
