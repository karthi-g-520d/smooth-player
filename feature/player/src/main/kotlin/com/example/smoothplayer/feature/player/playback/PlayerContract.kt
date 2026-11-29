package com.example.smoothplayer.feature.player.playback

import com.example.smoothplayer.engine.api.model.DebugView
import com.example.smoothplayer.engine.api.model.EngineError
import com.example.smoothplayer.engine.api.model.EngineState
import com.example.smoothplayer.engine.api.model.InterpolationMode
import com.example.smoothplayer.engine.api.model.Micros
import com.example.smoothplayer.engine.api.model.PlaybackStats
import com.example.smoothplayer.engine.api.model.RefreshTarget
import com.example.smoothplayer.engine.api.model.VideoInfo

/** Everything the player screen renders. */
public data class PlayerUiState(
    val phase: Phase = Phase.Idle,
    val videoInfo: VideoInfo? = null,
    val error: EngineError? = null,
    val position: Micros = Micros(0L),
    val stats: PlaybackStats? = null,
    val statsVisible: Boolean = false,
    val loggingEnabled: Boolean = false,
    /** A Step 8 benchmark run is on: the clip loops and the engine logs a row a second. */
    val benchRunning: Boolean = false,
    val interpolation: InterpolationMode = InterpolationMode.Duplicate,
    val debugView: DebugView = DebugView.Off,
    /** The refresh rate asked of the display. Auto by default: at most 60 made frames a second on top of the clip's. */
    val refresh: RefreshTarget = RefreshTarget.Auto,
    val fullscreen: Boolean = false,
    /** In full screen, whether the transport (seek bar and buttons) is showing. A tap on the picture toggles it. */
    val fullscreenControls: Boolean = false,
) {
    public enum class Phase { Idle, Preparing, Ready, Playing, Paused, Ended, Failed }
}

public sealed interface PlayerEvent {
    public data object ChooseFileClicked : PlayerEvent
    public data class FileChosen(val uri: String) : PlayerEvent
    public data object PlayPauseClicked : PlayerEvent
    public data class EngineStateChanged(val state: EngineState) : PlayerEvent
    public data class PositionChanged(val position: Micros) : PlayerEvent

    /** The user let go of the seek bar at [position]. The view model forwards it to the engine. */
    public data class SeekRequested(val position: Micros) : PlayerEvent

    public data class StatsReceived(val stats: PlaybackStats) : PlayerEvent
    public data object StatsToggled : PlayerEvent
    public data object LoggingToggled : PlayerEvent

    /** Starts or stops a benchmark run. The view model starts the engine's run log and loops the clip while it is on. */
    public data object BenchToggled : PlayerEvent

    /** The user switched between duplicating and blending frames. The view model forwards the new mode to the engine. */
    public data object InterpolationToggled : PlayerEvent

    /** The user stepped from auto to 60 Hz to 120 Hz. The view model forwards the new rate to the engine. */
    public data object RefreshToggled : PlayerEvent

    /** The user stepped to the next diagnostic view. The view model forwards the new view to the engine. */
    public data object DebugViewCycled : PlayerEvent

    /** Enters or leaves full screen. The picture fills the window, and the host hides everything else. */
    public data object FullscreenToggled : PlayerEvent

    /** The user tapped the picture. In full screen this shows or hides the transport. */
    public data object VideoTapped : PlayerEvent
}

public sealed interface PlayerEffect {
    public data object OpenFilePicker : PlayerEffect
}
