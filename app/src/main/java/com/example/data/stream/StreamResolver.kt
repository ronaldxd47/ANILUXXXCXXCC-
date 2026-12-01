package com.example.data.stream

import android.content.Context
import android.net.Uri
import android.util.Base64
import android.util.Log
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.extractor.ExtractorUtils
import com.example.data.stream.extractor.HosterExtractorRegistry
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.ValidationStatus
import com.example.data.stream.ranking.CandidateRanker
import com.example.playback.router.PlaybackRouter
import com.example.ui.PlaybackEngine
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody
import org.jsoup.Jsoup
import java.io.ByteArrayOutputStream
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
    private const val DEFAULT_USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val httpClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .build()

    data class ResolutionContext(
        val visitedUrls: MutableSet<String> = linkedSetOf(),
        val maxDepth: Int = MAX_IFRAME_DEPTH,
        val deadlineNanoMs: Long = monotonicNowMs() + 20_000L
    ) {
        fun isExpired(): Boolean = monotonicNowMs() > deadlineNanoMs
    }

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    /**
     * Resolves an iframe or media URL into a single highest-scoring [ResolvedStream] (backward compatible).
     */
    suspend fun resolve(
        context: Context,
        inputUrl: String,
        serverName: String = "Server"
    ): ResolvedStream = withContext(Dispatchers.IO) {
        val candidates = resolveCandidates(context, inputUrl, serverName)
        val best = candidates.firstOrNull()
        return@withContext best?.toResolvedStream() ?: ResolvedStream(
            url = inputUrl,
            mediaType = StreamMediaType.UNKNOWN,
            serverName = serverName
        )
    }

    /**
     * Mengekstrak seluruh candidate stream yang tersedia dari URL target,
     * melakukan validasi integritas multi-tahap, dan mengurutkan berdasarkan playability score.
     */
    suspend fun resolveCandidates(
        context: Context,
        inputUrl: String,
        serverName: String = "Server"
    ): List<StreamCandidate> = withContext(Dispatchers.IO) {
        if (inputUrl.isBlank()) return@withContext emptyList()

        var cleanUrl = inputUrl.trim()
        if (cleanUrl.startsWith("//")) {
            cleanUrl = "https:$cleanUrl"
        }

        // 1. Cek jika URL adalah Base64 encoded string
        if (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://")) {
            try {
                val decoded = String(Base64.decode(cleanUrl, Base64.DEFAULT)).trim()
                if (decoded.startsWith("http://") || decoded.startsWith("https://") ||
                    decoded.contains(".m3u8") || decoded.contains(".mp4")
                ) {
                    cleanUrl = decoded
                }
            } catch (_: Exception) {
                Log.d(TAG, "Base64 decode skipped")
            }
        }

        if (!cleanUrl.startsWith("http")) return@withContext emptyList()

        val candidates = mutableListOf<StreamCandidate>()
        val defaultHeaders = createStandardHeaders(cleanUrl)
        val reqPolicy = RequestPolicy.fromMap(defaultHeaders, cleanUrl)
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
                    if (resolutionCtx.isExpired()) break
                    val validated = StreamValidator.validateCandidate(candidate)
                    if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                        candidates.add(validated)
                    } else if (candidate.url.contains(".m3u8") && !validated.isDeadLink && validated.lastStatusCode in listOf(401, 403, 429)) {
                        candidates.add(
                            candidate.copy(
                                protocol = StreamProtocol.HLS,
                                validationStatus = ValidationStatus.INCONCLUSIVE,
                                isValidated = false,
                                lastStatusCode = validated.lastStatusCode
                            )
                        )
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Static stream parsing error for ${com.example.data.BaseAnimestreamScraper.redactForLog(cleanUrl)}: ${e.message}")
            }
        }

        // 4. Dynamic Headless Sniffing via WebView hanya jika static belum menemukan kandidat LibVLC-playable yang layak
        val hasPlayableNativeCandidate = candidates.any { cand ->
            (cand.isValidated || cand.validationStatus == ValidationStatus.REACHABLE || cand.validationStatus == ValidationStatus.INCONCLUSIVE) &&
                cand.isDirectVideo &&
                PlaybackRouter.route(cand) == PlaybackEngine.VLC
        }
        if (!hasPlayableNativeCandidate && !resolutionCtx.isExpired()) {
            try {
                val dynamicCandidates = HeadlessStreamExtractor.extractCandidateStreams(context, cleanUrl)
                for (dyn in dynamicCandidates) {
                    val candidateWithProvider = dyn.copy(providerName = serverName)
                    val validated = StreamValidator.validateCandidate(candidateWithProvider)
                    if (validated.validationStatus != ValidationStatus.REJECTED && !validated.isDeadLink) {
                        candidates.add(validated)
                    } else if (candidateWithProvider.url.contains(".m3u8") && !validated.isDeadLink) {
                        candidates.add(
                            candidateWithProvider.copy(
                                protocol = StreamProtocol.HLS,
                                validationStatus = ValidationStatus.INCONCLUSIVE,
                                isValidated = false,
                                lastStatusCode = validated.lastStatusCode
                            )
                        )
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
        val topRedacted = ranked.firstOrNull()?.url?.let { com.example.data.BaseAnimestreamScraper.redactForLog(it) }
        Log.d(TAG, "Resolved ${ranked.size} candidates for ${com.example.data.BaseAnimestreamScraper.redactForLog(cleanUrl)} (top=$topRedacted)")
        return@withContext ranked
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
     * Membedah halaman HTML static dengan batas ukuran byte serta pelacakan depth & cycle iframe.
     */
    private fun resolveStaticCandidates(
        targetUrl: String,
        serverName: String,
        requestPolicy: RequestPolicy,
        resolutionCtx: ResolutionContext,
        depth: Int
    ): List<StreamCandidate> {
        if (depth > resolutionCtx.maxDepth || resolutionCtx.isExpired()) return emptyList()
        val canonical = targetUrl.substringBefore("#")
        if (!resolutionCtx.visitedUrls.add(canonical)) return emptyList()

        val list = mutableListOf<StreamCandidate>()
        val headers = requestPolicy.headersForRequest(targetUrl, isManifest = true)
        val request = Request.Builder()
            .url(targetUrl)
            .headers(okhttp3.Headers.headersOf(*headers.flatMap { listOf(it.key, it.value) }.toTypedArray()))
            .build()

        httpClient.newCall(request).execute().use { response ->
            val contentType = response.header("Content-Type", "")?.lowercase() ?: ""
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

            val html = readBodyBounded(response.body, MAX_HTML_BYTES) ?: return list
            list.addAll(
                HosterExtractorRegistry.extractAll(
                    pageUrl = targetUrl,
                    html = html,
                    serverName = serverName,
                    requestPolicy = requestPolicy
                )
            )

            // Bounded iframe unwrapping (hanya jika belum menemukan kandidat langsung & belum melewati maxDepth)
            if (list.isEmpty() && depth < resolutionCtx.maxDepth && !resolutionCtx.isExpired()) {
                val doc = Jsoup.parse(html, targetUrl)
                val nestedIframe = doc.select("iframe[src], iframe[data-src]").firstOrNull { el ->
                    val s = el.attr("src").ifEmpty { el.attr("data-src") }.lowercase()
                    s.isNotBlank() && !s.contains("disqus") && !s.contains("ads") && !s.contains("doubleclick") && !s.contains("about:blank")
                }
                if (nestedIframe != null) {
                    val nestedRaw = nestedIframe.attr("src").ifEmpty { nestedIframe.attr("data-src") }
                    val nestedUrl = ExtractorUtils.resolveAbsoluteUrl(targetUrl, nestedRaw)
                    if (nestedUrl.startsWith("http") && !resolutionCtx.visitedUrls.contains(nestedUrl.substringBefore("#"))) {
                        val nestedPolicy = RequestPolicy.fromMap(createStandardHeaders(nestedUrl), targetUrl)
                        list.addAll(
                            resolveStaticCandidates(
                                targetUrl = nestedUrl,
                                serverName = serverName,
                                requestPolicy = nestedPolicy,
                                resolutionCtx = resolutionCtx,
                                depth = depth + 1
                            )
                        )
                    }
                }
            }
        }
        return list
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
        val lower = url.lowercase()
        return lower.endsWith(".mp4") || lower.contains(".mp4?") ||
            lower.endsWith(".m3u8") || lower.contains(".m3u8?") ||
            lower.endsWith(".mpd") || lower.contains(".mpd?") ||
            lower.endsWith(".webm") || lower.contains(".webm?") ||
            lower.endsWith(".mkv") || lower.contains(".mkv?") ||
            lower.contains("videoplayback")
    }

    fun createStandardHeaders(targetUrl: String): Map<String, String> {
        val domainOrigin = try {
            val uri = Uri.parse(targetUrl)
            if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else targetUrl
        } catch (_: Exception) {
            targetUrl
        }

        return mapOf(
            "User-Agent" to DEFAULT_USER_AGENT,
            "Referer" to targetUrl,
            "Origin" to domainOrigin,
            "Accept" to "*/*"
        )
    }
}
