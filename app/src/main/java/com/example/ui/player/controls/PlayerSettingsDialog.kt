package com.example.ui.player.controls

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.playback.PlaybackEngineState
import com.example.playback.PlayerAspectRatio
import com.example.playback.PlayerAudioTrack
import com.example.playback.PlayerSubtitleTrack
import com.example.playback.VlcTrackMetadata
import com.example.ui.theme.ObsidianBorder

/**
 * Dialog Pengaturan Player berbasis kemampuan aktual LibVLC:
 * Kecepatan Pemutaran, Rasio Layar, Track Audio, Track Subtitle, dan Diagnostik Engine LibVLC.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerSettingsDialog(
    playbackSpeed: Float,
    aspectRatio: PlayerAspectRatio = PlayerAspectRatio.BEST_FIT,
    availableAudioTracks: List<PlayerAudioTrack> = emptyList(),
    selectedAudioTrackId: Int? = null,
    availableSubtitles: List<PlayerSubtitleTrack> = emptyList(),
    selectedSubtitleId: Int? = null,
    subtitlesDisabled: Boolean = false,
    currentServerName: String = "",
    trackMetadata: VlcTrackMetadata = VlcTrackMetadata(),
    engineState: PlaybackEngineState = PlaybackEngineState.IDLE,
    voutCount: Int = 0,
    usingSoftwareDecoder: Boolean = false,
    onSpeedSelected: (Float) -> Unit,
    onAspectRatioSelected: (PlayerAspectRatio) -> Unit = {},
    onAudioTrackSelected: (Int) -> Unit = {},
    onSubtitleSelected: (Int?) -> Unit = {},
    onDismissRequest: () -> Unit
) {
    val speedOptions = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)

    AlertDialog(
        onDismissRequest = onDismissRequest,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = "Pengaturan",
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Text(
                    text = "Pengaturan Putar",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold
                )
            }
        },
        text = {
            Column(modifier = Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    text = "Kecepatan Putar",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    speedOptions.forEach { speed ->
                        val isSelected = playbackSpeed == speed
                        SettingsOptionChip(
                            label = "${speed}x",
                            isSelected = isSelected,
                            testTag = "speed_option_$speed",
                            onClick = { onSpeedSelected(speed) }
                        )
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                Text(
                    text = "Rasio Layar",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    PlayerAspectRatio.entries.forEach { ratio ->
                        SettingsOptionChip(
                            label = ratio.label,
                            isSelected = aspectRatio == ratio,
                            testTag = "aspect_option_${ratio.name.lowercase()}",
                            onClick = { onAspectRatioSelected(ratio) }
                        )
                    }
                }

                if (availableAudioTracks.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(18.dp))
                    Text(
                        text = "Track Audio",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        availableAudioTracks.forEach { audio ->
                            val isSelected = selectedAudioTrackId == audio.id ||
                                (selectedAudioTrackId == null && audio.isSelected)
                            SettingsOptionChip(
                                label = audio.label,
                                isSelected = isSelected,
                                testTag = "audio_option_${audio.id}",
                                onClick = { onAudioTrackSelected(audio.id) }
                            )
                        }
                    }
                }

                if (availableSubtitles.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(18.dp))

                    Text(
                        text = "Subtitle / Teks",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelLarge
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    FlowRow(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        val isOffSelected = subtitlesDisabled || selectedSubtitleId == null
                        SettingsOptionChip(
                            label = "Mati",
                            isSelected = isOffSelected,
                            testTag = "subtitle_option_off",
                            onClick = { onSubtitleSelected(null) }
                        )

                        availableSubtitles.forEach { sub ->
                            val isSelected = !subtitlesDisabled &&
                                (selectedSubtitleId == sub.id || (selectedSubtitleId == null && sub.isSelected))
                            SettingsOptionChip(
                                label = sub.label,
                                isSelected = isSelected,
                                testTag = "subtitle_option_${sub.id}",
                                onClick = { onSubtitleSelected(sub.id) }
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("player_diagnostics_card")
                ) {
                    val diagnosticLines = buildList {
                        add("Engine: LibVLC (${if (usingSoftwareDecoder) "Software Decoder" else "Hardware Decoder"})")
                        if (currentServerName.isNotBlank()) add("Server: $currentServerName")
                        add("Status: ${engineState.name} • Vout: $voutCount")
                        if (trackMetadata.videoWidth > 0 && trackMetadata.videoHeight > 0) {
                            val fpsStr = if (trackMetadata.fps > 1f) " @ ${trackMetadata.fps.toInt()}fps" else ""
                            val codecStr = trackMetadata.videoCodec.takeIf { it.isNotBlank() }?.let { " • $it" }.orEmpty()
                            add("Video: ${trackMetadata.videoWidth}x${trackMetadata.videoHeight}$fpsStr$codecStr")
                        }
                        if (trackMetadata.audioCodec.isNotBlank()) {
                            add("Audio: ${trackMetadata.audioCodec}")
                        }
                    }
                    Text(
                        text = diagnosticLines.joinToString("\n"),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onDismissRequest,
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.primary),
                shape = RoundedCornerShape(8.dp),
                modifier = Modifier
                    .defaultMinSize(minHeight = 48.dp)
                    .testTag("player_settings_done_btn")
            ) {
                Text(
                    text = "Selesai",
                    color = MaterialTheme.colorScheme.onPrimary,
                    fontWeight = FontWeight.Bold
                )
            }
        }
    )
}

@Composable
private fun SettingsOptionChip(
    label: String,
    isSelected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 56.dp, minHeight = 48.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(
                if (isSelected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.surfaceContainerHigh
            )
            .border(
                1.dp,
                if (isSelected) MaterialTheme.colorScheme.primary
                else MaterialTheme.colorScheme.outline,
                RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            color = if (isSelected) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurface,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold
        )
    }
}
