package com.example.smoothplayer.engine.impl.pacer

import com.example.smoothplayer.engine.api.model.Micros

private const val LATE_DROP_US = 40_000L
private const val MAX_WAIT_US = 8_000L

/** What to do with a decoded frame, given the master clock. */
internal sealed interface FrameDecision {
    /** Show the frame now. */
    data object Render : FrameDecision

    /** The frame is too late to be worth showing. */
    data object Drop : FrameDecision

    /** The frame is early. Hold it and check again after [delayUs]. */
    data class Wait(val delayUs: Long) : FrameDecision
}

/**
 * The simple A/V sync rule from the plan:
 * - show a frame whose PTS is at or before the clock,
 * - drop a frame that is more than [LATE_DROP_US] behind,
 * - otherwise wait, checking again at most every [MAX_WAIT_US].
 *
 * A stalled clock never holds a frame back, so video can finish after audio does.
 */
internal fun decideFrame(framePts: Micros, clock: Micros, stalled: Boolean): FrameDecision {
    if (stalled) return FrameDecision.Render
    val lateUs = clock.value - framePts.value
    return when {
        lateUs > LATE_DROP_US -> FrameDecision.Drop
        lateUs >= 0 -> FrameDecision.Render
        else -> FrameDecision.Wait(minOf(-lateUs, MAX_WAIT_US))
    }
}

/**
 * Frames go to the surface up to two ahead of the screen: the next frame is sent once the frame
 * released before the last one ([previousReleased]) is due, or, right after a seek when there is no such frame, once
 * the last one is. So when the screen reaches a frame, the frame after it has already been copied and its pair's motion
 * search has run, and the first in-betweens of the pair are warped instead of blended while the search catches up.
 * One frame ahead was not enough at 90 and 120 Hz: the next frame arrived as its pair started, and the in-betweens
 * before its search finished showed a blend. Duplicate mode prefetches too: the renderer picks the frame by content time
 * from the ring, so a frame sent early waits there instead of showing early, and one sent half a refresh before it
 * was due (4 ms at 120 Hz) was often copied too late and stuttered.
 */
internal fun shouldPrefetchNext(
    lastReleased: Micros?,
    previousReleased: Micros?,
    clock: Micros,
): Boolean {
    if (lastReleased == null) return false
    return lastReleased <= clock || (previousReleased != null && previousReleased <= clock)
}
