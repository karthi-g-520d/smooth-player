package com.example.smoothplayer.feature.player.playback

import com.example.smoothplayer.engine.api.model.DebugView
import com.example.smoothplayer.engine.api.model.EngineError
import com.example.smoothplayer.engine.api.model.EngineState
import com.example.smoothplayer.engine.api.model.InterpolationMode
import com.example.smoothplayer.engine.api.model.Micros
import com.example.smoothplayer.engine.api.model.PlaybackStats
import com.example.smoothplayer.engine.api.model.RefreshTarget
import com.example.smoothplayer.engine.api.model.VideoInfo
import org.junit.Assert.assertEquals
import org.junit.Test

class PlayerReducerTest {
    private val info = VideoInfo(
        durationUs = Micros(5_000_000),
        width = 1920,
        height = 1080,
        rotationDegrees = 0,
        hasAudio = true,
    )

    @Test
    fun `choosing a file moves to preparing and clears the error`() {
        val state = PlayerReducer.reduce(
            PlayerUiState(phase = PlayerUiState.Phase.Failed, error = EngineError.ThermalThrottled),
            PlayerEvent.FileChosen("content://clip.mp4"),
        )
        assertEquals(PlayerUiState.Phase.Preparing, state.phase)
        assertEquals(null, state.error)
    }

    @Test
    fun `engine ready carries the video info into ready`() {
        val state = PlayerReducer.reduce(
            PlayerUiState(phase = PlayerUiState.Phase.Preparing),
            PlayerEvent.EngineStateChanged(EngineState.Ready(info)),
        )
        assertEquals(PlayerUiState.Phase.Ready, state.phase)
        assertEquals(info, state.videoInfo)
    }

    @Test
    fun `engine failure keeps the error and moves to failed`() {
        val state = PlayerReducer.reduce(
            PlayerUiState(),
            PlayerEvent.EngineStateChanged(EngineState.Failed(EngineError.ThermalThrottled)),
        )
        assertEquals(PlayerUiState.Phase.Failed, state.phase)
        assertEquals(EngineError.ThermalThrottled, state.error)
    }

    @Test
    fun `engine playing and paused map straight through`() {
        val playing = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.EngineStateChanged(EngineState.Playing))
        assertEquals(PlayerUiState.Phase.Playing, playing.phase)

