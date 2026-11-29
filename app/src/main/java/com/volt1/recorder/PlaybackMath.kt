package com.volt1.recorder

/** Android-free arithmetic used by [MixPlayer]. */
object PlaybackMath {

    fun alignUp(value: Int, alignment: Int): Int {
        require(alignment > 0)
        val remainder = value % alignment
        return if (remainder == 0) value else value + alignment - remainder
    }

    /** Frame position extrapolated [sinceNanos] past a timestamp. */
    fun presentedFrame(framePosition: Long, sinceNanos: Long, sampleRate: Int): Long =
        (framePosition + sinceNanos.coerceAtLeast(0L) * sampleRate / 1_000_000_000L).coerceAtLeast(0L)

    fun framesToMs(frames: Long, sampleRate: Int): Long =
        if (sampleRate <= 0 || frames <= 0L) 0L else (frames * 1000L + sampleRate - 1) / sampleRate

    /** Absolute timeline position (0..1) of [playedFrames] into a selection. */
    fun progress(
        selectionStart: Long,
        playedFrames: Long,
        selectionFrames: Long,
        totalFrames: Long
    ): Float {
        if (totalFrames <= 0L) return 0f
        val absolute = selectionStart + playedFrames.coerceIn(0L, selectionFrames)
        return (absolute.toDouble() / totalFrames.toDouble()).toFloat().coerceIn(0f, 1f)
    }
}
