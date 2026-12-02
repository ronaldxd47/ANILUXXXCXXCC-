package com.example.ui

import android.util.Log
import com.example.data.BaseAnimestreamScraper
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * Klasifikasi terstruktur error pemutar LibVLC dan diagnostik video output.
 */
enum class PlayerFailureKind {
    HTTP_ERROR,
    CLEARTEXT_BLOCKED,
    SSL_HANDSHAKE,
    MALFORMED_OR_UNSUPPORTED,
    DECODER_FAILURE,
    NO_VIDEO_OUTPUT,
    AUDIO_ONLY,
    LOADING_TIMEOUT,
    NETWORK_ERROR,
    UNKNOWN
}

data class PlayerFailure(
    val kind: PlayerFailureKind,
    val message: String,
    val httpStatusCode: Int? = null,
    val cause: Throwable? = null
)

/**
 * Classifier cerdas untuk menganalisis kegagalan LibVLC (event error, HTTP upstream proxy,
 * timeout loading, maupun black screen / no video output) dan menentukan aksi pemulihan terbaik.
 */
object PlaybackErrorClassifier {
    private const val TAG = "PlaybackErrorClassifier"

    fun classify(
        failure: PlayerFailure,
        session: PlaybackSession
    ): PlaybackAction {
        Log.w(
            TAG,
            "Classifying PlayerFailure: kind=${failure.kind}, http=${failure.httpStatusCode}, msg=${BaseAnimestreamScraper.redactForLog(failure.message)}"
        )

        val causeChain = generateSequence<Throwable>(failure.cause) { it.cause }.take(8).toList()
        val combinedMessages = (listOf(failure.message) + causeChain.mapNotNull { it.message })
            .joinToString(" | ")
        val httpCode = failure.httpStatusCode ?: extractHttpStatusCode(combinedMessages)

        // 1. Cleartext HTTP
        if (failure.kind == PlayerFailureKind.CLEARTEXT_BLOCKED ||
            combinedMessages.contains("Cleartext HTTP traffic", ignoreCase = true)
        ) {
            val nextCand = session.nextCandidate
            return if (nextCand != null && nextCand.url.startsWith("https://", ignoreCase = true)) {
                Log.i(TAG, "Cleartext HTTP error, switching to HTTPS candidate: ${PlayerManager.redactUrl(nextCand.url)}")
                PlaybackAction.NextCandidate(nextCand, "Mencoba sumber aman (HTTPS) alternatif...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Server menggunakan stream HTTP, beralih ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Koneksi HTTP tidak diizinkan untuk server ini.")
            }
        }

        // 2. HTTP 404 / 410 (Dead Stream)
        if (httpCode == 404 || httpCode == 410) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Sumber video tidak ditemukan ($httpCode). Mencoba sumber alternatif...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Video direct stream tidak ditemukan (HTTP $httpCode). Mengalihkan ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Video tidak ditemukan di server ini (HTTP $httpCode). Silakan ganti server.")
            }
        }

        // 3. HTTP 401 / 403 (Auth / Token Expired / Referer Blocked)
        if (httpCode == 401 || httpCode == 403) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Server menolak sumber utama, mencoba sumber alternatif...")
            } else if (session.canReResolve) {
                PlaybackAction.ReResolve("Sesi token video kedaluwarsa (HTTP $httpCode). Memperbarui URL...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Server CDN menolak akses langsung (HTTP $httpCode). Mengalihkan ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Akses stream ditolak oleh penyedia video (HTTP $httpCode).")
            }
        }

        // 4. HTTP 429 / 5xx
        if (httpCode == 429 || (httpCode != null && httpCode in 500..599)) {
            val baseDelay = if (httpCode == 429) 2000L else 1000L
            val backoffMs = (baseDelay * (1L shl session.nativeAttempts.coerceAtMost(2))).coerceAtMost(4000L)
            return if (session.canRetryNative) {
                PlaybackAction.RetryNative(delayMs = backoffMs)
            } else if (session.nextCandidate != null) {
                PlaybackAction.NextCandidate(session.nextCandidate!!, "Server sibuk (HTTP $httpCode), mencoba mirror lain...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Server CDN sibuk (HTTP $httpCode), mengalihkan ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Server video sedang sibuk (HTTP $httpCode). Mohon coba lagi.")
            }
        }

        // 5. SSL Handshake
        if (failure.kind == PlayerFailureKind.SSL_HANDSHAKE || causeChain.any { it is SSLHandshakeException }) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Sertifikat server bermasalah, mencoba sumber lain...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Kendala koneksi SSL pada stream langsung, beralih ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Koneksi SSL ke server video gagal.")
            }
        }

        // 6. Audio-Only (tidak ada video track sama sekali di stream)
        if (failure.kind == PlayerFailureKind.AUDIO_ONLY) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Sumber hanya memuat audio tanpa video, mencoba sumber lain...")
            } else {
                PlaybackAction.FatalError(
                    failure.message.ifBlank { "Stream hanya berisi track audio tanpa video. Coba ganti server atau gunakan Pemutar Web." }
                )
            }
        }

        // 7. No Video Output (black screen dengan decoder hardware / surface mismatch) & Decoder Failure (maksimal 1x SW fallback)
        if (failure.kind == PlayerFailureKind.NO_VIDEO_OUTPUT || failure.kind == PlayerFailureKind.DECODER_FAILURE) {
            return if (!session.softwareFallbackAttempted && session.canRetryNative) {
                PlaybackAction.RetryNative(delayMs = 300L, forceSoftwareDecoder = true)
            } else if (session.nextCandidate != null) {
                PlaybackAction.NextCandidate(session.nextCandidate!!, "Output video tidak tampil, mencoba sumber alternatif...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Output video tidak tersedia pada decoder perangkat, beralih ke pemutar web...")
            } else {
                PlaybackAction.FatalError(
                    failure.message.ifBlank { "Audio berjalan tanpa gambar video (No Video Output). Coba mode decoder lunak atau ganti server." }
                )
            }
        }

        // 8. Malformed / Unsupported format
        if (failure.kind == PlayerFailureKind.MALFORMED_OR_UNSUPPORTED ||
            combinedMessages.contains("Input does not start with the #EXTM3U", ignoreCase = true) ||
            combinedMessages.contains("unsupported", ignoreCase = true)
        ) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Format tidak sesuai, mencoba sumber alternatif...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Format stream membutuhkan pemutar web khusus.")
            } else {
                PlaybackAction.FatalError("Format video tidak dapat diputar oleh LibVLC.")
            }
        }

        // 9. Loading Timeout / Network Error
        if (failure.kind == PlayerFailureKind.LOADING_TIMEOUT ||
            failure.kind == PlayerFailureKind.NETWORK_ERROR ||
            causeChain.any { it is SocketTimeoutException || it is UnknownHostException }
        ) {
            val nextCand = session.nextCandidate
            val backoffMs = (1200L * (1L shl session.nativeAttempts.coerceAtMost(2))).coerceAtMost(3500L)
            return if (session.canRetryNative && session.nativeAttempts == 0) {
                PlaybackAction.RetryNative(delayMs = backoffMs)
            } else if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Koneksi lambat atau timeout, mencoba sumber cadangan...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Koneksi stream timeout, mencoba pemutar web alternatif...")
            } else {
                PlaybackAction.FatalError(
                    failure.message.ifBlank { "Waktu muat video habis atau koneksi internet terputus." }
                )
            }
        }

        // 10. Generic Fallback
        val nextCand = session.nextCandidate
        return if (nextCand != null) {
            PlaybackAction.NextCandidate(nextCand, "Mencoba sumber video alternatif...")
        } else if (session.canFallbackToWeb) {
            PlaybackAction.FallbackToWeb("Terjadi kendala pemutaran LibVLC. Beralih ke pemutar web alternatif...")
        } else {
            PlaybackAction.FatalError(failure.message.ifBlank { "Gagal memutar video pada server ini." })
        }
    }

    private fun extractHttpStatusCode(message: String): Int? {
        val match = Regex("""\bHTTP\s+(\d{3})\b""", RegexOption.IGNORE_CASE).find(message)
        return match?.groupValues?.getOrNull(1)?.toIntOrNull()
    }
}
