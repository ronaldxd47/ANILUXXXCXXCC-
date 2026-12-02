package com.example.playback

import android.content.Context
import android.util.Log
import com.example.data.StreamEmbed
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.StreamResolver
import com.example.data.stream.model.PlaybackDiagnostics
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.ranking.CandidateRanker
import com.example.playback.router.PlaybackRouter
import com.example.ui.PlaybackAction
import com.example.ui.PlaybackEngine
import com.example.ui.PlaybackErrorClassifier
import com.example.ui.PlaybackSession
import com.example.ui.PlayerFailure
import com.example.ui.PlayerManager
import com.example.ui.PreparedPlaybackResult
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
 * State machine eksplisit untuk siklus resolusi, penyiapan pemutar, pemulihan, dan error fatal.
 */
enum class ControllerState {
    IDLE,
    RESOLVING,
    VALIDATING,
    PREPARING_PLAYER,
    READY,
    BUFFERING,
    RECOVERING,
    FALLBACK_WEB,
    FATAL
}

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
    val fallbackPreferIframe: Boolean = false,
    val controllerState: ControllerState = ControllerState.IDLE,
    val candidateCount: Int = 0,
    val triedCandidateCount: Int = 0,
    val fallbackAttempted: Boolean = false,
    val reResolveCount: Int = 0,
    val serverLatencyMs: Map<String, Long> = emptyMap()
)

