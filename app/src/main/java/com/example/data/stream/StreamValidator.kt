package com.example.data.stream

import android.util.Log
import com.example.data.BaseAnimestreamScraper
import com.example.data.network.NetworkClientProvider
import com.example.data.stream.detector.ContainerSniffer
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.RequestStage
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.ValidationStatus
import com.example.playback.proxy.LocalStreamProxy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.CookieJar
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.net.URI
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Service Layer multi-stage validator untuk memverifikasi kelayakan stream media (HLS, DASH, MP4, WebM, MKV).
 * Membedakan status bukti validasi (REACHABLE, IDENTIFIED, SUPPORTED, PLAYBACK_CONFIRMED, INCONCLUSIVE, REJECTED),
 * menyimpan HTTP status aktual (200/206/403/404/429), MIME, protocol, container, final URL tersanitasi,
 * bukti detector, durasi probe, codec info, serta monotonic TTL cache terisolasi konteks.
 */
object StreamValidator {
    private const val TAG = "StreamValidator"
    private const val MAX_PROBE_BYTES = 4096
    private const val MAX_REDIRECT_HOPS = 5

    private const val SUCCESS_CACHE_TTL_MS = 60_000L
    private const val DEAD_LINK_CACHE_TTL_MS = 60_000L
    private const val RATE_LIMIT_CACHE_TTL_MS = 15_000L
    private const val ERROR_CACHE_TTL_MS = 12_000L
    private const val INCONCLUSIVE_CACHE_TTL_MS = 8_000L
    private const val MAX_CACHE_ENTRIES = 200

    internal val sharedCookieJar: CookieJar get() = NetworkClientProvider.sharedCookieJar

    internal val smartDohDns: Dns get() = NetworkClientProvider.smartDohDns

    private val defaultProbeClient: OkHttpClient
        get() = NetworkClientProvider.probeClient

    enum class ForbiddenReason {
        NONE,
        TOKEN_EXPIRED,
        REFERER_REQUIRED,
        ORIGIN_REQUIRED,
        COOKIE_REQUIRED,
        WAF_BLOCKED,
        UNKNOWN_403
    }

    private data class CacheEntry(
        val result: ValidationResult,
        val expiresAtNanoMs: Long
    )

    private val validationCache = ConcurrentHashMap<String, CacheEntry>()

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    fun clearCache() {
        validationCache.clear()
    }

    private fun putCacheEntry(cacheKey: String, result: ValidationResult, ttlMs: Long) {
        if (ttlMs <= 0L) return
        val now = monotonicNowMs()
        if (validationCache.size >= MAX_CACHE_ENTRIES) {
            validationCache.entries.removeIf { it.value.expiresAtNanoMs <= now }
            if (validationCache.size >= MAX_CACHE_ENTRIES) {
                val excess = validationCache.size - MAX_CACHE_ENTRIES + 1
                validationCache.keys.take(excess).forEach { validationCache.remove(it) }
            }
        }
        validationCache[cacheKey] = CacheEntry(result, now + ttlMs)
    }

    internal fun recordCacheForTest(
        url: String,
        headers: Map<String, String>,
        result: ValidationResult,
        ttlMs: Long = SUCCESS_CACHE_TTL_MS
    ) {
        putCacheEntry(buildCacheKey(url, headers), result, ttlMs)
    }

    internal fun cacheSizeForTest(): Int = validationCache.size

    sealed class ValidationResult {
        abstract val sanitizedFinalUrl: String
        abstract val detectorEvidence: String
        abstract val probeDurationMs: Long
        abstract val supportedCodecs: List<String>
        abstract val unsupportedCodecs: List<String>

        data class Valid(
            val statusCode: Int,
            val mediaType: StreamMediaType,
            val contentType: String,
            val protocol: StreamProtocol = StreamProtocol.UNKNOWN,
            val container: ContainerFormat = ContainerFormat.UNKNOWN,
            val validationStatus: ValidationStatus = ValidationStatus.IDENTIFIED,
            val confidence: Float = 0.9f,
            val reason: String = "Teridentifikasi sebagai media",
            override val sanitizedFinalUrl: String = "",
            override val detectorEvidence: String = "",
            override val probeDurationMs: Long = 0L,
            override val supportedCodecs: List<String> = emptyList(),
            override val unsupportedCodecs: List<String> = emptyList()
        ) : ValidationResult()

