package com.example.ui.player.controls

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeOff
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.AmberGold
import com.example.ui.theme.CrimsonPrimary
import com.example.ui.theme.ObsidianBorder
import com.example.ui.theme.ObsidianSurfaceElevated
import com.example.ui.theme.SkyAccent
import com.example.ui.theme.TextPrimary
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

enum class PlayerAdjustmentType {
    BRIGHTNESS,
    VOLUME
}

/**
 * Animasi visual feedback double-tap to seek ("-10d" di kiri, "+10d" di kanan) gaya sinematik.
 */
@Composable
fun DoubleTapSeekFeedback(
    seekSide: String?,
    seekAmount: Int,
    isFullscreen: Boolean,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = seekSide != null,
        enter = fadeIn() + scaleIn(initialScale = 0.85f),
        exit = fadeOut() + scaleOut(targetScale = 0.95f),
        modifier = modifier.fillMaxSize()
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = if (seekSide == "left") Alignment.CenterStart else Alignment.CenterEnd
        ) {
            Box(
                modifier = Modifier
                    .padding(horizontal = if (isFullscreen) 48.dp else 20.dp)
                    .clip(CircleShape)
                    .background(ObsidianSurfaceElevated.copy(alpha = 0.9f))
                    .border(1.dp, CrimsonPrimary.copy(alpha = 0.65f), CircleShape)
                    .padding(horizontal = 16.dp, vertical = 10.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    if (seekSide == "left") {
                        Icon(
                            imageVector = Icons.Filled.FastRewind,
                            contentDescription = "Mundur $seekAmount detik",
                            tint = CrimsonPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "-${seekAmount}d",
                            color = TextPrimary,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                    } else {
                        Text(
                            text = "+${seekAmount}d",
                            color = TextPrimary,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold
                        )
                        Icon(
                            imageVector = Icons.Filled.FastForward,
                            contentDescription = "Maju $seekAmount detik",
                            tint = CrimsonPrimary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

/**
 * Pill HUD di tengah atas saat pengguna mengusap vertikal untuk mengatur Kecerahan (kiri)
 * atau Volume (kanan).
 */
@Composable
fun PlayerAdjustmentHud(
    type: PlayerAdjustmentType?,
    percent: Int,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = type != null,
        enter = fadeIn() + scaleIn(initialScale = 0.92f),
        exit = fadeOut() + scaleOut(targetScale = 0.95f),
        modifier = modifier.fillMaxSize()
    ) {
        if (type != null) {
            val accentColor = if (type == PlayerAdjustmentType.BRIGHTNESS) AmberGold else SkyAccent
            val icon = when {
                type == PlayerAdjustmentType.BRIGHTNESS -> Icons.Filled.BrightnessHigh
                percent <= 0 -> Icons.AutoMirrored.Filled.VolumeOff
                else -> Icons.AutoMirrored.Filled.VolumeUp
            }
            val label = if (type == PlayerAdjustmentType.BRIGHTNESS) "Kecerahan" else "Volume"

            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(top = 20.dp),
                contentAlignment = Alignment.TopCenter
            ) {
                Surface(
                    color = ObsidianSurfaceElevated.copy(alpha = 0.92f),
                    shape = RoundedCornerShape(14.dp),
                    border = androidx.compose.foundation.BorderStroke(1.dp, ObsidianBorder),
                    modifier = Modifier.testTag("player_adjustment_hud")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = icon,
                            contentDescription = label,
                            tint = accentColor,
                            modifier = Modifier.size(18.dp)
                        )
                        LinearProgressIndicator(
                            progress = { (percent / 100f).coerceIn(0f, 1f) },
                            color = accentColor,
                            trackColor = Color.White.copy(alpha = 0.16f),
                            modifier = Modifier
                                .width(88.dp)
                                .height(5.dp)
                                .clip(RoundedCornerShape(4.dp))
                        )
                        Text(
                            text = "$percent%",
                            color = TextPrimary,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }
    }
}

/**
 * Badge indikator saat pengguna menahan permukaan video untuk memutar 2.0x cepat.
 */
@Composable
fun FastForward2xBadge(
    visible: Boolean,
    modifier: Modifier = Modifier
) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn() + scaleIn(initialScale = 0.9f),
        exit = fadeOut() + scaleOut(targetScale = 0.95f),
        modifier = modifier.fillMaxSize()
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(top = 20.dp),
            contentAlignment = Alignment.TopCenter
        ) {
            Surface(
                color = ObsidianSurfaceElevated.copy(alpha = 0.92f),
                shape = CircleShape,
                border = androidx.compose.foundation.BorderStroke(1.dp, AmberGold.copy(alpha = 0.75f)),
                modifier = Modifier.testTag("player_2x_badge")
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.FastForward,
                        contentDescription = "Kecepatan 2.0x",
                        tint = AmberGold,
                        modifier = Modifier.size(15.dp)
                    )
                    Text(
                        text = "2.0x • Dipercepat",
                        color = TextPrimary,
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold
                    )
                }
            }
        }
    }
}

/**
 * Custom Modifier untuk menangani gesture permukaan video:
 * - Single-tap: Toggle visibilitas kontrol overlay (aktif walau terkunci agar tombol buka kunci bisa muncul).
 * - Double-tap (saat tidak terkunci): Seek forward / rewind 10 detik sesuai sisi layar.
 * - Long-press & hold (saat tidak terkunci): Boost kecepatan putar 2.0x hingga jari dilepas.
 * - Vertical drag (saat tidak terkunci): Kiri mengatur kecerahan, kanan mengatur volume.
 */
fun Modifier.playerGestureHandler(
    enabled: Boolean = true,
    onTap: () -> Unit,
    onDoubleTapSeek: (isRightSide: Boolean) -> Unit,
    onBrightnessGesture: (deltaFraction: Float) -> Unit = {},
    onVolumeGesture: (deltaFraction: Float) -> Unit = {},
    onLongPressSpeedStart: () -> Unit = {},
    onLongPressSpeedEnd: () -> Unit = {}
): Modifier = this
    .pointerInput(enabled) {
        detectTapGestures(
            onTap = { onTap() },
            onDoubleTap = { offset ->
                if (enabled) {
                    val isRight = offset.x > size.width / 2f
                    onDoubleTapSeek(isRight)
                }
            },
            onLongPress = {
                // Ditangani via onPress coroutine agar kita mendapat event lepas jari yang akurat.
            },
            onPress = {
                if (enabled) {
                    var boosted = false
                    coroutineScope {
                        val boostJob = launch {
                            delay(viewConfiguration.longPressTimeoutMillis)
                            boosted = true
                            onLongPressSpeedStart()
                        }
                        try {
                            tryAwaitRelease()
                        } finally {
                            boostJob.cancel()
                            if (boosted) {
                                onLongPressSpeedEnd()
                            }
                        }
                    }
                }
            }
        )
    }
    .pointerInput(enabled) {
        if (!enabled) return@pointerInput
        detectVerticalDragGestures { change, dragAmount ->
            val heightPx = size.height.toFloat().coerceAtLeast(180f)
            val deltaFraction = (-dragAmount / heightPx) * 1.15f
            val isRightHalf = change.position.x > (size.width / 2f)
            change.consume()
            if (isRightHalf) {
                onVolumeGesture(deltaFraction)
            } else {
                onBrightnessGesture(deltaFraction)
            }
        }
    }
