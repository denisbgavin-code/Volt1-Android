package com.volt1.recorder

import java.util.Locale
import kotlin.math.ceil
import kotlin.math.floor

/**
 * Android-free mapping from UI timeline fractions to sample frames.
 *
 * Computed in Double: Long * Float is evaluated in Float, whose 24-bit
 * mantissa cannot address every frame once a file exceeds 2^24 frames
 * (~5.8 min at 48 kHz) and would shift edit points by whole frames.
 */
object SelectionMath {

    fun cursorFrame(totalFrames: Long, position: Float): Long {
        if (totalFrames <= 0L) return 0L
        return floor(totalFrames.toDouble() * position.toDouble())
            .toLong()
            .coerceIn(0L, totalFrames - 1L)
    }

    /** A selection narrower than the whole track (0..1 means "none"). */
    fun hasRange(selectionStart: Float, selectionEnd: Float): Boolean =
        selectionEnd - selectionStart in 0.0005f..0.9995f

    /** A tap at [position] outside an existing selection clears it. */
    fun tapClearsSelection(position: Float, selectionStart: Float, selectionEnd: Float): Boolean =
        hasRange(selectionStart, selectionEnd) &&
            (position < selectionStart || position > selectionEnd)

    /** Non-empty [start, end) covering the selection fractions. */
    fun selectedFrames(
        totalFrames: Long,
        selectionStart: Float,
        selectionEnd: Float
    ): Pair<Long, Long> {
        require(totalFrames > 0L) { "Пустой WAV" }

        val start = floor(totalFrames.toDouble() * selectionStart.toDouble())
            .toLong()
            .coerceIn(0L, totalFrames - 1L)

        val end = ceil(totalFrames.toDouble() * selectionEnd.toDouble())
            .toLong()
            .coerceIn(start + 1L, totalFrames)

        return start to end
    }
}

object TimeFormat {

    /** HH:MM:SS.t */
    fun duration(elapsedMs: Long, locale: Locale = Locale.getDefault()): String {
        val safe = elapsedMs.coerceAtLeast(0L)
        val totalSeconds = safe / 1000L
        return String.format(
            locale,
            "%02d:%02d:%02d.%01d",
            totalSeconds / 3600L,
            (totalSeconds % 3600L) / 60L,
            totalSeconds % 60L,
            (safe % 1000L) / 100L
        )
    }

    /** Held peak and take maximum while recording, e.g. "-12.3 · max -3.1". */
    fun meter(heldDb: Float, maxDb: Float, locale: Locale = Locale.getDefault()): String =
        String.format(locale, "%5.1f · max %5.1f", heldDb.coerceAtLeast(-99.9f), maxDb.coerceAtLeast(-99.9f))

    /** Take maximum after recording, e.g. "max -3.1 dBFS". */
    fun maxPeak(maxDb: Float, locale: Locale = Locale.getDefault()): String =
        String.format(locale, "max %5.1f dBFS", maxDb.coerceAtLeast(-99.9f))

    /** Uses the device locale, as before (e.g. "-12,3 dBFS" in ru). */
    fun peakDb(db: Float, locale: Locale = Locale.getDefault()): String =
        String.format(locale, "%6.1f dBFS", db)
}

/** Where the view should be after an edit that changed the track length. */
data class ViewRestore(
    val visibleStart: Float,
    val visibleEnd: Float,
    val playback: Float
)

/**
 * Android-free mapping of positions across length-changing edits, so the
 * editor can stay at the same place and zoom after Cut / Crop.
 */
object EditMapping {

    /** Frame of the old file -> frame of the file with [start, end) removed. */
    fun afterDelete(frame: Long, start: Long, end: Long): Long = when {
        frame < start -> frame
        frame >= end -> frame - (end - start)
        else -> start
    }

    /** Frame of the old file -> frame of the file that keeps only [start, end). */
    fun afterCrop(frame: Long, start: Long, end: Long): Long =
        (frame - start).coerceIn(0L, end - start)

    /**
     * Keeps the zoom (same number of frames on screen) and moves the window
     * with the audio it showed. [playbackFrame] is already in new frames.
     */
    fun viewport(
        oldTotal: Long,
        newTotal: Long,
        visibleStart: Float,
        visibleEnd: Float,
        playbackFrame: Long,
        map: (Long) -> Long
    ): ViewRestore {
        require(oldTotal > 0L && newTotal > 0L)
        val oldStart = (oldTotal.toDouble() * visibleStart).toLong()
        val oldSpan = (oldTotal.toDouble() * (visibleEnd - visibleStart)).toLong().coerceAtLeast(1L)
        val span = oldSpan.coerceAtMost(newTotal)
        var start = map(oldStart.coerceIn(0L, oldTotal - 1L))

        // Keep the edit point (new playhead) on screen.
        if (playbackFrame < start || playbackFrame > start + span) {
            start = playbackFrame - span / 2
        }
        start = start.coerceIn(0L, newTotal - span)

        val n = newTotal.toDouble()
        return ViewRestore(
            visibleStart = (start / n).toFloat(),
            visibleEnd = ((start + span) / n).toFloat().coerceAtMost(1f),
            playback = (playbackFrame.coerceIn(0L, newTotal) / n).toFloat()
        )
    }
}
