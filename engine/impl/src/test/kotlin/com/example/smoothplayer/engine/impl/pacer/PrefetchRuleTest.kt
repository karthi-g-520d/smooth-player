package com.example.smoothplayer.engine.impl.pacer

import com.example.smoothplayer.engine.api.model.Micros
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

private const val FRAME_US = 33_333L
private const val T0 = 1_000_000L

class PrefetchRuleTest {
    @Test
    fun `before any frame is released nothing is prefetched`() {
        assertFalse(prefetch(last = null, previous = null, clock = T0))
    }

    @Test
    fun `after a seek the next frame goes once the landing frame is due`() {
        assertTrue(prefetch(last = T0, previous = null, clock = T0))
        assertFalse(prefetch(last = T0, previous = null, clock = T0 - 1))
    }

    @Test
    fun `frames stay two ahead of the clock`() {
        // The screen is between the previous frame and the last one: the frame after the last goes now.
        assertTrue(prefetch(last = T0 + FRAME_US, previous = T0, clock = T0 + 10_000))
    }

    @Test
    fun `frames never go three ahead`() {
        // Both released frames are still in the future.
        assertFalse(prefetch(last = T0 + 2 * FRAME_US, previous = T0 + FRAME_US, clock = T0 + 10_000))
    }

    private fun prefetch(last: Long?, previous: Long?, clock: Long): Boolean =
        shouldPrefetchNext(last?.let(::Micros), previous?.let(::Micros), Micros(clock))
}
