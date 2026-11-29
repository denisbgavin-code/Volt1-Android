package com.volt1.recorder

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import kotlin.random.Random

class TimelineTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun overlapCases() {
        // clip [100, 150) against blocks of 64 frames
        assertTrue(TimelineMath.overlap(0, 64, 100, 50).isEmpty)
        assertEquals(Overlap(36, 0, 28), TimelineMath.overlap(64, 64, 100, 50))
        assertEquals(Overlap(0, 28, 22), TimelineMath.overlap(128, 64, 100, 50))
        assertTrue(TimelineMath.overlap(150, 64, 100, 50).isEmpty)
        assertEquals(Overlap(10, 0, 50), TimelineMath.overlap(90, 64, 100, 50)) // clip inside block
        assertEquals(Overlap(0, 5, 10), TimelineMath.overlap(5, 10, 0, 1000))
    }

    @Test
    fun overlapMatchesBruteForce() {
        val random = Random(140)
        repeat(20_000) {
            val pos = random.nextLong(0, 5_000)
            val frames = random.nextInt(1, 2_000)
            val off = random.nextLong(0, 5_000)
            val len = random.nextLong(1, 3_000)
            val o = TimelineMath.overlap(pos, frames, off, len)
            var count = 0
            var first = -1
            for (i in 0 until frames) {
                val t = pos + i
                if (t >= off && t < off + len) { if (first < 0) first = i; count++ }
            }
            assertEquals(count, maxOf(0, o.count))
            if (count > 0) {
                assertEquals(first, o.destination)
                assertEquals(pos + first - off, o.fileStart)
            }
        }
    }

    @Test
    fun clipRangesAndEnd() {
        assertEquals(10L to 40L, TimelineMath.toClip(110, 140, 100, 1000))
        assertEquals(0L to 40L, TimelineMath.toClip(50, 140, 100, 1000))
        assertEquals(900L to 1000L, TimelineMath.toClip(1000, 5000, 100, 1000))
        assertNull(TimelineMath.toClip(0, 100, 100, 1000))
        assertNull(TimelineMath.toClip(1100, 1200, 100, 1000))
        assertEquals(1700L, TimelineMath.end(listOf(0, 1200, 500), listOf(1000, 500, 100)))
        assertEquals(0L, TimelineMath.end(emptyList(), emptyList()))
    }

    @Test
    fun snapping() {
        // snaps its start to another clip's end
        assertEquals(1000L, TimelineMath.snap(1008, 500, listOf(0L, 1000L), 20))
        // snaps its end to another clip's start (start = 3000 - 500)
        assertEquals(2500L, TimelineMath.snap(2490, 500, listOf(3000L), 20))
        // snaps to project start
        assertEquals(0L, TimelineMath.snap(15, 500, emptyList(), 20))
        // too far: unchanged
        assertEquals(1100L, TimelineMath.snap(1100, 500, listOf(1000L), 20))
        // never negative
        assertEquals(0L, TimelineMath.snap(-300, 500, emptyList(), 20))
        // closest wins
        assertEquals(1010L, TimelineMath.snap(1012, 100, listOf(1000L, 1010L), 20))
    }

    @Test
    fun mixdownHonoursOffsets() {
        val random = Random(141)
        val a = TestWav.randomSamples(random, 3_000, amplitude = 1_000_000)
        val b = TestWav.randomSamples(random, 2_000, amplitude = 1_000_000)
        val fa = TestWav.write(tmp.newFile(), a)
        val fb = TestWav.write(tmp.newFile(), b)
        val out = tmp.newFile()
        RandomAccessFile(fa, "r").use { ra ->
            RandomAccessFile(fb, "r").use { rb ->
                FileWavWriter(out, channels = 2).use { w ->
                    MixRenderer.render(
                        listOf(
                            MixSource(ra.channel, WavHeader.parse(ra.channel), 1_000),
                            MixSource(rb.channel, WavHeader.parse(rb.channel), 3_500)
                        ),
                        Mixer.gains(listOf(TrackMix(), TrackMix())),
                        w
                    )
                }
            }
        }
        val left = RandomAccessFile(out, "r").use { raf ->
            val l = WavHeader.parse(raf.channel)
            val buf = ByteBuffer.allocate(l.dataSize.toInt())
            readFullyAt(raf.channel, buf, l.dataOffset)
            IntArray(buf.capacity() / 6) { Pcm24.decode(buf.array(), it * 6) }
        }
        assertEquals(5_500, left.size)                         // ends with clip b
        val expected = IntArray(5_500)
        for (i in a.indices) expected[1_000 + i] += a[i]
        for (i in b.indices) expected[3_500 + i] += b[i]
        assertArrayEquals(expected, left)                      // silence before/between, overlap summed
    }

    @Test
    fun projectKeepsOffsets() {
        val spec = ProjectSpec(listOf(TrackSpec("u", "n", offsetFrames = 123_456L)), 0)
        assertEquals(spec, ProjectSpec.decode(spec.encode()))
        val corrupt = ProjectSpec.decode("volt1-project 1\nactive 0\ntrack u\tn\t0\t0\t0\t0\t\t-5\n")
        assertEquals(0L, corrupt.tracks.single().offsetFrames)
    }
}
