package com.volt1.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.random.Random

class MixerTest {

    @Test
    fun gainLaw() {
        assertEquals(1f, Mixer.dbToGain(0f), 0f)
        assertEquals(0f, Mixer.dbToGain(-60f), 0f)
        assertEquals(10.0.pow(-6.0 / 20).toFloat(), Mixer.dbToGain(-6f), 1e-7f)
        assertEquals(10.0.pow(6.0 / 20).toFloat(), Mixer.dbToGain(20f), 1e-6f) // clamped to +6
    }

    @Test
    fun balancePanKeepsCentreAtUnity() {
        assertEquals(1f, Mixer.panLeft(0f), 0f); assertEquals(1f, Mixer.panRight(0f), 0f)
        assertEquals(1f, Mixer.panLeft(-1f), 0f); assertEquals(0f, Mixer.panRight(-1f), 0f)
        assertEquals(0f, Mixer.panLeft(1f), 0f); assertEquals(1f, Mixer.panRight(1f), 0f)
        assertEquals(0.5f, Mixer.panLeft(0.5f), 0f); assertEquals(1f, Mixer.panRight(0.5f), 0f)
    }

    @Test
    fun muteAndSolo() {
        val t = listOf(TrackMix(), TrackMix(mute = true), TrackMix(), TrackMix())
        assertArrayEquals(booleanArrayOf(true, false, true, true), Mixer.audible(t))
        val solo = listOf(TrackMix(solo = true), TrackMix(), TrackMix(solo = true, mute = true), TrackMix())
        assertArrayEquals(booleanArrayOf(true, false, false, false), Mixer.audible(solo))
        val g = Mixer.gains(solo)
        assertEquals(1f, g.left[0], 0f)
        assertEquals(0f, g.left[1], 0f); assertEquals(0f, g.right[2], 0f)
    }

    @Test
    fun floatRoundTripIsBitExactFor24Bit() {
        val random = Random(120)
        val samples = TestWav.randomSamples(random, 100_000)
        repeat(4) { samples[random.nextInt(samples.size)] = if (it % 2 == 0) Pcm24.MIN_VALUE else Pcm24.MAX_VALUE }
        val bytes = TestWav.encode(samples)
        val f = FloatArray(samples.size)
        Mixer.decodeToFloat(bytes, samples.size, f)
        val back = ByteArray(bytes.size)
        assertEquals(0, Mixer.encodeFromFloat(f, samples.size, back))
        assertArrayEquals(bytes, back)
    }

    @Test
    fun encodeClipsAndCounts() {
        val out = ByteArray(9)
        assertEquals(2, Mixer.encodeFromFloat(floatArrayOf(1.5f, -2f, 0.25f), 3, out))
        assertEquals(Pcm24.MAX_VALUE, Pcm24.decode(out, 0))
        assertEquals(Pcm24.MIN_VALUE, Pcm24.decode(out, 3))
        assertEquals(2_097_152, Pcm24.decode(out, 6))
    }

    @Test
    fun accumulateSumsAndReportsPostFaderPeak() {
        val mix = FloatArray(6)
        val p1 = Mixer.accumulate(floatArrayOf(0.5f, -0.25f, 0f), 3, 1f, 0.5f, mix)
        val p2 = Mixer.accumulate(floatArrayOf(0.1f, 0.1f, 0.1f), 3, 0f, 1f, mix)
        assertEquals(0.5f, p1, 0f)
        assertEquals(0.1f, p2, 1e-7f)
        assertArrayEquals(floatArrayOf(0.5f, 0.35f, -0.25f, -0.025f, 0f, 0.1f), mix, 1e-7f)
    }
}

class MixRendererTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun readStereo(file: File): Pair<IntArray, IntArray> =
        RandomAccessFile(file, "r").use { raf ->
            val layout = WavHeader.parse(raf.channel)
            assertEquals(2, layout.channels)
            val buf = ByteBuffer.allocate(layout.dataSize.toInt())
            readFullyAt(raf.channel, buf, layout.dataOffset)
            val b = buf.array()
            val n = b.size / 6
            IntArray(n) { Pcm24.decode(b, it * 6) } to IntArray(n) { Pcm24.decode(b, it * 6 + 3) }
        }

    private fun render(files: List<File>, mixes: List<TrackMix>): Pair<MixStats, File> {
        val out = tmp.newFile()
        val rafs = files.map { RandomAccessFile(it, "r") }
        try {
            val sources = rafs.map { MixSource(it.channel, WavHeader.parse(it.channel)) }
            var stats: MixStats? = null
            FileWavWriter(out, channels = 2).use { stats = MixRenderer.render(sources, Mixer.gains(mixes), it) }
            return stats!! to out
        } finally {
            rafs.forEach { it.close() }
        }
    }

    @Test
    fun singleCentredTrackIsBitExactOnBothChannels() {
        val samples = TestWav.randomSamples(Random(121), 30_001)
        val (stats, out) = render(listOf(TestWav.write(tmp.newFile(), samples)), listOf(TrackMix()))
        val (l, r) = readStereo(out)
        assertArrayEquals(samples, l)
        assertArrayEquals(samples, r)
        assertEquals(0L, stats.clippedSamples)
        assertEquals(30_001L, stats.frames)
    }

    @Test
    fun mixesWithGainsPanMuteSoloAndLongestLength() {
        val random = Random(122)
        val a = TestWav.randomSamples(random, 20_000, amplitude = 2_000_000)
        val b = TestWav.randomSamples(random, 12_000, amplitude = 2_000_000)
        val c = TestWav.randomSamples(random, 50_000, amplitude = 2_000_000)
        val files = listOf(a, b, c).map { TestWav.write(tmp.newFile(), it) }
        val mixes = listOf(TrackMix(gainDb = -6f), TrackMix(pan = -1f), TrackMix(mute = true))
        val (stats, out) = render(files, mixes)
        val (l, r) = readStereo(out)

        assertEquals(20_000, l.size) // muted longest track does not extend the mix
        val g = Mixer.dbToGain(-6f)
        for (i in 0 until 20_000) {
            val fa = a[i] / 8_388_608f
            val fb = if (i < b.size) b[i] / 8_388_608f else 0f
            val el = ((fa * g + fb).toDouble() * 8_388_608.0).roundToLong().toInt()
            val er = ((fa * g + fb * 0f).toDouble() * 8_388_608.0).roundToLong().toInt()
            assertTrue(abs(el - l[i]) <= 1)
            assertTrue(abs(er - r[i]) <= 1)
        }
        assertEquals(0L, stats.clippedSamples)
    }

    @Test
    fun loudSumClipsAndIsCounted() {
        val loud = IntArray(1_000) { 6_000_000 }
        val f = TestWav.write(tmp.newFile(), loud)
        val (stats, out) = render(listOf(f, f), listOf(TrackMix(), TrackMix()))
        val (l, _) = readStereo(out)
        assertTrue(l.all { it == Pcm24.MAX_VALUE })
        assertEquals(2_000L, stats.clippedSamples)
        assertTrue(stats.peak > 1f)
    }

    @Test
    fun allSilentRefuses() {
        val f = TestWav.write(tmp.newFile(), IntArray(100))
        assertThrows(IllegalStateException::class.java) {
            render(listOf(f), listOf(TrackMix(mute = true)))
        }
    }

    @Test
    fun processorHookSeesEveryBlock() {
        val samples = IntArray(10_000) { 1_000 }
        val f = TestWav.write(tmp.newFile(), samples)
        var seen = 0L
        var master = 0L
        val rafs = RandomAccessFile(f, "r")
        rafs.use { raf ->
            FileWavWriter(tmp.newFile(), channels = 2).use { w ->
                MixRenderer.render(
                    listOf(MixSource(raf.channel, WavHeader.parse(raf.channel))),
                    Mixer.gains(listOf(TrackMix())),
                    w,
                    object : BlockProcessor {
                        override fun process(track: Int, samples: FloatArray, count: Int) {
                            seen += count
                        }
                        override fun processMaster(interleaved: FloatArray, count: Int) { master += count }
                    }
                )
            }
        }
        assertEquals(10_000L, seen)
        assertEquals(10_000L, master)
    }
}

class ProjectSpecTest {

    @Test
    fun roundTrip() {
        val spec = ProjectSpec(
            listOf(
                TrackSpec("content://media/external/audio/media/12", "Вокал\tдубль\\1", TrackMix(-3.5f, -0.25f, true, false)),
                TrackSpec("content://x/2", "Гитара\nпрямо", TrackMix(6f, 1f, false, true))
            ),
            active = 1
        )
        assertEquals(spec, ProjectSpec.decode(spec.encode()))
    }

    @Test
    fun garbageAndLimits() {
        assertEquals(ProjectSpec.EMPTY, ProjectSpec.decode(null))
        assertEquals(ProjectSpec.EMPTY, ProjectSpec.decode("hello"))
        val many = ProjectSpec(List(6) { TrackSpec("u$it", "t$it") }, 5).encode()
        val decoded = ProjectSpec.decode(many)
        assertEquals(4, decoded.tracks.size)
        assertEquals(3, decoded.active)
        val bad = "volt1-project 1\nactive x\ntrack a\tb\tNaNx\t9\t1\t0\ntrack short\n"
        val d = ProjectSpec.decode(bad)
        assertEquals(1, d.tracks.size)
        assertEquals(0f, d.tracks[0].mix.gainDb, 0f)
        assertEquals(1f, d.tracks[0].mix.pan, 0f)
        assertTrue(d.tracks[0].mix.mute)
    }
}

class TrackPanelMathTest {
    @Test
    fun faderMapping() {
        assertEquals(-60f, FaderMath.progressToDb(0), 0f)
        assertEquals(0f, FaderMath.progressToDb(120), 0f)
        assertEquals(6f, FaderMath.progressToDb(132), 0f)
        for (p in 0..132) assertEquals(p, FaderMath.dbToProgress(FaderMath.progressToDb(p)))
        assertEquals("−∞", FaderMath.formatDb(-60f))
        assertEquals("+0.0", FaderMath.formatDb(0f))
        assertEquals("-3.5", FaderMath.formatDb(-3.5f))
    }
}
