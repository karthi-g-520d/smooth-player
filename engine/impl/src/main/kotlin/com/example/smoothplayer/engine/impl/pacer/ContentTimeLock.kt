package com.example.smoothplayer.engine.impl.pacer

import kotlin.math.abs
import kotlin.math.roundToLong

/** Share of the gap between the audio clock and the locked time that is closed on each vsync. */
internal const val LOCK_GAIN = 1.0 / 32
/** A gap larger than this (a seek, a pause, a stall) is not smoothed: the locked time jumps to the clock. */
internal const val LOCK_RESET_US = 30_000L
private const val NS_PER_US = 1_000L

/**
 * Locks the content time each refresh shows to the display's vsync. Read on its own, the audio clock wobbles by a few
 * milliseconds from one vsync to the next. When a frame boundary sits near a vsync, that wobble moves the boundary
 * from one refresh to the next and back, so a frame is shown for one refresh, then three, instead of two and two: a
 * stutter, worst at 120 Hz where the refreshes are closest. Here the content time moves on by exactly the time between
 * vsyncs, and closes [gain] of its gap to the clock each vsync, so it follows the audio's rate and phase without its
 * wobble. A gap over [resetUs] jumps straight to the clock.
 */
internal class ContentTimeLock(
    private val gain: Double = LOCK_GAIN,
    private val resetUs: Long = LOCK_RESET_US,
) {
    private var lockedUs: Long? = null
    private var lastPresentNs = 0L

    /** Forgets the locked time, so the next [next] takes the clock as it is. */
    fun reset() {
        lockedUs = null
    }

    /** The content time to show at [presentNs], given the clock's reading for that moment, [clockUs]. */
    fun next(presentNs: Long, clockUs: Long): Long {
        val previous = lockedUs
        val locked = if (previous == null || presentNs <= lastPresentNs) {
            clockUs
        } else {
            val predicted = previous + (presentNs - lastPresentNs) / NS_PER_US
            val gap = clockUs - predicted
            if (abs(gap) > resetUs) clockUs else predicted + (gap * gain).roundToLong()
        }
        lockedUs = locked
        lastPresentNs = presentNs
        return locked
    }
}
