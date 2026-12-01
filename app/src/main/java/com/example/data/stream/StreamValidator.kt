package com.example.data.stream

import android.util.Log
import com.example.data.stream.detector.ContainerSniffer
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.ValidationStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Service Layer multi-stage validator untuk memverifikasi kelayakan stream media (HLS, DASH, MP4, WebM, MKV).
 * Membedakan status bukti validasi (IDENTIFIED vs REACHABLE vs INCONCLUSIVE vs REJECTED),
 * menyimpan HTTP status aktual (200/206/403/404), dan menggunakan monotonic cache key (URL + header fingerprint).
 */
object StreamValidator {
    private const val TAG = "StreamValidator"
    private const val MAX_PROBE_BYTES = 4096
    private const val VALID_CACHE_TTL_MS = 60_000L
    private const val SHORT_CACHE_TTL_MS = 12_000L
    private const val MAX_CACHE_ENTRIES = 200

    private val probeClient = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .build()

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

    private val validationCache = java.util.concurrent.ConcurrentHashMap<String, CacheEntry>()

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    fun clearCache() {
        validationCache.clear()
    }

    private fun putCacheEntry(cacheKey: String, result: ValidationResult, ttlMs: Long) {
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

    internal fun recordCacheForTest(url: String, headers: Map<String, String>, result: ValidationResult, ttlMs: Long = VALID_CACHE_TTL_MS) {
        putCacheEntry(buildCacheKey(url, headers), result, ttlMs)
    }

    internal fun cacheSizeForTest(): Int = validationCache.size

    sealed class ValidationResult {
        data class Valid(
            val statusCode: Int,
            val mediaType: StreamMediaType,
            val contentType: String,
            val protocol: StreamProtocol = StreamProtocol.UNKNOWN,
            val container: ContainerFormat = ContainerFormat.UNKNOWN,
            val validationStatus: ValidationStatus = ValidationStatus.IDENTIFIED,
            val confidence: Float = 0.9f,
            val reason: String = "Teridentifikasi sebagai media"
        ) : ValidationResult()

        data class Inconclusive(
            val statusCode: Int = 0,
            val reason: String,
            val protocolHint: StreamProtocol = StreamProtocol.UNKNOWN,
            val containerHint: ContainerFormat = ContainerFormat.UNKNOWN,
            val contentType: String = "",
            val confidence: Float = 0.35f
        ) : ValidationResult()

        data class Invalid(
            val statusCode: Int,
            val reason: String,
            val isTokenExpired: Boolean,
            val isDeadLink: Boolean = false,
            val forbiddenReason: ForbiddenReason = ForbiddenReason.NONE
        ) : ValidationResult()
    }

    internal fun buildCacheKey(url: String, headers: Map<String, String>): String {
        val canonicalUrl = url.substringBefore("#").trim()
        val canonicalHeaders = headers.entries
            .filter { (k, v) ->
                v.isNotBlank() && !k.equals("Host", ignoreCase = true) && !k.equals("Content-Length", ignoreCase = true)
            }
            .sortedBy { it.key.lowercase() }
            .joinToString("&") { "${it.key.lowercase()}=${it.value.trim()}" }
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalHeaders.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(16)
        return "$canonicalUrl|$digest"
    }

    /**
     * Memvalidasi stream URL secara asynchronous dengan header khusus.
     */
    suspend fun validateStream(
        url: String,
        headers: Map<String, String> = emptyMap()
    ): ValidationResult = withContext(Dispatchers.IO) {
        if (url.isBlank() || (!url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true))) {
            return@withContext ValidationResult.Invalid(
                statusCode = 0,
                reason = "URL stream tidak valid atau kosong",
                isTokenExpired = false
            )
        }

        val cacheKey = buildCacheKey(url, headers)
        val nowMs = monotonicNowMs()
        val cached = validationCache[cacheKey]
        if (cached != null && nowMs < cached.expiresAtNanoMs) {
            return@withContext cached.result
        }

        try {
            val safeHeaders = headers.filter { (k, _) ->
                !k.equals("Host", ignoreCase = true) &&
                    !k.equals("Content-Length", ignoreCase = true)
            }

            val requestBuilder = Request.Builder()
                .url(url)
                .header("Range", "bytes=0-$MAX_PROBE_BYTES")

            safeHeaders.forEach { (k, v) ->
                if (!k.equals("Range", ignoreCase = true)) {
                    requestBuilder.addHeader(k, v)
                }
            }

            probeClient.newCall(requestBuilder.build()).execute().use { resp ->
                val result = evaluateResponse(url = url, safeHeaders = safeHeaders, resp = resp)
                val ttl = when (result) {
                    is ValidationResult.Valid -> VALID_CACHE_TTL_MS
                    is ValidationResult.Invalid -> if (result.isDeadLink) VALID_CACHE_TTL_MS else SHORT_CACHE_TTL_MS
                    is ValidationResult.Inconclusive -> SHORT_CACHE_TTL_MS
                }
                putCacheEntry(cacheKey, result, ttl)
                return@withContext result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Stream probe error for ${com.example.data.BaseAnimestreamScraper.redactForLog(url)}: ${e.message}")
            val urlProtocol = ProtocolDetector.detect(url, "", "")
            val hintContainer = ContainerSniffer.sniff(byteArrayOf(), url)
            val fallbackRes = if (urlProtocol != StreamProtocol.UNKNOWN && urlProtocol != StreamProtocol.WEB_EMBED) {
                ValidationResult.Inconclusive(
                    statusCode = 0,
                    reason = "Probe jaringan gagal (${e.message ?: "timeout"}), petunjuk ekstensi URL dipertahankan tanpa status tervalidasi",
                    protocolHint = urlProtocol,
                    containerHint = hintContainer,
                    confidence = 0.35f
                )
            } else {
                ValidationResult.Invalid(
                    statusCode = 0,
                    reason = "Probe jaringan gagal: ${e.message}",
                    isTokenExpired = false
                )
            }
            putCacheEntry(cacheKey, fallbackRes, SHORT_CACHE_TTL_MS)
            return@withContext fallbackRes
        }
    }

    internal fun evaluateResponse(
        url: String,
        safeHeaders: Map<String, String>,
        resp: okhttp3.Response
    ): ValidationResult {
        val code = resp.code
        val contentType = resp.header("Content-Type", "")?.lowercase()?.trim() ?: ""
        val finalUrl = resp.request.url.toString()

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
                    ForbiddenReason.UNKNOWN_403 to "Server menolak akses langsung (HTTP $code; kemungkinan butuh header/cookie/token sesi)"
            }

            Log.w(TAG, "Probe HTTP $code on stream: ${com.example.data.BaseAnimestreamScraper.redactForLog(url)} -> $reasonText")
            return ValidationResult.Invalid(
                statusCode = code,
                reason = reasonText,
                isTokenExpired = (forbiddenReason == ForbiddenReason.TOKEN_EXPIRED),
                forbiddenReason = forbiddenReason
            )
        }

