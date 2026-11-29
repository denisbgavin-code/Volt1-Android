package com.volt1.recorder

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/*
 * Android-free effects, written from public, well-known algorithms:
 *  - Biquad filters: R. Bristow-Johnson, "Cookbook formulae for audio EQ
 *    biquad filter coefficients" (Audio EQ Cookbook).
 *  - Compressor: feed-forward, log-domain gain computer with soft knee and
 *    smooth branching peak detector (Giannoulis, Massberg, Reiss, "Digital
 *    Dynamic Range Compressor Design - A Tutorial and Analysis", JAES 2012).
 *  - Limiter: zero-latency safety limiter, instant attack + exponential
 *    release, so the output never exceeds the ceiling and stays aligned
 *    with the other tracks.
 * A disabled effect does not touch the samples at all (bit-exact).
 */

data class EqParams(
    val enabled: Boolean = false,
    val highPass: Boolean = false,
    val highPassHz: Float = 80f,
    val lowGainDb: Float = 0f,
    val lowHz: Float = 120f,
    val midGainDb: Float = 0f,
    val midHz: Float = 1_000f,
    val midQ: Float = 1f,
    val highGainDb: Float = 0f,
    val highHz: Float = 8_000f
)

data class CompressorParams(
    val enabled: Boolean = false,
    val thresholdDb: Float = -18f,
    val ratio: Float = 3f,
    val attackMs: Float = 10f,
    val releaseMs: Float = 120f,
    val kneeDb: Float = 6f,
    val makeupDb: Float = 0f
)

data class LimiterParams(
    val enabled: Boolean = false,
    val ceilingDb: Float = -1f,
    val releaseMs: Float = 60f
)

data class TrackEffects(
    val eq: EqParams = EqParams(),
    val compressor: CompressorParams = CompressorParams(),
    val limiter: LimiterParams = LimiterParams()
) {
    val anyEnabled: Boolean get() = eq.enabled || compressor.enabled || limiter.enabled

    /** Compact single-line form for the project file. */
    fun encode(): String = listOf(
        b(eq.enabled), b(eq.highPass), eq.highPassHz, eq.lowGainDb, eq.lowHz, eq.midGainDb, eq.midHz, eq.midQ,
        eq.highGainDb, eq.highHz,
        b(compressor.enabled), compressor.thresholdDb, compressor.ratio, compressor.attackMs,
        compressor.releaseMs, compressor.kneeDb, compressor.makeupDb,
        b(limiter.enabled), limiter.ceilingDb, limiter.releaseMs
    ).joinToString(",")

    companion object {
        private fun b(v: Boolean) = if (v) 1 else 0

        fun decode(text: String?): TrackEffects {
            val f = text?.split(',') ?: return TrackEffects()
            if (f.size < 20) return TrackEffects()
            fun fl(i: Int, def: Float, lo: Float, hi: Float) =
                (f[i].toFloatOrNull()?.takeIf { it.isFinite() } ?: def).coerceIn(lo, hi)
            fun bo(i: Int) = f[i] == "1"
            return TrackEffects(
                EqParams(
                    bo(0), bo(1), fl(2, 80f, 20f, 500f), fl(3, 0f, -15f, 15f), fl(4, 120f, 40f, 500f),
                    fl(5, 0f, -15f, 15f), fl(6, 1000f, 100f, 10_000f), fl(7, 1f, 0.2f, 8f),
                    fl(8, 0f, -15f, 15f), fl(9, 8000f, 2000f, 18_000f)
                ),
                CompressorParams(
                    bo(10), fl(11, -18f, -60f, 0f), fl(12, 3f, 1f, 20f), fl(13, 10f, 0.1f, 200f),
                    fl(14, 120f, 5f, 2000f), fl(15, 6f, 0f, 24f), fl(16, 0f, -12f, 24f)
                ),
                LimiterParams(bo(17), fl(18, -1f, -24f, 0f), fl(19, 60f, 5f, 1000f))
            )
        }
    }
}

/** Transposed direct form II biquad in double precision. */
class Biquad {
    private var b0 = 1.0
    private var b1 = 0.0
    private var b2 = 0.0
    private var a1 = 0.0
    private var a2 = 0.0
    private var z1 = 0.0
    private var z2 = 0.0

    fun set(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) {
        this.b0 = b0 / a0; this.b1 = b1 / a0; this.b2 = b2 / a0
        this.a1 = a1 / a0; this.a2 = a2 / a0
    }

