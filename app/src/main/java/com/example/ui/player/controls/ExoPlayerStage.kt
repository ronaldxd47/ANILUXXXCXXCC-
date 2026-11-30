package com.example.ui.player.controls

import android.app.Activity
import android.content.pm.ActivityInfo
import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.CaptionStyleCompat
import androidx.media3.ui.PlayerView
import com.example.R
import com.example.playback.EpisodeChapterMarker
import com.example.playback.PlaybackUiState
import com.example.ui.PlaybackEngine
import com.example.ui.player.WebPlayerView
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurfaceElevated
import com.example.ui.theme.TextPrimary

/**
 * Kontainer Dialog fullscreen dengan pengaturan orientasi landscape & system bars immersif.
 */
@Composable
fun FullscreenPlayerDialog(
    activity: Activity?,
    onDismiss: () -> Unit,
    content: @Composable () -> Unit
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        DisposableEffect(Unit) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            activity?.window?.let { win ->
                val controllerInsets = WindowCompat.getInsetsController(win, win.decorView)
                controllerInsets.hide(WindowInsetsCompat.Type.systemBars())
                controllerInsets.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
            onDispose {
                activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                activity?.window?.let { win ->
                    val controllerInsets = WindowCompat.getInsetsController(win, win.decorView)
                    controllerInsets.show(WindowInsetsCompat.Type.systemBars())
                }
            }
        }
        content()
    }
}

/**
 * Surface stage pemutar video yang menyatukan rendering TextureView Media3 ExoPlayer,
 * WebView Sandbox fallback, gesture handler, indikator HUD, serta kontrol overlay.
 */
