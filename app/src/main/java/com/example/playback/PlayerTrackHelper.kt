package com.example.playback

import android.net.Uri
import com.example.data.BaseAnimestreamScraper
import com.example.data.stream.ResolvedStream
import com.example.data.stream.model.SubtitleTrack
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import java.util.Locale

/**
 * Rasio layar yang benar-benar didukung oleh LibVLC [MediaPlayer.ScaleType].
 */
enum class PlayerAspectRatio(
    val label: String,
    val scaleType: MediaPlayer.ScaleType
) {
    BEST_FIT("Pas (Asli)", MediaPlayer.ScaleType.SURFACE_BEST_FIT),
    FIT_SCREEN("Sesuaikan Layar", MediaPlayer.ScaleType.SURFACE_FIT_SCREEN),
    FILL("Penuh (Potong)", MediaPlayer.ScaleType.SURFACE_FILL),
    RATIO_16_9("16:9", MediaPlayer.ScaleType.SURFACE_16_9),
    RATIO_4_3("4:3", MediaPlayer.ScaleType.SURFACE_4_3);

    fun next(): PlayerAspectRatio {
        val items = entries
        return items[(ordinal + 1) % items.size]
    }
}

/**
 * State siklus hidup pemutar LibVLC berbasis event aktual.
 */
enum class PlaybackEngineState {
    IDLE,
    OPENING,
    BUFFERING,
    PLAYING,
    PAUSED,
    STOPPED,
    ENDED,
    ERROR
}

/**
 * Representasi track subtitle/caption aktif dari LibVLC maupun track eksternal.
 */
data class PlayerSubtitleTrack(
    val id: Int,
    val label: String,
    val language: String? = null,
    val isSelected: Boolean = false
)

/**
 * Representasi track audio aktif dari LibVLC.
 */
data class PlayerAudioTrack(
    val id: Int,
    val label: String,
    val language: String? = null,
    val isSelected: Boolean = false
)

/**
 * Metadata diagnostik track video/audio aktual yang dilaporkan oleh LibVLC.
 */
data class VlcTrackMetadata(
    val videoWidth: Int = 0,
    val videoHeight: Int = 0,
    val videoCodec: String = "",
    val audioCodec: String = "",
    val fps: Float = 0f,
    val resolutionLabel: String = ""
)

/**
 * Helper terpusat untuk opsi inisialisasi LibVLC, konfigurasi media & subtitle,
 * ekstraksi track audio/subtitle/video aktual dari [MediaPlayer], dan sanitasi header/URL.
 */
object PlayerTrackHelper {

    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    fun redactUrl(url: String): String = BaseAnimestreamScraper.redactForLog(url)

    fun normalizeQualityLabel(raw: String): String = when {
        raw.contains("2160") -> "2160p"
        raw.contains("1440") -> "1440p"
        raw.contains("1080") -> "1080p"
        raw.contains("720") -> "720p"
        raw.contains("480") -> "480p"
        raw.contains("360") -> "360p"
        else -> "Auto"
    }

    fun formatResolutionLabel(height: Int): String = when {
        height <= 0 -> ""
        height >= 2000 -> "2160p"
        height >= 1400 -> "1440p"
        height >= 1000 -> "1080p"
        height >= 700 -> "720p"
        height >= 460 -> "480p"
        height >= 340 -> "360p"
        else -> "${height}p"
    }

    fun resolveNetworkCachingMs(
        dataSaverEnabled: Boolean,
        graphicsProfile: String = "Seimbang"
    ): Int {
        if (dataSaverEnabled) return 2500
        return when {
            graphicsProfile.contains("Performa", ignoreCase = true) -> 1200
            graphicsProfile.contains("Kompatibilitas", ignoreCase = true) -> 2400
            else -> 1800
        }
    }

    /**
     * Membangun daftar argumen global untuk instance [org.videolan.libvlc.LibVLC].
     */
    fun buildLibVlcOptions(
        subtitleStyle: String = "Kuning Sinematik",
        networkCachingMs: Int = 1800,
        userAgent: String = DEFAULT_USER_AGENT
    ): ArrayList<String> {
        val (fgColorHex, bgOpacity) = when {
            subtitleStyle.contains("Putih", ignoreCase = true) -> "16777215" to "160"
            subtitleStyle.contains("Tanpa Latar", ignoreCase = true) ||
                subtitleStyle.contains("Minimal", ignoreCase = true) ||
                subtitleStyle.contains("Kontras", ignoreCase = true) -> "16777215" to "0"
            else -> "16769126" to "145" // Kuning sinematik (#FFE066)
        }
        return arrayListOf(
            "--http-reconnect",
            "--network-caching=${networkCachingMs.coerceIn(500, 10_000)}",
            "--http-user-agent=${userAgent.ifBlank { DEFAULT_USER_AGENT }}",
            "--freetype-color=$fgColorHex",
            "--freetype-background-opacity=$bgOpacity",
            "--freetype-outline-thickness=4"
        )
    }

