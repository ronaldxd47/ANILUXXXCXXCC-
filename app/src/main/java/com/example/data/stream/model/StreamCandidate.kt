package com.example.data.stream.model

import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import java.util.UUID

/**
 * Status bukti validasi stream agar tidak mencampuradukkan endpoint reachable
 * dengan media yang benar-benar teridentifikasi dan terkonfirmasi playable.
 */
enum class ValidationStatus {
    UNCHECKED,
    REACHABLE,
    IDENTIFIED,
    SUPPORTED,
    PLAYBACK_CONFIRMED,
    INCONCLUSIVE,
    REJECTED;

    val hasVerifiedMediaEvidence: Boolean
        get() = this == IDENTIFIED || this == SUPPORTED || this == PLAYBACK_CONFIRMED
}

/**
 * Metadata codec video atau audio.
 */
data class CodecInfo(
    val codecName: String,
    val profile: String? = null,
    val level: String? = null,
    val bitDepth: Int = 8,
    val isHdr: Boolean = false
)

/**
 * Metadata resolusi / track stream.
 */
data class QualityInfo(
    val label: String = "Auto",
    val width: Int = 0,
    val height: Int = 0,
    val bitrate: Long = 0L,
    val frameRate: Float = 0f
)

/**
 * Metadata track subtitle eksternal (.vtt, .srt, .ass) yang menyertai stream.
 */
data class SubtitleTrack(
    val url: String,
    val label: String = "Indonesia",
    val language: String = "id",
    val mimeType: String? = null
)

/**
 * Representasi multi-layer candidate stream.
 * Digunakan oleh Stream Intelligence Platform untuk candidate ranking,
 * playability scoring, dan fallback routing.
 */
data class StreamCandidate(
    val id: String = UUID.randomUUID().toString(),
    val url: String,
    val protocol: StreamProtocol = StreamProtocol.UNKNOWN,
    val container: ContainerFormat = ContainerFormat.UNKNOWN,
    val mimeType: String? = null,
    val videoCodec: CodecInfo? = null,
    val audioCodec: CodecInfo? = null,
    val requestPolicy: RequestPolicy = RequestPolicy(),
    val quality: QualityInfo = QualityInfo(),
    val subtitles: List<SubtitleTrack> = emptyList(),
    val score: Int = 0,
    val confidence: Float = 0.5f,
    val isDirectVideo: Boolean = false,
    val providerName: String = "",
    val originalPageUrl: String = "",
    val iframeChain: List<String> = emptyList(),
    val isLive: Boolean = false,
    val validationStatus: ValidationStatus = ValidationStatus.UNCHECKED,
    val validationReason: String = "",
    val isValidated: Boolean = false,
    val lastStatusCode: Int = 0,
    val probeDurationMs: Long = 0L
) {
    val isDeadLink: Boolean
        get() = lastStatusCode == 404 || lastStatusCode == 410 ||
            (lastStatusCode in 400..499 && lastStatusCode != 401 && lastStatusCode != 403 && lastStatusCode != 429)

    /**
     * Konversi ke model ResolvedStream tanpa kehilangan granularitas RequestPolicy, container, atau status validasi.
     */
    fun toResolvedStream(): ResolvedStream {
        val mappedMediaType = when (protocol) {
            StreamProtocol.HLS -> StreamMediaType.HLS
            StreamProtocol.DASH -> StreamMediaType.DASH
            StreamProtocol.PROGRESSIVE -> StreamMediaType.PROGRESSIVE
            StreamProtocol.WEB_EMBED -> StreamMediaType.IFRAME
            else -> {
                if (container.isDirectVideo) StreamMediaType.PROGRESSIVE else StreamMediaType.UNKNOWN
            }
        }

        val effectiveValidated = isValidated || validationStatus.hasVerifiedMediaEvidence

        return ResolvedStream(
            url = url,
            mediaType = mappedMediaType,
            protocol = protocol,
            container = container,
            headers = requestPolicy.toSafeHeaderMap(),
            requestPolicy = requestPolicy,
            isDirectVideo = isDirectVideo || protocol.isAdaptive || container.isDirectVideo,
            serverName = providerName,
            originalIframeUrl = originalPageUrl.ifEmpty { url },
            quality = quality.label,
            contentType = mimeType ?: container.defaultMime,
            subtitles = subtitles,
            validationStatus = validationStatus,
            validationReason = validationReason,
            isValidated = effectiveValidated,
            lastStatusCode = lastStatusCode
        )
    }

    companion object {
        fun fromResolvedStream(stream: ResolvedStream): StreamCandidate {
            val protocol = if (stream.protocol != StreamProtocol.UNKNOWN) {
                stream.protocol
            } else {
                when (stream.mediaType) {
                    StreamMediaType.HLS -> StreamProtocol.HLS
                    StreamMediaType.DASH -> StreamProtocol.DASH
                    StreamMediaType.PROGRESSIVE, StreamMediaType.MP4 -> StreamProtocol.PROGRESSIVE
                    StreamMediaType.IFRAME -> StreamProtocol.WEB_EMBED
                    StreamMediaType.UNKNOWN -> {
                        val lower = stream.url.lowercase()
                        when {
                            lower.contains(".m3u8") -> StreamProtocol.HLS
                            lower.contains(".mpd") -> StreamProtocol.DASH
                            lower.endsWith(".mp4") || lower.contains(".mp4?") -> StreamProtocol.PROGRESSIVE
                            else -> StreamProtocol.UNKNOWN
                        }
                    }
                }
            }

            val container = if (stream.container != ContainerFormat.UNKNOWN) {
                stream.container
            } else {
                when (protocol) {
                    StreamProtocol.PROGRESSIVE -> {
                        val lower = stream.url.lowercase()
                        when {
                            lower.contains(".webm") -> ContainerFormat.WEBM
                            lower.contains(".mkv") -> ContainerFormat.MATROSKA
                            lower.contains(".ts") -> ContainerFormat.MPEG_TS
                            lower.contains(".flv") -> ContainerFormat.FLV
                            lower.contains(".mp4") || lower.contains("videoplayback") -> ContainerFormat.MP4
                            else -> ContainerFormat.UNKNOWN
                        }
                    }
                    else -> ContainerFormat.UNKNOWN
                }
            }

            val status = if (stream.validationStatus != ValidationStatus.UNCHECKED) {
                stream.validationStatus
            } else if (stream.isValidated) {
                ValidationStatus.IDENTIFIED
            } else {
                ValidationStatus.UNCHECKED
            }

            return StreamCandidate(
                url = stream.url,
                protocol = protocol,
                container = container,
                mimeType = stream.contentType.ifEmpty { null },
                requestPolicy = stream.requestPolicy,
                quality = QualityInfo(label = stream.quality),
                subtitles = stream.subtitles,
                isDirectVideo = stream.isDirect,
                providerName = stream.serverName,
                originalPageUrl = stream.originalIframeUrl,
                validationStatus = status,
                validationReason = stream.validationReason,
                isValidated = stream.isValidated || status.hasVerifiedMediaEvidence,
                lastStatusCode = stream.lastStatusCode,
                score = if (stream.isDirect) 80 else 30,
                confidence = if (stream.isValidated) 0.9f else 0.5f
            )
        }
    }
}