class PlaybackController(
    private val context: Context,
    private val playerManager: PlayerManager,
    private val scope: CoroutineScope,
    private val candidatesResolver: suspend (Context, String, String) -> List<StreamCandidate> =
        { ctx, url, srv -> StreamResolver.resolveCandidates(ctx, url, srv, activeSourcePageHint) },
    private val multiServerResolver: suspend (Context, List<StreamEmbed>, String?, String, Boolean) -> StreamResolver.MultiServerResolutionResult =
        { ctx, embeds, sourceUrl, quality, saver ->
            StreamResolver.resolveBestAcrossServers(ctx, embeds, sourceUrl, quality, saver)
        }
) {
    companion object {
        private const val TAG = "PlaybackController"
        private const val MAX_SERVER_FAILOVERS = 3

        @Volatile
        private var activeSourcePageHint: String? = null
    }

    private val generationCounter = AtomicLong(0L)
    private var activeTask: Job? = null
    private var lastSourcePageUrl: String? = null
    private var lastPreferredQuality: String = "Auto"
    private var lastDataSaver: Boolean = false
    private val alternativeEmbedsQueue = ArrayDeque<StreamEmbed>()
    private val triedEmbedUrls = mutableSetOf<String>()
    private val preProbedCandidatesByUrl = mutableMapOf<String, List<StreamCandidate>>()
    private var serverHopCount: Int = 0

    private val _state = MutableStateFlow(PlaybackUiState())
    val state: StateFlow<PlaybackUiState> = _state.asStateFlow()

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    /**
     * Memilih server tercepat & terbaik secara otomatis di antara seluruh mirror yang tersedia
     * (atau memulai server pilihan pengguna dengan antrean cadangan otomatis bila server tersebut bermasalah).
     */
    fun startAutoBestStream(
        embeds: List<StreamEmbed>,
        preferredServer: String = "Auto",
        resumePositionMs: Long = 0L,
        sourcePageUrl: String? = null,
        preferredQuality: String = "Auto",
        dataSaver: Boolean = false
    ) {
        val validEmbeds = embeds.filter { it.iframeUrl.isNotBlank() }
        if (validEmbeds.isEmpty()) {
            alternativeEmbedsQueue.clear()
            triedEmbedUrls.clear()
            preProbedCandidatesByUrl.clear()
            serverHopCount = 0
            startStream("", "Server 1", resumePositionMs, sourcePageUrl, preferredQuality, dataSaver)
            return
        }

        val isAutoMode = preferredServer.isBlank() ||
            preferredServer.startsWith("Auto", ignoreCase = true)

        if (!isAutoMode) {
            val matched = validEmbeds.firstOrNull {
                it.serverName.equals(preferredServer.trim(), ignoreCase = true)
            } ?: validEmbeds.firstOrNull {
                it.serverName.contains(preferredServer.substringBefore(" ").trim(), ignoreCase = true)
            }
            if (matched != null) {
                startServerWithFailover(
                    selectedEmbed = matched,
                    allEmbeds = validEmbeds,
                    resumePositionMs = resumePositionMs,
                    sourcePageUrl = sourcePageUrl,
                    preferredQuality = preferredQuality,
                    dataSaver = dataSaver
                )
                return
            }
        }

        val gen = generationCounter.incrementAndGet()
        activeTask?.cancel()
        lastSourcePageUrl = sourcePageUrl
        lastPreferredQuality = preferredQuality
        lastDataSaver = dataSaver
        activeSourcePageHint = sourcePageUrl
        alternativeEmbedsQueue.clear()
        triedEmbedUrls.clear()
        preProbedCandidatesByUrl.clear()
        serverHopCount = 0

        val startNanoMs = monotonicNowMs()
        val firstPlaceholder = validEmbeds.first()

        _state.value = PlaybackUiState(
            activeEmbedUrl = firstPlaceholder.iframeUrl,
            currentServerName = firstPlaceholder.serverName,
            isResolving = true,
            pipelineStageLabel = "Mencari server tercepat & terbaik...",
            activeEngine = PlaybackEngine.VLC,
            session = PlaybackSession(
                streamUrl = firstPlaceholder.iframeUrl,
                serverName = firstPlaceholder.serverName,
                activeEngine = PlaybackEngine.VLC
            ),
            controllerState = ControllerState.RESOLVING
        )

        activeTask = scope.launch {
            try {
                activeSourcePageHint = sourcePageUrl
                val multiResult = multiServerResolver(
                    context,
                    validEmbeds,
                    sourcePageUrl,
                    preferredQuality,
                    dataSaver
                )
                if (generationCounter.get() != gen) return@launch

                val winner = multiResult.selectedEmbed
                val latencyMap = multiResult.serverSummaries.associate { it.serverName to it.latencyMs }
                multiResult.serverSummaries.forEach { summary ->
                    preProbedCandidatesByUrl[summary.embedUrl.trim()] = summary.allCandidates
                }
                triedEmbedUrls.add(winner.iframeUrl.trim())
                alternativeEmbedsQueue.addAll(
                    multiResult.orderedAlternativeEmbeds.filter { it.iframeUrl.trim() != winner.iframeUrl.trim() }
                )

                val candidates = CandidateRanker.rankCandidates(
                    multiResult.rankedCandidates,
                    dataSaver = dataSaver,
                    preferredQuality = preferredQuality
                )
                applyResolvedCandidates(
                    embedUrl = winner.iframeUrl,
                    serverName = winner.serverName,
                    rawCandidates = candidates,
                    resumePositionMs = resumePositionMs,
                    startNanoMs = startNanoMs,
                    gen = gen,
                    latencyMap = latencyMap
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generationCounter.get() != gen) return@launch
                Log.w(TAG, "Auto-best multi-server resolution failed, falling back to first embed: ${e.message}")
                startServerWithFailover(
                    selectedEmbed = firstPlaceholder,
                    allEmbeds = validEmbeds,
                    resumePositionMs = resumePositionMs,
                    sourcePageUrl = sourcePageUrl,
                    preferredQuality = preferredQuality,
                    dataSaver = dataSaver
                )
            }
        }
    }

    /**
     * Memulai server yang dipilih pengguna secara manual sembari menyimpan daftar server alternatif
     * sebagai cadangan failover otomatis bila server yang dipilih gagal diputar LibVLC.
     */
    fun startServerWithFailover(
        selectedEmbed: StreamEmbed,
        allEmbeds: List<StreamEmbed>,
        resumePositionMs: Long = 0L,
        sourcePageUrl: String? = null,
        preferredQuality: String = "Auto",
        dataSaver: Boolean = false
    ) {
        val queue = allEmbeds.filter {
            it.iframeUrl.isNotBlank() && it.iframeUrl.trim() != selectedEmbed.iframeUrl.trim()
        }
        startStreamInternal(
            embedUrl = selectedEmbed.iframeUrl,
            serverName = selectedEmbed.serverName,
            resumePositionMs = resumePositionMs,
            sourcePageUrl = sourcePageUrl,
            preferredQuality = preferredQuality,
            dataSaver = dataSaver,
            backupEmbeds = queue,
            preserveQueue = false
        )
    }

    fun startStream(
        embedUrl: String,
        serverName: String,
        resumePositionMs: Long = 0L,
        sourcePageUrl: String? = null,
        preferredQuality: String = "Auto",
        dataSaver: Boolean = false
    ) {
        startStreamInternal(
            embedUrl = embedUrl,
            serverName = serverName,
            resumePositionMs = resumePositionMs,
            sourcePageUrl = sourcePageUrl,
            preferredQuality = preferredQuality,
            dataSaver = dataSaver,
            backupEmbeds = emptyList(),
            preserveQueue = false
        )
    }

    private fun startStreamInternal(
        embedUrl: String,
        serverName: String,
        resumePositionMs: Long,
        sourcePageUrl: String?,
        preferredQuality: String,
        dataSaver: Boolean,
        backupEmbeds: List<StreamEmbed>,
        preserveQueue: Boolean
    ) {
        val gen = generationCounter.incrementAndGet()
        activeTask?.cancel()
        lastSourcePageUrl = sourcePageUrl
        lastPreferredQuality = preferredQuality
        lastDataSaver = dataSaver
        activeSourcePageHint = sourcePageUrl

        if (!preserveQueue) {
            alternativeEmbedsQueue.clear()
            alternativeEmbedsQueue.addAll(backupEmbeds)
            triedEmbedUrls.clear()
            serverHopCount = 0
        }
        if (embedUrl.isNotBlank()) {
            triedEmbedUrls.add(embedUrl.trim())
        }

        if (embedUrl.isBlank()) {
            playerManager.pause()
            _state.value = PlaybackUiState(
                activeEmbedUrl = "",
                currentServerName = serverName,
                isResolving = false,
                pipelineStageLabel = "Server tidak tersedia",
                activeEngine = PlaybackEngine.VLC,
                hasPlaybackError = true,
                playbackErrorMessage = "Link server stream belum tersedia. Silakan pilih server lain.",
                controllerState = ControllerState.FATAL,
                serverLatencyMs = _state.value.serverLatencyMs
            )
            return
        }

        val startNanoMs = monotonicNowMs()
        val preservedLatencies = if (preserveQueue) _state.value.serverLatencyMs else emptyMap()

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
            ),
            controllerState = ControllerState.RESOLVING,
            serverLatencyMs = preservedLatencies
        )

        activeTask = scope.launch {
            try {
                _state.value = _state.value.copy(
                    pipelineStageLabel = "Memeriksa format stream...",
                    controllerState = ControllerState.VALIDATING
                )
                activeSourcePageHint = sourcePageUrl
                val cachedPreProbed = preProbedCandidatesByUrl[embedUrl.trim()]
                val rawCandidates = if (!cachedPreProbed.isNullOrEmpty() && preserveQueue) {
                    cachedPreProbed
                } else {
                    candidatesResolver(context, embedUrl, serverName)
                }
                if (generationCounter.get() != gen) return@launch

                val candidates = if (preferredQuality != "Auto" || dataSaver) {
                    CandidateRanker.rankCandidates(rawCandidates, dataSaver = dataSaver, preferredQuality = preferredQuality)
                } else {
                    rawCandidates
                }

                applyResolvedCandidates(
                    embedUrl = embedUrl,
                    serverName = serverName,
                    rawCandidates = candidates,
                    resumePositionMs = resumePositionMs,
                    startNanoMs = startNanoMs,
                    gen = gen,
                    latencyMap = preservedLatencies
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generationCounter.get() != gen) return@launch
                Log.e(TAG, "Stream resolution failed: ${e.message}")
                if (promoteNextAlternativeServer(resumePositionMs)) return@launch
                playerManager.pause()
                val webSession = _state.value.session.switchToWeb()
                _state.value = _state.value.copy(
                    isResolving = false,
                    pipelineStageLabel = "Beralih ke pemutar web...",
                    activeEngine = PlaybackEngine.WEBVIEW,
                    session = webSession,
                    hasPlaybackError = false,
                    fallbackPreferIframe = true,
                    controllerState = ControllerState.FALLBACK_WEB,
                    fallbackAttempted = true
                )
            }
        }
    }

    private fun applyResolvedCandidates(
        embedUrl: String,
        serverName: String,
        rawCandidates: List<StreamCandidate>,
        resumePositionMs: Long,
        startNanoMs: Long,
        gen: Long,
        latencyMap: Map<String, Long>
    ) {
        if (generationCounter.get() != gen) return
        val resolveDurationMs = (monotonicNowMs() - startNanoMs).coerceAtLeast(0L)
        val topCandidate = rawCandidates.firstOrNull()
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
            candidateCount = rawCandidates.size,
            selectedCandidateId = topCandidate?.id.orEmpty(),
            protocol = resolved.protocol,
            container = resolved.container,
            mimeType = resolved.contentType,
            activeEngine = targetEngine.name,
            httpStatus = resolved.lastStatusCode
        ).toSummaryString()

        val initialSession = PlaybackSession(
            streamUrl = resolved.url,
            serverName = serverName,
            activeEngine = targetEngine,
            resolvedStream = resolved,
            candidates = rawCandidates,
            currentCandidateIndex = 0,
            triedCandidateUrls = setOf(resolved.url.substringBefore("#").trim())
        )

        if (targetEngine == PlaybackEngine.VLC) {
            _state.value = _state.value.copy(
                activeEmbedUrl = embedUrl,
                currentServerName = serverName,
                isResolving = false,
                pipelineStageLabel = "Menyiapkan pemutar LibVLC...",
                activeEngine = PlaybackEngine.VLC,
                resolvedStream = resolved,
                session = initialSession,
                diagnosticsSummary = diag,
                hasPlaybackError = false,
                playbackErrorMessage = "",
                fallbackPreferIframe = false,
                controllerState = ControllerState.PREPARING_PLAYER,
                candidateCount = rawCandidates.size,
                triedCandidateCount = initialSession.triedCandidateUrls.size,
                fallbackAttempted = initialSession.webAttempts > 0,
                reResolveCount = initialSession.reResolveCount,
                serverLatencyMs = latencyMap
            )
            val prepareRes = playerManager.prepareStreamTyped(
                stream = resolved,
                playWhenReady = true,
                startPositionMs = resumePositionMs
            )
            if (generationCounter.get() != gen) return
            if (prepareRes !is PreparedPlaybackResult.Success) {
                handlePrepareFailure(prepareFailureMessage(prepareRes), resumePositionMs, gen)
            }
        } else {
            // Jika server saat ini hanya menghasilkan WebView embed sementara masih ada server lain belum dicoba, coba server alternatif dulu
            if (promoteNextAlternativeServer(resumePositionMs)) return
            playerManager.pause()
            _state.value = _state.value.copy(
                activeEmbedUrl = embedUrl,
                currentServerName = serverName,
                isResolving = false,
                pipelineStageLabel = "Memutar di WebView Sandbox...",
                activeEngine = PlaybackEngine.WEBVIEW,
                resolvedStream = resolved,
                session = initialSession.switchToWeb(),
                diagnosticsSummary = diag,
                hasPlaybackError = false,
                playbackErrorMessage = "",
                fallbackPreferIframe = false,
                controllerState = ControllerState.FALLBACK_WEB,
                candidateCount = rawCandidates.size,
                triedCandidateCount = initialSession.triedCandidateUrls.size,
                fallbackAttempted = true,
                reResolveCount = initialSession.reResolveCount,
                serverLatencyMs = latencyMap
            )
        }
    }

    private fun promoteNextAlternativeServer(resumePositionMs: Long): Boolean {
        if (serverHopCount >= MAX_SERVER_FAILOVERS) return false
        while (alternativeEmbedsQueue.isNotEmpty()) {
            val next = alternativeEmbedsQueue.removeFirst()
            val key = next.iframeUrl.trim()
            if (key.isBlank() || !triedEmbedUrls.add(key)) continue
            serverHopCount++
            Log.i(TAG, "Auto-failover ke server cadangan #$serverHopCount: ${next.serverName}")
            startStreamInternal(
                embedUrl = next.iframeUrl,
                serverName = next.serverName,
                resumePositionMs = resumePositionMs,
                sourcePageUrl = lastSourcePageUrl,
                preferredQuality = lastPreferredQuality,
                dataSaver = lastDataSaver,
                backupEmbeds = emptyList(),
                preserveQueue = true
            )
            return true
        }
        return false
    }

    fun onEngineStateChanged(engineState: PlaybackEngineState) {
        val current = _state.value
        if (current.activeEngine != PlaybackEngine.VLC) return
        val nextControllerState = when (engineState) {
            PlaybackEngineState.OPENING -> ControllerState.PREPARING_PLAYER
            PlaybackEngineState.BUFFERING -> ControllerState.BUFFERING
            PlaybackEngineState.PLAYING -> ControllerState.READY
            PlaybackEngineState.ERROR -> if (current.hasPlaybackError) ControllerState.FATAL else current.controllerState
            else -> current.controllerState
        }
        if (nextControllerState != current.controllerState) {
            _state.value = current.copy(controllerState = nextControllerState)
        }
    }

    private fun prepareFailureMessage(res: PreparedPlaybackResult): String = when (res) {
        is PreparedPlaybackResult.Success -> ""
        is PreparedPlaybackResult.PrepareFailure -> res.reason
        is PreparedPlaybackResult.UnsupportedFormat -> res.reason
        is PreparedPlaybackResult.Timeout -> res.reason
        is PreparedPlaybackResult.NetworkError -> res.reason
        is PreparedPlaybackResult.Cancelled -> res.reason
    }

    private fun handlePrepareFailure(reason: String?, resumePositionMs: Long, expectedGen: Long) {
        if (generationCounter.get() != expectedGen) return
        var session = _state.value.session
        var lastReason = reason

        while (session.hasNextCandidate) {
            if (generationCounter.get() != expectedGen) return
            val nextCand = session.nextCandidate ?: break
            session = session.advanceToNextCandidate()
            val nextStream = nextCand.toResolvedStream()
            val targetEngine = PlaybackRouter.route(nextCand)

            if (targetEngine == PlaybackEngine.VLC) {
                _state.value = _state.value.copy(
                    activeEngine = PlaybackEngine.VLC,
                    resolvedStream = nextStream,
                    session = session,
                    hasPlaybackError = false,
                    controllerState = ControllerState.RECOVERING,
                    pipelineStageLabel = "Mencoba kandidat stream alternatif...",
                    triedCandidateCount = session.triedCandidateUrls.size
                )
                val nextPrep = playerManager.prepareCandidateTyped(
                    nextCand,
                    playWhenReady = true,
                    startPositionMs = resumePositionMs
                )
                if (nextPrep is PreparedPlaybackResult.Success) return
                lastReason = prepareFailureMessage(nextPrep).ifBlank { lastReason }
            } else {
                playerManager.pause()
                val webSession = session.switchToWeb()
                _state.value = _state.value.copy(
                    activeEngine = PlaybackEngine.WEBVIEW,
                    resolvedStream = nextStream,
                    session = webSession,
                    hasPlaybackError = false,
                    controllerState = ControllerState.FALLBACK_WEB,
                    pipelineStageLabel = "Memutar di WebView Sandbox...",
                    triedCandidateCount = webSession.triedCandidateUrls.size,
                    fallbackAttempted = true
                )
                return
            }
        }

        if (promoteNextAlternativeServer(resumePositionMs)) return

        val currentState = _state.value
        if (currentState.session.canFallbackToWeb) {
            playerManager.pause()
            val webSession = currentState.session.switchToWeb()
            _state.value = currentState.copy(
                activeEngine = PlaybackEngine.WEBVIEW,
                session = webSession,
                hasPlaybackError = false,
                fallbackPreferIframe = true,
                controllerState = ControllerState.FALLBACK_WEB,
                pipelineStageLabel = "Beralih ke pemutar web...",
                fallbackAttempted = true
            )
        } else {
            _state.value = currentState.copy(
                hasPlaybackError = true,
                playbackErrorMessage = lastReason ?: "Gagal menyiapkan sumber media di LibVLC",
                controllerState = ControllerState.FATAL,
                pipelineStageLabel = "Gagal memutar video"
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
                        playbackErrorMessage = "",
                        controllerState = ControllerState.RECOVERING,
                        pipelineStageLabel = action.reason,
                        triedCandidateCount = nextSession.triedCandidateUrls.size
                    )
                    val prep = playerManager.prepareCandidateTyped(
                        action.candidate,
                        playWhenReady = true,
                        startPositionMs = currentPositionMs
                    )
                    if (prep !is PreparedPlaybackResult.Success) {
                        handlePrepareFailure(prepareFailureMessage(prep), currentPositionMs, gen)
                    }
                } else {
                    playerManager.pause()
                    val webSession = nextSession.switchToWeb()
                    _state.value = currentState.copy(
                        activeEngine = PlaybackEngine.WEBVIEW,
                        resolvedStream = nextStream,
                        session = webSession,
                        hasPlaybackError = false,
                        playbackErrorMessage = "",
                        fallbackPreferIframe = false,
                        controllerState = ControllerState.FALLBACK_WEB,
                        pipelineStageLabel = "Memutar di WebView Sandbox...",
                        triedCandidateCount = webSession.triedCandidateUrls.size,
                        fallbackAttempted = true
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
                        hasPlaybackError = false,
                        controllerState = ControllerState.RECOVERING
                    )
                    try {
                        activeSourcePageHint = lastSourcePageUrl
                        val rawCandidates = candidatesResolver(
                            context,
                            currentState.activeEmbedUrl,
                            currentState.currentServerName
                        )
                        if (generationCounter.get() != gen) return@launch

                        val candidates = CandidateRanker.rankCandidates(
                            rawCandidates,
                            dataSaver = lastDataSaver,
                            preferredQuality = lastPreferredQuality
                        )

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
                                hasPlaybackError = false,
                                controllerState = ControllerState.PREPARING_PLAYER,
                                pipelineStageLabel = "Menyiapkan pemutar LibVLC...",
                                candidateCount = updatedSession.candidates.size,
                                triedCandidateCount = updatedSession.triedCandidateUrls.size,
                                reResolveCount = updatedSession.reResolveCount
                            )
                            val prep = playerManager.prepareStreamTyped(
                                stream = fresh,
                                playWhenReady = true,
                                startPositionMs = currentPositionMs
                            )
                            if (generationCounter.get() != gen) return@launch
                            if (prep !is PreparedPlaybackResult.Success) {
                                handlePrepareFailure(prepareFailureMessage(prep), currentPositionMs, gen)
                            }
                        } else {
                            playerManager.pause()
                            val webSession = updatedSession.switchToWeb()
                            _state.value = _state.value.copy(
                                isResolving = false,
                                activeEngine = PlaybackEngine.WEBVIEW,
                                resolvedStream = fresh,
                                session = webSession,
                                fallbackPreferIframe = false,
                                controllerState = ControllerState.FALLBACK_WEB,
                                pipelineStageLabel = "Memutar di WebView Sandbox...",
                                fallbackAttempted = true,
                                reResolveCount = updatedSession.reResolveCount
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (generationCounter.get() != gen) return@launch
                        Log.e(TAG, "Re-resolve failed: ${e.message}")
                        playerManager.pause()
                        val webSession = currentState.session.switchToWeb()
                        _state.value = _state.value.copy(
                            isResolving = false,
                            activeEngine = PlaybackEngine.WEBVIEW,
                            session = webSession,
                            fallbackPreferIframe = true,
                            controllerState = ControllerState.FALLBACK_WEB,
                            fallbackAttempted = true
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
                _state.value = currentState.copy(
                    session = updatedSession,
                    hasPlaybackError = false,
                    controllerState = ControllerState.RECOVERING,
                    pipelineStageLabel = if (action.forceSoftwareDecoder) {
                        "Mencoba ulang dengan decoder lunak..."
                    } else {
                        "Mencoba ulang pemutaran LibVLC..."
                    },
                    triedCandidateCount = updatedSession.triedCandidateUrls.size
                )
                activeTask?.cancel()
                activeTask = scope.launch {
                    delay(action.delayMs)
                    if (generationCounter.get() != gen) return@launch
                    currentState.resolvedStream?.let { stream ->
                        val prep = playerManager.prepareStreamTyped(
                            stream = stream,
                            playWhenReady = true,
                            startPositionMs = currentPositionMs,
                            forceSoftwareDecoder = action.forceSoftwareDecoder
                        )
                        if (generationCounter.get() != gen) return@launch
                        if (prep !is PreparedPlaybackResult.Success) {
                            handlePrepareFailure(prepareFailureMessage(prep), currentPositionMs, gen)
                        }
                    }
                }
            }

            is PlaybackAction.FallbackToWeb -> {
                if (promoteNextAlternativeServer(currentPositionMs)) return
                Log.i(TAG, "Recovery FallbackToWeb: ${action.reason}")
                val currentStream = currentState.resolvedStream
                val iframeUrl = currentStream?.originalIframeUrl.orEmpty()
                val preferIframe = iframeUrl.isNotBlank() &&
                    iframeUrl != currentStream?.url &&
                    !iframeUrl.contains(".m3u8", ignoreCase = true) &&
                    !iframeUrl.contains(".mp4", ignoreCase = true)
                playerManager.pause()
                val webSession = currentState.session.switchToWeb()
                _state.value = currentState.copy(
                    activeEngine = PlaybackEngine.WEBVIEW,
                    session = webSession,
                    hasPlaybackError = false,
                    playbackErrorMessage = "",
                    fallbackPreferIframe = preferIframe,
                    controllerState = ControllerState.FALLBACK_WEB,
                    pipelineStageLabel = action.reason,
                    fallbackAttempted = true
                )
            }

            is PlaybackAction.FatalError -> {
                if (promoteNextAlternativeServer(currentPositionMs)) return
                Log.e(TAG, "Fatal playback error: ${action.userFriendlyMessage}")
                _state.value = currentState.copy(
                    hasPlaybackError = true,
                    playbackErrorMessage = action.userFriendlyMessage,
                    controllerState = ControllerState.FATAL,
                    pipelineStageLabel = "Gagal memutar video"
                )
            }
        }
    }

    fun retryManual(resumePositionMs: Long = 0L, forceSoftwareDecoder: Boolean = false) {
        val current = _state.value
        if (forceSoftwareDecoder && current.resolvedStream != null) {
            val gen = generationCounter.get()
            _state.value = current.copy(
                hasPlaybackError = false,
                playbackErrorMessage = "",
                activeEngine = PlaybackEngine.VLC,
                controllerState = ControllerState.RECOVERING,
                pipelineStageLabel = "Memulai ulang dengan decoder lunak..."
            )
            val prep = playerManager.prepareStreamTyped(
                stream = current.resolvedStream,
                playWhenReady = true,
                startPositionMs = resumePositionMs,
                forceSoftwareDecoder = true
            )
            if (prep !is PreparedPlaybackResult.Success) {
                handlePrepareFailure(prepareFailureMessage(prep), resumePositionMs, gen)
            }
            return
        }

        startStream(
            embedUrl = current.activeEmbedUrl,
            serverName = current.currentServerName,
            resumePositionMs = resumePositionMs,
            sourcePageUrl = lastSourcePageUrl,
            preferredQuality = lastPreferredQuality,
            dataSaver = lastDataSaver
        )
    }

    fun switchToWebManual() {
        playerManager.pause()
        val current = _state.value
        val webSession = current.session.switchToWeb()
        _state.value = current.copy(
            activeEngine = PlaybackEngine.WEBVIEW,
            session = webSession,
            hasPlaybackError = false,
            playbackErrorMessage = "",
            fallbackPreferIframe = true,
            controllerState = ControllerState.FALLBACK_WEB,
            pipelineStageLabel = "Pemutar Web Sandbox aktif",
            fallbackAttempted = true
        )
    }

    fun switchToNativeManual(resumePositionMs: Long = 0L) {
        startStream(
            embedUrl = _state.value.activeEmbedUrl,
            serverName = _state.value.currentServerName,
            resumePositionMs = resumePositionMs,
            sourcePageUrl = lastSourcePageUrl,
            preferredQuality = lastPreferredQuality,
            dataSaver = lastDataSaver
        )
    }

    fun dispose() {
        generationCounter.incrementAndGet()
        activeTask?.cancel()
        activeTask = null
        alternativeEmbedsQueue.clear()
        triedEmbedUrls.clear()
        preProbedCandidatesByUrl.clear()
        serverHopCount = 0
        _state.value = _state.value.copy(isResolving = false, controllerState = ControllerState.IDLE)
    }
}
