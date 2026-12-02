package com.example.ui

import com.example.data.stream.ResolvedStream
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.ValidationStatus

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
    data class NextCandidate(val candidate: StreamCandidate, val reason: String) : PlaybackAction()
    data class ReResolve(val reason: String) : PlaybackAction()
    data class RetryNative(
        val delayMs: Long = 1000L,
        val forceSoftwareDecoder: Boolean = false
    ) : PlaybackAction()
    data class FallbackToWeb(val reason: String) : PlaybackAction()
    data class FatalError(val userFriendlyMessage: String) : PlaybackAction()
}

/**
 * State machine untuk melacak sesi pemutaran, mencegah infinite loop switching antara LibVLC dan WebView,
 * melacak URL kandidat yang sudah pernah dicoba (`triedCandidateUrls`), serta mengelola candidate fallback traversal.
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
    val softwareFallbackAttempted: Boolean = false,
    val triedCandidateUrls: Set<String> = emptySet()
) {
    private fun canonicalUrl(url: String): String = url.substringBefore("#").trim()

    val canReResolve: Boolean
        get() = reResolveCount < maxReResolves

    val canRetryNative: Boolean
        get() = nativeAttempts < maxNativeRetries

    val canFallbackToWeb: Boolean
        get() = activeEngine == PlaybackEngine.VLC && webAttempts == 0

    private fun findNextUntriedIndex(): Int? {
        for (idx in (currentCandidateIndex + 1) until candidates.size) {
            val cand = candidates[idx]
            val key = canonicalUrl(cand.url)
            if (key.isNotEmpty() &&
                key !in triedCandidateUrls &&
                !cand.isDeadLink &&
                cand.validationStatus != ValidationStatus.REJECTED
            ) {
                return idx
            }
        }
        return null
    }

    val hasNextCandidate: Boolean
        get() = findNextUntriedIndex() != null

    val nextCandidate: StreamCandidate?
        get() = findNextUntriedIndex()?.let { candidates[it] }

    fun markUrlTried(url: String): PlaybackSession {
        val key = canonicalUrl(url)
        return if (key.isEmpty()) this else copy(triedCandidateUrls = triedCandidateUrls + key)
    }

    fun recordNativeAttempt(softwareDecoderUsed: Boolean = softwareFallbackAttempted): PlaybackSession {
        val currentKey = canonicalUrl(resolvedStream?.url ?: streamUrl)
        val updatedTried = if (currentKey.isNotEmpty()) triedCandidateUrls + currentKey else triedCandidateUrls
        return copy(
            nativeAttempts = nativeAttempts + 1,
            softwareFallbackAttempted = softwareFallbackAttempted || softwareDecoderUsed,
            triedCandidateUrls = updatedTried
        )
    }

    fun recordWebAttempt(): PlaybackSession =
        copy(webAttempts = webAttempts + 1, activeEngine = PlaybackEngine.WEBVIEW)

    fun advanceToNextCandidate(): PlaybackSession {
        val currentKey = canonicalUrl(resolvedStream?.url ?: streamUrl)
        val withCurrentTried = if (currentKey.isNotEmpty()) triedCandidateUrls + currentKey else triedCandidateUrls
        val nextIdx = findNextUntriedIndex() ?: return copy(triedCandidateUrls = withCurrentTried)
        val cand = candidates[nextIdx]
        val nextKey = canonicalUrl(cand.url)
        return copy(
            currentCandidateIndex = nextIdx,
            resolvedStream = cand.toResolvedStream(),
            streamUrl = cand.url,
            nativeAttempts = 0,
            softwareFallbackAttempted = false,
            triedCandidateUrls = if (nextKey.isNotEmpty()) withCurrentTried + nextKey else withCurrentTried
        )
    }

    fun recordReResolve(newStream: ResolvedStream): PlaybackSession {
        val nextKey = canonicalUrl(newStream.url)
        return copy(
            resolvedStream = newStream,
            streamUrl = newStream.url,
            reResolveCount = reResolveCount + 1,
            nativeAttempts = 0,
            softwareFallbackAttempted = false,
            triedCandidateUrls = if (nextKey.isNotEmpty()) triedCandidateUrls + nextKey else triedCandidateUrls
        )
    }

    fun switchToWeb(): PlaybackSession = copy(
        activeEngine = PlaybackEngine.WEBVIEW,
        webAttempts = webAttempts + 1
    )
}