        data class Inconclusive(
            val statusCode: Int = 0,
            val reason: String,
            val protocolHint: StreamProtocol = StreamProtocol.UNKNOWN,
            val containerHint: ContainerFormat = ContainerFormat.UNKNOWN,
            val contentType: String = "",
            val confidence: Float = 0.35f,
            override val sanitizedFinalUrl: String = "",
            override val detectorEvidence: String = "",
            override val probeDurationMs: Long = 0L,
            override val supportedCodecs: List<String> = emptyList(),
            override val unsupportedCodecs: List<String> = emptyList()
        ) : ValidationResult()

        data class Invalid(
            val statusCode: Int,
            val reason: String,
            val isTokenExpired: Boolean,
            val isDeadLink: Boolean = false,
            val forbiddenReason: ForbiddenReason = ForbiddenReason.NONE,
            val isRateLimited: Boolean = false,
            val contentType: String = "",
            val protocol: StreamProtocol = StreamProtocol.UNKNOWN,
            val container: ContainerFormat = ContainerFormat.UNKNOWN,
            override val sanitizedFinalUrl: String = "",
            override val detectorEvidence: String = "",
            override val probeDurationMs: Long = 0L,
            override val supportedCodecs: List<String> = emptyList(),
            override val unsupportedCodecs: List<String> = emptyList()
        ) : ValidationResult()
    }

    internal fun buildCacheKey(url: String, headers: Map<String, String>): String {
        return buildCacheKey(
            url = url,
            headers = headers,
            stage = RequestStage.MANIFEST,
            method = "GET",
            rangeSpec = "bytes=0-$MAX_PROBE_BYTES",
            followRedirects = true,
            policyFingerprint = ""
        )
    }

