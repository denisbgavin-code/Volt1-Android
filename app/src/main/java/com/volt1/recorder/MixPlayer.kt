package com.volt1.recorder

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.max
import kotlin.math.min

/**
 * Multitrack playback: mixes up to [Mixer.MAX_TRACKS] mono PCM24 files into
 * a stereo float AudioTrack. A single centred track at 0 dB is bit-exact
 * (24-bit fits a float mantissa). Gains can change while playing; each
 * track's post-fader peak feeds [meters].
 *
 * Each play() runs on its own worker that owns its own AudioTrack; stop()
 * only signals and interrupts the current one, so a finishing worker can
 * never release the track of the playback that replaced it.
 */
class MixPlayer {

    private var stopFlag = AtomicBoolean(true)

    // Guarded by this: the track of the current (latest) playback only.
    private var activeTrack: AudioTrack? = null

    @Volatile
    private var gains: MixGains = MixGains(FloatArray(0), FloatArray(0))

    @Volatile
    var processor: BlockProcessor? = null

    /** Post-fader peaks per source index, drained by the UI. */
    val meters = Array(Mixer.MAX_TRACKS) { LevelMeter.Accumulator() }
    val masterMeter = LevelMeter.Accumulator()

    /** Takes effect from the next ~21 ms block. */
    fun setGains(value: MixGains) {
        gains = value
    }

    @Synchronized
    fun play(
        context: Context,
        sources: List<WavInfo>,
        offsets: List<Long>,
        mixGains: MixGains,
        startFrame: Long,
        endFrameExclusive: Long,
        onProgress: (Long) -> Unit,
        onFinished: (String?) -> Unit
    ) {
        stop()
        require(offsets.size == sources.size)
        require(sources.size == mixGains.size && sources.isNotEmpty())
        gains = mixGains
        meters.forEach { it.reset() }
        masterMeter.reset()

        val localStop = AtomicBoolean(false)
        stopFlag = localStop

        Thread(
            {
                var track: AudioTrack? = null
                var errorMessage: String? = null

                try {
                    track = createTrack()
                    if (!publishTrack(localStop, track)) return@Thread

                    playRange(context, sources, offsets, track, startFrame, endFrameExclusive, localStop, onProgress)
                } catch (t: Throwable) {
                    errorMessage = t.message ?: t.javaClass.simpleName
                } finally {
                    if (track != null) {
                        clearTrack(track)
                        runCatching {
                            if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.stop()
                        }
                        runCatching { track.flush() }
                        runCatching { track.release() }
                    }
                    if (!localStop.get()) onFinished(errorMessage)
                }
            },
            "Volt1-Mix-Playback"
        ).start()
    }

    @Synchronized
    fun stop() {
        stopFlag.set(true)
        val track = activeTrack
        activeTrack = null
        // pause() interrupts a blocking write(); flush() drops queued audio.
        runCatching { track?.pause() }
        runCatching { track?.flush() }
    }

    @Synchronized
    private fun publishTrack(localStop: AtomicBoolean, track: AudioTrack): Boolean {
        if (localStop.get()) return false
        activeTrack = track
        return true
    }

    @Synchronized
    private fun clearTrack(track: AudioTrack) {
        if (activeTrack === track) activeTrack = null
    }

