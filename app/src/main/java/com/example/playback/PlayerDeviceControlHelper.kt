package com.example.playback

import android.app.Activity
import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import kotlin.math.roundToInt

/**
 * Helper terpusat untuk kontrol perangkat saat memutar video (kecerahan layar,
 * volume media dengan akumulator halus, dan siklus rasio layar ExoPlayer).
 */
object PlayerDeviceControlHelper {

    fun getCurrentBrightnessFraction(activity: Activity?): Float {
        if (activity == null) return 0.5f
        val winVal = activity.window?.attributes?.screenBrightness ?: -1f
        if (winVal in 0f..1f) return winVal
        val sysBrightness = runCatching {
            Settings.System.getInt(activity.contentResolver, Settings.System.SCREEN_BRIGHTNESS)
        }.getOrDefault(128)
        return (sysBrightness / 255f).coerceIn(0.05f, 1f)
    }

    fun applyBrightnessDelta(
        activity: Activity?,
        currentFraction: Float,
        deltaFraction: Float
    ): Pair<Float, Int> {
        val next = (currentFraction + deltaFraction).coerceIn(0.02f, 1f)
        activity?.window?.let { win ->
            val lp = win.attributes
            lp.screenBrightness = next
            win.attributes = lp
        }
        return next to (next * 100f).roundToInt().coerceIn(0, 100)
    }

    fun getCurrentVolumeFraction(context: Context): Float {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return 0.5f
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val cur = am.getStreamVolume(AudioManager.STREAM_MUSIC).coerceIn(0, max)
        return cur.toFloat() / max.toFloat()
    }

    fun applyVolumeDelta(
        context: Context,
        currentFraction: Float,
        deltaFraction: Float
    ): Pair<Float, Int> {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: return currentFraction to (currentFraction * 100f).roundToInt()
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
        val next = (currentFraction + deltaFraction).coerceIn(0f, 1f)
        val targetIndex = (next * max).roundToInt().coerceIn(0, max)
        runCatching {
            am.setStreamVolume(AudioManager.STREAM_MUSIC, targetIndex, 0)
        }
        return next to (next * 100f).roundToInt().coerceIn(0, 100)
    }

    @OptIn(UnstableApi::class)
    fun nextResizeMode(currentMode: Int): Int = when (currentMode) {
        AspectRatioFrameLayout.RESIZE_MODE_FIT -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> AspectRatioFrameLayout.RESIZE_MODE_FILL
        else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
    }

    @OptIn(UnstableApi::class)
    fun resizeModeLabel(mode: Int): String = when (mode) {
        AspectRatioFrameLayout.RESIZE_MODE_ZOOM -> "Zoom (Potong)"
        AspectRatioFrameLayout.RESIZE_MODE_FILL -> "Penuh (Rentang)"
        else -> "Pas (Asli)"
    }
}
