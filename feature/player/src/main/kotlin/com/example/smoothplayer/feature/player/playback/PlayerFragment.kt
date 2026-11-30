package com.example.smoothplayer.feature.player.playback

import android.os.Bundle
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.SeekBar
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.example.smoothplayer.engine.api.model.DebugView
import com.example.smoothplayer.engine.api.model.EngineError
import com.example.smoothplayer.engine.api.model.InBetweenCounts
import com.example.smoothplayer.engine.api.model.InterpolationMode
import com.example.smoothplayer.engine.api.model.MICROS_PER_SECOND
import com.example.smoothplayer.engine.api.model.Micros
import com.example.smoothplayer.engine.api.model.Nanos
import com.example.smoothplayer.engine.api.model.PlaybackStats
import com.example.smoothplayer.engine.api.model.RefreshTarget
import com.example.smoothplayer.engine.api.model.VideoInfo
import com.example.smoothplayer.engine.api.model.WarpFallback
import com.example.smoothplayer.feature.player.BuildConfig
import com.example.smoothplayer.feature.player.R
import com.example.smoothplayer.feature.player.databinding.FragmentPlayerBinding
import kotlinx.coroutines.launch

private const val VIDEO_MIME_FILTER = "video/*"
private const val MICROS_PER_MILLI = 1_000L
private const val NANOS_PER_MILLI = 1_000_000.0
private const val PERCENT = 100f
private const val HALF_TURN_DEGREES = 180

/**
 * Thin view: launches the file picker, forwards clicks and surface events, and renders [PlayerUiState].
 *
 * [onFullscreenChanged] lets the host screen hide its own panes and system bars, and turn the screen to match the
 * picture: its second argument is true when the video is wider than tall. The player cannot do that from inside its
 * own view, because the host owns the window and the layout around it.
 *
 * See the ValidFragment note on [com.example.smoothplayer.feature.player.capability.CapabilityFragment]:
 * the same custom FragmentFactory covers this fragment too.
 */
