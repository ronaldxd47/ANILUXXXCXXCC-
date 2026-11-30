package com.example.playback

import android.graphics.Color as AndroidColor
import android.graphics.Typeface
import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.TrackSelectionParameters
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.CaptionStyleCompat
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.StreamProtocol
import java.util.Locale

/**
 * Representasi track subtitle/caption aktif yang diekspos ke UI player.
 */
data class PlayerSubtitleTrack(
    val id: String,
    val label: String,
    val language: String?,
    val groupIndex: Int,
    val trackIndex: Int,
    val isSelected: Boolean
)

/**
 * Helper terpusat untuk resolusi MIME MediaItem, ekstraksi track kualitas/subtitle Media3,
 * pembentukan [TrackSelectionParameters], dan styling subtitle [CaptionStyleCompat].
 */
@OptIn(UnstableApi::class)
object PlayerTrackHelper {

    fun redactUrl(url: String): String {
        return url.replace(
            Regex("([?&](?:token|sig|signature|expires|auth|key|tkn)=)[^&]+", RegexOption.IGNORE_CASE)
        ) { "${it.groupValues[1]}REDACTED" }
    }

    fun normalizeQualityLabel(raw: String): String = when {
        raw.contains("2160") -> "2160p"
        raw.contains("1440") -> "1440p"
        raw.contains("1080") -> "1080p"
        raw.contains("720") -> "720p"
        raw.contains("480") -> "480p"
        raw.contains("360") -> "360p"
        else -> "Auto"
    }

    fun extractAvailableQualities(tracks: Tracks): List<String> {
        val detectedHeights = mutableSetOf<Int>()
        for (group in tracks.groups) {
            if (group.type == C.TRACK_TYPE_VIDEO) {
                for (i in 0 until group.length) {
                    val h = group.getTrackFormat(i).height
                    if (h > 0) detectedHeights.add(h)
                }
            }
        }
        if (detectedHeights.isEmpty()) return listOf("Auto")
        val mapped = detectedHeights
            .sortedDescending()
            .map { h ->
                when {
                    h >= 2000 -> "2160p"
                    h >= 1400 -> "1440p"
                    h >= 1000 -> "1080p"
                    h >= 700 -> "720p"
                    h >= 460 -> "480p"
                    else -> "360p"
                }
            }
            .distinct()
        return listOf("Auto") + mapped
    }

    fun extractSubtitleTracks(tracks: Tracks): List<PlayerSubtitleTrack> {
        val result = mutableListOf<PlayerSubtitleTrack>()
        var subCounter = 1
        tracks.groups.forEachIndexed { groupIdx, group ->
            if (group.type == C.TRACK_TYPE_TEXT) {
                for (trackIdx in 0 until group.length) {
                    val format = group.getTrackFormat(trackIdx)
                    val lang = format.language?.takeIf { it.isNotBlank() && it != C.LANGUAGE_UNDETERMINED }
                    val rawLabel = format.label?.takeIf { it.isNotBlank() }
                        ?: lang?.let { Locale.forLanguageTag(it).getDisplayLanguage(Locale("id", "ID")).takeIf { d -> d.isNotBlank() } ?: it.uppercase() }
                        ?: "Subtitle ${subCounter++}"
                    result.add(
                        PlayerSubtitleTrack(
                            id = "${groupIdx}_$trackIdx",
                            label = rawLabel,
                            language = lang,
                            groupIndex = groupIdx,
                            trackIndex = trackIdx,
                            isSelected = group.isTrackSelected(trackIdx)
                        )
                    )
                }
            }
        }
        return result
    }

    fun buildTrackSelectionParameters(
        current: TrackSelectionParameters,
        qualityLabel: String,
        dataSaverEnabled: Boolean,
        subtitlesDisabled: Boolean,
        tracks: Tracks?,
        selectedSubtitleTrackId: String?
    ): TrackSelectionParameters {
        val builder = current.buildUpon()
        builder.clearVideoSizeConstraints()
        builder.setMaxVideoBitrate(Int.MAX_VALUE)

        when (qualityLabel.lowercase()) {
            "2160p" -> builder.setMaxVideoSize(3840, 2160)
            "1440p" -> builder.setMaxVideoSize(2560, 1440)
            "1080p" -> builder.setMaxVideoSize(1920, 1080)
            "720p" -> builder.setMaxVideoSize(1280, 720)
            "480p" -> builder.setMaxVideoSize(854, 480)
            "360p" -> builder.setMaxVideoSize(640, 360)
            else -> {
                if (dataSaverEnabled) {
                    builder.setMaxVideoSize(854, 480)
                    builder.setMaxVideoBitrate(1_200_000)
                }
            }
        }

        builder.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, subtitlesDisabled)
        builder.clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (!subtitlesDisabled && tracks != null && !selectedSubtitleTrackId.isNullOrBlank()) {
            val parts = selectedSubtitleTrackId.split("_")
            val gIdx = parts.getOrNull(0)?.toIntOrNull()
            val tIdx = parts.getOrNull(1)?.toIntOrNull()
            if (gIdx != null && tIdx != null) {
                val group = tracks.groups.getOrNull(gIdx)
                if (group != null && group.type == C.TRACK_TYPE_TEXT && tIdx in 0 until group.length) {
                    builder.addOverride(TrackSelectionOverride(group.mediaTrackGroup, listOf(tIdx)))
                }
            }
        }

