package com.example.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.BatteryManager
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.StreamEmbed
import com.example.playback.EpisodePlaybackChapters
import com.example.playback.PlaybackController
import com.example.playback.PlayerDeviceControlHelper
import com.example.ui.player.controls.FullscreenPlayerDialog
import com.example.ui.player.controls.PlayerAdjustmentType
import com.example.ui.player.controls.PlayerSettingsDialog
import com.example.ui.player.controls.ServerSelectorDialog
import com.example.ui.player.controls.VlcPlayerStage
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Komponen Utama Video Player LibVLC (Thin UI Orchestrator).
 * Mengobservasi StateFlow [PlayerManager] dan [PlaybackController], mengelola siklus hidup LibVLC,
 * posisi resume episode, fullscreen window insets, serta mendelegasikan rendering stage ke [VlcPlayerStage].
 */
@Composable
fun VlcVideoPlayer(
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
    subtitleStyle: String = "Kuning Sinematik",
    preferredQuality: String = "Auto",
    graphicsProfile: String = "Seimbang",
    sourcePageUrl: String? = null,
    chapters: EpisodePlaybackChapters = EpisodePlaybackChapters(),
    preferredServer: String = "Auto (Tercepat & Terbaik)",
    manualServerSelectionTick: Long = 0L,
    autoFastestTriggerTick: Long = 0L,
    onActiveServerChanged: (serverName: String, iframeUrl: String) -> Unit = { _, _ -> },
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
    val engineState by playerManager.engineState.collectAsStateWithLifecycle()
    val isPlayingState by playerManager.isPlaying.collectAsStateWithLifecycle()
    val isBuffering by playerManager.isBuffering.collectAsStateWithLifecycle()
    val bufferingPercent by playerManager.bufferingPercent.collectAsStateWithLifecycle()
    val playerPosition by playerManager.currentPosition.collectAsStateWithLifecycle()
    val playerDuration by playerManager.duration.collectAsStateWithLifecycle()
    val voutCount by playerManager.voutCount.collectAsStateWithLifecycle()
    val isAudioOnly by playerManager.isAudioOnly.collectAsStateWithLifecycle()
    val noVideoOutputDetected by playerManager.noVideoOutputDetected.collectAsStateWithLifecycle()
    val usingSoftwareDecoder by playerManager.usingSoftwareDecoder.collectAsStateWithLifecycle()
    val trackMetadata by playerManager.trackMetadata.collectAsStateWithLifecycle()
    val actualResolution by playerManager.actualVideoResolution.collectAsStateWithLifecycle()
    val availableAudioTracks by playerManager.availableAudioTracks.collectAsStateWithLifecycle()
    val selectedAudioTrackId by playerManager.selectedAudioTrackId.collectAsStateWithLifecycle()
    val availableSubtitles by playerManager.availableSubtitles.collectAsStateWithLifecycle()
    val selectedSubtitleId by playerManager.selectedSubtitleId.collectAsStateWithLifecycle()
    val subtitlesDisabled by playerManager.subtitlesDisabled.collectAsStateWithLifecycle()
    val aspectRatio by playerManager.aspectRatio.collectAsStateWithLifecycle()

    var currentServerName by remember(sourcePageUrl) {
        val embed = streamEmbeds.find { it.iframeUrl == streamUrl } ?: streamEmbeds.firstOrNull()
        mutableStateOf(embed?.serverName ?: "Server 1")
    }
    var activeStreamUrl by remember(sourcePageUrl) {
        mutableStateOf(streamUrl.ifBlank { streamEmbeds.firstOrNull()?.iframeUrl.orEmpty() })
    }
    var episodeResumePositionMs by remember(sourcePageUrl) { mutableLongStateOf(initialPositionMs.coerceAtLeast(0L)) }

    var showControls by remember { mutableStateOf(true) }
    var isLocked by remember { mutableStateOf(false) }
    var isSeeking by remember { mutableStateOf(false) }
    var controlsInteractionTick by remember { mutableLongStateOf(0L) }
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

    var showNextCountdown by remember(streamUrl) { mutableStateOf(false) }
    var nextCountdownSeconds by remember(streamUrl) { mutableIntStateOf(5) }
    var currentTimeString by remember { mutableStateOf("") }
    var batteryLevel by remember { mutableIntStateOf(-1) }

    val latestOnSaveProgress by rememberUpdatedState(onSaveProgress)
    val latestOnActiveServerChanged by rememberUpdatedState(onActiveServerChanged)
    val latestAutoPlayNext by rememberUpdatedState(autoPlayNext)
    val latestHasNextEpisode by rememberUpdatedState(hasNextEpisode)

    val resolutionCodecBadge = remember(actualResolution, trackMetadata) {
        buildList {
            if (actualResolution.isNotBlank()) add(actualResolution)
            if (trackMetadata.videoCodec.isNotBlank()) add(trackMetadata.videoCodec.uppercase(Locale.US))
        }.joinToString(" • ")
    }

    LaunchedEffect(hardwareAccel, dataSaver, subtitleStyle, graphicsProfile) {
        playerManager.configureOptions(
            hardwareAccel = hardwareAccel,
            dataSaver = dataSaver,
            subtitleStyle = subtitleStyle,
            graphicsProfile = graphicsProfile
        )
    }

    DisposableEffect(lifecycleOwner, playerManager) {
        playerManager.attachLifecycle(lifecycleOwner)

        val listener = object : VlcPlaybackListener {
            override fun onEngineStateChanged(state: com.example.playback.PlaybackEngineState) {
                controller.onEngineStateChanged(state)
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) {
                    val (pos, dur) = playerManager.syncPlaybackProgress()
                    if (pos > 0L) {
                        episodeResumePositionMs = pos
                        latestOnSaveProgress(pos, dur)
                    }
                }
            }

            override fun onPlaybackEnded() {
                val (_, dur) = playerManager.syncPlaybackProgress()
                if (dur > 0L) {
                    latestOnSaveProgress(dur, dur)
                }
                if (latestAutoPlayNext && latestHasNextEpisode) {
                    nextCountdownSeconds = 5
                    showNextCountdown = true
                }
            }

            override fun onPlaybackFailure(failure: PlayerFailure) {
                val (pos, _) = playerManager.syncPlaybackProgress()
                controller.handlePlayerFailure(failure, pos.coerceAtLeast(episodeResumePositionMs))
            }
        }

        playerManager.initializePlayer(
            listener = listener,
            hardwareAccel = hardwareAccel,
            dataSaver = dataSaver,
            subtitleStyle = subtitleStyle,
            graphicsProfile = graphicsProfile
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

    LaunchedEffect(controllerState.currentServerName, controllerState.activeEmbedUrl) {
        if (controllerState.activeEmbedUrl.isNotBlank()) {
            currentServerName = controllerState.currentServerName
            activeStreamUrl = controllerState.activeEmbedUrl
            latestOnActiveServerChanged(controllerState.currentServerName, controllerState.activeEmbedUrl)
        }
    }

    LaunchedEffect(sourcePageUrl, streamEmbeds, preferredQuality, dataSaver, autoFastestTriggerTick) {
        if (streamEmbeds.isNotEmpty()) {
            controller.startAutoBestStream(
                embeds = streamEmbeds,
                preferredServer = if (autoFastestTriggerTick > 0L) "Auto" else preferredServer,
                resumePositionMs = episodeResumePositionMs,
                sourcePageUrl = sourcePageUrl,
                preferredQuality = preferredQuality,
                dataSaver = dataSaver
            )
        } else if (streamUrl.isNotBlank()) {
            controller.startStream(
                embedUrl = streamUrl,
                serverName = currentServerName,
                resumePositionMs = episodeResumePositionMs,
                sourcePageUrl = sourcePageUrl,
                preferredQuality = preferredQuality,
                dataSaver = dataSaver
            )
        }
    }

    LaunchedEffect(manualServerSelectionTick) {
        if (manualServerSelectionTick > 0L && streamUrl.isNotBlank()) {
            val matched = streamEmbeds.firstOrNull { it.iframeUrl == streamUrl }
                ?: StreamEmbed(currentServerName, streamUrl)
            currentServerName = matched.serverName
            activeStreamUrl = matched.iframeUrl
            episodeResumePositionMs = playerPosition.coerceAtLeast(episodeResumePositionMs)
            controller.startServerWithFailover(
                selectedEmbed = matched,
                allEmbeds = streamEmbeds,
                resumePositionMs = episodeResumePositionMs,
                sourcePageUrl = sourcePageUrl,
                preferredQuality = preferredQuality,
                dataSaver = dataSaver
            )
        }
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
            ticks++
            if (ticks % 5 == 0 && pos > 0L) {
                latestOnSaveProgress(pos, dur)
            }
            delay(1000)
        }
    }

    val seekRelative: (Long) -> Long = { deltaMs ->
        val basePos = playerPosition.coerceAtLeast(0L)
        val rawDur = playerDuration.takeIf { it > 0L } ?: 0L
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
        VlcPlayerStage(
            title = title,
            activeStreamUrl = activeStreamUrl,
            currentServerName = currentServerName,
            controllerState = controllerState,
            isPlaying = isPlayingState,
            isBuffering = isBuffering,
            bufferingPercent = bufferingPercent,
            isAudioOnly = isAudioOnly,
            noVideoOutputDetected = noVideoOutputDetected,
            usingSoftwareDecoder = usingSoftwareDecoder,
            currentPosition = playerPosition,
            bufferedPosition = 0L,
            duration = playerDuration,
            playbackSpeed = playbackSpeed,
            isSpeedBoosted = isSpeedBoosted,
            resolutionCodecBadge = resolutionCodecBadge,
            hasSubtitles = availableSubtitles.isNotEmpty(),
            subtitlesEnabled = !subtitlesDisabled && availableSubtitles.isNotEmpty(),
            audioTrackCount = availableAudioTracks.size,
            aspectRatio = aspectRatio,
            aspectToastLabel = aspectToastLabel,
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
            onAttachVideoLayout = { layout -> playerManager.attachVideoLayout(layout) },
            onDetachVideoLayout = { layout -> playerManager.detachVideoLayout(layout) },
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
            onSwitchToNative = { controller.switchToNativeManual(episodeResumePositionMs) },
            onRetry = { controller.retryManual(episodeResumePositionMs) },
            onRetrySoftwareDecoder = {
                controller.retryManual(episodeResumePositionMs, forceSoftwareDecoder = true)
            },
            onToggleAspectRatio = {
                val nextRatio = playerManager.cycleAspectRatio()
                aspectToastLabel = PlayerDeviceControlHelper.aspectRatioLabel(nextRatio)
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
            aspectRatio = aspectRatio,
            availableAudioTracks = availableAudioTracks,
            selectedAudioTrackId = selectedAudioTrackId,
            availableSubtitles = availableSubtitles,
            selectedSubtitleId = selectedSubtitleId,
            subtitlesDisabled = subtitlesDisabled,
            currentServerName = currentServerName,
            trackMetadata = trackMetadata,
            engineState = engineState,
            voutCount = voutCount,
            usingSoftwareDecoder = usingSoftwareDecoder,
            onSpeedSelected = { speed ->
                playbackSpeed = speed
                playerManager.setPlaybackSpeed(speed)
            },
            onAspectRatioSelected = { ratio ->
                playerManager.setAspectRatio(ratio)
                aspectToastLabel = PlayerDeviceControlHelper.aspectRatioLabel(ratio)
                aspectToastTrigger++
            },
            onAudioTrackSelected = { audioId ->
                playerManager.selectAudioTrack(audioId)
                showSettingsDialog = false
            },
            onSubtitleSelected = { trackId ->
                playerManager.selectSubtitle(trackId)
                showSettingsDialog = false
            },
            onDismissRequest = { showSettingsDialog = false }
        )
    }

    if (showServerSelector) {
        ServerSelectorDialog(
            streamEmbeds = streamEmbeds,
            currentServerName = currentServerName,
            controllerState = controllerState,
            onServerSelected = { embed ->
                episodeResumePositionMs = playerPosition.coerceAtLeast(episodeResumePositionMs)
                currentServerName = embed.serverName
                activeStreamUrl = embed.iframeUrl
                latestOnActiveServerChanged(embed.serverName, embed.iframeUrl)
                controller.startServerWithFailover(
                    selectedEmbed = embed,
                    allEmbeds = streamEmbeds,
                    resumePositionMs = episodeResumePositionMs,
                    sourcePageUrl = sourcePageUrl,
                    preferredQuality = preferredQuality,
                    dataSaver = dataSaver
                )
                showServerSelector = false
            },
            onAutoBestRequested = {
                episodeResumePositionMs = playerPosition.coerceAtLeast(episodeResumePositionMs)
                controller.startAutoBestStream(
                    embeds = streamEmbeds,
                    preferredServer = "Auto",
                    resumePositionMs = episodeResumePositionMs,
                    sourcePageUrl = sourcePageUrl,
                    preferredQuality = preferredQuality,
                    dataSaver = dataSaver
                )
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
