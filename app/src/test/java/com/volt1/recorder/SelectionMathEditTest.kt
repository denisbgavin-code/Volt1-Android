package com.volt1.recorder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class EditMappingTest {

    @Test
    fun deleteMapping() {
        assertEquals(99L, EditMapping.afterDelete(99, 100, 200))
        assertEquals(100L, EditMapping.afterDelete(100, 100, 200))
        assertEquals(100L, EditMapping.afterDelete(150, 100, 200))
        assertEquals(100L, EditMapping.afterDelete(200, 100, 200))
        assertEquals(800L, EditMapping.afterDelete(900, 100, 200))
    }

    @Test
    fun cropMapping() {
        assertEquals(0L, EditMapping.afterCrop(50, 100, 200))
        assertEquals(0L, EditMapping.afterCrop(100, 100, 200))
        assertEquals(50L, EditMapping.afterCrop(150, 100, 200))
        assertEquals(100L, EditMapping.afterCrop(500, 100, 200))
    }

    @Test
    fun cutKeepsZoomAndPlace() {
        // 60 s file, viewing 30.0..32.0 s, cut 30.5..31.0 s.
        val total = 48_000L * 60
        val start = 48_000L * 61 / 2
        val end = 48_000L * 31
        val v = EditMapping.viewport(
            oldTotal = total,
            newTotal = total - (end - start),
            visibleStart = 30f / 60f,
            visibleEnd = 32f / 60f,
            playbackFrame = start
        ) { EditMapping.afterDelete(it, start, end) }

        val newTotal = (total - (end - start)).toDouble()
        val spanFrames = (v.visibleEnd - v.visibleStart) * newTotal
        assertEquals(96_000.0, spanFrames, 30.0)               // still 2 s on screen
        assertEquals(48_000.0 * 30, v.visibleStart * newTotal, 30.0) // same left edge
        assertEquals(start.toDouble(), v.playback * newTotal, 30.0)  // playhead at the join
    }

    @Test
    fun editPointAlwaysOnScreenAndWindowInsideFile() {
        val random = Random(100)
        repeat(20_000) {
            val total = random.nextLong(1_000, 50_000_000)
            val s = random.nextLong(0, total - 1)
            val e = random.nextLong(s + 1, total + 1)
            if (s == 0L && e == total) return@repeat
            val vs = random.nextFloat()
            val ve = (vs + random.nextFloat() * (1f - vs)).coerceAtLeast(vs + 1e-6f).coerceAtMost(1f)
            val crop = random.nextBoolean()
            val newTotal = if (crop) e - s else total - (e - s)
            val playhead = if (crop) 0L else s
            val v = EditMapping.viewport(total, newTotal, vs, ve, playhead) {
                if (crop) EditMapping.afterCrop(it, s, e) else EditMapping.afterDelete(it, s, e)
            }
            assertTrue(v.visibleStart >= 0f && v.visibleEnd <= 1f && v.visibleEnd >= v.visibleStart)
            val p = v.playback
            assertTrue("$p not in ${v.visibleStart}..${v.visibleEnd}", p >= v.visibleStart - 1e-5f && p <= v.visibleEnd + 1e-5f)
        }
    }
}

class TapSelectionTest {
    @Test
    fun tapOutsideClearsInsideKeeps() {
        assertTrue(SelectionMath.tapClearsSelection(0.1f, 0.3f, 0.6f))
        assertTrue(SelectionMath.tapClearsSelection(0.9f, 0.3f, 0.6f))
        assertTrue(!SelectionMath.tapClearsSelection(0.45f, 0.3f, 0.6f))
        assertTrue(!SelectionMath.tapClearsSelection(0.3f, 0.3f, 0.6f))   // on the edge: keep
        assertTrue(!SelectionMath.tapClearsSelection(0.1f, 0f, 1f))       // no selection: nothing to clear
        assertTrue(!SelectionMath.tapClearsSelection(0.5f, 0.2f, 0.2f))   // empty
    }
}