        return builder.build()
    }

    fun buildMediaItem(stream: ResolvedStream): MediaItem {
        val uri = Uri.parse(stream.url)
        val builder = MediaItem.Builder().setUri(uri)

        val detectedProtocol = if (stream.protocol != StreamProtocol.UNKNOWN) {
            stream.protocol
        } else when (stream.mediaType) {
            StreamMediaType.HLS -> StreamProtocol.HLS
            StreamMediaType.DASH -> StreamProtocol.DASH
            StreamMediaType.PROGRESSIVE, StreamMediaType.MP4 -> StreamProtocol.PROGRESSIVE
            else -> ProtocolDetector.detect(stream.url, stream.contentType, "")
        }

        val lower = stream.url.lowercase()
        val mimeType: String? = when (detectedProtocol) {
            StreamProtocol.HLS -> MimeTypes.APPLICATION_M3U8
            StreamProtocol.DASH -> MimeTypes.APPLICATION_MPD
            StreamProtocol.SMOOTH_STREAMING -> "application/vnd.ms-sstr+xml"
            StreamProtocol.RTSP -> "application/x-rtsp"
            StreamProtocol.PROGRESSIVE -> when (stream.container) {
                ContainerFormat.WEBM -> MimeTypes.VIDEO_WEBM
                ContainerFormat.MATROSKA -> MimeTypes.VIDEO_MATROSKA
                ContainerFormat.MPEG_TS -> MimeTypes.VIDEO_MP2T
                ContainerFormat.MP4, ContainerFormat.FMP4 -> MimeTypes.VIDEO_MP4
                ContainerFormat.FLV -> "video/x-flv"
                else -> when {
                    lower.contains(".webm") || stream.contentType.contains("webm", ignoreCase = true) -> MimeTypes.VIDEO_WEBM
                    lower.contains(".mkv") || stream.contentType.contains("matroska", ignoreCase = true) -> MimeTypes.VIDEO_MATROSKA
                    lower.contains(".ts") || stream.contentType.contains("mp2t", ignoreCase = true) -> MimeTypes.VIDEO_MP2T
                    lower.endsWith(".mp4") || lower.contains(".mp4?") || stream.contentType.contains("mp4", ignoreCase = true) -> MimeTypes.VIDEO_MP4
                    else -> null
                }
            }
            else -> null
        }

        if (mimeType != null) {
            builder.setMimeType(mimeType)
        }

        if (stream.subtitles.isNotEmpty()) {
            val subtitleConfigs = stream.subtitles.mapIndexed { idx, sub ->
                val subMime = sub.mimeType ?: when {
                    sub.url.contains(".srt", ignoreCase = true) -> MimeTypes.APPLICATION_SUBRIP
                    sub.url.contains(".ass", ignoreCase = true) || sub.url.contains(".ssa", ignoreCase = true) -> MimeTypes.TEXT_SSA
                    else -> MimeTypes.TEXT_VTT
                }
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(sub.url))
                    .setMimeType(subMime)
                    .setLanguage(sub.language)
                    .setLabel(sub.label)
                    .setSelectionFlags(if (idx == 0) C.SELECTION_FLAG_DEFAULT else 0)
                    .build()
            }
            builder.setSubtitleConfigurations(subtitleConfigs)
        }

        return builder.build()
    }

    fun sanitizeHeaders(customHeaders: Map<String, String>): MutableMap<String, String> {
        val safeHeaders = mutableMapOf<String, String>()
        safeHeaders["Accept"] = "*/*"
        customHeaders.forEach { (key, value) ->
            val k = key.trim()
            val v = value.trim()
            if (k.isNotEmpty() && v.isNotEmpty() &&
                !k.startsWith("Sec-Fetch-", ignoreCase = true) &&
                !k.equals("Host", ignoreCase = true) &&
                !k.equals("Content-Length", ignoreCase = true) &&
                !k.equals("User-Agent", ignoreCase = true)
            ) {
                safeHeaders[k] = v
            }
        }
        return safeHeaders
    }

    fun toCaptionStyleCompat(styleName: String): CaptionStyleCompat {
        return when {
            styleName.contains("Putih", ignoreCase = true) -> CaptionStyleCompat(
                AndroidColor.WHITE,
                AndroidColor.argb(160, 0, 0, 0),
                AndroidColor.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                AndroidColor.BLACK,
                Typeface.SANS_SERIF
            )
            styleName.contains("Tanpa Latar", ignoreCase = true) || styleName.contains("Minimal", ignoreCase = true) -> CaptionStyleCompat(
                AndroidColor.WHITE,
                AndroidColor.TRANSPARENT,
                AndroidColor.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_DROP_SHADOW,
                AndroidColor.BLACK,
                Typeface.SANS_SERIF
            )
            else -> CaptionStyleCompat( // "Kuning Sinematik"
                AndroidColor.rgb(255, 224, 102),
                AndroidColor.argb(145, 0, 0, 0),
                AndroidColor.TRANSPARENT,
                CaptionStyleCompat.EDGE_TYPE_OUTLINE,
                AndroidColor.BLACK,
                Typeface.SANS_SERIF
            )
        }
    }
}
