package com.example.ui.player.controls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Audiotrack
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.ZoomOutMap
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.playback.EpisodeChapterMarker
import com.example.playback.PlayerAspectRatio
import com.example.ui.theme.AmberGold
import com.example.ui.theme.CrimsonPrimary
import com.example.ui.theme.ObsidianSurfaceElevated
import com.example.ui.theme.SkyAccent
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.utils.FormatUtils
import kotlin.math.abs

/**
 * Bottom bar overlay player untuk LibVLC:
 * floating scrub preview pill, chapter markers, timestamp mono, Skip Intro/Outro,
 * toggle Subtitle CC, chip Audio Track (bila multi-audio), speed chip, server & rasio layar, serta fullscreen.
 */
@Composable
internal fun PlayerBottomBar(
    currentPosition: Long,
    bufferedPosition: Long,
    duration: Long,
    playbackSpeed: Float,
    currentServerName: String,
    aspectRatio: PlayerAspectRatio,
    isFullscreen: Boolean,
    showSkipIntro: Boolean,
    skipChapterLabel: String = "+85d",
    chapterMarkers: List<EpisodeChapterMarker> = emptyList(),
    hasSubtitles: Boolean,
    subtitlesEnabled: Boolean,
    audioTrackCount: Int = 0,
    onSeek: (Long) -> Unit,
    onScrubStateChanged: (Boolean) -> Unit = {},
    onSkipIntro: () -> Unit,
    onToggleSubtitle: () -> Unit,
    onOpenAudioTracks: () -> Unit = {},
    onPlaybackSpeedCycle: () -> Unit,
    onServerSelectorClick: () -> Unit,
    onToggleAspectRatio: () -> Unit,
    onToggleFullscreen: () -> Unit
) {
    var isScrubbing by remember { mutableStateOf(false) }
    var scrubFraction by remember { mutableFloatStateOf(0f) }

    val playbackFraction = if (duration > 0L) (currentPosition.toFloat() / duration).coerceIn(0f, 1f) else 0f
    val bufferedFraction = if (duration > 0L && bufferedPosition > 0L) {
        (bufferedPosition.toFloat() / duration).coerceIn(0f, 1f)
    } else 0f
    val displayedFraction = if (isScrubbing) scrubFraction else playbackFraction
    val displayedPositionMs = if (isScrubbing && duration > 0L) {
        (scrubFraction * duration).toLong().coerceIn(0L, duration)
    } else {
        currentPosition
    }
    val activeScrubChapter = remember(isScrubbing, displayedPositionMs, chapterMarkers) {
        if (isScrubbing) chapterMarkers.firstOrNull { it.contains(displayedPositionMs) } else null
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Transparent, Color.Black.copy(alpha = 0.92f))
                )
            )
            .padding(
                horizontal = if (isFullscreen) 14.dp else 8.dp,
                vertical = if (isFullscreen) 6.dp else 0.dp
            )
    ) {
        AnimatedVisibility(
            visible = isScrubbing && duration > 0L,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.CenterHorizontally)
        ) {
            val deltaMs = displayedPositionMs - currentPosition
            val deltaPrefix = if (deltaMs >= 0L) "+" else "-"
            Surface(
                color = ObsidianSurfaceElevated.copy(alpha = 0.95f),
                shape = RoundedCornerShape(10.dp),
                border = BorderStroke(1.dp, CrimsonPrimary.copy(alpha = 0.65f)),
                modifier = Modifier
                    .padding(bottom = 4.dp)
                    .testTag("player_scrub_preview_pill")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (activeScrubChapter != null) {
                        Text(
                            text = activeScrubChapter.title,
                            color = AmberGold,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = FormatUtils.formatTime(displayedPositionMs),
                        color = TextPrimary,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "($deltaPrefix${FormatUtils.formatTime(abs(deltaMs))})",
                        color = TextSecondary,
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(if (isFullscreen) 28.dp else 22.dp),
            contentAlignment = Alignment.Center
        ) {
            BoxWithConstraints(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 8.dp)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color.White.copy(alpha = 0.16f))
            ) {
                if (bufferedFraction > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(bufferedFraction)
                            .background(Color.White.copy(alpha = 0.36f))
                    )
                }
                if (duration > 0L && chapterMarkers.isNotEmpty()) {
                    chapterMarkers.forEach { marker ->
                        if (marker.isSkippable) {
                            val startFrac = (marker.startMs.toFloat() / duration).coerceIn(0f, 1f)
                            val endFrac = (marker.endMs.toFloat() / duration).coerceIn(startFrac, 1f)
                            val spanFrac = (endFrac - startFrac).coerceAtLeast(0.01f)
                            Box(
                                modifier = Modifier
                                    .offset(x = maxWidth * startFrac)
                                    .fillMaxHeight()
                                    .width(maxWidth * spanFrac)
                                    .background(AmberGold.copy(alpha = 0.72f))
                            )
                        }
                    }
                }
            }

            Slider(
                value = displayedFraction,
                enabled = duration > 0L,
                onValueChange = { frac ->
                    if (!isScrubbing) {
                        isScrubbing = true
                        onScrubStateChanged(true)
                    }
                    scrubFraction = frac.coerceIn(0f, 1f)
                },
                onValueChangeFinished = {
                    if (duration > 0L) {
                        val target = (scrubFraction * duration).toLong().coerceIn(0L, duration)
                        onSeek(target)
                    }
                    isScrubbing = false
                    onScrubStateChanged(false)
                },
                colors = SliderDefaults.colors(
                    thumbColor = CrimsonPrimary,
                    activeTrackColor = CrimsonPrimary,
                    inactiveTrackColor = Color.Transparent
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("player_seek_slider")
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "${FormatUtils.formatTime(displayedPositionMs)} / ${FormatUtils.formatTime(duration)}",
                color = TextPrimary,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = if (isFullscreen) 11.sp else 10.sp
                ),
                modifier = Modifier.testTag("player_time_label")
            )

            Row(verticalAlignment = Alignment.CenterVertically) {
                if (showSkipIntro) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(onClick = onSkipIntro)
                            .padding(horizontal = 3.dp)
                            .testTag("player_skip_intro_btn"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(AmberGold.copy(alpha = 0.22f))
                                .border(0.75.dp, AmberGold.copy(alpha = 0.7f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.FastForward,
                                    contentDescription = skipChapterLabel,
                                    tint = AmberGold,
                                    modifier = Modifier.size(11.dp)
                                )
                                Spacer(modifier = Modifier.width(3.dp))
                                Text(
                                    text = skipChapterLabel,
                                    color = AmberGold,
                                    fontSize = if (isFullscreen) 10.sp else 9.sp,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                        }
                    }
                }

                if (hasSubtitles) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(onClick = onToggleSubtitle)
                            .padding(horizontal = 3.dp)
                            .testTag("player_subtitle_btn"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(
                                    if (subtitlesEnabled) SkyAccent.copy(alpha = 0.24f)
                                    else Color.White.copy(alpha = 0.14f)
                                )
                                .border(
                                    0.5.dp,
                                    if (subtitlesEnabled) SkyAccent.copy(alpha = 0.7f)
                                    else Color.White.copy(alpha = 0.22f),
                                    RoundedCornerShape(4.dp)
                                )
                                .padding(horizontal = 7.dp, vertical = 3.dp)
                        ) {
                            Text(
                                text = "CC",
                                color = if (subtitlesEnabled) SkyAccent else TextSecondary,
                                fontSize = if (isFullscreen) 10.sp else 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                if (isFullscreen && audioTrackCount > 1) {
                    IconButton(
                        onClick = onOpenAudioTracks,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("player_audio_btn")
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .background(Color.White.copy(alpha = 0.14f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Audiotrack,
                                contentDescription = "Track Audio",
                                tint = TextPrimary,
                                modifier = Modifier.size(15.dp)
                            )
                        }
                    }
                }

                Box(
                    modifier = Modifier
                        .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                        .clickable(onClick = onPlaybackSpeedCycle)
                        .padding(horizontal = 3.dp)
                        .testTag("player_speed_btn"),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(4.dp))
                            .background(Color.White.copy(alpha = 0.14f))
                            .border(0.5.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(4.dp))
                            .padding(horizontal = 7.dp, vertical = 3.dp)
                    ) {
                        Text(
                            text = "${playbackSpeed}x",
                            color = TextPrimary,
                            fontSize = if (isFullscreen) 10.sp else 9.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }

                if (isFullscreen) {
                    Box(
                        modifier = Modifier
                            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                            .clickable(onClick = onServerSelectorClick)
                            .padding(horizontal = 3.dp)
                            .testTag("player_server_btn"),
                        contentAlignment = Alignment.Center
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .background(Color.White.copy(alpha = 0.14f))
                                .border(0.5.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.Dns,
                                    contentDescription = "Pilih Server",
                                    tint = AmberGold,
                                    modifier = Modifier.size(11.dp)
                                )
                                Spacer(modifier = Modifier.width(4.dp))
                                Text(
                                    text = currentServerName,
                                    color = TextPrimary,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    maxLines = 1
                                )
                            }
                        }
                    }

                    IconButton(
                        onClick = onToggleAspectRatio,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("player_aspect_btn")
                    ) {
                        Box(
                            modifier = Modifier
                                .size(30.dp)
                                .background(Color.White.copy(alpha = 0.14f), CircleShape),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = when (aspectRatio) {
                                    PlayerAspectRatio.FILL -> Icons.Filled.ZoomOutMap
                                    PlayerAspectRatio.FIT_SCREEN -> Icons.Filled.FitScreen
                                    else -> Icons.Filled.AspectRatio
                                },
                                contentDescription = "Aspek Rasio: ${aspectRatio.label}",
                                tint = TextPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onToggleFullscreen,
                    modifier = Modifier
                        .size(48.dp)
                        .testTag("player_fullscreen_btn")
                ) {
                    Box(
                        modifier = Modifier
                            .size(30.dp)
                            .background(Color.White.copy(alpha = 0.14f), CircleShape),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isFullscreen) Icons.Filled.FullscreenExit else Icons.Filled.Fullscreen,
                            contentDescription = if (isFullscreen) "Keluar Layar Penuh" else "Layar Penuh",
                            tint = TextPrimary,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                }
            }
        }
    }
}
