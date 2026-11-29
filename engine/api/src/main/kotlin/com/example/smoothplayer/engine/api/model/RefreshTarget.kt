package com.example.smoothplayer.engine.api.model

/**
 * The screen refresh rate playback asks the display for. The device makes the final choice, and the overlay shows the
 * rate it picked. At [Hz60] a 30 fps clip gets two refreshes per frame; at [Hz120] it gets four, so the interpolating
 * modes draw three times as many in-between frames. [Auto] picks the fastest rate the display supports that adds at
 * most 60 made frames a second to the clip: 120 Hz for 60 fps, 90 Hz for 30 fps where the panel has it, else 60 Hz.
 * Its [hz] is 0, because the rate depends on the clip and the display.
 */
public enum class RefreshTarget(public val hz: Float) {
    Auto(0f),
    Hz60(60f),
    Hz120(120f),
}
