package com.example.ui.player.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.playback.EpisodeChapterMarker
import com.example.playback.PlayerAspectRatio
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurfaceElevated
import com.example.ui.theme.TextPrimary

/**
 * Orkestrator overlay kontrol video player Editorial Midnight Cinema untuk LibVLC.
 * Menggabungkan [PlayerTopBar], [PlayerCenterControls], [PlayerBottomBar], serta status kunci layar.
 */
@Composable
fun PlayerControlsOverlay(
    title: String,
    isPlaying: Boolean,
    currentPosition: Long,
    duration: Long,
    playbackSpeed: Float,
    currentServerName: String,
    aspectRatio: PlayerAspectRatio,
    isLocked: Boolean,
    isFullscreen: Boolean,
    batteryLevel: Int,
    currentTimeString: String,
    currentEpisodeIndex: Int,
    totalEpisodes: Int,
    isBuffering: Boolean = false,
    bufferedPosition: Long = 0L,
    resolutionCodecBadge: String = "",
    usingSoftwareDecoder: Boolean = false,
    hasSubtitles: Boolean = false,
    subtitlesEnabled: Boolean = false,
    audioTrackCount: Int = 0,
    hasPrevEpisode: Boolean = currentEpisodeIndex > 0,
    hasNextEpisode: Boolean = currentEpisodeIndex in 0 until (totalEpisodes - 1),
    showSkipIntro: Boolean = false,
    skipChapterLabel: String = "+85d",
    chapterMarkers: List<EpisodeChapterMarker> = emptyList(),
    onPlayPauseToggle: () -> Unit,
    onSeek: (Long) -> Unit,
    onScrubStateChanged: (Boolean) -> Unit = {},
    onRewind10: () -> Unit,
    onForward10: () -> Unit,
    onSkipIntro: () -> Unit = {},
    onToggleSubtitle: () -> Unit = {},
    onPrevEpisode: () -> Unit = {},
    onNextEpisode: () -> Unit = {},
    onEpisodeChange: (Int) -> Unit,
    onPlaybackSpeedCycle: () -> Unit,
    onLockToggle: () -> Unit,
    onSettingsClick: () -> Unit,
    onServerSelectorClick: () -> Unit,
    onSwitchToWeb: () -> Unit,
    onToggleAspectRatio: () -> Unit,
    onToggleFullscreen: () -> Unit,
    onBack: () -> Unit,
    onDismissControls: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    listOf(
                        Color.Black.copy(alpha = 0.78f),
                        Color.Transparent,
                        Color.Black.copy(alpha = 0.88f)
                    )
                )
            )
            .pointerInput(Unit) {
                detectTapGestures(onTap = { onDismissControls() })
            }
    ) {
        if (isLocked) {
            IconButton(
                onClick = onLockToggle,
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    .size(48.dp)
                    .testTag("player_unlock_btn")
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .background(ObsidianSurfaceElevated.copy(alpha = 0.85f), CircleShape)
                        .border(1.dp, ObsidianBorder, CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Lock,
                        contentDescription = "Buka Kunci Layar",
                        tint = TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        } else {
            Column(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.SpaceBetween
            ) {
                PlayerTopBar(
                    title = title,
                    isFullscreen = isFullscreen,
                    batteryLevel = batteryLevel,
                    currentTimeString = currentTimeString,
                    resolutionCodecBadge = resolutionCodecBadge,
                    usingSoftwareDecoder = usingSoftwareDecoder,
                    onBack = onBack,
                    onSwitchToWeb = onSwitchToWeb,
                    onSettingsClick = onSettingsClick,
                    onLockToggle = onLockToggle
                )

                if (isBuffering) {
                    Spacer(modifier = Modifier.height(1.dp))
                } else {
                    PlayerCenterControls(
                        isPlaying = isPlaying,
                        isFullscreen = isFullscreen,
                        hasPrevEpisode = hasPrevEpisode,
                        hasNextEpisode = hasNextEpisode,
                        onPlayPauseToggle = onPlayPauseToggle,
                        onRewind10 = onRewind10,
                        onForward10 = onForward10,
                        onPrevEpisode = {
                            if (hasPrevEpisode) {
                                onPrevEpisode()
                            } else if (currentEpisodeIndex > 0) {
                                onEpisodeChange(currentEpisodeIndex - 1)
                            }
                        },
                        onNextEpisode = {
                            if (hasNextEpisode) {
                                onNextEpisode()
                            } else if (currentEpisodeIndex < totalEpisodes - 1) {
                                onEpisodeChange(currentEpisodeIndex + 1)
                            }
                        }
                    )
                }

                PlayerBottomBar(
                    currentPosition = currentPosition,
                    bufferedPosition = bufferedPosition,
                    duration = duration,
                    playbackSpeed = playbackSpeed,
                    currentServerName = currentServerName,
                    aspectRatio = aspectRatio,
                    isFullscreen = isFullscreen,
                    showSkipIntro = showSkipIntro,
                    skipChapterLabel = skipChapterLabel,
                    chapterMarkers = chapterMarkers,
                    hasSubtitles = hasSubtitles,
                    subtitlesEnabled = subtitlesEnabled,
                    audioTrackCount = audioTrackCount,
                    onSeek = onSeek,
                    onScrubStateChanged = onScrubStateChanged,
                    onSkipIntro = onSkipIntro,
                    onToggleSubtitle = onToggleSubtitle,
                    onOpenAudioTracks = onSettingsClick,
                    onPlaybackSpeedCycle = onPlaybackSpeedCycle,
                    onServerSelectorClick = onServerSelectorClick,
                    onToggleAspectRatio = onToggleAspectRatio,
                    onToggleFullscreen = onToggleFullscreen
                )
            }
        }
    }
}