    fun reset() { z1 = 0.0; z2 = 0.0 }

    fun process(x: Double): Double {
        val y = b0 * x + z1
        z1 = b1 * x - a1 * y + z2
        z2 = b2 * x - a2 * y
        return y
    }

    /** |H(e^jw)| at [hz] (for tests and display). */
    fun magnitude(hz: Double, sampleRate: Double): Double {
        val w = 2 * PI * hz / sampleRate
        val cr = cos(w); val ci = -sin(w); val c2r = cos(2 * w); val c2i = -sin(2 * w)
        val nr = b0 + b1 * cr + b2 * c2r; val ni = b1 * ci + b2 * c2i
        val dr = 1 + a1 * cr + a2 * c2r; val di = a1 * ci + a2 * c2i
        return sqrt((nr * nr + ni * ni) / (dr * dr + di * di))
    }

    companion object {
        private fun omega(hz: Double, fs: Double) = 2 * PI * (hz.coerceIn(1.0, fs * 0.49)) / fs

        fun highPass(hz: Double, q: Double, fs: Double) = Biquad().apply {
            val w = omega(hz, fs); val alpha = sin(w) / (2 * q); val c = cos(w)
            set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha)
        }

        fun peaking(hz: Double, q: Double, gainDb: Double, fs: Double) = Biquad().apply {
            val a = 10.0.pow(gainDb / 40); val w = omega(hz, fs); val alpha = sin(w) / (2 * q); val c = cos(w)
            set(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a)
        }

        /** Shelf slope S = 1. */
        fun lowShelf(hz: Double, gainDb: Double, fs: Double) = Biquad().apply {
            val a = 10.0.pow(gainDb / 40); val w = omega(hz, fs); val c = cos(w); val s = sin(w)
            val alpha = s / 2 * sqrt(2.0); val sq = 2 * sqrt(a) * alpha
            set(
                a * ((a + 1) - (a - 1) * c + sq), 2 * a * ((a - 1) - (a + 1) * c), a * ((a + 1) - (a - 1) * c - sq),
                (a + 1) + (a - 1) * c + sq, -2 * ((a - 1) + (a + 1) * c), (a + 1) + (a - 1) * c - sq
            )
        }

        fun highShelf(hz: Double, gainDb: Double, fs: Double) = Biquad().apply {
            val a = 10.0.pow(gainDb / 40); val w = omega(hz, fs); val c = cos(w); val s = sin(w)
            val alpha = s / 2 * sqrt(2.0); val sq = 2 * sqrt(a) * alpha
            set(
                a * ((a + 1) + (a - 1) * c + sq), -2 * a * ((a - 1) + (a + 1) * c), a * ((a + 1) + (a - 1) * c - sq),
                (a + 1) - (a - 1) * c + sq, 2 * ((a - 1) - (a + 1) * c), (a + 1) - (a - 1) * c - sq
            )
        }
    }
}

/** 4-band EQ: optional 12 dB/oct high-pass, low shelf, bell, high shelf. */
class Equalizer(params: EqParams, private val fs: Double) {
    private val stages: List<Biquad>

    init {
        val list = ArrayList<Biquad>()
        if (params.highPass) list += Biquad.highPass(params.highPassHz.toDouble(), 0.7071, fs)
        if (params.lowGainDb != 0f) list += Biquad.lowShelf(params.lowHz.toDouble(), params.lowGainDb.toDouble(), fs)
        if (params.midGainDb != 0f) list += Biquad.peaking(params.midHz.toDouble(), params.midQ.toDouble(), params.midGainDb.toDouble(), fs)
        if (params.highGainDb != 0f) list += Biquad.highShelf(params.highHz.toDouble(), params.highGainDb.toDouble(), fs)
        stages = list
    }

    val isIdentity: Boolean get() = stages.isEmpty()

    fun process(samples: FloatArray, count: Int) {
        if (stages.isEmpty()) return
        for (i in 0 until count) {
            var x = samples[i].toDouble()
            for (s in stages) x = s.process(x)
            samples[i] = x.toFloat()
        }
    }

    fun magnitude(hz: Double): Double = stages.fold(1.0) { acc, s -> acc * s.magnitude(hz, fs) }
}