    /**
     * Membangun opsi per-[org.videolan.libvlc.Media] untuk LibVLC sesuai [ResolvedStream]
     * dan kebijakan header. Catatan: jika stream diproksi melalui LocalStreamProxy, header lengkap
     * (`Origin`, `Cookie`, `Authorization`, per-stage headers) diteruskan oleh proxy.
     */
    fun buildMediaOptions(
        stream: ResolvedStream,
        effectivePlaybackUrl: String,
        useHardwareDecoder: Boolean,
        dataSaverEnabled: Boolean,
        graphicsProfile: String = "Seimbang"
    ): List<String> {
        val options = mutableListOf<String>()
        val targetIsLoopbackProxy = effectivePlaybackUrl.startsWith("http://127.0.0.1:")

        val cachingMs = when {
            dataSaverEnabled -> 2500
            graphicsProfile.contains("Performa", ignoreCase = true) -> 1200
            graphicsProfile.contains("Kompatibilitas", ignoreCase = true) -> 2200
            else -> 1500
        }
        options.add(":network-caching=$cachingMs")
        options.add(":http-reconnect")

        if (!targetIsLoopbackProxy) {
            val ua = stream.requestPolicy.userAgent?.takeIf { it.isNotBlank() }
                ?: stream.headers["User-Agent"]?.takeIf { it.isNotBlank() }
                ?: DEFAULT_USER_AGENT
            options.add(":http-user-agent=$ua")

            val referer = stream.requestPolicy.referer?.takeIf { it.isNotBlank() }
                ?: stream.headers["Referer"]?.takeIf { it.isNotBlank() }
            if (!referer.isNullOrBlank()) {
                options.add(":http-referrer=$referer")
            }

            if (!stream.requestPolicy.cookie.isNullOrBlank()) {
                options.add(":http-forward-cookies")
            }
        }

        if (!useHardwareDecoder) {
            options.add(":avcodec-hw=none")
            options.add(":no-mediacodec-dr")
        }
        return options
    }

    fun buildMediaOptions(
        stream: ResolvedStream,
        effectivePlaybackUrl: String,
        useHardwareDecoder: Boolean,
        dataSaverEnabled: Boolean
    ): List<String> = buildMediaOptions(
        stream = stream,
        effectivePlaybackUrl = effectivePlaybackUrl,
        useHardwareDecoder = useHardwareDecoder,
        dataSaverEnabled = dataSaverEnabled,
        graphicsProfile = "Seimbang"
    )

    fun filterSafeExternalSubtitles(subtitles: List<SubtitleTrack>): List<SubtitleTrack> {
        return subtitles.filter { track ->
            val clean = track.url.trim()
            clean.startsWith("https://", ignoreCase = true) ||
                clean.startsWith("http://", ignoreCase = true)
        }
    }

    fun parseSubtitleUri(url: String): Uri? = runCatching { Uri.parse(url.trim()) }.getOrNull()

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

    fun extractAudioTracks(mediaPlayer: MediaPlayer): List<PlayerAudioTrack> {
        val activeId = runCatching { mediaPlayer.audioTrack }.getOrDefault(-1)
        val raw = runCatching { mediaPlayer.audioTracks }.getOrNull() ?: return emptyList()
        return raw
            .filter { it.id >= 0 }
            .mapIndexed { idx, desc ->
                val cleanName = desc.name?.takeIf { it.isNotBlank() } ?: "Audio ${idx + 1}"
                PlayerAudioTrack(
                    id = desc.id,
                    label = cleanName,
                    isSelected = desc.id == activeId
                )
            }
    }

    fun extractSubtitleTracks(mediaPlayer: MediaPlayer): List<PlayerSubtitleTrack> {
        val activeId = runCatching { mediaPlayer.spuTrack }.getOrDefault(-1)
        val raw = runCatching { mediaPlayer.spuTracks }.getOrNull() ?: return emptyList()
        return raw
            .filter { it.id >= 0 }
            .mapIndexed { idx, desc ->
                val cleanName = desc.name?.takeIf { it.isNotBlank() } ?: "Subtitle ${idx + 1}"
                PlayerSubtitleTrack(
                    id = desc.id,
                    label = cleanName,
                    isSelected = desc.id == activeId
                )
            }
    }

    fun extractVideoMetadata(mediaPlayer: MediaPlayer): VlcTrackMetadata {
        val videoTrack: IMedia.VideoTrack? = runCatching { mediaPlayer.currentVideoTrack }.getOrNull()
        val width = videoTrack?.width ?: 0
        val height = videoTrack?.height ?: 0
        val codec = videoTrack?.codec?.trim().orEmpty()
        val fps = if (videoTrack != null && videoTrack.frameRateDen > 0) {
            videoTrack.frameRateNum.toFloat() / videoTrack.frameRateDen.toFloat()
        } else {
            0f
        }
        val audioLabel = runCatching {
            val activeAudioId = mediaPlayer.audioTrack
            mediaPlayer.audioTracks
                ?.firstOrNull { it.id == activeAudioId && it.id >= 0 }
                ?.name
                ?.trim()
                .orEmpty()
        }.getOrDefault("")

        return VlcTrackMetadata(
            videoWidth = width,
            videoHeight = height,
            videoCodec = codec,
            audioCodec = audioLabel,
            fps = fps,
            resolutionLabel = formatResolutionLabel(height)
        )
    }

    fun formatTrackLanguageLabel(langCode: String?): String {
        val clean = langCode?.trim()?.takeIf { it.isNotEmpty() } ?: return ""
        return runCatching {
            Locale.forLanguageTag(clean)
                .getDisplayLanguage(Locale.forLanguageTag("id-ID"))
                .takeIf { it.isNotBlank() }
                ?: clean.uppercase(Locale.US)
        }.getOrDefault(clean.uppercase(Locale.US))
    }
}
