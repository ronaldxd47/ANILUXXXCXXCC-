package com.example.data.stream

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.example.data.BaseAnimestreamScraper
import com.example.data.StreamEmbed
import com.example.data.network.NetworkClientProvider
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.extractor.ExtractorUtils
import com.example.data.stream.extractor.HosterExtractorRegistry
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.RequestStage
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.ValidationStatus
import com.example.data.stream.ranking.CandidateRanker
import com.example.playback.proxy.LocalStreamProxy
import com.example.playback.router.PlaybackRouter
import com.example.ui.PlaybackEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
import java.net.URI
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Service Layer terpusat untuk Stream Resolution (Stream Intelligence Platform).
 * Menemukan dan mengevaluasi seluruh StreamCandidate dengan bounded HTML fetch,
 * traversal iframe berbatas depth & cycle detection, validasi berbasis bukti, dan deduplikasi kanonik.
 */
object StreamResolver {
    private const val TAG = "StreamResolver"
    private const val MAX_HTML_BYTES = 2 * 1024 * 1024 // 2 MB cap untuk HTML/JSON halaman embed
    private const val MAX_IFRAME_DEPTH = 2
    private const val MAX_REDIRECT_HOPS = 5
    private const val MAX_MULTI_SERVER_PROBES = 8
    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private val httpClient: OkHttpClient
        get() = NetworkClientProvider.streamClient

    data class ServerProbeSummary(
        val serverName: String,
        val embedUrl: String,
        val bestCandidate: StreamCandidate?,
        val latencyMs: Long,
        val allCandidates: List<StreamCandidate>
    )

    data class MultiServerResolutionResult(
        val selectedEmbed: StreamEmbed,
        val rankedCandidates: List<StreamCandidate>,
        val orderedAlternativeEmbeds: List<StreamEmbed>,
        val serverSummaries: List<ServerProbeSummary>
    )

    data class ResolutionContext(
        val visitedUrls: MutableSet<String> = linkedSetOf(),
        val maxDepth: Int = MAX_IFRAME_DEPTH,
        val perStageTimeoutMs: Long = 8_000L,
        val maxBodyBytes: Int = MAX_HTML_BYTES,
        val deadlineNanoMs: Long = monotonicNowMs() + 20_000L,
        val attemptHistory: MutableList<String> = mutableListOf(),
        val skipReasons: MutableMap<String, String> = linkedMapOf()
    ) {
        fun isExpired(): Boolean = monotonicNowMs() > deadlineNanoMs

        fun recordSkip(url: String, reasonCode: String) {
            skipReasons[BaseAnimestreamScraper.redactForLog(url)] = reasonCode
        }
    }

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    /**
     * Resolves an iframe or media URL into a single highest-scoring [ResolvedStream] (backward compatible).
     */
    suspend fun resolve(
        context: Context,
        inputUrl: String,
        serverName: String = "Server",
        sourcePageUrl: String? = null
    ): ResolvedStream = withContext(Dispatchers.IO) {
        val candidates = resolveCandidates(context, inputUrl, serverName, sourcePageUrl)
        val best = candidates.firstOrNull()
        return@withContext best?.toResolvedStream() ?: ResolvedStream(
            url = inputUrl,
            mediaType = StreamMediaType.UNKNOWN,
            serverName = serverName
        )
    }

    /**
     * Overload 3 parameter untuk menjaga kompatibilitas pemanggil lama.
     */
    suspend fun resolveCandidates(
        context: Context,
        inputUrl: String,
        serverName: String = "Server"
    ): List<StreamCandidate> = resolveCandidates(context, inputUrl, serverName, sourcePageUrl = null)

    /**
     * Mengekstrak seluruh candidate stream yang tersedia dari URL target,
     * melakukan validasi integritas multi-tahap, dan mengurutkan berdasarkan playability score.
     */
    suspend fun resolveCandidates(
        context: Context,
        inputUrl: String,
        serverName: String = "Server",
        sourcePageUrl: String? = null
    ): List<StreamCandidate> = withContext(Dispatchers.IO) {
        if (inputUrl.isBlank()) return@withContext emptyList()

        var cleanUrl = ExtractorUtils.unescapeUrl(inputUrl)
        if (cleanUrl.startsWith("//")) {
            cleanUrl = "https:$cleanUrl"
        }

        // 1. Cek jika URL adalah Base64 encoded string
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            try {
                val decoded = String(Base64.decode(cleanUrl, Base64.DEFAULT)).trim()
                if (decoded.startsWith("http://", ignoreCase = true) ||
                    decoded.startsWith("https://", ignoreCase = true) ||
                    decoded.contains(".m3u8") ||
                    decoded.contains(".mp4")
                ) {
                    cleanUrl = ExtractorUtils.unescapeUrl(decoded)
                }
            } catch (_: Exception) {
                Log.d(TAG, "Base64 decode skipped")
            }
        }