class Compressor(private val p: CompressorParams, fs: Double) {
    private val attack = coefficient(p.attackMs, fs)
    private val release = coefficient(p.releaseMs, fs)
    private val makeup = 10.0.pow(p.makeupDb / 20.0)
    private var envelopeDb = 0.0 // gain reduction (>= 0 dB) after smoothing

    var lastReductionDb = 0.0
        private set

    fun process(samples: FloatArray, count: Int) {
        var maxReduction = 0.0
        for (i in 0 until count) {
            val x = samples[i].toDouble()
            val levelDb = if (x == 0.0) -200.0 else 20 * log10(abs(x))
            val target = levelDb - staticCurve(levelDb, p)
            val coef = if (target > envelopeDb) attack else release
            envelopeDb = coef * envelopeDb + (1 - coef) * target
            maxReduction = max(maxReduction, envelopeDb)
            samples[i] = (x * 10.0.pow(-envelopeDb / 20.0) * makeup).toFloat()
        }
        lastReductionDb = maxReduction
    }

    companion object {
        fun coefficient(ms: Float, fs: Double): Double =
            exp(-1.0 / (max(ms.toDouble(), 0.01) * 0.001 * fs))

        /** Output level (dB) for a steady input level (dB): soft-knee curve. */
        fun staticCurve(inputDb: Double, p: CompressorParams): Double {
            val t = p.thresholdDb.toDouble()
            val r = p.ratio.toDouble().coerceAtLeast(1.0)
            val w = p.kneeDb.toDouble()
            val over = inputDb - t
            return when {
                2 * over < -w -> inputDb
                w > 0 && 2 * abs(over) <= w -> inputDb + (1 / r - 1) * (over + w / 2).pow(2) / (2 * w)
                else -> t + over / r
            }
        }
    }
}

class Limiter(p: LimiterParams, fs: Double) {
    private val ceiling = 10.0.pow(p.ceilingDb / 20.0)
    private val release = Compressor.coefficient(p.releaseMs, fs)
    private var gain = 1.0

    fun process(samples: FloatArray, count: Int) {
        for (i in 0 until count) {
            val x = samples[i].toDouble()
            val a = abs(x)
            val target = if (a > ceiling) ceiling / a else 1.0
            gain = if (target < gain) target else target - (target - gain) * release
            var y = x * gain
            if (abs(y) > ceiling) y = if (y > 0) ceiling else -ceiling // float safety
            samples[i] = y.toFloat()
        }
    }
}

/** Effect chain of one track: EQ -> compressor -> limiter. */
class EffectChain(val params: TrackEffects, fs: Double = 48_000.0) {
    private val eq = if (params.eq.enabled) Equalizer(params.eq, fs).takeUnless { it.isIdentity } else null
    private val comp = if (params.compressor.enabled) Compressor(params.compressor, fs) else null
    private val lim = if (params.limiter.enabled) Limiter(params.limiter, fs) else null

    val gainReductionDb: Double get() = comp?.lastReductionDb ?: 0.0

    fun process(samples: FloatArray, count: Int) {
        eq?.process(samples, count)
        comp?.process(samples, count)
        lim?.process(samples, count)
    }
}

/**
 * [BlockProcessor] for playback and mixdown. Parameters may be replaced
 * while playing (rebuilds that track's chain, resetting its filter state).
 */
class EffectsProcessor(initial: List<TrackEffects>, private val fs: Double = 48_000.0) : BlockProcessor {
    @Volatile
    private var params: List<TrackEffects> = initial
    private var chains: Array<EffectChain?> = arrayOfNulls(initial.size)

    fun update(value: List<TrackEffects>) {
        params = value
    }

    override fun process(track: Int, samples: FloatArray, frames: Int) {
        val p = params.getOrNull(track) ?: return
        if (!p.anyEnabled) return
        if (track >= chains.size) chains = chains.copyOf(track + 1)
        var chain = chains[track]
        if (chain == null || chain.params != p) {
            chain = EffectChain(p, fs)
            chains[track] = chain
        }
        chain.process(samples, frames)
    }
}

/** dB helpers shared by the effects UI. */
object EffectsMath {
    fun logSlider(position: Int, steps: Int, min: Float, max: Float): Float =
        (min * (max / min).toDouble().pow(position.toDouble() / steps)).toFloat()

    fun logPosition(value: Float, steps: Int, min: Float, max: Float): Int =
        (ln(value.coerceIn(min, max).toDouble() / min) / ln(max.toDouble() / min) * steps).let { kotlin.math.round(it).toInt() }
}
