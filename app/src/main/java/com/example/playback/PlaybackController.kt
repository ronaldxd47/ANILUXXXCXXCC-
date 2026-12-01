package com.example.playback

import android.content.Context
import android.util.Log
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.StreamResolver
import com.example.data.stream.model.PlaybackDiagnostics
import com.example.playback.router.PlaybackRouter
import com.example.ui.PlaybackAction
import com.example.ui.PlaybackEngine
import com.example.ui.PlaybackErrorClassifier
import com.example.ui.PlaybackSession
import com.example.ui.PlayerFailure
import com.example.ui.PlayerManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * State tunggal yang terkoordinasi untuk mengendalikan siklus resolusi,
 * tahap pipeline, routing (LibVLC vs WebView), diagnostik tersanitasi, serta error recovery.
 */
data class PlaybackUiState(
    val activeEmbedUrl: String = "",
    val currentServerName: String = "Server",
    val isResolving: Boolean = false,
    val pipelineStageLabel: String = "Menyiapkan sumber stream...",
    val activeEngine: PlaybackEngine = PlaybackEngine.VLC,
    val resolvedStream: ResolvedStream? = null,
    val session: PlaybackSession = PlaybackSession(streamUrl = "", serverName = ""),
    val diagnosticsSummary: String = "",
    val hasPlaybackError: Boolean = false,
    val playbackErrorMessage: String = "",
    val fallbackPreferIframe: Boolean = false
)