@Suppress("ValidFragment")
public class PlayerFragment(
    private val viewModelFactory: ViewModelProvider.Factory,
    private val onFullscreenChanged: (fullscreen: Boolean, landscape: Boolean) -> Unit,
) : Fragment(R.layout.fragment_player) {

    // HEADER
    private var _binding: FragmentPlayerBinding? = null
    private val binding get() = checkNotNull(_binding)
    private val viewModel: PlayerViewModel by lazy {
        ViewModelProvider(this, viewModelFactory)[PlayerViewModel::class.java]
    }
    private val openDocument = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { viewModel.onEvent(PlayerEvent.FileChosen(it.toString())) }
    }

    // True while the finger is on the seek bar. Position updates must not move the thumb under it.
    private var seekBarTracking = false

    // Back leaves full screen rather than leaving the screen. Enabled only while full screen.
    private val exitFullscreenOnBack = object : OnBackPressedCallback(false) {
        override fun handleOnBackPressed() {
            viewModel.onEvent(PlayerEvent.FullscreenToggled)
        }
    }

    // The full-screen layout last applied to the views. Render runs on every position tick, so the layout is only
    // changed when this value changes. Null means the views have not been laid out for either state yet.
    private var appliedFullscreen: Boolean? = null
    private var appliedTransport: Boolean? = null

    // Surface events go to the view model's render target, not to a new one. See PlayerViewModel.
    private val surfaceCallback = object : SurfaceHolder.Callback {
        override fun surfaceCreated(holder: SurfaceHolder) = Unit

        override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
            viewModel.renderTarget.onSurfaceChanged(holder.surface, width, height)
        }

        override fun surfaceDestroyed(holder: SurfaceHolder) {
            viewModel.renderTarget.onSurfaceDestroyed()
        }
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        _binding = FragmentPlayerBinding.bind(view)
        bindListeners()
        binding.videoSurface.holder.addCallback(surfaceCallback)
        requireActivity().onBackPressedDispatcher.addCallback(viewLifecycleOwner, exitFullscreenOnBack)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.uiState.collect(::render) }
                launch { viewModel.effects.collect(::handleEffect) }
            }
        }
    }

    // BODY
    private fun render(state: PlayerUiState) = with(binding) {
        infoText.text = when (state.phase) {
            PlayerUiState.Phase.Idle -> getString(R.string.player_idle)
            PlayerUiState.Phase.Preparing -> getString(R.string.player_preparing)
            PlayerUiState.Phase.Ready, PlayerUiState.Phase.Playing, PlayerUiState.Phase.Paused,
            PlayerUiState.Phase.Ended -> state.videoInfo?.toLine().orEmpty()
            PlayerUiState.Phase.Failed -> getString(R.string.player_failed, state.error?.toMessage().orEmpty())
        }
        val hasVideo = state.phase == PlayerUiState.Phase.Ready ||
            state.phase == PlayerUiState.Phase.Playing ||
            state.phase == PlayerUiState.Phase.Paused ||
            state.phase == PlayerUiState.Phase.Ended
        playPauseButton.isEnabled = hasVideo
        playPauseButton.setText(
            if (state.phase == PlayerUiState.Phase.Playing) R.string.player_pause else R.string.player_play,
        )
        val durationMs = (state.videoInfo?.durationUs?.value ?: 0L) / MICROS_PER_MILLI
        seekBar.isEnabled = hasVideo
        seekBar.max = durationMs.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        renderSeekPosition(state.position)
        renderStats(state)
        modeButton.setText(
            when (state.interpolation) {
                InterpolationMode.Duplicate -> R.string.player_mode_duplicate
                InterpolationMode.Blend -> R.string.player_mode_blend
                InterpolationMode.MotionCompensated -> R.string.player_mode_motion
            },
        )
        refreshButton.setText(
            when (state.refresh) {
                RefreshTarget.Auto -> R.string.player_refresh_auto
                RefreshTarget.Hz60 -> R.string.player_refresh_60
                RefreshTarget.Hz120 -> R.string.player_refresh_120
            },
        )
        viewButton.setText(
            when (state.debugView) {
                DebugView.Off -> R.string.player_view_normal
                DebugView.MotionVectors -> R.string.player_view_motion
                DebugView.MatchError -> R.string.player_view_match_error
                DebugView.WarpConfidence -> R.string.player_view_warp_confidence
            },
        )
        renderFullscreen(state.fullscreen, state.videoInfo.isLandscape())
        renderTransport(!state.fullscreen)
        renderOverlayControls(state)
    }

    private fun renderStats(state: PlayerUiState) = with(binding) {
        statsButton.setText(if (state.statsVisible) R.string.player_stats_hide else R.string.player_stats_show)
        logButton.setText(if (state.loggingEnabled) R.string.player_log_stop else R.string.player_log_start)
        benchButton.setText(if (state.benchRunning) R.string.player_bench_stop else R.string.player_bench_start)
        statsText.visibility = if (state.statsVisible) View.VISIBLE else View.GONE
        statsText.text = state.stats?.toOverlayText() ?: getString(R.string.player_stats_waiting)
    }

    /**
     * Full screen gives the picture the whole screen: the file button, the info line, the stats row and the transport
     * (see [renderTransport]) go, and a tap on the picture brings up the compact overlay row instead. The host turns the screen to match the video.
     */
    private fun renderFullscreen(fullscreen: Boolean, landscape: Boolean) {
        if (fullscreen == appliedFullscreen) return
        appliedFullscreen = fullscreen
        onFullscreenChanged(fullscreen, landscape)
        exitFullscreenOnBack.isEnabled = fullscreen
        with(binding) {
            val spacing = resources.getDimensionPixelSize(R.dimen.dimen_player_spacing)
            val videoHeight = resources.getDimensionPixelSize(R.dimen.dimen_player_video_height)
            playerContent.layoutParams = playerContent.layoutParams.apply {
                height = if (fullscreen) ViewGroup.LayoutParams.MATCH_PARENT else ViewGroup.LayoutParams.WRAP_CONTENT
            }
            val padding = if (fullscreen) 0 else spacing
            playerContent.setPadding(padding, padding, padding, padding)
            videoContainer.layoutParams = (videoContainer.layoutParams as LinearLayout.LayoutParams).apply {
                if (fullscreen) {
                    height = 0
                    weight = 1f
                    topMargin = 0
                } else {
                    height = videoHeight
                    weight = 0f
                    topMargin = spacing
                }
            }
            chooseButton.setShown(!fullscreen)
            infoText.setShown(!fullscreen)
            controlsRow.setShown(!fullscreen)
            fullscreenButton.setText(
                if (fullscreen) R.string.player_fullscreen_exit else R.string.player_fullscreen_enter,
            )
        }
    }

    /** The compact row over the picture in full screen: shown after a tap, with short labels for the same actions. */
    private fun renderOverlayControls(state: PlayerUiState) = with(binding) {
        overlayControls.setShown(state.fullscreen && state.fullscreenControls)
        overlayPlayButton.setText(
            if (state.phase == PlayerUiState.Phase.Playing) R.string.player_pause else R.string.player_play,
        )
        overlayModeButton.setText(
            when (state.interpolation) {
                InterpolationMode.Duplicate -> R.string.player_overlay_mode_duplicate
                InterpolationMode.Blend -> R.string.player_overlay_mode_blend
                InterpolationMode.MotionCompensated -> R.string.player_overlay_mode_motion
            },
        )
        overlayRefreshButton.setText(
            when (state.refresh) {
                RefreshTarget.Auto -> R.string.player_overlay_refresh_auto
                RefreshTarget.Hz60 -> R.string.player_overlay_refresh_60
                RefreshTarget.Hz120 -> R.string.player_overlay_refresh_120
            },
        )
    }

    /** The seek bar, the playback buttons and the full-screen button. Hidden in full screen, where the overlay row takes over. */
    private fun renderTransport(shown: Boolean) = with(binding) {
        if (shown == appliedTransport) return@with
        appliedTransport = shown
        listOf(seekBar, playPauseButton, modeButton, refreshButton, viewButton, fullscreenButton).forEach { it.setShown(shown) }
    }

    /** True when the video, after its rotation, is wider than tall, or when it is not known yet. */
    private fun VideoInfo?.isLandscape(): Boolean {
        val info = this ?: return true
        val quarterTurn = Math.floorMod(info.rotationDegrees, HALF_TURN_DEGREES) != 0
        return if (quarterTurn) info.height >= info.width else info.width >= info.height
    }

    private fun View.setShown(shown: Boolean) {
        visibility = if (shown) View.VISIBLE else View.GONE
    }

    private fun PlaybackStats.toOverlayText(): String {
        val text = getString(
            R.string.player_stats,
            displayFps,
            contentFps,
            renderedFrames,
            droppedFrames,
            avDrift?.let { getString(R.string.player_stats_drift, it.value / MICROS_PER_MILLI) } ?: notAvailable(),
            presentGpuP50?.let { getString(R.string.player_stats_gpu, it.value / NANOS_PER_MILLI) } ?: notAvailable(),
            presentGpuP95?.let { getString(R.string.player_stats_gpu, it.value / NANOS_PER_MILLI) } ?: notAvailable(),
            motionGpuP50?.let { getString(R.string.player_stats_gpu, it.value / NANOS_PER_MILLI) } ?: notAvailable(),
            motionGpuP95?.let { getString(R.string.player_stats_gpu, it.value / NANOS_PER_MILLI) } ?: notAvailable(),
            refreshHz,
            thermalHeadroom?.let { getString(R.string.player_stats_thermal, it) } ?: notAvailable(),
            cadenceText(),
        )
        val cpu = getString(
            R.string.player_stats_cpu,
            drawCpuP95?.let { getString(R.string.player_stats_gpu, it.value / NANOS_PER_MILLI) } ?: notAvailable(),
            statsPollMax?.let { getString(R.string.player_stats_gpu, it.value / NANOS_PER_MILLI) } ?: notAvailable(),
        )
        val pictures = getString(R.string.player_stats_pictures, displayFps, generatedFps, outputFps)
        val withWarp = warpText()?.let { "$pictures\n$text\n$cpu\n$it" } ?: "$pictures\n$text\n$cpu"
        val withBench = "$withWarp\n${benchText()}"
        val withBuild = "$withBench\n${getString(R.string.player_build, BuildConfig.BUILD_ID)}"
        val withLog = logPath?.let { "$withBuild\n${getString(R.string.player_log_saved, it)}" } ?: withBuild
        return benchPath?.let { "$withLog\n${getString(R.string.player_bench_saved, it)}" } ?: withLog
    }

    /** The benchmark's stage timings (only measured during a run) and the battery and heat readings. */
    private fun PlaybackStats.benchText(): String {
        fun ms(value: Nanos?): String = value?.let { getString(R.string.player_stats_gpu, it.value / NANOS_PER_MILLI) }
            ?: notAvailable()
        val probing = if (stageProbeOn) getString(R.string.player_bench_probing) else ""
        val stages = getString(R.string.player_bench_stages, ms(stageCopyP95), ms(stageMotionP95), ms(stageWarpP95), probing)
        val vitals = getString(
            R.string.player_bench_vitals,
            batteryPercent?.let { getString(R.string.player_bench_percent, it) } ?: notAvailable(),
            batteryCurrentMa?.let { getString(R.string.player_bench_ma, it) } ?: notAvailable(),
            batteryTempC?.let { getString(R.string.player_bench_temp, it) } ?: notAvailable(),
            thermalStatus?.toString() ?: notAvailable(),
        )
        return "$stages\n$vitals"
    }

    /** The warp's fallback, share of warped in-betweens and scene cuts. Null outside the motion-compensated mode. */
    private fun PlaybackStats.warpText(): String? {
        val fallback = warpFallback ?: return null
        val state = getString(
            when (fallback) {
                WarpFallback.None -> R.string.player_warp_on
                WarpFallback.LowConfidence -> R.string.player_warp_low_confidence
                WarpFallback.Thermal -> R.string.player_warp_thermal
                WarpFallback.GpuBudget -> R.string.player_warp_gpu_budget
            },
        )
        val warped = warpPercent?.let { getString(R.string.player_stats_percent, it) } ?: notAvailable()
        val split = inBetweens?.let { "\n${inBetweenText(it)}" } ?: ""
        val line = getString(R.string.player_stats_warp, state, warped, sceneCuts) + split
        val unmatched = lastCutLowConfidence ?: return line
        val toneChange = lastCutHistogram ?: return line
        return "$line\n${getString(R.string.player_stats_last_cut, unmatched, toneChange)}"
    }

    /** Each way of drawing an in-between, as a share of all of them since the file opened. */
    private fun inBetweenText(counts: InBetweenCounts): String {
        val total = counts.total
        fun share(count: Long): String =
            if (total > 0L) getString(R.string.player_stats_percent, count * PERCENT / total) else notAvailable()
        return getString(
            R.string.player_stats_in_betweens,
            share(counts.warped),
            share(counts.searchPending),
            share(counts.notSearched),
            share(counts.lowConfidence),
            share(counts.held),
        )
    }

    /** The current one-second cadence, with the whole-playback average beside it once there is one. */
    private fun PlaybackStats.cadenceText(): String {
        val current = cadenceExactPercent?.let { getString(R.string.player_stats_percent, it) } ?: notAvailable()
        val average = cadenceAverageExactPercent ?: return current
        // One decimal, because the acceptance bar is 99.5% and whole percents cannot show whether it is met.
        return getString(R.string.player_stats_cadence, current, getString(R.string.player_stats_percent_precise, average))
    }

    private fun notAvailable(): String = getString(R.string.player_stats_na)

    private fun renderSeekPosition(position: Micros) {
        // Position updates must not move the thumb while the finger is on it.
        if (seekBarTracking) return
        binding.seekBar.progress = (position.value / MICROS_PER_MILLI).toInt()
    }

    // FOOTER
    private fun bindListeners() = with(binding) {
        chooseButton.setOnClickListener { viewModel.onEvent(PlayerEvent.ChooseFileClicked) }
        playPauseButton.setOnClickListener { viewModel.onEvent(PlayerEvent.PlayPauseClicked) }
        statsButton.setOnClickListener { viewModel.onEvent(PlayerEvent.StatsToggled) }
        logButton.setOnClickListener { viewModel.onEvent(PlayerEvent.LoggingToggled) }
        benchButton.setOnClickListener { viewModel.onEvent(PlayerEvent.BenchToggled) }
        modeButton.setOnClickListener { viewModel.onEvent(PlayerEvent.InterpolationToggled) }
        refreshButton.setOnClickListener { viewModel.onEvent(PlayerEvent.RefreshToggled) }
        viewButton.setOnClickListener { viewModel.onEvent(PlayerEvent.DebugViewCycled) }
        fullscreenButton.setOnClickListener { viewModel.onEvent(PlayerEvent.FullscreenToggled) }
        videoSurface.setOnClickListener { viewModel.onEvent(PlayerEvent.VideoTapped) }
        overlayPlayButton.setOnClickListener { viewModel.onEvent(PlayerEvent.PlayPauseClicked) }
        overlayModeButton.setOnClickListener { viewModel.onEvent(PlayerEvent.InterpolationToggled) }
        overlayRefreshButton.setOnClickListener { viewModel.onEvent(PlayerEvent.RefreshToggled) }
        overlayStatsButton.setOnClickListener { viewModel.onEvent(PlayerEvent.StatsToggled) }
        overlayExitButton.setOnClickListener { viewModel.onEvent(PlayerEvent.FullscreenToggled) }
        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) = Unit

            override fun onStartTrackingTouch(bar: SeekBar) {
                seekBarTracking = true
            }

            // Seek once on release, not on every drag step, so the decoder is not flushed dozens of times.
            override fun onStopTrackingTouch(bar: SeekBar) {
                seekBarTracking = false
                viewModel.onEvent(PlayerEvent.SeekRequested(Micros(bar.progress * MICROS_PER_MILLI)))
            }
        })
    }

    private fun handleEffect(effect: PlayerEffect) {
        when (effect) {
            PlayerEffect.OpenFilePicker -> openDocument.launch(arrayOf(VIDEO_MIME_FILTER))
        }
    }

    override fun onDestroyView() {
        _binding?.videoSurface?.holder?.removeCallback(surfaceCallback)
        _binding = null
        appliedFullscreen = null
        appliedTransport = null
        super.onDestroyView()
    }

    private fun VideoInfo.toLine(): String = getString(
        R.string.player_info,
        width,
        height,
        durationUs.value / MICROS_PER_SECOND,
        hasAudio,
        rotationDegrees,
    )

    private fun EngineError.toMessage(): String = when (this) {
        is EngineError.CodecFailed -> getString(R.string.player_error_codec, diagnostic)
        is EngineError.UnsupportedFormat -> getString(R.string.player_error_unsupported_format, mime)
        is EngineError.GlFailed -> getString(R.string.player_error_gl, glError.toString(16), where)
        is EngineError.SourceUnavailable -> getString(R.string.player_error_source_unavailable, reason)
        EngineError.ThermalThrottled -> getString(R.string.player_error_thermal)
    }
}