    internal fun buildCacheKey(
        url: String,
        headers: Map<String, String>,
        stage: RequestStage = RequestStage.MANIFEST,
        method: String = "GET",
        rangeSpec: String = "bytes=0-$MAX_PROBE_BYTES",
        followRedirects: Boolean = true,
        policyFingerprint: String = ""
    ): String {
        val canonicalUrl = url.substringBefore("#").trim()
        val canonicalHeaders = headers.entries
            .filter { (k, v) ->
                v.isNotBlank() && !k.equals("Host", ignoreCase = true) && !k.equals("Content-Length", ignoreCase = true)
            }
            .sortedBy { it.key.lowercase(Locale.US) }
            .joinToString("&") { "${it.key.lowercase(Locale.US)}=${it.value.trim()}" }
        val contextString = "$canonicalHeaders|stage=${stage.name}|m=${method.uppercase(Locale.US)}|r=$rangeSpec|red=$followRedirects|pf=$policyFingerprint"
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(contextString.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
        return "$canonicalUrl|$digest"
    }

    /**
     * Memvalidasi stream URL secara asynchronous dengan header khusus,
     * redirect policy aman, dan context-aware TTL cache.
     */
    suspend fun validateStream(
        url: String,
        headers: Map<String, String> = emptyMap(),
        requestPolicy: RequestPolicy? = null,
        stage: RequestStage = RequestStage.MANIFEST,
        followRedirects: Boolean = true,
        client: OkHttpClient = defaultProbeClient
    ): ValidationResult = withContext(Dispatchers.IO) {
        val startNs = System.nanoTime()
        if (url.isBlank() || (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true))) {
            return@withContext ValidationResult.Invalid(
                statusCode = 0,
                reason = "URL stream tidak valid atau kosong",
                isTokenExpired = false,
                sanitizedFinalUrl = BaseAnimestreamScraper.redactForLog(url),
                detectorEvidence = "url_syntax_invalid",
                probeDurationMs = 0L
            )
        }

        val effectivePolicy = requestPolicy
        val policyFingerprint = effectivePolicy?.contextFingerprint().orEmpty()
        val cacheKey = buildCacheKey(
            url = url,
            headers = headers,
            stage = stage,
            method = "GET",
            rangeSpec = "bytes=0-$MAX_PROBE_BYTES",
            followRedirects = followRedirects,
            policyFingerprint = policyFingerprint
        )
        val nowMs = monotonicNowMs()
        val cached = validationCache[cacheKey]
        if (cached != null && nowMs < cached.expiresAtNanoMs) {
            return@withContext cached.result
        }

        try {
            var currentUrl = url
            var redirectCount = 0
            var finalResponse: Response? = null

            while (true) {
                val perHopHeaders = if (effectivePolicy != null) {
                    effectivePolicy.headersForStage(currentUrl, stage)
                } else {
                    sanitizeHeaders(headers)
                }
                val requestBuilder = Request.Builder()
                    .url(currentUrl)
                    .header("Range", "bytes=0-$MAX_PROBE_BYTES")

                perHopHeaders.forEach { (k, v) ->
                    if (!k.equals("Range", ignoreCase = true)) {
                        requestBuilder.header(k, v)
                    }
                }

                val resp = client.newCall(requestBuilder.build()).execute()
                if (followRedirects && resp.code in listOf(301, 302, 303, 307, 308)) {
                    val location = resp.header("Location")
                    resp.close()
                    if (location.isNullOrBlank() || redirectCount >= MAX_REDIRECT_HOPS) {
                        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                        val res = ValidationResult.Invalid(
                            statusCode = resp.code,
                            reason = "Redirect stream melebihi batas atau kosong (HTTP ${resp.code})",
                            isTokenExpired = false,
                            sanitizedFinalUrl = BaseAnimestreamScraper.redactForLog(currentUrl),
                            detectorEvidence = "redirect_limit_or_empty",
                            probeDurationMs = elapsedMs
                        )
                        putCacheEntry(cacheKey, res, ERROR_CACHE_TTL_MS)
                        return@withContext res
                    }
                    val resolvedNext = resolveRedirectUrl(currentUrl, location)
                    if (resolvedNext == null || (!isTestLoopbackAllowed(url, resolvedNext) && !LocalStreamProxy.isSafePublicUpstreamUrl(resolvedNext))) {
                        val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                        val res = ValidationResult.Invalid(
                            statusCode = 403,
                            reason = "Redirect diblokir karena mengarah ke host internal/tidak aman",
                            isTokenExpired = false,
                            forbiddenReason = ForbiddenReason.UNKNOWN_403,
                            sanitizedFinalUrl = BaseAnimestreamScraper.redactForLog(resolvedNext ?: location),
                            detectorEvidence = "ssrf_redirect_blocked",
                            probeDurationMs = elapsedMs
                        )
                        return@withContext res
                    }
                    currentUrl = resolvedNext
                    redirectCount++
                    continue
                }
                finalResponse = resp
                break
            }

            finalResponse.use { resp ->
                val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
                val effectiveHeaders = effectivePolicy?.headersForStage(currentUrl, stage) ?: sanitizeHeaders(headers)
                val result = evaluateResponse(
                    url = url,
                    safeHeaders = effectiveHeaders,
                    resp = resp,
                    probeDurationMs = elapsedMs
                )
                cacheIfAllowed(cacheKey, result)
                return@withContext result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startNs)
            Log.w(TAG, "Stream probe error for ${BaseAnimestreamScraper.redactForLog(url)}: ${e.message}")
            val urlProtocol = ProtocolDetector.detect(url, "", "")
            val hintContainer = ContainerSniffer.sniff(byteArrayOf(), url)
            val fallbackRes = if (urlProtocol != StreamProtocol.UNKNOWN && urlProtocol != StreamProtocol.WEB_EMBED) {
                ValidationResult.Inconclusive(
                    statusCode = 0,
                    reason = "Probe jaringan gagal (${e.message ?: "timeout"}), petunjuk ekstensi URL dipertahankan tanpa status tervalidasi",
                    protocolHint = urlProtocol,
                    containerHint = hintContainer,
                    confidence = 0.35f,
                    sanitizedFinalUrl = BaseAnimestreamScraper.redactForLog(url),
                    detectorEvidence = "network_exception:${e::class.java.simpleName}",
                    probeDurationMs = elapsedMs
                )
            } else {
                ValidationResult.Invalid(
                    statusCode = 0,
                    reason = "Probe jaringan gagal: ${e.message}",
                    isTokenExpired = false,
                    sanitizedFinalUrl = BaseAnimestreamScraper.redactForLog(url),
                    detectorEvidence = "network_exception:${e::class.java.simpleName}",
                    probeDurationMs = elapsedMs
                )
            }
            val ttl = if (fallbackRes is ValidationResult.Inconclusive) INCONCLUSIVE_CACHE_TTL_MS else ERROR_CACHE_TTL_MS
            putCacheEntry(cacheKey, fallbackRes, ttl)
            return@withContext fallbackRes
        }
    }

