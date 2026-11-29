package com.volt1.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.random.Random

class EffectsTest {

    private val fs = 48_000.0

    private fun db(x: Double) = 20 * log10(x)

    /** Steady-state gain of [process] for a sine at [hz], measured. */
    private fun measuredGainDb(hz: Double, process: (FloatArray, Int) -> Unit): Double {
        val n = 48_000
        val a = 0.25
        val x = FloatArray(n) { (a * sin(2 * PI * hz * it / fs)).toFloat() }
        process(x, n)
        // RMS over whole periods of the settled second half: robust at high
        // frequencies where samples miss the true peak.
        var sum = 0.0
        for (i in n / 2 until n) sum += x[i].toDouble() * x[i]
        val rms = kotlin.math.sqrt(sum / (n / 2))
        return db(rms / (a / kotlin.math.sqrt(2.0)))
    }

    @Test
    fun peakingBellHitsGainAtCentreAndFlatFarAway() {
        val f = Biquad.peaking(1_000.0, 1.0, 6.0, fs)
        assertEquals(6.0, db(f.magnitude(1_000.0, fs)), 1e-6)
        assertEquals(0.0, db(f.magnitude(20.0, fs)), 0.05)
        assertEquals(0.0, db(f.magnitude(20_000.0, fs)), 0.1)
        val cut = Biquad.peaking(3_000.0, 2.0, -9.0, fs)
        assertEquals(-9.0, db(cut.magnitude(3_000.0, fs)), 1e-6)
    }

    @Test
    fun shelvesAndHighPass() {
        val low = Biquad.lowShelf(120.0, 6.0, fs)
        assertEquals(6.0, db(low.magnitude(10.0, fs)), 0.05)
        assertEquals(3.0, db(low.magnitude(120.0, fs)), 0.05)     // half gain at corner
        assertEquals(0.0, db(low.magnitude(10_000.0, fs)), 0.05)
        val high = Biquad.highShelf(8_000.0, -6.0, fs)
        assertEquals(-6.0, db(high.magnitude(23_000.0, fs)), 0.2)
        assertEquals(0.0, db(high.magnitude(100.0, fs)), 0.01)
        val hp = Biquad.highPass(80.0, 0.7071, fs)
        assertEquals(-3.01, db(hp.magnitude(80.0, fs)), 0.05)      // Butterworth corner
        assertEquals(0.0, db(hp.magnitude(5_000.0, fs)), 0.01)
        assertTrue(db(hp.magnitude(20.0, fs)) < -23.0)            // 12 dB/oct, 2 octaves
    }

    @Test
    fun equalizerMeasuredResponseMatchesTheory() {
        val p = EqParams(enabled = true, lowGainDb = 4f, midGainDb = -6f, midHz = 1_500f, midQ = 1.5f, highGainDb = 3f)
        for (hz in listOf(60.0, 400.0, 1_500.0, 6_000.0, 14_000.0)) {
            val theory = db(Equalizer(p, fs).magnitude(hz))
            val eq = Equalizer(p, fs)
            assertEquals("at $hz Hz", theory, measuredGainDb(hz) { x, n -> eq.process(x, n) }, 0.15)
        }
    }

    @Test
    fun disabledOrFlatEffectsAreBitExact() {
        val random = Random(130)
        val original = FloatArray(10_000) { (random.nextInt(-8_388_608, 8_388_608) / 8_388_608f) }
        val samples = original.copyOf()
        EffectChain(TrackEffects()).process(samples, samples.size)
        assertArrayEquals(original, samples, 0f)
        EffectChain(TrackEffects(eq = EqParams(enabled = true))).process(samples, samples.size) // all 0 dB
        assertArrayEquals(original, samples, 0f)
        val proc = EffectsProcessor(listOf(TrackEffects(), TrackEffects()))
        proc.process(1, samples, samples.size)
        assertArrayEquals(original, samples, 0f)
    }

    @Test
    fun compressorStaticCurve() {
        val p = CompressorParams(enabled = true, thresholdDb = -20f, ratio = 4f, kneeDb = 0f)
        assertEquals(-30.0, Compressor.staticCurve(-30.0, p), 1e-9)
        assertEquals(-20.0, Compressor.staticCurve(-20.0, p), 1e-9)
        assertEquals(-17.5, Compressor.staticCurve(-10.0, p), 1e-9)
        val soft = p.copy(kneeDb = 10f)
        assertEquals(-26.0, Compressor.staticCurve(-26.0, soft), 1e-9)   // below the knee
        // middle of the knee: (1/4 - 1) * 5^2 / (2 * 10) = -0.9375
        assertEquals(-20.9375, Compressor.staticCurve(-20.0, soft), 1e-9)
        assertEquals(-17.5, Compressor.staticCurve(-10.0, soft), 1e-9)   // above the knee
        // continuous at both knee edges
        assertEquals(Compressor.staticCurve(-25.0, soft), Compressor.staticCurve(-25.0 + 1e-9, soft), 1e-6)
        assertEquals(Compressor.staticCurve(-15.0, soft), Compressor.staticCurve(-15.0 - 1e-9, soft), 1e-6)
    }

