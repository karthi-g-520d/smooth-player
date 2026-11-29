package com.example.smoothplayer.engine.api.model

/**
 * The screen refresh rate playback asks the display for. The device makes the final choice, and the overlay shows the
 * rate it picked. At [Hz60] a 30 fps clip gets two refreshes per frame; at [Hz120] it gets four, so the interpolating
 * modes draw twice as many in-between frames.
 */
public enum class RefreshTarget(public val hz: Float) {
    Hz60(60f),
    Hz120(120f),
}
