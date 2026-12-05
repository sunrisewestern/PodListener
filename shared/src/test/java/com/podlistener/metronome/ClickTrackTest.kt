package com.podlistener.metronome

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClickTrackTest {
    @Test
    fun beatLengthFollowsPace() {
        assertEquals(48_000, ClickTrack.framesPerBeat(60, 48_000))
        assertEquals(16_941, ClickTrack.framesPerBeat(170, 48_000))
        assertEquals(12_000, ClickTrack.framesPerBeat(240, 48_000))
        // Out-of-range paces are clamped.
        assertEquals(ClickTrack.framesPerBeat(Metronome.MAX_BPM, 48_000), ClickTrack.framesPerBeat(1_000, 48_000))
        assertEquals(ClickTrack.framesPerBeat(Metronome.MIN_BPM, 48_000), ClickTrack.framesPerBeat(0, 48_000))
    }

    @Test
    fun clickIsShortAndAudibleAndFitsTheFastestBeat() {
        val click = ClickTrack.click(48_000)
        assertEquals(48_000 * ClickTrack.CLICK_MS / 1_000, click.size)
        assertTrue(click.size < ClickTrack.framesPerBeat(Metronome.MAX_BPM, 48_000))
        assertTrue(click.maxOf { it.toInt() } > Short.MAX_VALUE / 2)
        assertEquals(0, click[0].toInt()) // starts from silence: no pop
    }

    @Test
    fun fillPutsTheClickFirstThenSilence() {
        val click = shortArrayOf(5, 6, 7)
        val out = ShortArray(4) { 99 }
        ClickTrack.fill(out, 4, 0, click)
        assertEquals(listOf<Short>(5, 6, 7, 0), out.toList())
        ClickTrack.fill(out, 2, 2, click)
        assertEquals(listOf<Short>(7, 0), out.take(2))
    }
}
