package com.example.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.BatteryManager
import androidx.annotation.OptIn
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.example.data.StreamEmbed
import com.example.playback.EpisodePlaybackChapters
import com.example.playback.PlaybackController
import com.example.playback.PlayerDeviceControlHelper
import com.example.ui.player.controls.ExoPlayerStage
import com.example.ui.player.controls.FullscreenPlayerDialog
import com.example.ui.player.controls.PlayerAdjustmentType
import com.example.ui.player.controls.PlayerSettingsDialog
import com.example.ui.player.controls.ServerSelectorDialog
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Komponen Utama Video Player (Thin UI Orchestrator).
 * Mengobservasi StateFlow [PlayerManager] dan [PlaybackController], mengelola siklus hidup player,
 * fullscreen window insets, serta mendelegasikan rendering stage ke [ExoPlayerStage].
 */
@OptIn(UnstableApi::class)
@Composable
fun ExoVideoPlayer(
    title: String,
    streamUrl: String,
    streamEmbeds: List<StreamEmbed>,
    currentEpisodeIndex: Int,
    totalEpisodes: Int,
    hasPrevEpisode: Boolean = currentEpisodeIndex > 0,
    hasNextEpisode: Boolean = currentEpisodeIndex in 0 until (totalEpisodes - 1),
    nextEpisodeTitle: String? = null,
    onPrevEpisode: () -> Unit = { if (currentEpisodeIndex > 0) Unit },
    onNextEpisode: () -> Unit = {},
    onEpisodeChange: (Int) -> Unit,
    onBack: () -> Unit,
    initialPositionMs: Long = 0L,
    hardwareAccel: Boolean = true,
    dataSaver: Boolean = false,
    autoPlayNext: Boolean = true,
    defaultQuality: String = "Auto",
    subtitleStyle: String = "Kuning Sinematik",
    chapters: EpisodePlaybackChapters = EpisodePlaybackChapters(),
    onSaveProgress: (positionMs: Long, durationMs: Long) -> Unit = { _, _ -> },
    onPlaybackEnded: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val activity = remember(context) { context.findActivity() }
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val playerManager = remember(context) { PlayerManager.getInstance(context) }
    val controller = remember(context, playerManager) { PlaybackController(context, playerManager, scope) }

    val controllerState by controller.state.collectAsStateWithLifecycle()
    val exoPlayer by playerManager.playerFlow.collectAsStateWithLifecycle()
    val isPlayingState by playerManager.isPlaying.collectAsStateWithLifecycle()
    val isBuffering by playerManager.isBuffering.collectAsStateWithLifecycle()
    val playerPosition by playerManager.currentPosition.collectAsStateWithLifecycle()
    val playerBufferedPosition by playerManager.bufferedPosition.collectAsStateWithLifecycle()
    val playerDuration by playerManager.duration.collectAsStateWithLifecycle()
    val availableQualities by playerManager.availableQualities.collectAsStateWithLifecycle()
    val currentQuality by playerManager.currentQuality.collectAsStateWithLifecycle()
    val actualResolution by playerManager.actualVideoResolution.collectAsStateWithLifecycle()
    val availableSubtitles by playerManager.availableSubtitles.collectAsStateWithLifecycle()
    val selectedSubtitleId by playerManager.selectedSubtitleId.collectAsStateWithLifecycle()
    val subtitlesDisabled by playerManager.subtitlesDisabled.collectAsStateWithLifecycle()

    var currentServerName by remember(streamUrl) {
        val embed = streamEmbeds.find { it.iframeUrl == streamUrl }
        mutableStateOf(embed?.serverName ?: "Server Default")
    }
    var activeStreamUrl by remember(streamUrl) { mutableStateOf(streamUrl) }
    var episodeResumePositionMs by remember(streamUrl) { mutableLongStateOf(initialPositionMs.coerceAtLeast(0L)) }

    var showControls by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var isSeeking by remember { mutableStateOf(false) }
    var controlsInteractionTick by remember { mutableLongStateOf(0L) }
    var resizeMode by remember { mutableIntStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT) }
    var playbackSpeed by remember { mutableFloatStateOf(1.0f) }
    var isSpeedBoosted by remember { mutableStateOf(false) }
    var isFullscreen by remember { mutableStateOf(false) }

    var showSettingsDialog by remember { mutableStateOf(false) }
    var showServerSelector by remember { mutableStateOf(false) }

    var doubleTapSeekSide by remember { mutableStateOf<String?>(null) }
    var doubleTapSeekAmount by remember { mutableIntStateOf(0) }
    var doubleTapAnimTrigger by remember { mutableLongStateOf(0L) }

    var brightnessFraction by remember(activity) {
        mutableFloatStateOf(PlayerDeviceControlHelper.getCurrentBrightnessFraction(activity))
    }
    var volumeFraction by remember(context) {
        mutableFloatStateOf(PlayerDeviceControlHelper.getCurrentVolumeFraction(context))
    }
    var activeAdjustmentType by remember { mutableStateOf<PlayerAdjustmentType?>(null) }
    var activeAdjustmentPercent by remember { mutableIntStateOf(0) }
    var adjustmentTrigger by remember { mutableLongStateOf(0L) }

    var aspectToastLabel by remember { mutableStateOf<String?>(null) }
    var aspectToastTrigger by remember { mutableLongStateOf(0L) }

    var bandwidthSpeedText by remember { mutableStateOf("Auto") }
    var showNextCountdown by remember(streamUrl) { mutableStateOf(false) }
    var nextCountdownSeconds by remember(streamUrl) { mutableIntStateOf(5) }
    var currentTimeString by remember { mutableStateOf("") }
    var batteryLevel by remember { mutableIntStateOf(-1) }

    val captionStyle = remember(subtitleStyle) {
        PlayerManager.toCaptionStyleCompat(subtitleStyle)
    }

    val latestOnSaveProgress by rememberUpdatedState(onSaveProgress)
    val latestAutoPlayNext by rememberUpdatedState(autoPlayNext)
    val latestHasNextEpisode by rememberUpdatedState(hasNextEpisode)

    LaunchedEffect(hardwareAccel, dataSaver, defaultQuality) {
        playerManager.configureOptions(
            hardwareAccel = hardwareAccel,
            dataSaver = dataSaver,
            defaultQuality = defaultQuality
        )
    }

    DisposableEffect(lifecycleOwner, playerManager) {
        playerManager.attachLifecycle(lifecycleOwner)

        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) {
                    val (pos, dur) = playerManager.syncPlaybackProgress()
                    if (pos > 0L) {
                        episodeResumePositionMs = pos
                        latestOnSaveProgress(pos, dur)
                    }
                }
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_ENDED) {
                    val (_, dur) = playerManager.syncPlaybackProgress()
                    if (dur > 0L) {
                        latestOnSaveProgress(dur, dur)
                    }
                    if (latestAutoPlayNext && latestHasNextEpisode) {
                        nextCountdownSeconds = 5
                        showNextCountdown = true
                    }
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                val (pos, _) = playerManager.syncPlaybackProgress()
                controller.handlePlayerError(error, pos)
            }
        }

        playerManager.initializePlayer(
            refererUrl = streamUrl,
            externalListener = listener,
            hardwareAccel = hardwareAccel
        )

        onDispose {
            val (lastPos, lastDur) = playerManager.syncPlaybackProgress()
            if (lastPos > 0L) {
                latestOnSaveProgress(lastPos, lastDur)
            }
            controller.dispose()
            playerManager.detachLifecycle()
            playerManager.releasePlayer()
        }
    }

    LaunchedEffect(activeStreamUrl, currentServerName) {
        controller.startStream(
            embedUrl = activeStreamUrl,
            serverName = currentServerName,
            resumePositionMs = episodeResumePositionMs
        )
    }

    LaunchedEffect(doubleTapAnimTrigger) {
        if (doubleTapAnimTrigger > 0L) {
            delay(750)
            doubleTapSeekSide = null
            doubleTapSeekAmount = 0
        }
    }

    LaunchedEffect(adjustmentTrigger) {
        if (adjustmentTrigger > 0L) {
            delay(950)
            activeAdjustmentType = null
        }
    }

    LaunchedEffect(aspectToastTrigger) {
        if (aspectToastTrigger > 0L) {
            delay(1100)
            aspectToastLabel = null
        }
    }

    LaunchedEffect(showNextCountdown) {
        if (showNextCountdown) {
            for (sec in 5 downTo 1) {
                nextCountdownSeconds = sec
                delay(1000)
                if (!showNextCountdown) return@LaunchedEffect
            }
            showNextCountdown = false
            onPlaybackEnded()
        }
    }

    LaunchedEffect(isFullscreen, showControls) {
        if (isFullscreen && showControls) {
            val bm = context.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
            batteryLevel = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
            val sdf = SimpleDateFormat("HH:mm", Locale.getDefault())
            currentTimeString = sdf.format(Date())
        }
    }

    LaunchedEffect(showControls, isPlayingState, isSeeking, controlsInteractionTick, isLocked) {
        if (showControls && isPlayingState && !isLocked && !isSeeking) {
            delay(3000)
            showControls = false
        }
    }

    LaunchedEffect(isPlayingState) {
        var ticks = 0
        while (isPlayingState) {
            val (pos, dur) = playerManager.syncPlaybackProgress()
            if (pos > 0L) {
                episodeResumePositionMs = pos
            }
            bandwidthSpeedText = playerManager.getFormattedBandwidthSpeed()
            ticks++
            if (ticks % 5 == 0 && pos > 0L) {
                latestOnSaveProgress(pos, dur)
            }
            delay(1000)
        }
    }

    val seekRelative: (Long) -> Long = { deltaMs ->
        val p = playerManager.player ?: exoPlayer
        val basePos = p?.currentPosition?.coerceAtLeast(0L) ?: playerPosition
        val rawDur = p?.duration?.takeIf { it > 0L } ?: playerDuration
        val target = if (rawDur > 0L) {
            (basePos + deltaMs).coerceIn(0L, rawDur)
        } else {
            (basePos + deltaMs).coerceAtLeast(0L)
        }
        playerManager.seekTo(target)
        episodeResumePositionMs = target
        target
    }

    val activeSkipSegment = remember(playerPosition, playerDuration, chapters) {
        chapters.activeSkippableSegment(playerPosition, playerDuration)
    }

    val stageSlot: @Composable (Boolean, Modifier) -> Unit = { fullscreenMode, stageModifier ->
        ExoPlayerStage(
            title = title,
            activeStreamUrl = activeStreamUrl,
            currentServerName = currentServerName,
            controllerState = controllerState,
            exoPlayer = exoPlayer,
            isPlaying = isPlayingState,
            isBuffering = isBuffering,
            currentPosition = playerPosition,
            bufferedPosition = playerBufferedPosition,
            duration = playerDuration,
            playbackSpeed = playbackSpeed,
            isSpeedBoosted = isSpeedBoosted,
            bandwidthSpeedText = bandwidthSpeedText,
            actualResolution = actualResolution,
            hasSubtitles = availableSubtitles.isNotEmpty(),
            subtitlesEnabled = !subtitlesDisabled && availableSubtitles.isNotEmpty(),
            resizeMode = resizeMode,
            aspectToastLabel = aspectToastLabel,
            captionStyle = captionStyle,
            showControls = showControls,
            isLocked = isLocked,
            isFullscreen = fullscreenMode,
            batteryLevel = batteryLevel,
            currentTimeString = currentTimeString,
            currentEpisodeIndex = currentEpisodeIndex,
            totalEpisodes = totalEpisodes,
            hasPrevEpisode = hasPrevEpisode,
            hasNextEpisode = hasNextEpisode,
            showSkipChapter = activeSkipSegment != null,
            skipChapterLabel = if (chapters.markers.isNotEmpty() && activeSkipSegment != null) {
                activeSkipSegment.skipActionLabel()
            } else {
                "+85d"
            },
            chapterMarkers = chapters.markers,
            showNextCountdown = showNextCountdown,
            nextEpisodeTitle = nextEpisodeTitle,
            nextCountdownSeconds = nextCountdownSeconds,
            doubleTapSeekSide = doubleTapSeekSide,
            doubleTapSeekAmount = doubleTapSeekAmount,
            adjustmentType = activeAdjustmentType,
            adjustmentPercent = activeAdjustmentPercent,
            onTapSurface = {
                showControls = !showControls
                if (showControls) controlsInteractionTick++
            },
            onDoubleTapSeek = { isRight ->
                val side = if (isRight) "right" else "left"
                doubleTapSeekAmount = if (doubleTapSeekSide == side) doubleTapSeekAmount + 10 else 10
                doubleTapSeekSide = side
                doubleTapAnimTrigger++
                seekRelative(if (isRight) 10_000L else -10_000L)
                showControls = true
                controlsInteractionTick++
            },
            onBrightnessGesture = { delta ->
                val (nextFrac, pct) = PlayerDeviceControlHelper.applyBrightnessDelta(
                    activity = activity,
                    currentFraction = brightnessFraction,
                    deltaFraction = delta
                )
                brightnessFraction = nextFrac
                activeAdjustmentType = PlayerAdjustmentType.BRIGHTNESS
                activeAdjustmentPercent = pct
                adjustmentTrigger++
            },
            onVolumeGesture = { delta ->
                val (nextFrac, pct) = PlayerDeviceControlHelper.applyVolumeDelta(
                    context = context,
                    currentFraction = volumeFraction,
                    deltaFraction = delta
                )
                volumeFraction = nextFrac
                activeAdjustmentType = PlayerAdjustmentType.VOLUME
                activeAdjustmentPercent = pct
                adjustmentTrigger++
            },
            onLongPressSpeedStart = {
                if (!isSpeedBoosted) {
                    isSpeedBoosted = true
                    playerManager.setPlaybackSpeed(2.0f)
                }
            },
            onLongPressSpeedEnd = {
                if (isSpeedBoosted) {
                    isSpeedBoosted = false
                    playerManager.setPlaybackSpeed(playbackSpeed)
                }
            },
            onPlayPauseToggle = {
                playerManager.togglePlayPause()
                controlsInteractionTick++
            },
            onSeek = { targetMs ->
                playerManager.seekTo(targetMs)
                episodeResumePositionMs = targetMs
                controlsInteractionTick++
            },
            onScrubStateChanged = { scrubbing ->
                isSeeking = scrubbing
                controlsInteractionTick++
            },
            onRewind10 = {
                seekRelative(-10_000L)
                controlsInteractionTick++
            },
            onForward10 = {
                seekRelative(10_000L)
                controlsInteractionTick++
            },
            onSkipIntro = {
                val targetEnd = activeSkipSegment?.endMs
                if (targetEnd != null && chapters.markers.isNotEmpty()) {
                    playerManager.seekTo(targetEnd)
                    episodeResumePositionMs = targetEnd
                } else {
                    seekRelative(85_000L)
                }
                controlsInteractionTick++
            },
            onToggleSubtitle = {
                if (subtitlesDisabled) {
                    val targetId = selectedSubtitleId ?: availableSubtitles.firstOrNull()?.id
                    playerManager.selectSubtitle(targetId)
                } else {
                    playerManager.selectSubtitle(null)
                }
                controlsInteractionTick++
            },
            onPrevEpisode = {
                onSaveProgress(playerPosition, playerDuration)
                onPrevEpisode()
                controlsInteractionTick++
            },
            onNextEpisode = {
                onSaveProgress(playerPosition, playerDuration)
                onNextEpisode()
                controlsInteractionTick++
            },
            onEpisodeChange = { idx ->
                onSaveProgress(playerPosition, playerDuration)
                onEpisodeChange(idx)
                controlsInteractionTick++
            },
            onPlaybackSpeedCycle = {
                playbackSpeed = when (playbackSpeed) {
                    1.0f -> 1.25f
                    1.25f -> 1.5f
                    1.5f -> 2.0f
                    2.0f -> 0.75f
                    else -> 1.0f
                }
                playerManager.setPlaybackSpeed(playbackSpeed)
                controlsInteractionTick++
            },
            onLockToggle = {
                isLocked = !isLocked
                controlsInteractionTick++
            },
            onSettingsClick = { showSettingsDialog = true },
            onServerSelectorClick = { showServerSelector = true },
            onSwitchToWeb = { controller.switchToWebManual() },
            onSwitchToExo = { controller.switchToExoManual(episodeResumePositionMs) },
            onRetry = { controller.retryManual(episodeResumePositionMs) },
            onToggleAspectRatio = {
                val nextMode = PlayerDeviceControlHelper.nextResizeMode(resizeMode)
                resizeMode = nextMode
                aspectToastLabel = PlayerDeviceControlHelper.resizeModeLabel(nextMode)
                aspectToastTrigger++
                controlsInteractionTick++
            },
            onToggleFullscreen = { isFullscreen = !fullscreenMode },
            onBack = onBack,
            onDismissControls = { showControls = false },
            onAutoPlayNow = {
                showNextCountdown = false
                onPlaybackEnded()
            },
            onAutoPlayCancel = { showNextCountdown = false },
            modifier = stageModifier
        )
    }

    if (isFullscreen) {
        FullscreenPlayerDialog(
            activity = activity,
            onDismiss = { isFullscreen = false }
        ) {
            stageSlot(true, Modifier.fillMaxSize())
        }
    } else {
        stageSlot(false, modifier)
    }

    if (showSettingsDialog) {
        PlayerSettingsDialog(
            playbackSpeed = playbackSpeed,
            currentQuality = currentQuality,
            availableQualities = availableQualities,
            availableSubtitles = availableSubtitles,
            selectedSubtitleId = selectedSubtitleId,
            subtitlesDisabled = subtitlesDisabled,
            resizeMode = resizeMode,
            currentServerName = currentServerName,
            actualResolution = actualResolution,
            onSpeedSelected = { speed ->
                playbackSpeed = speed
                playerManager.setPlaybackSpeed(speed)
            },
            onQualitySelected = { quality ->
                playerManager.setVideoQuality(quality)
                showSettingsDialog = false
            },
            onSubtitleSelected = { trackId ->
                playerManager.selectSubtitle(trackId)
                showSettingsDialog = false
            },
            onAspectRatioSelected = { mode ->
                resizeMode = mode
                aspectToastLabel = PlayerDeviceControlHelper.resizeModeLabel(mode)
                aspectToastTrigger++
            },
            onDismissRequest = { showSettingsDialog = false }
        )
    }

    if (showServerSelector) {
        ServerSelectorDialog(
            streamEmbeds = streamEmbeds,
            currentServerName = currentServerName,
            onServerSelected = { embed ->
                episodeResumePositionMs = playerPosition.coerceAtLeast(episodeResumePositionMs)
                currentServerName = embed.serverName
                activeStreamUrl = embed.iframeUrl
                showServerSelector = false
            },
            onDismissRequest = { showServerSelector = false }
        )
    }
}

private fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
