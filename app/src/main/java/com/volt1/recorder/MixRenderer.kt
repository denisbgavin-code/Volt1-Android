package com.volt1.recorder

import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import kotlin.math.max
import kotlin.math.min

/** One input of a mixdown: an open mono PCM24/48 file and its layout. */
class MixSource(val channel: FileChannel, val layout: WavLayout, val offset: Long = 0L)

/** Result of a mixdown. */
data class MixStats(val frames: Long, val clippedSamples: Long, val peak: Float)

/**
 * Android-free offline mixdown: sums all sources with their gains into
 * interleaved stereo PCM24, as long as the longest audible source.
 */
object MixRenderer {

    const val BLOCK_FRAMES = 4_096

    fun render(
        sources: List<MixSource>,
        gains: MixGains,
        sink: PcmSink,
        processor: BlockProcessor? = null
    ): MixStats {
        require(sources.size == gains.size)
        sources.forEach { WavEdit.validateEditable(it.layout) }

        val total = sources.indices
            .filter { gains.left[it] != 0f || gains.right[it] != 0f }
            .maxOfOrNull { sources[it].offset + sources[it].layout.totalFrames } ?: 0L
        if (total <= 0L) error("Нет звучащих дорожек для сведения")

        val bytes = ByteArray(BLOCK_FRAMES * 3)
        val samples = FloatArray(BLOCK_FRAMES)
        val mix = FloatArray(BLOCK_FRAMES * 2)
        val out = ByteArray(BLOCK_FRAMES * 2 * 3)
        val outBuffer = ByteBuffer.wrap(out)

        var position = 0L
        var clipped = 0L
        var peak = 0f

        while (position < total) {
            val frames = min(BLOCK_FRAMES.toLong(), total - position).toInt()
            mix.fill(0f, 0, frames * 2)

            sources.forEachIndexed { i, src ->
                val gl = gains.left[i]
                val gr = gains.right[i]
                if (gl == 0f && gr == 0f) return@forEachIndexed
                val o = TimelineMath.overlap(position, frames, src.offset, src.layout.totalFrames)
                if (o.isEmpty) return@forEachIndexed
                readFullyAt(src.channel, ByteBuffer.wrap(bytes, 0, o.count * 3), src.layout.frameOffset(o.fileStart))
                Mixer.decodeToFloat(bytes, o.count, samples)
                processor?.process(i, samples, o.count)
                Mixer.accumulate(samples, o.count, gl, gr, mix, o.destination)
            }
            processor?.processMaster(mix, frames)

            for (k in 0 until frames * 2) peak = max(peak, kotlin.math.abs(mix[k]))
            clipped += Mixer.encodeFromFloat(mix, frames * 2, out)
            sink.write(outBuffer, frames * 6)
            position += frames
        }
        return MixStats(total, clipped, peak)
    }
}

/** Hook for per-track and master processing (effects), used by both paths. */
interface BlockProcessor {
    fun process(track: Int, samples: FloatArray, frames: Int)
    fun processMaster(interleaved: FloatArray, frames: Int) {}
}
