package com.example.ui.player.controls

import androidx.annotation.OptIn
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
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import com.example.playback.PlayerSubtitleTrack
import com.example.ui.theme.ObsidianBorder

/**
 * Dialog Pengaturan Player untuk memilih Kecepatan Pemutaran (Playback Speed),
 * Rasio Layar, Kualitas Video dinamis dari track HLS/DASH, dan Track Subtitle aktif.
 */
@OptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalLayoutApi::class)
@Composable
fun PlayerSettingsDialog(
    playbackSpeed: Float,
    currentQuality: String,
    availableQualities: List<String> = listOf("Auto", "1080p", "720p", "480p", "360p"),
    availableSubtitles: List<PlayerSubtitleTrack> = emptyList(),
    selectedSubtitleId: String? = null,
    subtitlesDisabled: Boolean = false,
    resizeMode: Int = AspectRatioFrameLayout.RESIZE_MODE_FIT,
    currentServerName: String = "",
    actualResolution: String = "",
    onSpeedSelected: (Float) -> Unit,
    onQualitySelected: (String) -> Unit,
    onSubtitleSelected: (String?) -> Unit = {},
    onAspectRatioSelected: (Int) -> Unit = {},
    onDismissRequest: () -> Unit
) {
    val speedOptions = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f)
    val qualityList = availableQualities.ifEmpty { listOf("Auto", "1080p", "720p", "480p", "360p") }
    val aspectOptions = listOf(
        Triple("Pas", AspectRatioFrameLayout.RESIZE_MODE_FIT, "aspect_option_fit"),
        Triple("Zoom", AspectRatioFrameLayout.RESIZE_MODE_ZOOM, "aspect_option_zoom"),
        Triple("Penuh", AspectRatioFrameLayout.RESIZE_MODE_FILL, "aspect_option_fill")
    )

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
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    aspectOptions.forEach { (label, mode, tag) ->
                        val isSelected = resizeMode == mode
                        SettingsOptionChip(
                            label = label,
                            isSelected = isSelected,
                            testTag = tag,
                            onClick = { onAspectRatioSelected(mode) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(modifier = Modifier.height(18.dp))

                val qualityHeader = if (currentQuality.equals("Auto", ignoreCase = true) && actualResolution.isNotBlank()) {
                    "Resolusi Video (Aktif: $actualResolution)"
                } else {
                    "Resolusi Video"
                }
                Text(
                    text = qualityHeader,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.labelLarge
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    qualityList.forEach { res ->
                        val isSelected = currentQuality.equals(res, ignoreCase = true)
                        SettingsOptionChip(
                            label = res,
                            isSelected = isSelected,
                            testTag = "quality_option_$res",
                            onClick = { onQualitySelected(res) }
                        )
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

                if (currentServerName.isNotBlank() || actualResolution.isNotBlank()) {
                    Spacer(modifier = Modifier.height(18.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, ObsidianBorder),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        val parts = buildList {
                            add("Engine: ExoPlayer")
                            if (currentServerName.isNotBlank()) add("Server: $currentServerName")
                            if (actualResolution.isNotBlank()) add("Output: $actualResolution")
                        }
                        Text(
                            text = parts.joinToString(" • "),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.labelSmall,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)
                        )
                    }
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
