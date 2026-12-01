package com.example.ui

import com.example.data.stream.ResolvedStream
import com.example.data.stream.model.StreamCandidate

/**
 * Representasi engine playback aktif.
 * Direct stream menggunakan [VLC] (VideoLAN LibVLC), sedangkan iframe/embed hoster menggunakan [WEBVIEW].
 */
enum class PlaybackEngine {
    VLC,
    WEBVIEW
}

/**
 * Aksi rekomendasi dari PlaybackErrorClassifier.
 */
sealed class PlaybackAction {
    /**
     * Beralih ke candidate alternatif berikutnya dalam daftar hasil ranking resolver.
     */
    data class NextCandidate(val candidate: StreamCandidate, val reason: String) : PlaybackAction()

    /**
     * Meminta Controller/Resolver untuk melakukan resolve ulang (fresh token / signed URL).
     */
    data class ReResolve(val reason: String) : PlaybackAction()

    /**
     * Mengulang pemutaran LibVLC dengan backoff singkat (opsional memaksa software decoder).
     */
    data class RetryNative(
        val delayMs: Long = 1000L,
        val forceSoftwareDecoder: Boolean = false
    ) : PlaybackAction()

    /**
     * Alihkan pemutaran ke Web Sandbox Player (khusus iframe/embed atau fallback darurat).
     */
    data class FallbackToWeb(val reason: String) : PlaybackAction()

    /**
     * Error fatal yang tidak bisa dipulihkan otomatis (tampilkan UI error + opsi aksi ke pengguna).
     */
    data class FatalError(val userFriendlyMessage: String) : PlaybackAction()
}

/**
 * State machine untuk melacak sesi pemutaran, mencegah infinite loop switching antara LibVLC dan WebView,
 * serta mengelola candidate fallback traversal.
 */
data class PlaybackSession(
    val streamUrl: String,
    val serverName: String,
    val activeEngine: PlaybackEngine = PlaybackEngine.VLC,
    val resolvedStream: ResolvedStream? = null,
    val candidates: List<StreamCandidate> = emptyList(),
    val currentCandidateIndex: Int = 0,
    val nativeAttempts: Int = 0,
    val webAttempts: Int = 0,
    val reResolveCount: Int = 0,
    val maxReResolves: Int = 1,
    val maxNativeRetries: Int = 2,
    val softwareFallbackAttempted: Boolean = false
) {
    val canReResolve: Boolean
        get() = reResolveCount < maxReResolves

    val canRetryNative: Boolean
        get() = nativeAttempts < maxNativeRetries

    val canFallbackToWeb: Boolean
        get() = activeEngine == PlaybackEngine.VLC && webAttempts == 0

    val hasNextCandidate: Boolean
        get() = currentCandidateIndex + 1 < candidates.size

    val nextCandidate: StreamCandidate?
        get() = if (hasNextCandidate) candidates[currentCandidateIndex + 1] else null

    fun recordNativeAttempt(softwareDecoderUsed: Boolean = softwareFallbackAttempted): PlaybackSession =
        copy(
            nativeAttempts = nativeAttempts + 1,
            softwareFallbackAttempted = softwareFallbackAttempted || softwareDecoderUsed
        )

    fun recordWebAttempt(): PlaybackSession =
        copy(webAttempts = webAttempts + 1, activeEngine = PlaybackEngine.WEBVIEW)

    fun advanceToNextCandidate(): PlaybackSession {
        if (!hasNextCandidate) return this
        val nextIdx = currentCandidateIndex + 1
        val cand = candidates[nextIdx]
        return copy(
            currentCandidateIndex = nextIdx,
            resolvedStream = cand.toResolvedStream(),
            streamUrl = cand.url,
            nativeAttempts = 0,
            softwareFallbackAttempted = false
        )
    }

    fun recordReResolve(newStream: ResolvedStream): PlaybackSession = copy(
        resolvedStream = newStream,
        streamUrl = newStream.url,
        reResolveCount = reResolveCount + 1,
        nativeAttempts = 0,
        softwareFallbackAttempted = false
    )

    fun switchToWeb(): PlaybackSession = copy(
        activeEngine = PlaybackEngine.WEBVIEW,
        webAttempts = webAttempts + 1
    )
}
