package com.volt1.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import kotlin.math.abs
import kotlin.random.Random

class SilenceTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun reference(samples: IntArray, s: Int, e: Int): IntArray {
        val out = samples.copyOf()
        val n = e - s
        val ramp = minOf(240, n / 2)
        for (i in 0 until n) {
            val fromEnd = n - 1 - i
            val gain = when {
                ramp <= 0 -> 0.0
                i < ramp -> 1.0 - (i + 1).toDouble() / (ramp + 1)
                fromEnd < ramp -> 1.0 - (fromEnd + 1).toDouble() / (ramp + 1)
                else -> 0.0
            }
            out[s + i] = (samples[s + i] * gain).toInt()
        }
        return out
    }

    private fun silence(samples: IntArray, s: Long, e: Long): IntArray =
        TestWav.edit(TestWav.write(tmp.newFile(), samples), tmp.newFile()) { ch, l, sink ->
            WavProcess.silence(ch, l, sink, s, e)
        }

    @Test
    fun middleIsDigitalZeroOutsideIsUntouched() {
        val samples = TestWav.randomSamples(Random(110), 200_000)
        val out = silence(samples, 50_000, 150_000)
        assertEquals(samples.size, out.size)
        assertArrayEquals(samples.copyOfRange(0, 50_000), out.copyOfRange(0, 50_000))
        assertArrayEquals(samples.copyOfRange(150_000, 200_000), out.copyOfRange(150_000, 200_000))
        for (i in 50_240 until 149_760) assertEquals(0, out[i])
        assertArrayEquals(reference(samples, 50_000, 150_000), out)
    }

    @Test
    fun rampsAreMonotonicAndNeverLouder() {
        val samples = IntArray(10_000) { 4_000_000 }
        val out = silence(samples, 1_000, 9_000)
        for (i in 1_000 until 1_240) {
            assertTrue(out[i] < 4_000_000)
            if (i > 1_000) assertTrue(out[i] <= out[i - 1])
        }
        for (i in 8_761 until 9_000) assertTrue(out[i] >= out[i - 1])
        assertTrue(out[1_000] > 3_900_000)    // starts just below the original
        assertTrue(out[1_239] < 20_000)        // reaches ~0 at the end of the ramp
        assertTrue(out[8_999] > 3_900_000)
    }

    @Test
    fun shortRangesUseHalfRangeRampsAndRandomMatchesReference() {
        val random = Random(111)
        repeat(200) {
            val n = random.nextInt(2, 3_000)
            val samples = TestWav.randomSamples(random, n)
            val s = random.nextInt(0, n - 1)
            val e = random.nextInt(s + 1, n + 1)
            val out = silence(samples, s.toLong(), e.toLong())
            assertArrayEquals("n=$n $s..$e", reference(samples, s, e), out)
            for (i in s until e) assertTrue(abs(out[i].toLong()) <= abs(samples[i].toLong()))
        }
        // one frame: no ramp, just zero
        val one = silence(intArrayOf(5, 6_000_000, 7), 1, 2)
        assertArrayEquals(intArrayOf(5, 0, 7), one)
    }

    @Test
    fun gainCurve() {
        assertEquals(0.0, WavProcess.silenceGain(0, 1, 0), 0.0)
        assertEquals(240L, WavProcess.silenceRamp(10_000))
        assertEquals(5L, WavProcess.silenceRamp(11))
        assertEquals(1.0 - 1.0 / 241, WavProcess.silenceGain(0, 10_000, 240), 1e-12)
        assertEquals(0.0, WavProcess.silenceGain(240, 10_000, 240), 0.0)
        assertEquals(1.0 - 1.0 / 241, WavProcess.silenceGain(9_999, 10_000, 240), 1e-12)
    }
}