    private fun cacheIfAllowed(cacheKey: String, result: ValidationResult) {
        when (result) {
            is ValidationResult.Valid -> putCacheEntry(cacheKey, result, SUCCESS_CACHE_TTL_MS)
            is ValidationResult.Inconclusive -> putCacheEntry(cacheKey, result, INCONCLUSIVE_CACHE_TTL_MS)
            is ValidationResult.Invalid -> {
                // Aturan Fase 1: Jangan cache 401/403 sebagai hasil universal
                if (result.statusCode == 401 || result.statusCode == 403) {
                    return
                }
                val ttl = when {
                    result.statusCode == 429 || result.isRateLimited -> RATE_LIMIT_CACHE_TTL_MS
                    result.isDeadLink -> DEAD_LINK_CACHE_TTL_MS
                    else -> ERROR_CACHE_TTL_MS
                }
                putCacheEntry(cacheKey, result, ttl)
            }
        }
    }

    private fun sanitizeHeaders(headers: Map<String, String>): Map<String, String> =
        headers.filter { (k, _) ->
            !k.equals("Host", ignoreCase = true) && !k.equals("Content-Length", ignoreCase = true)
        }

    private fun resolveRedirectUrl(baseUrl: String, location: String): String? {
        return try {
            URI(baseUrl).resolve(location.trim()).toString()
        } catch (_: Exception) {
            null
        }
    }

    private fun isTestLoopbackAllowed(initialUrl: String, nextUrl: String): Boolean {
        val initialHost = RequestPolicy.extractHost(initialUrl) ?: return false
        val nextHost = RequestPolicy.extractHost(nextUrl) ?: return false
        val isLoopback = initialHost == "127.0.0.1" || initialHost == "localhost"
        return isLoopback && (nextHost == "127.0.0.1" || nextHost == "localhost")
    }

    internal fun evaluateResponse(
        url: String,
        safeHeaders: Map<String, String>,
        resp: Response,
        probeDurationMs: Long = 0L
    ): ValidationResult {
        val code = resp.code
        val contentType = resp.header("Content-Type", "")?.lowercase(Locale.US)?.trim() ?: ""
        val finalUrl = resp.request.url.toString()
        val sanitizedFinal = BaseAnimestreamScraper.redactForLog(finalUrl)

        if (code == 401 || code == 403) {
            val serverHeader = resp.header("Server", "") ?: ""
            val cfRay = resp.header("CF-RAY")
            val hasReferer = safeHeaders.keys.any { it.equals("Referer", ignoreCase = true) }
            val hasTokenParam = Regex("([?&](?:token|sig|signature|expires|auth|tkn)=)", RegexOption.IGNORE_CASE).containsMatchIn(url)

            val (forbiddenReason, reasonText) = when {
                cfRay != null || serverHeader.contains("cloudflare", ignoreCase = true) ->
                    ForbiddenReason.WAF_BLOCKED to "Akses diblokir proteksi WAF / Cloudflare (HTTP $code)"
                hasTokenParam && hasReferer ->
                    ForbiddenReason.TOKEN_EXPIRED to "Token URL kemungkinan kedaluwarsa atau ditolak CDN (HTTP $code)"
                else ->
                    ForbiddenReason.UNKNOWN_403 to "Server menolak akses langsung (HTTP $code; butuh header/cookie/token sesi)"
            }

            Log.w(TAG, "Probe HTTP $code on stream: ${BaseAnimestreamScraper.redactForLog(url)} -> $reasonText")
            return ValidationResult.Invalid(
                statusCode = code,
                reason = reasonText,
                isTokenExpired = (forbiddenReason == ForbiddenReason.TOKEN_EXPIRED),
                forbiddenReason = forbiddenReason,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "http_auth_denied:$code:${forbiddenReason.name}",
                probeDurationMs = probeDurationMs
            )
        }

        if (code == 404 || code == 410) {
            Log.w(TAG, "Probe HTTP $code on stream: ${BaseAnimestreamScraper.redactForLog(url)} (dead stream link)")
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Stream tidak ditemukan di server (HTTP $code)",
                isTokenExpired = false,
                isDeadLink = true,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "http_not_found:$code",
                probeDurationMs = probeDurationMs
            )
        }

