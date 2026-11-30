package com.example.ui

import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import javax.net.ssl.SSLHandshakeException

/**
 * Classifier cerdas untuk menganalisis error pemutar Media3 / ExoPlayer
 * (termasuk unwrapping rantai cause bersarang) dan menentukan tindakan pemulihan yang tepat.
 */
@OptIn(UnstableApi::class)
object PlaybackErrorClassifier {
    private const val TAG = "PlaybackErrorClassifier"

    fun classify(
        error: PlaybackException,
        session: PlaybackSession
    ): PlaybackAction {
        Log.w(TAG, "Classifying PlaybackException: code=${error.errorCodeName} (${error.errorCode}), msg=${error.message}")

        val causeChain = generateSequence<Throwable>(error) { it.cause }.take(8).toList()
        val combinedMessages = causeChain.mapNotNull { it.message }.joinToString(" | ")

        // 1. Inspeksi HTTP Status (401 / 403 / 404 / 410 / 429 / 5xx) & Cleartext HTTP pada seluruh rantai cause
        val httpCode = causeChain.filterIsInstance<HttpDataSource.InvalidResponseCodeException>()
            .firstOrNull()?.responseCode

        val isCleartext = error.errorCode == PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED ||
            causeChain.any { it is HttpDataSource.CleartextNotPermittedException } ||
            combinedMessages.contains("Cleartext HTTP traffic", ignoreCase = true)

        if (isCleartext) {
            val nextCand = session.nextCandidate
            return if (nextCand != null && nextCand.url.startsWith("https://")) {
                Log.i(TAG, "Cleartext HTTP error, switching to HTTPS candidate: ${PlayerManager.redactUrl(nextCand.url)}")
                PlaybackAction.NextCandidate(nextCand, "Mencoba sumber aman (HTTPS) alternatif...")
            } else if (session.canFallbackToWeb) {
                Log.i(TAG, "Cleartext HTTP error detected: recommending Web Sandbox fallback")
                PlaybackAction.FallbackToWeb("Server menggunakan stream HTTP, beralih ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Koneksi HTTP ke server video tidak diizinkan")
            }
        }

        if (httpCode == 404 || httpCode == 410) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                Log.i(TAG, "HTTP $httpCode on active stream, trying next candidate: ${PlayerManager.redactUrl(nextCand.url)}")
                PlaybackAction.NextCandidate(nextCand, "Sumber video tidak ditemukan ($httpCode). Mencoba sumber alternatif...")
            } else if (session.canFallbackToWeb) {
                Log.i(TAG, "HTTP $httpCode detected, falling back to Web Sandbox embed")
                PlaybackAction.FallbackToWeb("Video direct stream tidak ditemukan (HTTP $httpCode). Mengalihkan ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Video tidak ditemukan di server ini (HTTP $httpCode). Silakan ganti server.")
            }
        }

        if (httpCode == 401 || httpCode == 403 || error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                Log.i(TAG, "HTTP ${httpCode ?: 403} on active stream, trying next candidate: ${PlayerManager.redactUrl(nextCand.url)}")
                PlaybackAction.NextCandidate(nextCand, "Server menolak sumber utama, mencoba sumber alternatif...")
            } else if (session.canReResolve) {
                Log.i(TAG, "HTTP ${httpCode ?: 403} detected: recommending Re-resolve for fresh token")
                PlaybackAction.ReResolve("Sesi token video kedaluwarsa (HTTP ${httpCode ?: 403}). Memperbarui URL...")
            } else if (session.canFallbackToWeb) {
                Log.i(TAG, "Re-resolve exhausted, falling back to Web Sandbox")
                PlaybackAction.FallbackToWeb("Server CDN menolak akses langsung (HTTP ${httpCode ?: 403}). Mengalihkan ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Akses stream ditolak oleh penyedia video (HTTP ${httpCode ?: 403})")
            }
        }

        if (httpCode == 429 || (httpCode != null && httpCode in 500..599)) {
            return if (session.canRetryExo) {
                PlaybackAction.RetryExo(delayMs = if (httpCode == 429) 2500L else 1200L)
            } else if (session.nextCandidate != null) {
                PlaybackAction.NextCandidate(session.nextCandidate!!, "Server sibuk (HTTP $httpCode), mencoba mirror lain...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Server CDN sibuk (HTTP $httpCode), mengalihkan ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Server video sedang sibuk (HTTP $httpCode). Mohon coba lagi.")
            }
        }

        // 2. SSL / Certificate Handshake Error
        if (causeChain.any { it is SSLHandshakeException }) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Sertifikat server bermasalah, mencoba sumber lain...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Kendala koneksi SSL pada stream langsung, beralih ke pemutar web...")
            } else {
                PlaybackAction.FatalError("Koneksi SSL ke server video gagal")
            }
        }

        // 3. Manifest & Container Corrupted / Unsupported
        if (error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ||
            error.errorCode == PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED ||
            combinedMessages.contains("Cannot find sync byte", ignoreCase = true) ||
            combinedMessages.contains("Input does not start with the #EXTM3U", ignoreCase = true) ||
            combinedMessages.contains("None of the available extractors", ignoreCase = true) ||
            combinedMessages.contains("UnrecognizedInputFormatException", ignoreCase = true)
        ) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                Log.i(TAG, "Malformed/unsupported media on active stream, trying next candidate: ${PlayerManager.redactUrl(nextCand.url)}")
                PlaybackAction.NextCandidate(nextCand, "Format tidak sesuai, mencoba sumber alternatif...")
            } else if (session.canFallbackToWeb) {
                Log.i(TAG, "Malformed manifest or non-standard container: falling back to Web Sandbox")
                PlaybackAction.FallbackToWeb("Format stream membutuhkan pemutar web khusus")
            } else {
                PlaybackAction.FatalError("Format video tidak didukung oleh pemutar sistem")
            }
        }

        // 4. Decoder / AudioTrack Failure
        if (error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_DECODING_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_INIT_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED
        ) {
            val nextCand = session.nextCandidate
            return if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Decoder perangkat tidak kompatibel, mencoba format lain...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Codec perangkat tidak kompatibel, beralih ke web player...")
            } else {
                PlaybackAction.FatalError("Codec video/audio perangkat tidak kompatibel")
            }
        }

        // 5. Behind Live Window / Seek range error
        if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE
        ) {
            return if (session.canRetryExo) {
                PlaybackAction.RetryExo(delayMs = 500L)
            } else {
                PlaybackAction.FallbackToWeb("Posisi buffer stream bergeser, mengalihkan ke pemutar web...")
            }
        }

        // 6. Network Timeout / Connection Failed
        if (error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED ||
            error.errorCode == PlaybackException.ERROR_CODE_IO_UNSPECIFIED ||
            causeChain.any { it is SocketTimeoutException || it is UnknownHostException }
        ) {
            val nextCand = session.nextCandidate
            return if (session.canRetryExo) {
                PlaybackAction.RetryExo(delayMs = 1500L)
            } else if (nextCand != null) {
                PlaybackAction.NextCandidate(nextCand, "Koneksi lambat, mencoba sumber cadangan...")
            } else if (session.canFallbackToWeb) {
                PlaybackAction.FallbackToWeb("Koneksi ExoPlayer lambat, mencoba pemutar web alternatif...")
            } else {
                PlaybackAction.FatalError("Koneksi jaringan internet terputus atau timeout")
            }
        }

        // 7. Generic Fallback
        val nextCand = session.nextCandidate
        return if (nextCand != null) {
            PlaybackAction.NextCandidate(nextCand, "Mencoba sumber video alternatif...")
        } else if (session.canFallbackToWeb) {
            PlaybackAction.FallbackToWeb("Terjadi kendala pemutaran. Beralih ke pemutar web alternatif...")
        } else {
            PlaybackAction.FatalError("Gagal memutar video: ${error.errorCodeName}")
        }
    }
}
