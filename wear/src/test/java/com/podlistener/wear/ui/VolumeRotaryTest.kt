package com.podlistener.wear.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class VolumeRotaryTest {

    @Test
    fun singleLowResBezelDetentTriggersOneStepEvenWithTinyFloatRounding() {
        val step = 64f
        assertEquals(1 to 0f, accumulateRotarySteps(0f, 64f, step))
        assertEquals(1 to 0f, accumulateRotarySteps(0f, 63.5f, step))
        assertEquals(-1 to 0f, accumulateRotarySteps(0f, -63.5f, step))
        assertEquals(-1 to 0f, accumulateRotarySteps(0f, -64f, step))
    }

    @Test
    fun multipleDetentsAccumulateAndClampToTenSteps() {
        val step = 48f
        assertEquals(3 to 0f, accumulateRotarySteps(0f, 144f, step))
        assertEquals(10 to 48f, accumulateRotarySteps(0f, 1_000f, step))
        assertEquals(-10 to -48f, accumulateRotarySteps(0f, -1_000f, step))
    }

    @Test
    fun reversingDirectionClearsPriorAccumulator() {
        val step = 48f
        val (s1, acc1) = accumulateRotarySteps(0f, 30f, step)
        assertEquals(0, s1)
        assertEquals(30f, acc1, 0.01f)

        // Spinning the other way should discard +30f rather than requiring an extra 30f to cancel out.
        val (s2, acc2) = accumulateRotarySteps(acc1, -48f, step)
        assertEquals(-1, s2)
        assertEquals(0f, acc2, 0.01f)
    }

    @Test
    fun fractionalDeltasAccumulateAcrossEvents() {
        val step = 48f
        val (s1, a1) = accumulateRotarySteps(0f, 20f, step)
        assertEquals(0, s1)
        val (s2, a2) = accumulateRotarySteps(a1, 20f, step)
        assertEquals(0, s2)
        val (s3, a3) = accumulateRotarySteps(a2, 20f, step)
        assertEquals(1, s3)
        assertEquals(12f, a3, 0.01f)
    }

    @Test
    fun invalidOrZeroDeltasAreNoOps() {
        assertEquals(0 to 10f, accumulateRotarySteps(10f, 0f, 48f))
        assertEquals(0 to 10f, accumulateRotarySteps(10f, Float.NaN, 48f))
        assertEquals(0 to 10f, accumulateRotarySteps(10f, Float.POSITIVE_INFINITY, 48f))
        assertEquals(0 to 10f, accumulateRotarySteps(10f, 48f, 0f))
    }

    @Test
    fun volumeLevelComputesFractionAndPercent() {
        val low = VolumeLevel(current = 0, min = 0, max = 15)
        assertEquals(0f, low.fraction, 0.001f)
        assertEquals(0, low.percent)

        val mid = VolumeLevel(current = 6, min = 2, max = 10)
        assertEquals(0.5f, mid.fraction, 0.001f)
        assertEquals(50, mid.percent)

        val high = VolumeLevel(current = 15, min = 0, max = 15)
        assertEquals(1f, high.fraction, 0.001f)
        assertEquals(100, high.percent)
    }
}
