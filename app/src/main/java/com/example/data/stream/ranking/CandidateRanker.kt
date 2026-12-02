package com.example.data.stream.ranking

import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.ValidationStatus
import java.util.Locale

/**
 * Hasil ranking terstruktur yang menyertakan alasan pemilihan (explainable ranking) dan penalti.
 */
data class RankedCandidate(
    val candidate: StreamCandidate,
    val score: Int,
    val reasons: List<String>,
    val penalties: List<String>
)

/**
 * Engine penilai dan perangking candidate stream berbasis bukti validasi, kompatibilitas protokol/container,
 * resolusi/codec, dan preferensi pemutaran (termasuk [dataSaver] & [preferredQuality]).
 */
object CandidateRanker {

    fun evaluateCandidate(
        candidate: StreamCandidate,
        dataSaver: Boolean = false,
        preferredQuality: String = "Auto"
    ): RankedCandidate {
        val reasons = mutableListOf<String>()
        val penalties = mutableListOf<String>()
        val lowerUrl = candidate.url.lowercase(Locale.US)

        if (candidate.isDeadLink || candidate.validationStatus == ValidationStatus.REJECTED) {
            return RankedCandidate(
                candidate.copy(score = -100),
                -100,
                emptyList(),
                listOf("Kandidat ditolak / dead link (${candidate.lastStatusCode})")
            )
        }

        if (lowerUrl.contains("googleads") ||
            lowerUrl.contains("doubleclick") ||
            lowerUrl.contains("adservice") ||
            lowerUrl.contains("/pagead/") ||
            lowerUrl.contains("popunder") ||
            lowerUrl.contains("adsterra")
        ) {
            return RankedCandidate(candidate.copy(score = -100), -100, emptyList(), listOf("Domain iklan diblokir"))
        }

        if (lowerUrl.contains("analytics") ||
            lowerUrl.contains("/collect?") ||
            lowerUrl.contains("/beacon") ||
            lowerUrl.contains("histats")
        ) {
            return RankedCandidate(candidate.copy(score = -90), -90, emptyList(), listOf("Tracker analytics diblokir"))
        }

        if (lowerUrl.endsWith(".jpg") || lowerUrl.endsWith(".png") ||
            lowerUrl.endsWith(".jpeg") || lowerUrl.endsWith(".webp") ||
            lowerUrl.contains("thumbnail") || lowerUrl.contains("/poster/")
        ) {
            return RankedCandidate(candidate.copy(score = -80), -80, emptyList(), listOf("Aset gambar non-video"))
        }

        var score = 0

        when (candidate.protocol) {
            StreamProtocol.HLS -> {
                score += 40
                reasons.add("Protokol adaptif HLS didukung LibVLC")
            }
            StreamProtocol.DASH -> {
                score += 36
                reasons.add("Protokol adaptif DASH didukung LibVLC")
            }
            StreamProtocol.PROGRESSIVE -> {
                val containerPoints = when (candidate.container) {
                    ContainerFormat.MP4, ContainerFormat.FMP4 -> 32
                    ContainerFormat.WEBM, ContainerFormat.MATROSKA -> 30
                    ContainerFormat.MPEG_TS, ContainerFormat.FLV -> 26
                    else -> 18
                }
                score += containerPoints
                reasons.add("Progressive stream (${candidate.container.name}) didukung LibVLC")
            }
            StreamProtocol.RTSP -> {
                score += 22
                reasons.add("Protokol RTSP didukung native oleh LibVLC")
            }
            StreamProtocol.WEB_EMBED -> {
                score += 12
                reasons.add("WebView fallback embed")
            }
            StreamProtocol.SMOOTH_STREAMING -> {
                score += 8
                penalties.add("SmoothStreaming lebih aman diarahkan ke WebView atau mirror lain")
            }
            StreamProtocol.UNKNOWN -> {
                score += 4
                penalties.add("Protokol belum teridentifikasi")
            }
        }

        when (candidate.validationStatus) {
            ValidationStatus.PLAYBACK_CONFIRMED -> {
                score += 35
                reasons.add("Playback terkonfirmasi")
            }
            ValidationStatus.SUPPORTED -> {
                score += 30
                reasons.add("Format & codec didukung perangkat")
            }
            ValidationStatus.IDENTIFIED -> {
                score += 25
                reasons.add("Format media teridentifikasi lewat probe jaringan")
            }
            ValidationStatus.REACHABLE -> {
                score += 12
                reasons.add("Endpoint merespons HTTP sukses")
            }
            ValidationStatus.INCONCLUSIVE -> {
                score -= 5
                penalties.add("Bukti probe jaringan belum konklusif")
            }
            ValidationStatus.UNCHECKED -> {
                if (candidate.isValidated) {
                    score += 25
                    reasons.add("Tervalidasi")
                }
            }
            ValidationStatus.REJECTED -> Unit
        }

        if (!candidate.mimeType.isNullOrBlank()) {
            if (candidate.mimeType.contains("mpegurl", ignoreCase = true) ||
                candidate.mimeType.contains("video/", ignoreCase = true) ||
                candidate.mimeType.contains("dash+xml", ignoreCase = true)
            ) {
                score += 10
                reasons.add("MIME media valid (${candidate.mimeType})")
            }
        }

        val height = candidate.quality.height.takeIf { it > 0 }
            ?: inferHeightFromLabel(candidate.quality.label)
        val preferredHeight = inferHeightFromLabel(preferredQuality)

        if (height > 0) {
            if (dataSaver) {
                if (height <= 480) {
                    score += 8
                    reasons.add("Cocok untuk Mode Hemat Kuota (${height}p)")
                } else if (height >= 1080) {
                    score -= 6
                    penalties.add("Resolusi tinggi saat Mode Hemat Kuota aktif")
                }
            } else {
                when {
                    height >= 1080 -> {
                        score += 10
                        reasons.add("Resolusi tinggi ${height}p")
                    }
                    height >= 720 -> {
                        score += 7
                        reasons.add("Resolusi HD ${height}p")
                    }
                    height >= 480 -> {
                        score += 4
                        reasons.add("Resolusi SD ${height}p")
                    }
                }
            }

            if (!dataSaver && preferredHeight > 0 && height == preferredHeight) {
                score += 12
                reasons.add("Sesuai preferensi kualitas ($preferredQuality)")
            }
        }

        candidate.videoCodec?.let { codec ->
            val lowerCodec = codec.codecName.lowercase(Locale.US)
            if (lowerCodec.contains("avc") || lowerCodec.contains("h264") || lowerCodec.contains("hevc") || lowerCodec.contains("vp9") || lowerCodec.contains("av1")) {
                score += 5
                reasons.add("Codec terdeteksi (${codec.codecName})")
            }
        }

        if (candidate.isDirectVideo) {
            score += 10
            reasons.add("Direct media stream")
        }

        if (candidate.subtitles.isNotEmpty()) {
            score += 3
            reasons.add("Menyertakan ${candidate.subtitles.size} track subtitle")
        }

        if (candidate.validationStatus.hasVerifiedMediaEvidence && candidate.probeDurationMs > 0L) {
            when {
                candidate.probeDurationMs <= 250L -> {
                    score += 14
                    reasons.add("Server sangat cepat (${candidate.probeDurationMs}ms)")
                }
                candidate.probeDurationMs <= 600L -> {
                    score += 10
                    reasons.add("Respons server cepat (${candidate.probeDurationMs}ms)")
                }
                candidate.probeDurationMs <= 1200L -> {
                    score += 6
                    reasons.add("Respons server baik (${candidate.probeDurationMs}ms)")
                }
                candidate.probeDurationMs <= 2500L -> {
                    score += 2
                }
                candidate.probeDurationMs > 4500L -> {
                    score -= 4
                    penalties.add("Respons server lambat (${candidate.probeDurationMs}ms)")
                }
            }
        }

        val finalScore = score.coerceIn(-100, 100)
        return RankedCandidate(
            candidate = candidate.copy(score = finalScore),
            score = finalScore,
            reasons = reasons,
            penalties = penalties
        )
    }