class PlaybackController(
    private val context: Context,
    private val playerManager: PlayerManager,
    private val scope: CoroutineScope,
    private val candidatesResolver: suspend (Context, String, String) -> List<com.example.data.stream.model.StreamCandidate> =
        { ctx, url, srv -> StreamResolver.resolveCandidates(ctx, url, srv) }
) {
    companion object {
        private const val TAG = "PlaybackController"
    }

    private val generationCounter = AtomicLong(0L)
    private var activeTask: Job? = null

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    fun startStream(
        embedUrl: String,
        serverName: String,
        resumePositionMs: Long = 0L
    ) {
        val gen = generationCounter.incrementAndGet()
        activeTask?.cancel()

        if (embedUrl.isBlank()) {
            playerManager.pause()
            _state.value = PlaybackUiState(
                activeEmbedUrl = "",
                currentServerName = serverName,
                isResolving = false,
                pipelineStageLabel = "Server tidak tersedia",
                activeEngine = PlaybackEngine.VLC,
                hasPlaybackError = true,
                playbackErrorMessage = "Link server stream belum tersedia. Silakan pilih server lain."
            )
            return
        }

        val startNanoMs = monotonicNowMs()

        _state.value = PlaybackUiState(
            activeEmbedUrl = embedUrl,
            currentServerName = serverName,
            isResolving = true,
            pipelineStageLabel = "Mencari sumber video...",
            activeEngine = PlaybackEngine.VLC,
            session = PlaybackSession(
                streamUrl = embedUrl,
                serverName = serverName,
                activeEngine = PlaybackEngine.VLC
            )
        )

        activeTask = scope.launch {
            try {
                _state.value = _state.value.copy(pipelineStageLabel = "Memeriksa format stream...")
                val candidates = candidatesResolver(context, embedUrl, serverName)
                if (generationCounter.get() != gen) return@launch

                val resolveDurationMs = (monotonicNowMs() - startNanoMs).coerceAtLeast(0L)
                val topCandidate = candidates.firstOrNull()
                val resolved = topCandidate?.toResolvedStream()
                    ?: ResolvedStream(
                        url = embedUrl,
                        mediaType = StreamMediaType.IFRAME,
                        serverName = serverName,
                        originalIframeUrl = embedUrl,
                        isDirectVideo = false
                    )

                val targetEngine = topCandidate?.let { PlaybackRouter.route(it) }
                    ?: PlaybackRouter.route(resolved)

                val diag = PlaybackDiagnostics(
                    providerName = serverName,
                    resolveDurationMs = resolveDurationMs,
                    candidateCount = candidates.size,
                    selectedCandidateId = topCandidate?.id.orEmpty(),
                    protocol = resolved.protocol,
                    container = resolved.container,
                    mimeType = resolved.contentType,
                    activeEngine = targetEngine.name,
                    httpStatus = resolved.lastStatusCode
                ).toSummaryString()

                val initialSession = PlaybackSession(
                    streamUrl = embedUrl,
                    serverName = serverName,
                    activeEngine = targetEngine,
                    resolvedStream = resolved,
                    candidates = candidates,
                    currentCandidateIndex = 0
                )

                if (targetEngine == PlaybackEngine.VLC) {
                    _state.value = _state.value.copy(
                        isResolving = false,
                        pipelineStageLabel = "Menyiapkan pemutar LibVLC...",
                        activeEngine = PlaybackEngine.VLC,
                        resolvedStream = resolved,
                        session = initialSession,
                        diagnosticsSummary = diag,
                        hasPlaybackError = false,
                        playbackErrorMessage = "",
                        fallbackPreferIframe = false
                    )
                    val prepareRes = playerManager.prepareStream(
                        stream = resolved,
                        playWhenReady = true,
                        startPositionMs = resumePositionMs
                    )
                    if (prepareRes.isFailure) {
                        handlePrepareFailure(prepareRes.exceptionOrNull(), resumePositionMs)
                    }
                } else {
                    playerManager.pause()
                    _state.value = _state.value.copy(
                        isResolving = false,
                        pipelineStageLabel = "Memutar di WebView Sandbox...",
                        activeEngine = PlaybackEngine.WEBVIEW,
                        resolvedStream = resolved,
                        session = initialSession.switchToWeb(),
                        diagnosticsSummary = diag,
                        hasPlaybackError = false,
                        playbackErrorMessage = "",
                        fallbackPreferIframe = false
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generationCounter.get() != gen) return@launch
                Log.e(TAG, "Stream resolution failed: ${e.message}")
                playerManager.pause()
                _state.value = _state.value.copy(
                    isResolving = false,
                    pipelineStageLabel = "Beralih ke pemutar web...",
                    activeEngine = PlaybackEngine.WEBVIEW,
                    session = _state.value.session.switchToWeb(),
                    hasPlaybackError = false,
                    fallbackPreferIframe = true
                )
            }
        }
    }

    private fun handlePrepareFailure(cause: Throwable?, resumePositionMs: Long) {
        var session = _state.value.session
        var lastCause = cause

        while (session.hasNextCandidate) {
            val nextCand = session.nextCandidate ?: break
            session = session.advanceToNextCandidate()
            val nextStream = nextCand.toResolvedStream()
            val targetEngine = PlaybackRouter.route(nextCand)

            if (targetEngine == PlaybackEngine.VLC) {
                _state.value = _state.value.copy(
                    activeEngine = PlaybackEngine.VLC,
                    resolvedStream = nextStream,
                    session = session,
                    hasPlaybackError = false
                )
                val nextPrep = playerManager.prepareCandidate(
                    nextCand,
                    playWhenReady = true,
                    startPositionMs = resumePositionMs
                )
                if (nextPrep.isSuccess) return
                lastCause = nextPrep.exceptionOrNull() ?: lastCause
            } else {
                playerManager.pause()
                _state.value = _state.value.copy(
                    activeEngine = PlaybackEngine.WEBVIEW,
                    resolvedStream = nextStream,
                    session = session.switchToWeb(),
                    hasPlaybackError = false
                )
                return
            }
        }

        val currentState = _state.value
        if (currentState.session.canFallbackToWeb) {
            playerManager.pause()
            _state.value = currentState.copy(
                activeEngine = PlaybackEngine.WEBVIEW,
                session = currentState.session.switchToWeb(),
                hasPlaybackError = false,
                fallbackPreferIframe = true
            )
        } else {
            _state.value = currentState.copy(
                hasPlaybackError = true,
                playbackErrorMessage = lastCause?.message ?: "Gagal menyiapkan sumber media di LibVLC"
            )
        }
    }

    fun handlePlayerFailure(failure: PlayerFailure, currentPositionMs: Long) {
        val currentState = _state.value
        val gen = generationCounter.get()
        val action = PlaybackErrorClassifier.classify(failure, currentState.session)

        when (action) {
            is PlaybackAction.NextCandidate -> {
                val safeCandUrl = PlayerManager.redactUrl(action.candidate.url)
                Log.i(TAG, "Recovery NextCandidate: ${action.reason} -> $safeCandUrl")
                val nextSession = currentState.session.advanceToNextCandidate()
                val nextStream = action.candidate.toResolvedStream()
                val targetEngine = PlaybackRouter.route(action.candidate)

                if (targetEngine == PlaybackEngine.VLC) {
                    _state.value = currentState.copy(
                        activeEngine = PlaybackEngine.VLC,
                        resolvedStream = nextStream,
                        session = nextSession,
                        hasPlaybackError = false,
                        playbackErrorMessage = ""
                    )
                    val prep = playerManager.prepareCandidate(
                        action.candidate,
                        playWhenReady = true,
                        startPositionMs = currentPositionMs
                    )
                    if (prep.isFailure) {
                        handlePrepareFailure(prep.exceptionOrNull(), currentPositionMs)
                    }
                } else {
                    playerManager.pause()
                    _state.value = currentState.copy(
                        activeEngine = PlaybackEngine.WEBVIEW,
                        resolvedStream = nextStream,
                        session = nextSession.switchToWeb(),
                        hasPlaybackError = false,
                        playbackErrorMessage = "",
                        fallbackPreferIframe = false
                    )
                }
            }

            is PlaybackAction.ReResolve -> {
                Log.i(TAG, "Recovery ReResolve: ${action.reason}")
                activeTask?.cancel()
                activeTask = scope.launch {
                    _state.value = _state.value.copy(
                        isResolving = true,
                        pipelineStageLabel = "Memperbarui URL stream...",
                        hasPlaybackError = false
                    )
                    try {
                        val candidates = candidatesResolver(
                            context,
                            currentState.activeEmbedUrl,
                            currentState.currentServerName
                        )
                        if (generationCounter.get() != gen) return@launch

                        val fresh = candidates.firstOrNull()?.toResolvedStream()
                            ?: ResolvedStream(
                                url = currentState.activeEmbedUrl,
                                mediaType = StreamMediaType.IFRAME,
                                serverName = currentState.currentServerName,
                                originalIframeUrl = currentState.activeEmbedUrl,
                                isDirectVideo = false
                            )

                        val updatedSession = currentState.session.recordReResolve(fresh).copy(
                            candidates = candidates.ifEmpty { currentState.session.candidates },
                            currentCandidateIndex = 0
                        )
                        val targetEngine = PlaybackRouter.route(fresh)
                        if (targetEngine == PlaybackEngine.VLC) {
                            _state.value = _state.value.copy(
                                isResolving = false,
                                activeEngine = PlaybackEngine.VLC,
                                resolvedStream = fresh,
                                session = updatedSession,
                                hasPlaybackError = false
                            )
                            val prep = playerManager.prepareStream(
                                stream = fresh,
                                playWhenReady = true,
                                startPositionMs = currentPositionMs
                            )
                            if (prep.isFailure) {
                                handlePrepareFailure(prep.exceptionOrNull(), currentPositionMs)
                            }
                        } else {
                            playerManager.pause()
                            _state.value = _state.value.copy(
                                isResolving = false,
                                activeEngine = PlaybackEngine.WEBVIEW,
                                resolvedStream = fresh,
                                session = updatedSession.switchToWeb(),
                                fallbackPreferIframe = false
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (generationCounter.get() != gen) return@launch
                        Log.e(TAG, "Re-resolve failed: ${e.message}")
                        playerManager.pause()
                        _state.value = _state.value.copy(
                            isResolving = false,
                            activeEngine = PlaybackEngine.WEBVIEW,
                            session = currentState.session.switchToWeb(),
                            fallbackPreferIframe = true
                        )
                    }
                }
            }

            is PlaybackAction.RetryNative -> {
                Log.i(
                    TAG,
                    "Recovery RetryNative after ${action.delayMs}ms (forceSoftware=${action.forceSoftwareDecoder})"
                )
                val updatedSession = currentState.session.recordNativeAttempt(action.forceSoftwareDecoder)
                _state.value = currentState.copy(session = updatedSession, hasPlaybackError = false)
                activeTask?.cancel()
                activeTask = scope.launch {
                    delay(action.delayMs)
                    if (generationCounter.get() != gen) return@launch
                    currentState.resolvedStream?.let { stream ->
                        val prep = playerManager.prepareStream(
                            stream = stream,
                            playWhenReady = true,
                            startPositionMs = currentPositionMs,
                            forceSoftwareDecoder = action.forceSoftwareDecoder
                        )
                        if (prep.isFailure) {
                            handlePrepareFailure(prep.exceptionOrNull(), currentPositionMs)
                        }
                    }
                }
            }

            is PlaybackAction.FallbackToWeb -> {
                Log.i(TAG, "Recovery FallbackToWeb: ${action.reason}")
                val currentStream = currentState.resolvedStream
                val iframeUrl = currentStream?.originalIframeUrl.orEmpty()
                val preferIframe = iframeUrl.isNotBlank() &&
                    iframeUrl != currentStream?.url &&
                    !iframeUrl.contains(".m3u8", ignoreCase = true) &&
                    !iframeUrl.contains(".mp4", ignoreCase = true)
                playerManager.pause()
                _state.value = currentState.copy(
                    activeEngine = PlaybackEngine.WEBVIEW,
                    session = currentState.session.switchToWeb(),
                    hasPlaybackError = false,
                    playbackErrorMessage = "",
                    fallbackPreferIframe = preferIframe
                )
            }

            is PlaybackAction.FatalError -> {
                Log.e(TAG, "Fatal playback error: ${action.userFriendlyMessage}")
                _state.value = currentState.copy(
                    hasPlaybackError = true,
                    playbackErrorMessage = action.userFriendlyMessage
                )
            }
        }
    }

    fun retryManual(resumePositionMs: Long = 0L, forceSoftwareDecoder: Boolean = false) {
        val current = _state.value
        if (forceSoftwareDecoder && current.resolvedStream != null) {
            _state.value = current.copy(
                hasPlaybackError = false,
                playbackErrorMessage = "",
                activeEngine = PlaybackEngine.VLC
            )
            playerManager.prepareStream(
                stream = current.resolvedStream,
                playWhenReady = true,
                startPositionMs = resumePositionMs,
                forceSoftwareDecoder = true
            )
            return
        }

        val freshSession = PlaybackSession(
            streamUrl = current.activeEmbedUrl,
            serverName = current.currentServerName,
            activeEngine = PlaybackEngine.VLC,
            resolvedStream = current.resolvedStream,
            candidates = current.session.candidates
        )
        _state.value = current.copy(
            hasPlaybackError = false,
            playbackErrorMessage = "",
            activeEngine = PlaybackEngine.VLC,
            session = freshSession
        )
        startStream(current.activeEmbedUrl, current.currentServerName, resumePositionMs)
    }

    fun switchToWebManual() {
        playerManager.pause()
        val current = _state.value
        _state.value = current.copy(
            activeEngine = PlaybackEngine.WEBVIEW,
            session = current.session.switchToWeb(),
            hasPlaybackError = false,
            playbackErrorMessage = "",
            fallbackPreferIframe = true
        )
    }

    fun switchToNativeManual(resumePositionMs: Long = 0L) {
        startStream(_state.value.activeEmbedUrl, _state.value.currentServerName, resumePositionMs)
    }

    fun dispose() {
        generationCounter.incrementAndGet()
        activeTask?.cancel()
        activeTask = null
        _state.value = _state.value.copy(isResolving = false)
    }
}
