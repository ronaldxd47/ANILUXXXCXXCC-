package com.example.ui.player.controls

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.BatteryFull
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.theme.AmberGold
import com.example.ui.theme.JadeVerified
import com.example.ui.theme.TextPrimary
import com.example.utils.FormatUtils

/**
 * Top bar overlay player: judul episode, badge resolusi & codec aktual dari LibVLC,
 * indikator decoder software (bila aktif), status baterai & jam (fullscreen), tombol Web fallback,
 * Pengaturan, dan Kunci Layar.
 */
@Composable
internal fun PlayerTopBar(
    title: String,
    isFullscreen: Boolean,
    batteryLevel: Int,
    currentTimeString: String,
    resolutionCodecBadge: String,
    usingSoftwareDecoder: Boolean,
    onBack: () -> Unit,
    onSwitchToWeb: () -> Unit,
    onSettingsClick: () -> Unit,
    onLockToggle: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    listOf(Color.Black.copy(alpha = 0.85f), Color.Transparent)
                )
            )
            .padding(
                horizontal = if (isFullscreen) 12.dp else 4.dp,
                vertical = if (isFullscreen) 6.dp else 0.dp
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (isFullscreen) {
            IconButton(
                onClick = onBack,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("player_back_btn")
            ) {
                Box(
                    modifier = Modifier
                        .size(32.dp)
                        .background(Color.White.copy(alpha = 0.14f), CircleShape)
                        .border(0.5.dp, Color.White.copy(alpha = 0.22f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Kembali",
                        tint = TextPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        } else {
            Spacer(modifier = Modifier.width(8.dp))
        }

        val formattedEpTitle = remember(title) { FormatUtils.formatEpisodeTitle(title) }
        Text(
            text = formattedEpTitle,
            color = TextPrimary,
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = if (isFullscreen) 14.sp else 12.sp,
                fontWeight = FontWeight.SemiBold
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f)
        )

        if (resolutionCodecBadge.isNotBlank()) {
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(JadeVerified.copy(alpha = 0.16f))
                    .border(0.5.dp, JadeVerified.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 7.dp, vertical = 3.dp)
                    .testTag("player_resolution_badge")
            ) {
                Text(
                    text = resolutionCodecBadge,
                    color = JadeVerified,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        if (usingSoftwareDecoder) {
            Spacer(modifier = Modifier.width(6.dp))
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(AmberGold.copy(alpha = 0.18f))
                    .border(0.5.dp, AmberGold.copy(alpha = 0.6f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 6.dp, vertical = 3.dp)
                    .testTag("player_sw_decoder_badge")
            ) {
                Text(
                    text = "SW",
                    color = AmberGold,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold
                )
            }
        }

        if (isFullscreen) {
            Spacer(modifier = Modifier.width(6.dp))
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.White.copy(alpha = 0.12f))
                    .border(0.5.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Icon(
                    imageVector = if (batteryLevel in 0..20) Icons.Filled.BatteryAlert else Icons.Filled.BatteryFull,
                    contentDescription = "Status Baterai",
                    tint = if (batteryLevel in 0..20) MaterialTheme.colorScheme.error else TextPrimary.copy(alpha = 0.9f),
                    modifier = Modifier.size(12.dp)
                )
                if (batteryLevel >= 0) {
                    Spacer(modifier = Modifier.width(3.dp))
                    Text(
                        text = "$batteryLevel%",
                        color = TextPrimary.copy(alpha = 0.9f),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
                if (currentTimeString.isNotEmpty()) {
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = currentTimeString,
                        color = TextPrimary.copy(alpha = 0.9f),
                        style = MaterialTheme.typography.labelSmall
                    )
                }
            }

            Spacer(modifier = Modifier.width(4.dp))
        }

        Box(
            modifier = Modifier
                .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
                .clickable(onClick = onSwitchToWeb)
                .padding(horizontal = 4.dp)
                .testTag("player_switch_web_btn"),
            contentAlignment = Alignment.Center
        ) {
            Box(
                modifier = Modifier
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.White.copy(alpha = 0.14f))
                    .border(0.5.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(6.dp))
                    .padding(horizontal = 8.dp, vertical = 4.dp)
            ) {
                Text("Web", color = TextPrimary, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        IconButton(
            onClick = onSettingsClick,
            modifier = Modifier
                .size(48.dp)
                .testTag("player_settings_btn")
        ) {
            Box(
                modifier = Modifier
                    .size(30.dp)
                    .background(Color.White.copy(alpha = 0.14f), CircleShape)
                    .border(0.5.dp, Color.White.copy(alpha = 0.2f), CircleShape),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Settings,
                    contentDescription = "Pengaturan Putar",
                    tint = TextPrimary,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        if (isFullscreen) {
            IconButton(
                onClick = onLockToggle,
                modifier = Modifier
                    .size(48.dp)
                    .testTag("player_lock_btn")
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .background(Color.White.copy(alpha = 0.14f), CircleShape)
                        .border(0.5.dp, Color.White.copy(alpha = 0.2f), CircleShape),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.LockOpen,
                        contentDescription = "Kunci Layar",
                        tint = TextPrimary,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
        }
    }
}