@OptIn(UnstableApi::class)
@Composable
fun ExoPlayerStage(
    title: String,
    activeStreamUrl: String,
    currentServerName: String,
    controllerState: PlaybackUiState,
    exoPlayer: ExoPlayer?,
    isPlaying: Boolean,
    isBuffering: Boolean,
    currentPosition: Long,
    bufferedPosition: Long,
    duration: Long,
    playbackSpeed: Float,
    isSpeedBoosted: Boolean,
    bandwidthSpeedText: String,
    actualResolution: String,
    hasSubtitles: Boolean,
    subtitlesEnabled: Boolean,
    resizeMode: Int,
    aspectToastLabel: String?,
    captionStyle: CaptionStyleCompat,
    showControls: Boolean,
    isLocked: Boolean,
    isFullscreen: Boolean,
    batteryLevel: Int,
    currentTimeString: String,
    currentEpisodeIndex: Int,
    totalEpisodes: Int,
    hasPrevEpisode: Boolean,
    hasNextEpisode: Boolean,
    showSkipChapter: Boolean,
    skipChapterLabel: String,
    chapterMarkers: List<EpisodeChapterMarker>,
    showNextCountdown: Boolean,
    nextEpisodeTitle: String?,
    nextCountdownSeconds: Int,
    doubleTapSeekSide: String?,
    doubleTapSeekAmount: Int,
    adjustmentType: PlayerAdjustmentType?,
    adjustmentPercent: Int,
    onTapSurface: () -> Unit,
    onDoubleTapSeek: (Boolean) -> Unit,
    onBrightnessGesture: (Float) -> Unit,
    onVolumeGesture: (Float) -> Unit,
    onLongPressSpeedStart: () -> Unit,
    onLongPressSpeedEnd: () -> Unit,
    onPlayPauseToggle: () -> Unit,
    onSeek: (Long) -> Unit,
    onScrubStateChanged: (Boolean) -> Unit,
    onRewind10: () -> Unit,
    onForward10: () -> Unit,
    onSkipIntro: () -> Unit,
    onToggleSubtitle: () -> Unit,
    onPrevEpisode: () -> Unit,
    onNextEpisode: () -> Unit,
    onEpisodeChange: (Int) -> Unit,
    onPlaybackSpeedCycle: () -> Unit,
    onLockToggle: () -> Unit,
    onSettingsClick: () -> Unit,
    onServerSelectorClick: () -> Unit,
    onSwitchToWeb: () -> Unit,
    onSwitchToExo: () -> Unit,
    onRetry: () -> Unit,
    onToggleAspectRatio: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onBack: () -> Unit,
    onDismissControls: () -> Unit,
    onAutoPlayNow: () -> Unit,
    onAutoPlayCancel: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isWebMode = controllerState.activeEngine == PlaybackEngine.WEBVIEW ||
        (controllerState.resolvedStream != null && !controllerState.resolvedStream.isDirect)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (isWebMode && !controllerState.isResolving) {
            val stream = controllerState.resolvedStream
            val webUrl = if (!controllerState.fallbackPreferIframe && stream?.url?.isNotBlank() == true) {
                stream.url
            } else {
                stream?.originalIframeUrl?.takeIf { it.isNotBlank() && !it.contains(".m3u8", ignoreCase = true) }
                    ?: activeStreamUrl
            }

            WebPlayerView(
                url = webUrl,
                title = title,
                headers = stream?.headers ?: emptyMap(),
                baseUrl = stream?.originalIframeUrl
                    ?: stream?.headers?.get("Referer")
                    ?: activeStreamUrl,
                onBack = onBack,
                onSwitchToExo = onSwitchToExo,
                onOpenServerSelector = onServerSelectorClick,
                onToggleFullscreen = onToggleFullscreen,
                isFullscreen = isFullscreen
            )
        } else {
            AndroidView(
                factory = { ctx ->
                    val inflated = LayoutInflater.from(ctx)
                        .inflate(R.layout.view_exo_texture_player, null, false) as PlayerView
                    inflated.apply {
                        useController = false
                        setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                        artworkDisplayMode = PlayerView.ARTWORK_DISPLAY_MODE_OFF
                        keepScreenOn = isPlaying || isBuffering
                        this.resizeMode = resizeMode
                        this.player = exoPlayer
                        subtitleView?.apply {
                            setApplyEmbeddedStyles(false)
                            setStyle(captionStyle)
                        }
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                    }
                },
                update = { view ->
                    view.resizeMode = resizeMode
                    view.keepScreenOn = isPlaying || isBuffering
                    view.subtitleView?.apply {
                        setApplyEmbeddedStyles(false)
                        setStyle(captionStyle)
                    }
                    if (view.player !== exoPlayer) {
                        view.player = exoPlayer
                    }
                },
                onReset = { view ->
                    view.keepScreenOn = false
                    view.player = null
                },
                onRelease = { view ->
                    view.keepScreenOn = false
                    view.player = null
                },
                modifier = Modifier
                    .fillMaxSize()
                    .testTag("exo_player_surface")
                    .playerGestureHandler(
                        enabled = !isLocked,
                        onTap = onTapSurface,
                        onDoubleTapSeek = onDoubleTapSeek,
                        onBrightnessGesture = onBrightnessGesture,
                        onVolumeGesture = onVolumeGesture,
                        onLongPressSpeedStart = onLongPressSpeedStart,
                        onLongPressSpeedEnd = onLongPressSpeedEnd
                    )
            )

            if (controllerState.isResolving) {
                ResolvingOverlay(
                    stageLabel = controllerState.pipelineStageLabel,
                    onSwitchToWeb = onSwitchToWeb
                )
            }

            if (isBuffering && !controllerState.isResolving && !controllerState.hasPlaybackError) {
                BufferingOverlay()
            }

            if (controllerState.hasPlaybackError) {
                PlaybackErrorOverlay(
                    errorMessage = controllerState.playbackErrorMessage,
                    onRetry = onRetry,
                    onSwitchToWeb = onSwitchToWeb,
                    onOpenServerSelector = onServerSelectorClick
                )
            }

            if (showNextCountdown) {
                AutoPlayCountdownOverlay(
                    nextEpisodeTitle = nextEpisodeTitle.orEmpty(),
                    secondsRemaining = nextCountdownSeconds,
                    onPlayNow = onAutoPlayNow,
                    onCancel = onAutoPlayCancel
                )
            }

            DoubleTapSeekFeedback(
                seekSide = doubleTapSeekSide,
                seekAmount = doubleTapSeekAmount,
                isFullscreen = isFullscreen
            )

            PlayerAdjustmentHud(
                type = adjustmentType,
                percent = adjustmentPercent
            )

            FastForward2xBadge(
                visible = isSpeedBoosted && adjustmentType == null
            )

            AnimatedVisibility(
                visible = aspectToastLabel != null && adjustmentType == null && !isSpeedBoosted,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 20.dp)
            ) {
                aspectToastLabel?.let { label ->
                    Surface(
                        color = ObsidianSurfaceElevated.copy(alpha = 0.9f),
                        shape = CircleShape,
                        border = BorderStroke(1.dp, ObsidianBorder)
                    ) {
                        Text(
                            text = "Rasio: $label",
                            color = TextPrimary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                        )
                    }
                }
            }

            AnimatedVisibility(
                visible = showControls,
                enter = fadeIn(),
                exit = fadeOut()
            ) {
                PlayerControlsOverlay(
                    title = title,
                    isPlaying = isPlaying,
                    currentPosition = currentPosition,
                    bufferedPosition = bufferedPosition,
                    duration = duration,
                    playbackSpeed = playbackSpeed,
                    bandwidthSpeedText = bandwidthSpeedText,
                    actualResolution = actualResolution,
                    hasSubtitles = hasSubtitles,
                    subtitlesEnabled = subtitlesEnabled,
                    currentServerName = currentServerName,
                    resizeMode = resizeMode,
                    isLocked = isLocked,
                    isFullscreen = isFullscreen,
                    batteryLevel = batteryLevel,
                    currentTimeString = currentTimeString,
                    currentEpisodeIndex = currentEpisodeIndex,
                    totalEpisodes = totalEpisodes,
                    hasPrevEpisode = hasPrevEpisode,
                    hasNextEpisode = hasNextEpisode,
                    showSkipIntro = showSkipChapter,
                    skipChapterLabel = skipChapterLabel,
                    chapterMarkers = chapterMarkers,
                    onPlayPauseToggle = onPlayPauseToggle,
                    onSeek = onSeek,
                    onScrubStateChanged = onScrubStateChanged,
                    onRewind10 = onRewind10,
                    onForward10 = onForward10,
                    onSkipIntro = onSkipIntro,
                    onToggleSubtitle = onToggleSubtitle,
                    onPrevEpisode = onPrevEpisode,
                    onNextEpisode = onNextEpisode,
                    onEpisodeChange = onEpisodeChange,
                    onPlaybackSpeedCycle = onPlaybackSpeedCycle,
                    onLockToggle = onLockToggle,
                    onSettingsClick = onSettingsClick,
                    onServerSelectorClick = onServerSelectorClick,
                    onSwitchToWeb = onSwitchToWeb,
                    onToggleAspectRatio = onToggleAspectRatio,
                    onToggleFullscreen = onToggleFullscreen,
                    onBack = onBack,
                    onDismissControls = onDismissControls
                )
            }
        }
    }
}