        if (code == 429) {
            return ValidationResult.Invalid(
                statusCode = 429,
                reason = "Terlalu banyak permintaan (HTTP 429 Rate Limit)",
                isTokenExpired = false,
                isRateLimited = true,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "http_rate_limit:429",
                probeDurationMs = probeDurationMs
            )
        }

        if (code == 204) {
            return ValidationResult.Invalid(
                statusCode = 204,
                reason = "Server mengembalikan HTTP 204 No Content (body kosong)",
                isTokenExpired = false,
                isDeadLink = false,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "http_204_empty",
                probeDurationMs = probeDurationMs
            )
        }

        if (code !in 200..299 && code != 206) {
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Server mengembalikan kode error HTTP $code",
                isTokenExpired = false,
                isDeadLink = code in 400..499,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "http_error:$code",
                probeDurationMs = probeDurationMs
            )
        }

        if (isLoginOrErrorRedirect(url, finalUrl)) {
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Stream redirect ke halaman login/error/challenge",
                isTokenExpired = true,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "login_or_error_redirect",
                probeDurationMs = probeDurationMs
            )
        }

        // Bounded body sample (maksimal 4096 bytes)
        val bodyBytes = resp.body?.byteStream()?.use { input ->
            val buffer = ByteArray(MAX_PROBE_BYTES)
            var totalRead = 0
            while (totalRead < buffer.size) {
                val read = input.read(buffer, totalRead, buffer.size - totalRead)
                if (read == -1) break
                totalRead += read
            }
            if (totalRead == buffer.size) buffer else buffer.copyOf(totalRead)
        } ?: byteArrayOf()

        if (bodyBytes.isEmpty()) {
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Respons HTTP $code memiliki body kosong",
                isTokenExpired = false,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "empty_body_on_$code",
                probeDurationMs = probeDurationMs
            )
        }

        val bodySnippet = String(bodyBytes, Charsets.UTF_8).take(2048)
        val trimmedSnippet = bodySnippet.trimStart()
        val lowerSnippet = trimmedSnippet.lowercase(Locale.US)

        val isHtmlOrChallenge = lowerSnippet.startsWith("<!doctype html") ||
            lowerSnippet.contains("<html") ||
            lowerSnippet.contains("<script") ||
            lowerSnippet.contains("cf-browser-verification") ||
            lowerSnippet.contains("challenge-platform") ||
            lowerSnippet.contains("just a moment") ||
            lowerSnippet.contains("checking your browser") ||
            contentType.contains("text/html")

        if (isHtmlOrChallenge) {
            Log.w(TAG, "Candidate stream returned HTML/challenge page instead of media: ${BaseAnimestreamScraper.redactForLog(url)}")
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Server mengembalikan halaman HTML/challenge, bukan stream media",
                isTokenExpired = false,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "html_or_challenge_body",
                probeDurationMs = probeDurationMs
            )
        }

        val isJsonApiResponse = contentType.contains("application/json") ||
            contentType.contains("+json") ||
            ((trimmedSnippet.startsWith("{") || trimmedSnippet.startsWith("[")) &&
                !lowerSnippet.startsWith("#extm3u") &&
                !lowerSnippet.contains("<mpd"))

        if (isJsonApiResponse) {
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Server mengembalikan respons JSON/API, bukan stream media langsung",
                isTokenExpired = false,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "json_api_body",
                probeDurationMs = probeDurationMs
            )
        }

        val isExplicitNonMediaMime = contentType.contains("text/css") ||
            contentType.contains("javascript") ||
            contentType.startsWith("image/") ||
            contentType.contains("application/pdf")

        if (isExplicitNonMediaMime) {
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "MIME bukan media video/manifest ($contentType)",
                isTokenExpired = false,
                contentType = contentType,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "non_media_mime:$contentType",
                probeDurationMs = probeDurationMs
            )
        }

        val sampleProtocol = ProtocolDetector.detect(finalUrl, contentType, bodySnippet)
        val magicContainer = if (bodyBytes.size >= 2) ContainerSniffer.sniffMagicOnly(bodyBytes, finalUrl) else ContainerFormat.UNKNOWN
        val binaryContainer = if (magicContainer != ContainerFormat.UNKNOWN) magicContainer else ContainerSniffer.sniff(bodyBytes, finalUrl)

        val hasManifestEvidence = bodySnippet.contains("#EXTM3U") ||
            bodySnippet.contains("<MPD", ignoreCase = true) ||
            bodySnippet.contains("<SmoothStreamingMedia", ignoreCase = true)

        val hasMediaMime = contentType.contains("mpegurl") ||
            contentType.contains("dash+xml") ||
            contentType.startsWith("video/")

        val hasBinaryMagicEvidence = magicContainer != ContainerFormat.UNKNOWN &&
            !(contentType == "application/octet-stream" && !magicContainer.isDirectVideo)

        val (supportedCodecs, unsupportedCodecs) = extractCodecEvidence(bodySnippet)

        if (!hasManifestEvidence && !hasMediaMime && !hasBinaryMagicEvidence) {
            val hasAmbiguousBinaryHint = (contentType == "application/octet-stream" || contentType.isBlank()) &&
                (sampleProtocol == StreamProtocol.HLS || sampleProtocol == StreamProtocol.DASH || binaryContainer.isDirectVideo)
            if (hasAmbiguousBinaryHint) {
                return ValidationResult.Inconclusive(
                    statusCode = code,
                    reason = "Respons HTTP $code ($contentType) belum cukup membuktikan format stream media",
                    protocolHint = sampleProtocol,
                    containerHint = binaryContainer,
                    contentType = contentType,
                    confidence = 0.35f,
                    sanitizedFinalUrl = sanitizedFinal,
                    detectorEvidence = "ambiguous_mime_url_hint:$sampleProtocol/$binaryContainer",
                    probeDurationMs = probeDurationMs,
                    supportedCodecs = supportedCodecs,
                    unsupportedCodecs = unsupportedCodecs
                )
            }
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Format dan MIME respons tidak dikenali sebagai media ($contentType)",
                isTokenExpired = false,
                contentType = contentType,
                protocol = sampleProtocol,
                container = binaryContainer,
                sanitizedFinalUrl = sanitizedFinal,
                detectorEvidence = "unrecognized_format_and_mime",
                probeDurationMs = probeDurationMs,
                supportedCodecs = supportedCodecs,
                unsupportedCodecs = unsupportedCodecs
            )
        }

        val effectiveProtocol = if (sampleProtocol != StreamProtocol.UNKNOWN) {
            sampleProtocol
        } else if (binaryContainer.isDirectVideo) {
            StreamProtocol.PROGRESSIVE
        } else {
            StreamProtocol.UNKNOWN
        }

        val mappedMediaType = when (effectiveProtocol) {
            StreamProtocol.HLS -> StreamMediaType.HLS
            StreamProtocol.DASH -> StreamMediaType.DASH
            StreamProtocol.PROGRESSIVE -> StreamMediaType.PROGRESSIVE
            else -> if (binaryContainer.isDirectVideo) StreamMediaType.PROGRESSIVE else StreamMediaType.UNKNOWN
        }

        val evidenceParts = buildList {
            if (hasManifestEvidence) add("manifest_text")
            if (hasMediaMime) add("mime:$contentType")
            if (hasBinaryMagicEvidence) add("magic:${magicContainer.name}")
        }.joinToString("+")

        return ValidationResult.Valid(
            statusCode = code,
            mediaType = mappedMediaType,
            contentType = contentType.ifEmpty { binaryContainer.defaultMime },
            protocol = effectiveProtocol,
            container = binaryContainer,
            validationStatus = ValidationStatus.IDENTIFIED,
            confidence = if (hasManifestEvidence || binaryContainer.isDirectVideo) 0.95f else 0.8f,
            reason = "Teridentifikasi via HTTP $code ($effectiveProtocol / $binaryContainer)",
            sanitizedFinalUrl = sanitizedFinal,
            detectorEvidence = evidenceParts,
            probeDurationMs = probeDurationMs,
            supportedCodecs = supportedCodecs,
            unsupportedCodecs = unsupportedCodecs
        )
    }

    private fun isLoginOrErrorRedirect(initialUrl: String, finalUrl: String): Boolean {
        val initPath = runCatching { URI(initialUrl).path.orEmpty().lowercase(Locale.US) }.getOrDefault("")
        val finalUri = runCatching { URI(finalUrl) }.getOrNull() ?: return false
        val finalPath = (finalUri.path.orEmpty() + "?" + finalUri.query.orEmpty()).lowercase(Locale.US)
        if (initPath == finalUri.path.orEmpty().lowercase(Locale.US)) return false
        val blockedMarkers = listOf("/login", "/signin", "/sign-in", "/auth/", "/sso", "/error", "/404", "/403", "/blocked", "/captcha", "/challenge")
        return blockedMarkers.any { finalPath.contains(it) }
    }

    private fun extractCodecEvidence(bodySnippet: String): Pair<List<String>, List<String>> {
        val codecsMatch = Regex("""CODECS\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(bodySnippet)
            ?: Regex("""codecs\s*=\s*"([^"]+)"""", RegexOption.IGNORE_CASE).find(bodySnippet)
            ?: return emptyList<String>() to emptyList()
        val rawCodecs = codecsMatch.groupValues[1].split(",").map { it.trim() }.filter { it.isNotEmpty() }
        val supported = mutableListOf<String>()
        val unsupported = mutableListOf<String>()
        rawCodecs.forEach { codec ->
            val lower = codec.lowercase(Locale.US)
            if (lower.startsWith("dvh1") || lower.startsWith("dvhe") || lower.startsWith("av01.2")) {
                unsupported.add(codec)
            } else {
                supported.add(codec)
            }
        }
        return supported to unsupported
    }

    /**
     * Memvalidasi objek StreamCandidate secara menyeluruh dengan isolasi origin header.
     */
    suspend fun validateCandidate(candidate: StreamCandidate): StreamCandidate {
        val stage = when (candidate.protocol) {
            StreamProtocol.HLS, StreamProtocol.DASH -> RequestStage.MANIFEST
            else -> RequestStage.SEGMENT
        }
        val headers = candidate.requestPolicy.headersForStage(
            targetUrl = candidate.url,
            stage = stage
        )
        return when (val result = validateStream(
            url = candidate.url,
            headers = headers,
            requestPolicy = candidate.requestPolicy,
            stage = stage
        )) {
            is ValidationResult.Valid -> candidate.copy(
                protocol = if (candidate.protocol == StreamProtocol.UNKNOWN) result.protocol else candidate.protocol,
                container = if (candidate.container == ContainerFormat.UNKNOWN) result.container else candidate.container,
                mimeType = result.contentType.ifBlank { candidate.mimeType },
                validationStatus = result.validationStatus,
                validationReason = result.reason,
                isValidated = true,
                confidence = result.confidence,
                lastStatusCode = result.statusCode,
                probeDurationMs = result.probeDurationMs
            )
            is ValidationResult.Inconclusive -> candidate.copy(
                protocol = if (candidate.protocol == StreamProtocol.UNKNOWN) result.protocolHint else candidate.protocol,
                container = if (candidate.container == ContainerFormat.UNKNOWN) result.containerHint else candidate.container,
                mimeType = result.contentType.ifBlank { candidate.mimeType },
                validationStatus = ValidationStatus.INCONCLUSIVE,
                validationReason = result.reason,
                isValidated = false,
                confidence = result.confidence,
                lastStatusCode = result.statusCode,
                probeDurationMs = result.probeDurationMs
            )
            is ValidationResult.Invalid -> candidate.copy(
                validationStatus = ValidationStatus.REJECTED,
                validationReason = result.reason,
                isValidated = false,
                confidence = 0.1f,
                lastStatusCode = result.statusCode,
                probeDurationMs = result.probeDurationMs
            )
        }
    }
}