        if (!cleanUrl.startsWith("http", ignoreCase = true)) return@withContext emptyList()

        val candidates = mutableListOf<StreamCandidate>()
        val initialReferer = sourcePageUrl?.takeIf { it.startsWith("http", ignoreCase = true) } ?: cleanUrl
        val defaultHeaders = createStandardHeaders(cleanUrl, refererOverride = initialReferer)
        val reqPolicy = RequestPolicy.fromMap(defaultHeaders, initialReferer)
        val resolutionCtx = ResolutionContext()

        // 2. Direct extension check (Fast path — tanpa memaksa container ke MP4 sebelum validator sniff)
        if (isObviousDirectStream(cleanUrl)) {
            val protocol = ProtocolDetector.detect(cleanUrl, "", "")
            val directCandidate = StreamCandidate(
                url = cleanUrl,
                protocol = protocol,
                container = ContainerFormat.UNKNOWN,
                requestPolicy = reqPolicy,
                isDirectVideo = true,
                providerName = serverName,
                originalPageUrl = cleanUrl
            )
            val validated = StreamValidator.validateCandidate(directCandidate)
            if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                candidates.add(validated)
            } else {
                resolutionCtx.recordSkip(cleanUrl, "REJECTED")
            }
        }

        // 3. Static HTTP GET & HTML/JavaScript parsing via HosterExtractorRegistry
        if (!resolutionCtx.isExpired()) {
            try {
                val staticList = resolveStaticCandidates(
                    targetUrl = cleanUrl,
                    serverName = serverName,
                    requestPolicy = reqPolicy,
                    resolutionCtx = resolutionCtx,
                    depth = 0
                )
                for (candidate in staticList) {
                    if (resolutionCtx.isExpired()) {
                        resolutionCtx.recordSkip(candidate.url, "EXPIRED")
                        break
                    }
                    val validated = StreamValidator.validateCandidate(candidate)
                    if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                        candidates.add(validated)
                    } else if (candidate.url.contains(".m3u8", ignoreCase = true) &&
                        !validated.isDeadLink &&
                        validated.lastStatusCode in listOf(401, 403, 429)
                    ) {
                        candidates.add(
                            candidate.copy(
                                protocol = StreamProtocol.HLS,
                                validationStatus = ValidationStatus.INCONCLUSIVE,
                                isValidated = false,
                                validationReason = validated.validationReason,
                                lastStatusCode = validated.lastStatusCode
                            )
                        )
                    } else {
                        resolutionCtx.recordSkip(candidate.url, "REJECTED")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Static stream parsing error for ${BaseAnimestreamScraper.redactForLog(cleanUrl)}: ${e.message}")
            }
        }

        // 4. Dynamic Headless Sniffing via WebView hanya jika static belum menemukan kandidat LibVLC-playable yang terverifikasi/layak
        val hasPlayableNativeCandidate = candidates.any { cand ->
            (cand.validationStatus.hasVerifiedMediaEvidence || cand.validationStatus == ValidationStatus.INCONCLUSIVE) &&
                cand.isDirectVideo &&
                PlaybackRouter.route(cand) == PlaybackEngine.VLC
        }
        if (!hasPlayableNativeCandidate && !resolutionCtx.isExpired()) {
            try {
                val dynamicCandidates = HeadlessStreamExtractor.extractCandidateStreams(
                    context = context,
                    pageUrl = cleanUrl,
                    refererHint = initialReferer
                )
                for (dyn in dynamicCandidates) {
                    val candidateWithProvider = dyn.copy(providerName = serverName)
                    val validated = StreamValidator.validateCandidate(candidateWithProvider)
                    if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                        candidates.add(validated)
                    } else if (candidateWithProvider.url.contains(".m3u8", ignoreCase = true) && !validated.isDeadLink) {
                        candidates.add(
                            candidateWithProvider.copy(
                                protocol = StreamProtocol.HLS,
                                validationStatus = ValidationStatus.INCONCLUSIVE,
                                isValidated = false,
                                validationReason = validated.validationReason,
                                lastStatusCode = validated.lastStatusCode
                            )
                        )
                    } else {
                        resolutionCtx.recordSkip(dyn.url, "REJECTED")
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Headless dynamic extraction error: ${e.message}")
            }
        }

        // 5. Fallback Web Sandbox Candidate (Iframe embed)
        candidates.add(
            StreamCandidate(
                url = cleanUrl,
                protocol = StreamProtocol.WEB_EMBED,
                container = ContainerFormat.UNKNOWN,
                requestPolicy = reqPolicy,
                isDirectVideo = false,
                providerName = serverName,
                originalPageUrl = cleanUrl,
                validationStatus = ValidationStatus.UNCHECKED,
                score = 15,
                confidence = 0.5f
            )
        )

        // 6. Deduplikasi kanonik (URL tanpa fragment + context fingerprint) lalu ranking
        val deduplicated = deduplicateCandidates(candidates)
        val ranked = CandidateRanker.rankCandidates(deduplicated)
        val topRedacted = ranked.firstOrNull()?.url?.let { BaseAnimestreamScraper.redactForLog(it) }
        Log.d(
            TAG,
            "Resolved ${ranked.size} candidates for ${BaseAnimestreamScraper.redactForLog(cleanUrl)} (top=$topRedacted, skipped=${resolutionCtx.skipReasons.size})"
        )
        return@withContext ranked
    }

    /**
     * Memeriksa beberapa server mirror secara paralel (bounded concurrency) untuk memilih server
     * terbaik dan tercepat yang siap diputar LibVLC tanpa memblokir karena server lambat/mati.
     */
    suspend fun resolveBestAcrossServers(
        context: Context,
        embeds: List<StreamEmbed>,
        sourcePageUrl: String? = null,
        preferredQuality: String = "Auto",
        dataSaver: Boolean = false
    ): MultiServerResolutionResult = withContext(Dispatchers.IO) {
        val uniqueEmbeds = embeds.filter { it.iframeUrl.isNotBlank() }
            .distinctBy { it.iframeUrl.trim() }
        if (uniqueEmbeds.isEmpty()) {
            val fallbackEmbed = StreamEmbed(serverName = "Server 1", iframeUrl = "")
            return@withContext MultiServerResolutionResult(
                selectedEmbed = fallbackEmbed,
                rankedCandidates = emptyList(),
                orderedAlternativeEmbeds = emptyList(),
                serverSummaries = emptyList()
            )
        }

        val probeTargets = uniqueEmbeds.take(MAX_MULTI_SERVER_PROBES)
        val remainderEmbeds = uniqueEmbeds.drop(MAX_MULTI_SERVER_PROBES)
        val concurrency = NetworkClientProvider.recommendedProbeConcurrency(context, dataSaver)
        val semaphore = Semaphore(concurrency.coerceAtLeast(1))

        val initialSummaries = coroutineScope {
            probeTargets.mapIndexed { idx, embed ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        probeSingleServerStatic(
                            embed = embed,
                            sourcePageUrl = sourcePageUrl,
                            preferredQuality = preferredQuality,
                            dataSaver = dataSaver,
                            originalIndex = idx
                        )
                    }
                }
            }.awaitAll()
        }

        val hasFastNativeWinner = initialSummaries.any { summary ->
            val top = summary.bestCandidate ?: return@any false
            top.isDirectVideo &&
                PlaybackRouter.route(top) == PlaybackEngine.VLC &&
                (top.validationStatus.hasVerifiedMediaEvidence || top.validationStatus == ValidationStatus.INCONCLUSIVE)
        }

        val finalSummaries = if (hasFastNativeWinner) {
            initialSummaries
        } else {
            // Tahap B: Jalankan WebView headless sniffer maks 2 server teratas hanya bila static gagal total
            val mutableSummaries = initialSummaries.toMutableList()
            for (idx in mutableSummaries.indices.take(2)) {
                val target = mutableSummaries[idx]
                val cleanUrl = normalizeInputUrl(target.embedUrl)
                if (!cleanUrl.startsWith("http", ignoreCase = true)) continue
                val startHeadlessMs = monotonicNowMs()
                val dynamicCandidates = try {
                    HeadlessStreamExtractor.extractCandidateStreams(
                        context = context,
                        pageUrl = cleanUrl,
                        refererHint = sourcePageUrl?.takeIf { it.startsWith("http", ignoreCase = true) } ?: cleanUrl
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "Multi-server headless probe skipped for ${target.serverName}: ${e.message}")
                    emptyList()
                }
                if (dynamicCandidates.isEmpty()) continue

                val validatedDyn = mutableListOf<StreamCandidate>()
                for (dyn in dynamicCandidates) {
                    val validated = StreamValidator.validateCandidate(dyn.copy(providerName = target.serverName))
                    if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                        validatedDyn.add(validated)
                    } else if (dyn.url.contains(".m3u8", ignoreCase = true) && !validated.isDeadLink) {
                        validatedDyn.add(
                            dyn.copy(
                                providerName = target.serverName,
                                protocol = StreamProtocol.HLS,
                                validationStatus = ValidationStatus.INCONCLUSIVE,
                                isValidated = false,
                                validationReason = validated.validationReason,
                                lastStatusCode = validated.lastStatusCode
                            )
                        )
                    }
                }
                val merged = CandidateRanker.rankCandidates(
                    deduplicateCandidates(target.allCandidates + validatedDyn),
                    dataSaver = dataSaver,
                    preferredQuality = preferredQuality
                )
                val bestMerged = merged.firstOrNull()
                val elapsed = (target.latencyMs + (monotonicNowMs() - startHeadlessMs)).coerceAtLeast(1L)
                mutableSummaries[idx] = target.copy(
                    bestCandidate = bestMerged,
                    latencyMs = bestMerged?.probeDurationMs?.takeIf { it > 0L } ?: elapsed,
                    allCandidates = merged
                )
                if (bestMerged != null && bestMerged.isDirectVideo &&
                    PlaybackRouter.route(bestMerged) == PlaybackEngine.VLC &&
                    (bestMerged.validationStatus.hasVerifiedMediaEvidence || bestMerged.validationStatus == ValidationStatus.INCONCLUSIVE)
                ) {
                    break
                }
            }
            mutableSummaries
        }

        val indexedSummaries = finalSummaries.withIndex().sortedWith(
            compareByDescending<IndexedValue<ServerProbeSummary>> { entry ->
                val cand = entry.value.bestCandidate
                if (cand != null) {
                    CandidateRanker.evaluateCandidate(cand, dataSaver = dataSaver, preferredQuality = preferredQuality).score
                } else {
                    Int.MIN_VALUE
                }
            }.thenBy { it.value.latencyMs }
                .thenBy { it.index }
        )

        val sortedSummaries = indexedSummaries.map { it.value }
        val winnerSummary = sortedSummaries.first()
        val winnerEmbed = probeTargets.firstOrNull { it.iframeUrl == winnerSummary.embedUrl }
            ?: probeTargets.first()
        val orderedAlternatives = sortedSummaries.drop(1).mapNotNull { sum ->
            probeTargets.firstOrNull { it.iframeUrl == sum.embedUrl }
        } + remainderEmbeds

        Log.i(
            TAG,
            "Auto-best server selected: ${winnerEmbed.serverName} (${winnerSummary.latencyMs}ms, candidates=${winnerSummary.allCandidates.size})"
        )

        return@withContext MultiServerResolutionResult(
            selectedEmbed = winnerEmbed,
            rankedCandidates = winnerSummary.allCandidates,
            orderedAlternativeEmbeds = orderedAlternatives,
            serverSummaries = sortedSummaries
        )
    }

    private suspend fun probeSingleServerStatic(
        embed: StreamEmbed,
        sourcePageUrl: String?,
        preferredQuality: String,
        dataSaver: Boolean,
        originalIndex: Int
    ): ServerProbeSummary {
        val cleanUrl = normalizeInputUrl(embed.iframeUrl)
        if (!cleanUrl.startsWith("http", ignoreCase = true)) {
            return ServerProbeSummary(
                serverName = embed.serverName,
                embedUrl = embed.iframeUrl,
                bestCandidate = null,
                latencyMs = Long.MAX_VALUE,
                allCandidates = emptyList()
            )
        }

        val startMs = monotonicNowMs()
        val candidates = mutableListOf<StreamCandidate>()
        val initialReferer = sourcePageUrl?.takeIf { it.startsWith("http", ignoreCase = true) } ?: cleanUrl
        val defaultHeaders = createStandardHeaders(cleanUrl, refererOverride = initialReferer)
        val reqPolicy = RequestPolicy.fromMap(defaultHeaders, initialReferer)
        val resolutionCtx = ResolutionContext(
            perStageTimeoutMs = 5_000L,
            deadlineNanoMs = monotonicNowMs() + 9_000L
        )

        try {
            if (isObviousDirectStream(cleanUrl)) {
                val protocol = ProtocolDetector.detect(cleanUrl, "", "")
                val directCandidate = StreamCandidate(
                    url = cleanUrl,
                    protocol = protocol,
                    container = ContainerFormat.UNKNOWN,
                    requestPolicy = reqPolicy,
                    isDirectVideo = true,
                    providerName = embed.serverName,
                    originalPageUrl = cleanUrl
                )
                val validated = StreamValidator.validateCandidate(directCandidate)
                if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                    candidates.add(validated)
                }
            }

            if (!resolutionCtx.isExpired()) {
                val staticList = resolveStaticCandidates(
                    targetUrl = cleanUrl,
                    serverName = embed.serverName,
                    requestPolicy = reqPolicy,
                    resolutionCtx = resolutionCtx,
                    depth = 0
                )
                for (candidate in staticList) {
                    if (resolutionCtx.isExpired()) break
                    val validated = StreamValidator.validateCandidate(candidate)
                    if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                        candidates.add(validated)
                    } else if (candidate.url.contains(".m3u8", ignoreCase = true) &&
                        !validated.isDeadLink &&
                        validated.lastStatusCode in listOf(401, 403, 429)
                    ) {
                        candidates.add(
                            candidate.copy(
                                protocol = StreamProtocol.HLS,
                                validationStatus = ValidationStatus.INCONCLUSIVE,
                                isValidated = false,
                                validationReason = validated.validationReason,
                                lastStatusCode = validated.lastStatusCode
                            )
                        )
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.d(TAG, "Server ${embed.serverName} static probe failed (#$originalIndex): ${e.message}")
        }

        // Tetap sediakan fallback web embed sebagai opsi terakhir untuk server tersebut
        candidates.add(
            StreamCandidate(
                url = cleanUrl,
                protocol = StreamProtocol.WEB_EMBED,
                container = ContainerFormat.UNKNOWN,
                requestPolicy = reqPolicy,
                isDirectVideo = false,
                providerName = embed.serverName,
                originalPageUrl = cleanUrl,
                validationStatus = ValidationStatus.UNCHECKED,
                score = 15,
                confidence = 0.5f
            )
        )

        val ranked = CandidateRanker.rankCandidates(
            deduplicateCandidates(candidates),
            dataSaver = dataSaver,
            preferredQuality = preferredQuality
        )
        val best = ranked.firstOrNull()
        val totalElapsed = (monotonicNowMs() - startMs).coerceAtLeast(1L)
        val measuredLatency = best?.probeDurationMs?.takeIf { it > 0L } ?: totalElapsed

        return ServerProbeSummary(
            serverName = embed.serverName,
            embedUrl = embed.iframeUrl,
            bestCandidate = best,
            latencyMs = measuredLatency,
            allCandidates = ranked
        )
    }

    private fun normalizeInputUrl(inputUrl: String): String {
        var cleanUrl = ExtractorUtils.unescapeUrl(inputUrl)
        if (cleanUrl.startsWith("//")) {
            cleanUrl = "https:$cleanUrl"
        }
        if (!cleanUrl.startsWith("http://", ignoreCase = true) &&
            !cleanUrl.startsWith("https://", ignoreCase = true)
        ) {
            try {
                val decoded = String(Base64.decode(cleanUrl, Base64.DEFAULT)).trim()
                if (decoded.startsWith("http://", ignoreCase = true) ||
                    decoded.startsWith("https://", ignoreCase = true) ||
                    decoded.contains(".m3u8") ||
                    decoded.contains(".mp4")
                ) {
                    cleanUrl = ExtractorUtils.unescapeUrl(decoded)
                }
            } catch (_: Exception) {
                Log.d(TAG, "Base64 decode skipped")
            }
        }
        return cleanUrl
    }

    internal fun deduplicateCandidates(candidates: List<StreamCandidate>): List<StreamCandidate> {
        val map = linkedMapOf<String, StreamCandidate>()
        for (candidate in candidates) {
            val key = "${candidate.url.substringBefore("#")}|${candidate.requestPolicy.contextFingerprint()}"
            val existing = map[key]
            if (existing == null || (!existing.isValidated && candidate.isValidated)) {
                map[key] = candidate
            }
        }
        return map.values.toList()
    }

    /**
     * Membedah halaman HTML static dengan batas ukuran byte, redirect policy aman,
     * serta pelacakan depth & cycle iframe.
     */
    internal fun resolveStaticCandidates(
        targetUrl: String,
        serverName: String,
        requestPolicy: RequestPolicy,
        resolutionCtx: ResolutionContext,
        depth: Int,
        client: OkHttpClient = httpClient
    ): List<StreamCandidate> {
        if (depth > resolutionCtx.maxDepth || resolutionCtx.isExpired()) {
            if (resolutionCtx.isExpired()) resolutionCtx.recordSkip(targetUrl, "EXPIRED")
            return emptyList()
        }
        val canonical = targetUrl.substringBefore("#")
        if (!resolutionCtx.visitedUrls.add(canonical)) {
            resolutionCtx.recordSkip(targetUrl, "ALREADY_TRIED")
            return emptyList()
        }
        resolutionCtx.attemptHistory.add(BaseAnimestreamScraper.redactForLog(canonical))

        val list = mutableListOf<StreamCandidate>()
        executeWithSafeRedirects(
            initialUrl = targetUrl,
            policy = requestPolicy,
            client = client,
            resolutionCtx = resolutionCtx
        )?.use { response ->
            val contentType = response.header("Content-Type", "")?.lowercase(Locale.US) ?: ""
            val finalUrl = response.request.url.toString()

            if (contentType.contains("mpegurl") || contentType.contains("video/") || contentType.contains("dash+xml")) {
                val protocol = ProtocolDetector.detect(finalUrl, contentType, "")
                list.add(
                    StreamCandidate(
                        url = finalUrl,
                        protocol = protocol,
                        mimeType = contentType,
                        requestPolicy = requestPolicy,
                        isDirectVideo = true,
                        providerName = serverName,
                        originalPageUrl = targetUrl
                    )
                )
                return list
            }

            val html = readBodyBounded(response.body, resolutionCtx.maxBodyBytes)
            if (html == null) {
                resolutionCtx.recordSkip(finalUrl, "BODY_TOO_LARGE")
                return list
            }

            val finalPolicy = if (finalUrl != targetUrl) {
                val initHost = RequestPolicy.extractHost(targetUrl)
                val finalHost = RequestPolicy.extractHost(finalUrl)
                val effectiveReferer = if (finalHost != null && finalHost != initHost) {
                    finalUrl
                } else {
                    requestPolicy.referer ?: targetUrl
                }
                RequestPolicy.fromMap(
                    createStandardHeaders(finalUrl, refererOverride = effectiveReferer),
                    effectiveReferer
                )
            } else {
                requestPolicy
            }

            list.addAll(
                HosterExtractorRegistry.extractAll(
                    pageUrl = finalUrl,
                    html = html,
                    serverName = serverName,
                    requestPolicy = finalPolicy
                )
            )

            // Bounded iframe unwrapping (hanya jika belum menemukan kandidat langsung & belum melewati maxDepth)
            if (list.isEmpty() && depth < resolutionCtx.maxDepth && !resolutionCtx.isExpired()) {
                val doc = Jsoup.parse(html, finalUrl)
                val nestedIframe = doc.select("iframe[src], iframe[data-src]").firstOrNull { el ->
                    val s = el.attr("src").ifEmpty { el.attr("data-src") }.lowercase(Locale.US)
                    s.isNotBlank() &&
                        !s.contains("disqus") &&
                        !s.contains("ads") &&
                        !s.contains("doubleclick") &&
                        !s.contains("about:blank")
                }
                if (nestedIframe != null) {
                    val nestedRaw = nestedIframe.attr("src").ifEmpty { nestedIframe.attr("data-src") }
                    val nestedUrl = ExtractorUtils.resolveAbsoluteUrl(finalUrl, nestedRaw)
                    if (nestedUrl.startsWith("http", ignoreCase = true) &&
                        !resolutionCtx.visitedUrls.contains(nestedUrl.substringBefore("#"))
                    ) {
                        val nestedPolicy = RequestPolicy.fromMap(
                            createStandardHeaders(nestedUrl, refererOverride = finalUrl),
                            finalUrl
                        )
                        list.addAll(
                            resolveStaticCandidates(
                                targetUrl = nestedUrl,
                                serverName = serverName,
                                requestPolicy = nestedPolicy,
                                resolutionCtx = resolutionCtx,
                                depth = depth + 1,
                                client = client
                            )
                        )
                    }
                }
            }
        }
        return list
    }

    private fun executeWithSafeRedirects(
        initialUrl: String,
        policy: RequestPolicy,
        client: OkHttpClient,
        resolutionCtx: ResolutionContext
    ): Response? {
        var currentUrl = initialUrl
        var hops = 0
        while (true) {
            val headers = policy.headersForStage(currentUrl, RequestStage.IFRAME)
            val reqBuilder = Request.Builder().url(currentUrl).get()
            headers.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank() &&
                    !k.equals("Host", ignoreCase = true) &&
                    !k.equals("Content-Length", ignoreCase = true)
                ) {
                    reqBuilder.header(k, v)
                }
            }
            val resp = client.newCall(reqBuilder.build()).execute()
            if (resp.code in listOf(301, 302, 303, 307, 308)) {
                val location = resp.header("Location")
                resp.close()
                if (location.isNullOrBlank() || hops >= MAX_REDIRECT_HOPS) {
                    resolutionCtx.recordSkip(currentUrl, "REJECTED")
                    return null
                }
                val nextUrl = runCatching { URI(currentUrl).resolve(location.trim()).toString() }.getOrNull()
                val sameLoopback = isTestLoopbackAllowed(initialUrl, nextUrl.orEmpty())
                if (nextUrl == null || (!sameLoopback && !LocalStreamProxy.isSafePublicUpstreamUrl(nextUrl))) {
                    resolutionCtx.recordSkip(nextUrl ?: location, "DISALLOWED_ORIGIN")
                    return null
                }
                currentUrl = nextUrl
                hops++
                continue
            }
            return resp
        }
    }

    private fun isTestLoopbackAllowed(initialUrl: String, nextUrl: String): Boolean {
        val initHost = RequestPolicy.extractHost(initialUrl) ?: return false
        val nextHost = RequestPolicy.extractHost(nextUrl) ?: return false
        return (initHost == "127.0.0.1" || initHost == "localhost") &&
            (nextHost == "127.0.0.1" || nextHost == "localhost")
    }

    internal fun readBodyBounded(body: ResponseBody?, maxBytes: Int = MAX_HTML_BYTES): String? {
        if (body == null) return null
        val contentLength = body.contentLength()
        if (contentLength > maxBytes) {
            Log.w(TAG, "BODY_TOO_LARGE: contentLength=$contentLength > $maxBytes, skipping full read")
            return null
        }
        return body.byteStream().use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read == -1) break
                total += read
                if (total > maxBytes) {
                    Log.w(TAG, "BODY_TOO_LARGE: streamed response exceeded $maxBytes bytes")
                    return@use null
                }
                out.write(buffer, 0, read)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    private fun isObviousDirectStream(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.endsWith(".mp4") || lower.contains(".mp4?") ||
            lower.endsWith(".m3u8") || lower.contains(".m3u8?") ||
            lower.endsWith(".mpd") || lower.contains(".mpd?") ||
            lower.endsWith(".webm") || lower.contains(".webm?") ||
            lower.endsWith(".mkv") || lower.contains(".mkv?") ||
            lower.contains("videoplayback")
    }

    /**
     * Membangun header GET standar tanpa menyisipkan header `Origin` palsu
     * (menghindari CDN 403 & proxy loopback yang tidak perlu).
     */
    fun createStandardHeaders(
        targetUrl: String,
        refererOverride: String? = null
    ): Map<String, String> {
        val referer = refererOverride?.takeIf { it.isNotBlank() } ?: run {
            try {
                val uri = Uri.parse(targetUrl)
                if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}/" else targetUrl
            } catch (_: Exception) {
                targetUrl
            }
        }
        return mapOf(
            "User-Agent" to DEFAULT_USER_AGENT,
            "Referer" to referer,
            "Accept" to "*/*"
        )
    }
}
