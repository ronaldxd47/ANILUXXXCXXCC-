package com.example.ui.player.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.ui.theme.CrimsonPrimary
import com.example.ui.theme.CrimsonPrimaryPressed
import com.example.ui.theme.TextPrimary

/**
 * Tombol aksi tengah player: Episode Sebelumnya, Rewind 10d, Play/Pause utama, Forward 10d, Episode Berikutnya.
 */
@Composable
internal fun PlayerCenterControls(
    isPlaying: Boolean,
    isFullscreen: Boolean,
    hasPrevEpisode: Boolean,
    hasNextEpisode: Boolean,
    onPlayPauseToggle: () -> Unit,
    onRewind10: () -> Unit,
    onForward10: () -> Unit,
    onPrevEpisode: () -> Unit,
    onNextEpisode: () -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isFullscreen && hasPrevEpisode) {
            IconButton(
                onClick = onPrevEpisode,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("player_prev_episode_btn")
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                        .border(0.75.dp, Color.White.copy(alpha = 0.24f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.SkipPrevious,
                        contentDescription = "Episode Sebelumnya",
                        tint = TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.width(8.dp))
        }

        IconButton(
            onClick = onRewind10,
            modifier = Modifier
                .size(48.dp)
                .testTag("player_rewind_btn")
        ) {
            Box(
                modifier = Modifier
                    .size(if (isFullscreen) 38.dp else 34.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .border(0.75.dp, Color.White.copy(alpha = 0.24f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Replay10,
                    contentDescription = "Mundur 10 Detik",
                    tint = TextPrimary,
                    modifier = Modifier.size(if (isFullscreen) 19.dp else 17.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(if (isFullscreen) 16.dp else 10.dp))

        IconButton(
            onClick = onPlayPauseToggle,
            modifier = Modifier
                .size(if (isFullscreen) 60.dp else 52.dp)
                .testTag("player_play_pause_btn")
        ) {
            Box(
                modifier = Modifier
                    .size(if (isFullscreen) 54.dp else 46.dp)
                    .background(
                        Brush.radialGradient(listOf(CrimsonPrimary, CrimsonPrimaryPressed)),
                        CircleShape
                    )
                    .border(1.25.dp, Color.White.copy(alpha = 0.35f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (isPlaying) "Jeda" else "Putar",
                    tint = Color.White,
                    modifier = Modifier.size(if (isFullscreen) 28.dp else 24.dp)
                )
            }
        }

        Spacer(modifier = Modifier.width(if (isFullscreen) 16.dp else 10.dp))

        IconButton(
            onClick = onForward10,
            modifier = Modifier
                .size(48.dp)
                .testTag("player_forward_btn")
        ) {
            Box(
                modifier = Modifier
                    .size(if (isFullscreen) 38.dp else 34.dp)
                    .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                    .border(0.75.dp, Color.White.copy(alpha = 0.24f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Forward10,
                    contentDescription = "Maju 10 Detik",
                    tint = TextPrimary,
                    modifier = Modifier.size(if (isFullscreen) 19.dp else 17.dp)
                )
            }
        }

        if (isFullscreen && hasNextEpisode) {
            Spacer(modifier = Modifier.width(8.dp))
            IconButton(
                onClick = onNextEpisode,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("player_next_episode_btn")
            ) {
                Box(
                    modifier = Modifier
                        .size(36.dp)
                        .background(Color.Black.copy(alpha = 0.55f), CircleShape)
                        .border(0.75.dp, Color.White.copy(alpha = 0.24f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.SkipNext,
                        contentDescription = "Episode Selanjutnya",
                        tint = TextPrimary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}