    private fun inferHeightFromLabel(label: String): Int = when {
        label.contains("2160") -> 2160
        label.contains("1440") -> 1440
        label.contains("1080") -> 1080
        label.contains("720") -> 720
        label.contains("480") -> 480
        label.contains("360") -> 360
        else -> 0
    }

    fun calculateScore(candidate: StreamCandidate, dataSaver: Boolean = false): Int =
        evaluateCandidate(candidate, dataSaver).score

    fun rankWithDiagnostics(
        candidates: List<StreamCandidate>,
        dataSaver: Boolean = false,
        preferredQuality: String = "Auto"
    ): List<RankedCandidate> {
        return candidates
            .map { evaluateCandidate(it, dataSaver, preferredQuality) }
            .filter { it.score >= 0 }
            .sortedWith(
                compareByDescending<RankedCandidate> { it.score }
                    .thenByDescending { it.candidate.confidence }
                    .thenBy {
                        val ms = it.candidate.probeDurationMs
                        if (ms > 0L) ms else Long.MAX_VALUE
                    }
            )
    }

    fun rankWithDiagnostics(
        candidates: List<StreamCandidate>,
        dataSaver: Boolean = false
    ): List<RankedCandidate> = rankWithDiagnostics(candidates, dataSaver, "Auto")

    fun rankCandidates(
        candidates: List<StreamCandidate>,
        dataSaver: Boolean = false,
        preferredQuality: String = "Auto"
    ): List<StreamCandidate> {
        return rankWithDiagnostics(candidates, dataSaver, preferredQuality).map { it.candidate }
    }

    fun rankCandidates(candidates: List<StreamCandidate>, dataSaver: Boolean = false): List<StreamCandidate> =
        rankCandidates(candidates, dataSaver, "Auto")
}