        val paused = PlayerReducer.reduce(playing, PlayerEvent.EngineStateChanged(EngineState.Paused))
        assertEquals(PlayerUiState.Phase.Paused, paused.phase)
    }

    @Test
    fun `end of stream keeps the video info so the screen can still show it`() {
        val state = PlayerReducer.reduce(
            PlayerUiState(phase = PlayerUiState.Phase.Playing, videoInfo = info),
            PlayerEvent.EngineStateChanged(EngineState.Ended),
        )
        assertEquals(PlayerUiState.Phase.Ended, state.phase)
        assertEquals(info, state.videoInfo)
    }

    @Test
    fun `a position update moves the seek position and keeps the phase`() {
        val state = PlayerReducer.reduce(
            PlayerUiState(phase = PlayerUiState.Phase.Playing),
            PlayerEvent.PositionChanged(Micros(2_500_000)),
        )
        assertEquals(Micros(2_500_000), state.position)
        assertEquals(PlayerUiState.Phase.Playing, state.phase)
    }

    @Test
    fun `stats toggle the overlay and the logging toggle switches the log on and off`() {
        val shown = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.StatsToggled)
        assertEquals(true, shown.statsVisible)
        assertEquals(false, PlayerReducer.reduce(shown, PlayerEvent.StatsToggled).statsVisible)

        val logging = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.LoggingToggled)
        assertEquals(true, logging.loggingEnabled)
        assertEquals(false, PlayerReducer.reduce(logging, PlayerEvent.LoggingToggled).loggingEnabled)
    }

    @Test
    fun `the bench button starts and stops a run`() {
        val running = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.BenchToggled)
        assertEquals(true, running.benchRunning)
        assertEquals(false, PlayerReducer.reduce(running, PlayerEvent.BenchToggled).benchRunning)
    }

    @Test
    fun `choosing another file ends a bench run`() {
        val state = PlayerReducer.reduce(PlayerUiState(benchRunning = true), PlayerEvent.FileChosen("content://next.mp4"))
        assertEquals(false, state.benchRunning)
    }

    @Test
    fun `the interpolation toggle steps from duplicate to blend to motion-compensated and back`() {
        val blend = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.InterpolationToggled)
        assertEquals(InterpolationMode.Blend, blend.interpolation)
        val motion = PlayerReducer.reduce(blend, PlayerEvent.InterpolationToggled)
        assertEquals(InterpolationMode.MotionCompensated, motion.interpolation)
        assertEquals(InterpolationMode.Duplicate, PlayerReducer.reduce(motion, PlayerEvent.InterpolationToggled).interpolation)
    }

    @Test
    fun `full screen starts with the transport hidden and a tap on the picture toggles it`() {
        val full = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.FullscreenToggled)
        assertEquals(false, full.fullscreenControls)
        val shown = PlayerReducer.reduce(full, PlayerEvent.VideoTapped)
        assertEquals(true, shown.fullscreenControls)
        assertEquals(false, PlayerReducer.reduce(shown, PlayerEvent.VideoTapped).fullscreenControls)
        val left = PlayerReducer.reduce(shown, PlayerEvent.FullscreenToggled)
        assertEquals(false, left.fullscreen)
        assertEquals(false, left.fullscreenControls)
    }

    @Test
    fun `a tap on the picture outside full screen changes nothing`() {
        assertEquals(PlayerUiState(), PlayerReducer.reduce(PlayerUiState(), PlayerEvent.VideoTapped))
    }

    @Test
    fun `the refresh button steps from auto to 60 Hz to 120 Hz and back`() {
        assertEquals(RefreshTarget.Auto, PlayerUiState().refresh)
        val sixty = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.RefreshToggled)
        assertEquals(RefreshTarget.Hz60, sixty.refresh)
        val fast = PlayerReducer.reduce(sixty, PlayerEvent.RefreshToggled)
        assertEquals(RefreshTarget.Hz120, fast.refresh)
        assertEquals(RefreshTarget.Auto, PlayerReducer.reduce(fast, PlayerEvent.RefreshToggled).refresh)
    }

    @Test
    fun `the view button steps from normal to motion vectors to match error to warp confidence and back`() {
        val motion = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.DebugViewCycled)
        assertEquals(DebugView.MotionVectors, motion.debugView)
        val error = PlayerReducer.reduce(motion, PlayerEvent.DebugViewCycled)
        assertEquals(DebugView.MatchError, error.debugView)
        val confidence = PlayerReducer.reduce(error, PlayerEvent.DebugViewCycled)
        assertEquals(DebugView.WarpConfidence, confidence.debugView)
        assertEquals(DebugView.Off, PlayerReducer.reduce(confidence, PlayerEvent.DebugViewCycled).debugView)
    }

    @Test
    fun `the fullscreen toggle switches full screen on and off`() {
        val full = PlayerReducer.reduce(PlayerUiState(), PlayerEvent.FullscreenToggled)
        assertEquals(true, full.fullscreen)
        assertEquals(false, PlayerReducer.reduce(full, PlayerEvent.FullscreenToggled).fullscreen)
    }

    @Test
    fun `received stats replace the last snapshot`() {
        val stats = PlaybackStats(displayFps = 30f, renderedFrames = 90L)
        assertEquals(stats, PlayerReducer.reduce(PlayerUiState(), PlayerEvent.StatsReceived(stats)).stats)
    }

    @Test
    fun `a seek request leaves the state alone, because the engine acts on it`() {
        val before = PlayerUiState(phase = PlayerUiState.Phase.Paused, position = Micros(1_000_000))
        assertEquals(before, PlayerReducer.reduce(before, PlayerEvent.SeekRequested(Micros(9_000_000))))
    }
}
