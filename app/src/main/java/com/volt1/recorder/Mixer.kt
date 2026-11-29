package com.volt1.recorder

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToLong

/** Mixer settings of one track. */
data class TrackMix(
    val gainDb: Float = 0f,
    val pan: Float = 0f,
    val mute: Boolean = false,
    val solo: Boolean = false
)

/** Per-track output gains for the left and right channel. */
class MixGains(val left: FloatArray, val right: FloatArray) {
    val size: Int get() = left.size
}

/**
 * Android-free mixing rules.
 *
 * Pan uses a 0 dB balance law (centre = unity on both sides, the opposite
 * side is attenuated linearly), so a single centred track at 0 dB is
 * reproduced bit-exactly, which this recorder cares about.
 */
object Mixer {

    const val MAX_TRACKS = 4
    const val MIN_GAIN_DB = -60f
    const val MAX_GAIN_DB = 6f

    /** dB -> linear; the bottom of the fader range is silence. */
    fun dbToGain(db: Float): Float =
        if (db <= MIN_GAIN_DB) 0f else 10.0.pow(db.coerceAtMost(MAX_GAIN_DB) / 20.0).toFloat()

    fun panLeft(pan: Float): Float = if (pan <= 0f) 1f else 1f - pan.coerceAtMost(1f)
    fun panRight(pan: Float): Float = if (pan >= 0f) 1f else 1f + pan.coerceAtLeast(-1f)

    /** Mute always wins; when any track is soloed only soloed tracks play. */
    fun audible(tracks: List<TrackMix>): BooleanArray {
        val anySolo = tracks.any { it.solo }
        return BooleanArray(tracks.size) { i ->
            val t = tracks[i]
            !t.mute && (!anySolo || t.solo)
        }
    }

    fun gains(tracks: List<TrackMix>): MixGains {
        val audible = audible(tracks)
        val left = FloatArray(tracks.size)
        val right = FloatArray(tracks.size)
        tracks.forEachIndexed { i, t ->
            if (audible[i]) {
                val g = dbToGain(t.gainDb)
                left[i] = g * panLeft(t.pan)
                right[i] = g * panRight(t.pan)
            }
        }
        return MixGains(left, right)
    }

    /**
     * Adds [frames] samples of one track (full-scale = 1.0) into the
     * interleaved stereo [out] and returns the post-fader peak.
     */
    fun accumulate(
        input: FloatArray,
        frames: Int,
        gainLeft: Float,
        gainRight: Float,
        out: FloatArray
    ): Float {
        var peak = 0f
        val g = max(gainLeft, gainRight)
        for (i in 0 until frames) {
            val s = input[i]
            out[2 * i] += s * gainLeft
            out[2 * i + 1] += s * gainRight
            val m = abs(s * g)
            if (m > peak) peak = m
        }
        return peak
    }

    /** Mono PCM24 bytes -> float, full scale 2^23 (exact for 24-bit). */
    fun decodeToFloat(bytes: ByteArray, frames: Int, out: FloatArray) {
        for (i in 0 until frames) out[i] = Pcm24.decode(bytes, i * 3) / FULL_SCALE
    }

    /** Float -> PCM24 with rounding and clipping; returns clipped count. */
    fun encodeFromFloat(input: FloatArray, count: Int, out: ByteArray): Int {
        var clipped = 0
        for (i in 0 until count) {
            val v = (input[i].toDouble() * FULL_SCALE).roundToLong()
            val c = v.coerceIn(Pcm24.MIN_VALUE.toLong(), Pcm24.MAX_VALUE.toLong())
            if (c != v) clipped++
            Pcm24.encode(c.toInt(), out, i * 3)
        }
        return clipped
    }

    const val FULL_SCALE = 8_388_608f
}

/** Android-free mapping of the track volume fader. */
object FaderMath {
    /** 0.5 dB steps from -60 (= off) to +6 dB. */
    const val STEPS = 132

    fun progressToDb(progress: Int): Float =
        Mixer.MIN_GAIN_DB + progress.coerceIn(0, STEPS) * 0.5f

    fun dbToProgress(db: Float): Int =
        ((db.coerceIn(Mixer.MIN_GAIN_DB, Mixer.MAX_GAIN_DB) - Mixer.MIN_GAIN_DB) / 0.5f).let { kotlin.math.round(it).toInt() }

    fun formatDb(db: Float): String =
        if (db <= Mixer.MIN_GAIN_DB) "−∞" else String.format(java.util.Locale.US, "%+.1f", db)
}
