package com.example.smoothplayer.engine.api

import com.example.smoothplayer.engine.api.model.DebugView
import com.example.smoothplayer.engine.api.model.EngineState
import com.example.smoothplayer.engine.api.model.InterpolationMode
import com.example.smoothplayer.engine.api.model.Micros
import com.example.smoothplayer.engine.api.model.PlaybackStats
import com.example.smoothplayer.engine.api.model.RefreshTarget
import kotlinx.coroutines.flow.StateFlow

/**
 * Opens and controls one local video source.
 *
 * [play], [pause], [seekTo] and [release] are commands: they return immediately and the effect, if any,
 * shows up in [state] and [position]. [open] suspends while the source is probed, mirroring how the capability
 * screen's one-shot probe is called, but the engine's state keeps changing after that call returns.
 */
public interface PlaybackEngine {
    public val state: StateFlow<EngineState>

    /** Time of the frame on screen, in the video's PTS timeline. Updated as frames are shown. */
    public val position: StateFlow<Micros>

    /** Per-second measurements for the debug overlay. Updated about once a second while frames are shown. */
    public val stats: StateFlow<PlaybackStats>

    /** Opens [uri] (a content:// or file:// URI string) for playback, replacing any current source. */
    public suspend fun open(uri: String)

    public fun play()

    public fun pause()

    /**
     * Moves playback to [position], clamped to the video's length. Playback keeps going if it was playing.
     * Otherwise it stays paused on the frame at the target.
     */
    public fun seekTo(position: Micros)

    /**
     * Starts or stops writing one CSV row per frame to a file in the app's external files folder. The file
     * path is reported in [stats]. Turning logging on mid-playback starts writing from the next frame.
     */
    public fun setTelemetryLogging(enabled: Boolean)

    /**
     * Starts a Step 8 benchmark run when [label] is not null, or ends the current one when it is. A run writes one CSV
     * row per second (cadence, stage timings, heat, battery) to Download/SmoothPlayer, headed by [label] and the clip,
     * and times the pipeline stages for the first minute of every five (see [PlaybackStats.stageProbeOn]). Those
     * timings wait for the GPU, so they cost cadence while they run. The path is reported in [PlaybackStats.benchPath].
     * Looping the clip is up to the caller.
     */
    public fun setBenchmark(label: String?)

    /**
     * Chooses how each refresh's frame is picked. Takes effect on the next refresh, and playback keeps going.
     * [InterpolationMode.Blend] and [InterpolationMode.MotionCompensated] decode one frame ahead of the screen, so the
     * frame after the current one is ready when an in-between frame needs it.
     */
    public fun setInterpolationMode(mode: InterpolationMode)

    /** Chooses a diagnostic view in place of the normal picture. Takes effect on the next refresh. */
    public fun setDebugView(view: DebugView)

    /**
     * Asks the display for [target]'s refresh rate, worked out for the open clip when it is [RefreshTarget.Auto].
     * Takes effect within a few refreshes, if the device allows it.
     */
    public fun setRefreshTarget(target: RefreshTarget)

    /** Releases all resources. The engine cannot be reused after this; create a new instance. */
    public fun release()
}
