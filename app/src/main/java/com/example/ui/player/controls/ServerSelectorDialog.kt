package com.example.ui.player.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Dns
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.data.StreamEmbed
import com.example.data.stream.model.ValidationStatus
import com.example.playback.PlaybackUiState
import com.example.ui.PlaybackEngine
import com.example.ui.theme.AmberGold
import com.example.ui.theme.JadeVerified
import com.example.ui.theme.SkyAccent

/**
 * Dialog Pemilihan Server Streaming (Mirror / Alternative Provider).
 * Menampilkan metadata faktual protokol/status validasi/engine saat tersedia tanpa data palsu.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ServerSelectorDialog(
    streamEmbeds: List<StreamEmbed>,
    currentServerName: String,
    onServerSelected: (StreamEmbed) -> Unit,
    onDismissRequest: () -> Unit,
    controllerState: PlaybackUiState? = null,
    onAutoBestRequested: (() -> Unit)? = null
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        containerColor = MaterialTheme.colorScheme.surfaceContainer,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        shape = RoundedCornerShape(16.dp),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.Dns,
                    contentDescription = "Server",
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.width(12.dp))
                Column {
                    Text(
                        text = "Pilih Server Putar",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    if (controllerState != null && controllerState.candidateCount > 0) {
                        Text(
                            text = "${controllerState.candidateCount} kandidat • dicoba ${controllerState.triedCandidateCount}x",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 320.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (onAutoBestRequested != null && streamEmbeds.size > 1) {
                    OutlinedButton(
                        onClick = {
                            onAutoBestRequested()
                            onDismissRequest()
                        },
                        shape = RoundedCornerShape(10.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 48.dp)
                            .testTag("server_auto_fastest_btn")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Bolt,
                            contentDescription = "Auto Tercepat",
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Cari Server Tercepat Otomatis",
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
                streamEmbeds.forEachIndexed { index, embed ->
                    val isSelected = currentServerName == embed.serverName
                    val activeStream = if (isSelected) controllerState?.resolvedStream else null
                    val activeCandidate = if (isSelected) {
                        controllerState?.session?.let { s -> s.candidates.getOrNull(s.currentCandidateIndex) }
                    } else {
                        null
                    }

                    val formatBadge = when {
                        activeStream != null -> when {
                            !activeStream.isDirect -> "Web Embed"
                            activeStream.mediaType.name == "HLS" -> "HLS"
                            activeStream.mediaType.name == "DASH" -> "DASH"
                            else -> "MP4"
                        }
                        embed.iframeUrl.contains(".m3u8", ignoreCase = true) -> "HLS"
                        embed.iframeUrl.contains(".mp4", ignoreCase = true) -> "MP4"
                        embed.iframeUrl.startsWith("samehadaku-ajax:", ignoreCase = true) -> "Mirror AJAX"
                        else -> "Embed"
                    }

                    val effectiveValidation = activeStream?.validationStatus ?: activeCandidate?.validationStatus
                    val statusLabel = when {
                        isSelected && controllerState?.hasPlaybackError == true -> "Kendala"
                        effectiveValidation == ValidationStatus.PLAYBACK_CONFIRMED ||
                            effectiveValidation == ValidationStatus.SUPPORTED ||
                            effectiveValidation == ValidationStatus.IDENTIFIED -> "Terverifikasi"
                        effectiveValidation == ValidationStatus.INCONCLUSIVE -> "Perlu Cek"
                        isSelected && controllerState?.activeEngine == PlaybackEngine.WEBVIEW -> "WebView"
                        isSelected && activeStream?.isDirect == true -> "LibVLC"
                        else -> null
                    }

                    val statusColor = when (statusLabel) {
                        "Terverifikasi", "LibVLC" -> JadeVerified
                        "Kendala" -> MaterialTheme.colorScheme.error
                        "Perlu Cek" -> AmberGold
                        "WebView" -> SkyAccent
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }

                    val measuredLatency = controllerState?.serverLatencyMs?.get(embed.serverName)
                    val detailLine = buildList {
                        add(formatBadge)
                        activeStream?.quality?.takeIf { it.isNotBlank() && it != "Auto" }?.let { add(it) }
                        if (measuredLatency != null && measuredLatency in 1L until Long.MAX_VALUE) {
                            add("${measuredLatency}ms")
                        }
                        if (isSelected && controllerState != null) {
                            add(if (controllerState.activeEngine == PlaybackEngine.WEBVIEW) "WebView" else "LibVLC")
                        }
                    }.joinToString(" • ")

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 52.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceContainerHigh
                            )
                            .border(
                                1.dp,
                                if (isSelected) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outline,
                                RoundedCornerShape(10.dp)
                            )
                            .clickable {
                                onServerSelected(embed)
                                onDismissRequest()
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp)
                            .testTag("server_option_$index"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 8.dp)) {
                            Text(
                                text = embed.serverName,
                                color = if (isSelected) Color.White else MaterialTheme.colorScheme.onSurface,
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                Text(
                                    text = detailLine,
                                    color = if (isSelected) Color.White.copy(alpha = 0.8f)
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                if (statusLabel != null) {
                                    Text(
                                        text = statusLabel,
                                        color = statusColor,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.SemiBold,
                                        maxLines = 1,
                                        modifier = Modifier.testTag("server_status_badge_$index")
                                    )
                                }
                            }
                        }
                        if (isSelected) {
                            Icon(
                                imageVector = Icons.Filled.Check,
                                contentDescription = "Dipilih",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismissRequest,
                modifier = Modifier.defaultMinSize(minHeight = 48.dp)
            ) {
                Text("Tutup", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    )
}