        if (code == 404 || code == 410) {
            Log.w(TAG, "Probe HTTP $code on stream: ${com.example.data.BaseAnimestreamScraper.redactForLog(url)} (dead stream link)")
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Stream tidak ditemukan di server (HTTP $code)",
                isTokenExpired = false,
                isDeadLink = true
            )
        }

        if (code == 429) {
            return ValidationResult.Invalid(
                statusCode = 429,
                reason = "Terlalu banyak permintaan (HTTP 429 Rate Limit)",
                isTokenExpired = false
            )
        }

        if (code !in 200..299 && code != 206) {
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Server mengembalikan kode error HTTP $code",
                isTokenExpired = false,
                isDeadLink = code in 400..499
            )
        }

        if (code == 204) {
            return ValidationResult.Invalid(
                statusCode = 204,
                reason = "Server mengembalikan HTTP 204 No Content (body kosong)",
                isTokenExpired = false,
                isDeadLink = false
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
            return ValidationResult.Inconclusive(
                statusCode = code,
                reason = "Respons HTTP $code tidak memiliki isi body untuk verifikasi format",
                protocolHint = ProtocolDetector.detect(finalUrl, contentType, ""),
                containerHint = ContainerFormat.UNKNOWN,
                contentType = contentType,
                confidence = 0.25f
            )
        }

        val bodySnippet = String(bodyBytes, Charsets.UTF_8).take(2048)

        if (bodySnippet.contains("<!DOCTYPE html", ignoreCase = true) ||
            bodySnippet.contains("<html", ignoreCase = true) ||
            contentType.contains("text/html")
        ) {
            Log.w(TAG, "Candidate stream returned HTML web page instead of media: ${com.example.data.BaseAnimestreamScraper.redactForLog(url)}")
            return ValidationResult.Invalid(
                statusCode = code,
                reason = "Server mengembalikan halaman web HTML, bukan stream media",
                isTokenExpired = false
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

        if (!hasManifestEvidence && !hasMediaMime && !hasBinaryMagicEvidence) {
            return ValidationResult.Inconclusive(
                statusCode = code,
                reason = "Respons HTTP $code ($contentType) belum cukup membuktikan format stream media",
                protocolHint = sampleProtocol,
                containerHint = binaryContainer,
                contentType = contentType,
                confidence = 0.35f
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

        return ValidationResult.Valid(
            statusCode = code,
            mediaType = mappedMediaType,
            contentType = contentType.ifEmpty { binaryContainer.defaultMime },
            protocol = effectiveProtocol,
            container = binaryContainer,
            validationStatus = ValidationStatus.IDENTIFIED,
            confidence = if (hasManifestEvidence || binaryContainer.isDirectVideo) 0.95f else 0.8f,
            reason = "Teridentifikasi via HTTP $code ($effectiveProtocol / $binaryContainer)"
        )
    }

    /**
     * Memvalidasi objek StreamCandidate secara menyeluruh dengan isolasi origin header.
     */
    suspend fun validateCandidate(candidate: StreamCandidate): StreamCandidate {
        val headers = candidate.requestPolicy.headersForRequest(
            targetUrl = candidate.url,
            isManifest = candidate.protocol == StreamProtocol.HLS || candidate.protocol == StreamProtocol.DASH
        )
        return when (val result = validateStream(candidate.url, headers)) {
            is ValidationResult.Valid -> candidate.copy(
                protocol = if (candidate.protocol == StreamProtocol.UNKNOWN) result.protocol else candidate.protocol,
                container = if (candidate.container == ContainerFormat.UNKNOWN) result.container else candidate.container,
                mimeType = result.contentType.ifBlank { candidate.mimeType },
                validationStatus = result.validationStatus,
                validationReason = result.reason,
                isValidated = true,
                confidence = result.confidence,
                lastStatusCode = result.statusCode
            )
            is ValidationResult.Inconclusive -> candidate.copy(
                protocol = if (candidate.protocol == StreamProtocol.UNKNOWN) result.protocolHint else candidate.protocol,
                container = if (candidate.container == ContainerFormat.UNKNOWN) result.containerHint else candidate.container,
                mimeType = result.contentType.ifBlank { candidate.mimeType },
                validationStatus = ValidationStatus.INCONCLUSIVE,
                validationReason = result.reason,
                isValidated = false,
                confidence = result.confidence,
                lastStatusCode = result.statusCode
            )
            is ValidationResult.Invalid -> candidate.copy(
                validationStatus = ValidationStatus.REJECTED,
                validationReason = result.reason,
                isValidated = false,
                confidence = 0.1f,
                lastStatusCode = result.statusCode
            )
        }
    }
}