    @Test
    fun compressorSteadyStateGainOnSine() {
        // -6 dBFS sine, threshold -20, ratio 4, hard knee: peaks land at -20 + 14/4 = -16.5 dB.
        val p = CompressorParams(enabled = true, thresholdDb = -20f, ratio = 4f, attackMs = 1f, releaseMs = 2_000f, kneeDb = 0f)
        val c = Compressor(p, fs)
        val n = 96_000
        val a = 10.0.pow(-6.0 / 20)
        val x = FloatArray(n) { (a * sin(2 * PI * 440 * it / fs)).toFloat() }
        c.process(x, n)
        var peak = 0.0
        for (i in n / 2 until n) peak = max(peak, abs(x[i].toDouble()))
        assertEquals(-16.5, db(peak), 0.6)
        assertTrue(c.lastReductionDb in 9.0..11.0)
        // makeup gain adds on top
        val c2 = Compressor(p.copy(makeupDb = 6f), fs)
        val y = FloatArray(n) { (a * sin(2 * PI * 440 * it / fs)).toFloat() }
        c2.process(y, n)
        var peak2 = 0.0
        for (i in n / 2 until n) peak2 = max(peak2, abs(y[i].toDouble()))
        assertEquals(db(peak) + 6.0, db(peak2), 0.1)
    }

    @Test
    fun quietSignalPassesCompressorUntouchedInLevel() {
        val p = CompressorParams(enabled = true, thresholdDb = -10f, ratio = 8f, kneeDb = 0f)
        val g = measuredGainDb(1_000.0) { x, n -> Compressor(p, fs).process(x, n) } // 0.25 = -12 dBFS
        assertEquals(0.0, g, 0.01)
    }

    @Test
    fun limiterNeverExceedsCeiling() {
        val random = Random(131)
        val lim = Limiter(LimiterParams(enabled = true, ceilingDb = -1f, releaseMs = 50f), fs)
        val ceiling = 10.0.pow(-1.0 / 20)
        repeat(20) {
            val x = FloatArray(4_800) { (random.nextDouble(-3.0, 3.0) * sin(it * 0.01)).toFloat() }
            lim.process(x, x.size)
            assertTrue(x.all { abs(it.toDouble()) <= ceiling + 1e-6 })
        }
    }

    @Test
    fun limiterTurnsDownInsteadOfClipping() {
        // A sine 6 dB over the ceiling must come out as a smaller sine, not
        // as a wave flattened at the ceiling: compare with the best-fitting
        // scaled sine (a zero-latency limiter may dent each peak slightly).
        val lim = Limiter(LimiterParams(enabled = true, ceilingDb = -6f, releaseMs = 200f), fs)
        val n = 48_000
        val input = FloatArray(n) { (sin(2 * PI * 200 * it / fs)).toFloat() }
        val x = input.copyOf()
        lim.process(x, n)
        var xy = 0.0; var xx = 0.0
        for (i in n / 2 until n) { xy += x[i].toDouble() * input[i]; xx += input[i].toDouble() * input[i] }
        val k = xy / xx
        var err = 0.0
        for (i in n / 2 until n) err = max(err, abs(x[i] - k * input[i]))
        assertTrue("shape error ${err / k}", err / k < 0.03)
    }

    @Test
    fun limiterLeavesQuietSignalAloneAndRecovers() {
        val lim = Limiter(LimiterParams(enabled = true, ceilingDb = -1f, releaseMs = 10f), fs)
        val loud = FloatArray(100) { 1f }
        lim.process(loud, 100)
        val quiet = FloatArray(48_000) { 0.1f }
        lim.process(quiet, quiet.size)
        assertEquals(0.1f, quiet.last(), 1e-6f)          // gain back to unity
        val fresh = FloatArray(1_000) { (0.5 * sin(it * 0.05)).toFloat() }
        val copy = fresh.copyOf()
        Limiter(LimiterParams(enabled = true), fs).process(fresh, fresh.size)
        assertArrayEquals(copy, fresh, 0f)
    }

    @Test
    fun processorRebuildsChainWhenParamsChange() {
        val proc = EffectsProcessor(listOf(TrackEffects(eq = EqParams(enabled = true, midGainDb = 6f))))
        val a = measuredGainDb(1_000.0) { x, n -> proc.process(0, x, n) }
        assertEquals(6.0, a, 0.15)
        proc.update(listOf(TrackEffects(eq = EqParams(enabled = true, midGainDb = -6f))))
        val b = measuredGainDb(1_000.0) { x, n -> proc.process(0, x, n) }
        assertEquals(-6.0, b, 0.15)
    }

    @Test
    fun effectsEncodingRoundTripAndGarbage() {
        val fx = TrackEffects(
            EqParams(true, true, 95f, 3f, 150f, -4.5f, 2_200f, 1.7f, 2f, 9_000f),
            CompressorParams(true, -24f, 4.5f, 3f, 250f, 8f, 5f),
            LimiterParams(true, -0.5f, 40f)
        )
        assertEquals(fx, TrackEffects.decode(fx.encode()))
        assertEquals(TrackEffects(), TrackEffects.decode(null))
        assertEquals(TrackEffects(), TrackEffects.decode("1,2,3"))
        val weird = TrackEffects.decode(List(20) { "NaN" }.joinToString(","))
        assertEquals(TrackEffects(), weird)
        val spec = ProjectSpec(listOf(TrackSpec("u", "n", TrackMix(), fx)), 0)
        assertEquals(spec, ProjectSpec.decode(spec.encode()))
        // v1 line without effects still loads
        val old = ProjectSpec.decode("volt1-project 1\nactive 0\ntrack u\tn\t0.0\t0.0\t0\t0\n")
        assertEquals(TrackEffects(), old.tracks.single().fx)
    }

    @Test
    fun logSliderMapping() {
        assertEquals(20f, EffectsMath.logSlider(0, 200, 20f, 400f), 1e-4f)
        assertEquals(400f, EffectsMath.logSlider(200, 200, 20f, 400f), 1e-3f)
        for (p in 0..200) assertEquals(p, EffectsMath.logPosition(EffectsMath.logSlider(p, 200, 20f, 400f), 200, 20f, 400f))
    }
}