    private fun createTrack(): AudioTrack {
        val minBuffer = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT
        )
        if (minBuffer <= 0) error("Android не поддерживает float playback")

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(PlaybackMath.alignUp(max(minBuffer * 2, 96 * 1024), STEREO_FLOAT_FRAME))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        if (track.state != AudioTrack.STATE_INITIALIZED) {
            runCatching { track.release() }
            error("AudioTrack не инициализирован")
        }
        return track
    }

    private fun playRange(
        context: Context,
        sources: List<WavInfo>,
        offsets: List<Long>,
        track: AudioTrack,
        startFrame: Long,
        endFrameExclusive: Long,
        stop: AtomicBoolean,
        onProgress: (Long) -> Unit
    ) {
        sources.forEach { WavFile.validateEditable(it) }
        val start = startFrame.coerceAtLeast(0L)
        val end = endFrameExclusive.coerceAtLeast(start + 1L)
        val rangeFrames = end - start

        fun report(played: Long) = onProgress(start + played.coerceIn(0L, rangeFrames))

        val descriptors = ArrayList<ParcelFileDescriptor>()
        val inputs = ArrayList<FileInputStream>()
        try {
            for (s in sources) {
                val pfd = context.contentResolver.openFileDescriptor(s.uri, "r")
                    ?: error("Не удалось открыть ${s.displayName}")
                descriptors += pfd
                inputs += FileInputStream(pfd.fileDescriptor)
            }
            val channels = inputs.map { it.channel }

            val bytes = ByteArray(CHUNK_FRAMES * 3)
            val samples = FloatArray(CHUNK_FRAMES)
            val mix = FloatArray(CHUNK_FRAMES * 2)

            report(0L)
            track.play()

            var position = start
            while (position < end && !stop.get()) {
                val frames = min(CHUNK_FRAMES.toLong(), end - position).toInt()
                mix.fill(0f, 0, frames * 2)
                val g = gains
                val proc = processor

                for (i in sources.indices) {
                    val gl = g.left.getOrElse(i) { 0f }
                    val gr = g.right.getOrElse(i) { 0f }
                    val layout = sources[i].layout
                    val o = TimelineMath.overlap(position, frames, offsets[i], layout.totalFrames)
                    if (o.isEmpty) {
                        meters[i].onBlock(0f, 0)
                        continue
                    }
                    readFullyAt(channels[i], ByteBuffer.wrap(bytes, 0, o.count * 3), layout.frameOffset(o.fileStart))
                    Mixer.decodeToFloat(bytes, o.count, samples)
                    proc?.process(i, samples, o.count)
                    val peak = Mixer.accumulate(samples, o.count, gl, gr, mix, o.destination)
                    meters[i].onBlock(peak.coerceAtMost(1f), if (peak >= 1f) 1 else 0)
                }
                proc?.processMaster(mix, frames)

                var masterPeak = 0f
                for (k in 0 until frames * 2) masterPeak = max(masterPeak, kotlin.math.abs(mix[k]))
                masterMeter.onBlock(masterPeak.coerceAtMost(1f), if (masterPeak >= 1f) 1 else 0)

                var offset = 0
                val total = frames * 2
                while (offset < total && !stop.get()) {
                    val written = track.write(mix, offset, total - offset, AudioTrack.WRITE_BLOCKING)
                    if (written < 0) error("AudioTrack.write(): $written")
                    offset += written
                    report(presentedFrames(track))
                }
                position += frames
            }

            if (!stop.get()) awaitDrain(track, rangeFrames, stop, ::report)
        } finally {
            inputs.forEach { runCatching { it.close() } }
            descriptors.forEach { runCatching { it.close() } }
        }
    }

    /**
     * Waits until every written frame has been played. A streaming track
     * that never filled its buffer does not start and the last partial
     * period may never be mixed; if the head stops advancing, stop() forces
     * the remaining frames out and progress is then estimated by the clock.
     */
    private fun awaitDrain(
        track: AudioTrack,
        rangeFrames: Long,
        stop: AtomicBoolean,
        report: (Long) -> Unit
    ) {
        var lastHead = -1L
        var lastChange = SystemClock.elapsedRealtime()

        while (!stop.get()) {
            val head = headFrames(track).coerceAtMost(rangeFrames)
            report(presentedFrames(track).coerceAtMost(rangeFrames))
            if (head >= rangeFrames) return

            val now = SystemClock.elapsedRealtime()
            if (head != lastHead) {
                lastHead = head
                lastChange = now
            } else if (now - lastChange >= STALL_TIMEOUT_MS) {
                runCatching { track.stop() }
                val drainStart = SystemClock.elapsedRealtime()
                val drainMs = PlaybackMath.framesToMs(rangeFrames - head, SAMPLE_RATE) + DRAIN_MARGIN_MS
                while (!stop.get()) {
                    val elapsed = SystemClock.elapsedRealtime() - drainStart
                    if (elapsed >= drainMs) break
                    report((head + elapsed * SAMPLE_RATE / 1000L).coerceAtMost(rangeFrames))
                    SystemClock.sleep(PROGRESS_POLL_MS)
                }
                if (!stop.get()) report(rangeFrames)
                return
            }
            SystemClock.sleep(PROGRESS_POLL_MS)
        }
    }

    private fun headFrames(track: AudioTrack): Long =
        track.playbackHeadPosition.toLong() and 0xffffffffL

    /** Frame audible now (getTimestamp, latency compensated), else head. */
    private fun presentedFrames(track: AudioTrack): Long {
        val timestamp = AudioTimestamp()
        val ok = runCatching { track.getTimestamp(timestamp) }.getOrDefault(false)
        if (!ok || timestamp.nanoTime <= 0L) return headFrames(track)
        val since = (System.nanoTime() - timestamp.nanoTime).coerceAtLeast(0L)
        return PlaybackMath.presentedFrame(timestamp.framePosition, since, SAMPLE_RATE)
    }

    companion object {
        const val SAMPLE_RATE = 48_000
        private const val STEREO_FLOAT_FRAME = 8
        private const val CHUNK_FRAMES = 1_024
        private const val PROGRESS_POLL_MS = 20L
        private const val STALL_TIMEOUT_MS = 300L
        private const val DRAIN_MARGIN_MS = 50L
    }
}
