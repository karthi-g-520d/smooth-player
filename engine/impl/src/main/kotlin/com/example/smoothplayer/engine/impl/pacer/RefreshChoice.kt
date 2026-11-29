package com.example.smoothplayer.engine.impl.pacer

import kotlin.math.abs
import kotlin.math.roundToInt

/** At most this many generated frames a second, so the GPU work stays bounded whatever the panel can do. */
internal const val MAX_GENERATED_PER_SECOND = 60f

/** Rate used when the clip's frame rate is unknown, and the fallback when the display lists no usable mode. */
internal const val DEFAULT_REFRESH_HZ = 60f

/** Slack for rates that are not exact (59.94 Hz panels, 29.97 fps clips). */
private const val RATE_TOLERANCE_HZ = 1f

/** How close refresh / fps must be to a whole number for every frame to get the same number of refreshes. */
private const val WHOLE_MULTIPLE_TOLERANCE = 0.03f

/**
 * The refresh rate for "auto": the fastest supported rate that adds no more than [maxGenerated] made frames a second to
 * a [contentFps] clip, preferring a whole multiple of the frame rate so every real frame gets the same number of
 * refreshes. 30 fps on a 60/90/120 Hz panel gives 90 Hz (30 real + 60 made); on a 60/120 Hz panel, 60 Hz. 60 fps gives
 * 120 Hz. A rate below the clip's own is never chosen while a faster one exists.
 */
internal fun autoRefreshHz(
    contentFps: Float,
    supportedHz: List<Float>,
    maxGenerated: Float = MAX_GENERATED_PER_SECOND,
): Float {
    val rates = supportedHz.filter { it > 0f }.distinct().sorted()
    if (rates.isEmpty()) return DEFAULT_REFRESH_HZ
    if (contentFps <= 0f) return rates.lastOrNull { it <= DEFAULT_REFRESH_HZ + RATE_TOLERANCE_HZ } ?: rates.first()
    val cap = contentFps + maxGenerated + RATE_TOLERANCE_HZ
    val fitting = rates.filter { it >= contentFps - RATE_TOLERANCE_HZ && it <= cap }
    if (fitting.isEmpty()) return rates.firstOrNull { it >= contentFps - RATE_TOLERANCE_HZ } ?: rates.last()
    return fitting.lastOrNull { isWholeMultiple(it, contentFps) } ?: fitting.last()
}

private fun isWholeMultiple(hz: Float, fps: Float): Boolean {
    val ratio = hz / fps
    return abs(ratio - ratio.roundToInt()) <= WHOLE_MULTIPLE_TOLERANCE
}
