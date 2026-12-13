package com.example.smoothplayer.engine.impl.pacer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

private const val PERIOD_NS = 8_333_333L // 120 Hz
private const val FRAME_US = 16_667L // 60 fps
private const val START_NS = 1_000_000_000L
private const val PHASE_US = 2_083L

class ContentTimeLockTest {
    @Test
    fun `the first reading is taken as it is`() {
        assertEquals(500_000L, ContentTimeLock().next(START_NS, 500_000L))
    }

    @Test
    fun `a wobbling clock still shows every 60 fps frame for two 120 Hz refreshes`() {
        val lock = ContentTimeLock()
        // Frame boundaries sit a quarter refresh (about 2 ms) from the vsyncs, and the clock wobbles by up to 3 ms
        // either way, enough to move a boundary across a vsync.
        val wobbleUs = longArrayOf(0, 3_000, -3_000, 2_000, -2_500, 1_000, -1_000, 2_800)
        val shownFrames = (0 until 2_400).map { i ->
            val presentNs = START_NS + i * PERIOD_NS
            val trueUs = i * PERIOD_NS / 1_000 + PHASE_US
            val contentUs = lock.next(presentNs, trueUs + wobbleUs[i % wobbleUs.size])
            Math.floorDiv(contentUs, FRAME_US)
        }
        // After the lock settles, each frame is held for two refreshes.
        val settled = shownFrames.drop(240)
        val runLengths = mutableListOf<Int>()
        var current = settled.first()
        var length = 0
        for (frame in settled) {
            if (frame == current) {
                length++
            } else {
                runLengths += length
                current = frame
                length = 1
            }
        }
        val uneven = runLengths.drop(1).count { it != 2 }
        assertTrue("uneven runs: $uneven of ${runLengths.size}", uneven == 0)
    }

    @Test
    fun `without the lock the same wobble makes uneven runs`() {
        val wobbleUs = longArrayOf(0, 3_000, -3_000, 2_000, -2_500, 1_000, -1_000, 2_800)
        val shownFrames = (0 until 240).map { i -> Math.floorDiv(i * PERIOD_NS / 1_000 + PHASE_US + wobbleUs[i % 8], FRAME_US) }
        assertTrue(shownFrames.zipWithNext().any { (a, b) -> b < a } || shownFrames.groupingBy { it }.eachCount().values.any { it != 2 })
    }

    @Test
    fun `the locked time follows a clock that runs slightly fast`() {
        val lock = ContentTimeLock()
        var contentUs = 0L
        var trueUs = 0L
        for (i in 0 until 1_200) {
            trueUs = i * PERIOD_NS / 1_000 * 1_001 / 1_000 // 0.1% fast
            contentUs = lock.next(START_NS + i * PERIOD_NS, trueUs)
        }
        assertTrue("gap ${trueUs - contentUs} us", abs(trueUs - contentUs) < 1_000)
    }

    @Test
    fun `a jump in the clock is taken at once`() {
        val lock = ContentTimeLock()
        lock.next(START_NS, 0L)
        assertEquals(5_000_000L, lock.next(START_NS + PERIOD_NS, 5_000_000L))
    }
}
