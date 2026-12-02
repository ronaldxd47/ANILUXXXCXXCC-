package com.example.data.stream.model

import java.net.URI
import java.security.MessageDigest

/**
 * Tahap permintaan HTTP dalam pipeline resolusi & pemutaran media.
 */
enum class RequestStage {
    MANIFEST,
    SEGMENT,
    KEY,
    SUBTITLE,
    IFRAME,
    API
}

/**
 * Kebijakan header jaringan granular per tahap request
 * (manifest, media segment, encryption key, subtitle, iframe, dan API).
 * Menyediakan isolasi credential, Origin, dan Referer lintas domain, serta sanitasi logging.
 */
data class RequestPolicy(
    val manifestHeaders: Map<String, String> = emptyMap(),
    val segmentHeaders: Map<String, String> = emptyMap(),
    val keyHeaders: Map<String, String> = emptyMap(),
    val subtitleHeaders: Map<String, String> = emptyMap(),
    val iframeHeaders: Map<String, String> = emptyMap(),
    val apiHeaders: Map<String, String> = emptyMap(),
    val referer: String? = null,
    val origin: String? = null,
    val cookie: String? = null,
    val userAgent: String? = null,
    val allowedCredentialHosts: Set<String> = emptySet(),
    val allowedRefererHosts: Set<String> = emptySet()
) {
    /**
     * Menggabungkan seluruh header default manifest yang aman untuk probe awal atau MediaSource default.
     */
    fun toSafeHeaderMap(): Map<String, String> = buildHeadersFrom(
        stageHeaders = manifestHeaders,
        includeCredentials = true,
        includeOrigin = true,
        includeReferer = true
    )

    /**
     * Memilih header yang tepat berdasarkan target URL & [RequestStage]
     * sekaligus membatasi header sensitif (Cookie / Authorization / Origin / Referer) lintas domain.
     */
    fun headersForStage(
        targetUrl: String,
        stage: RequestStage
    ): Map<String, String> {
        val stageHeaders = when (stage) {
            RequestStage.SUBTITLE -> subtitleHeaders
            RequestStage.KEY -> keyHeaders
            RequestStage.MANIFEST -> manifestHeaders
            RequestStage.IFRAME -> iframeHeaders.ifEmpty { manifestHeaders }
            RequestStage.API -> apiHeaders.ifEmpty { manifestHeaders }
            RequestStage.SEGMENT -> segmentHeaders
        }
        val isSubtitle = stage == RequestStage.SUBTITLE
        val sameHostOrAllowedCred = isCredentialAllowedForUrl(targetUrl)
        val allowCredentials = !isSubtitle && sameHostOrAllowedCred
        val allowOrigin = !isSubtitle && (sameHostOrAllowedCred || isSameOriginAs(origin, targetUrl))
        val allowReferer = if (isSubtitle) {
            sameHostOrAllowedCred
        } else {
            isRefererAllowedForUrl(targetUrl)
        }
        return buildHeadersFrom(
            stageHeaders = stageHeaders,
            includeCredentials = allowCredentials,
            includeOrigin = allowOrigin,
            includeReferer = allowReferer
        )
    }

    /**
     * Overload kompatibel untuk memfilter header berdasarkan target URL & flags resource.
     */
    fun headersForRequest(
        targetUrl: String,
        isSubtitle: Boolean = false,
        isKey: Boolean = false,
        isManifest: Boolean = false
    ): Map<String, String> {
        val stage = when {
            isSubtitle -> RequestStage.SUBTITLE
            isKey -> RequestStage.KEY
            isManifest -> RequestStage.MANIFEST
            else -> RequestStage.SEGMENT
        }
        return headersForStage(targetUrl, stage)
    }

    /**
     * Memeriksa apakah target URL berada dalam origin/host yang diizinkan menerima Cookie/Authorization.
     */
    fun isCredentialAllowedForUrl(targetUrl: String): Boolean {
        val targetHost = extractHost(targetUrl) ?: return false
        val allowSet = effectiveAllowedHosts()
        if (allowSet.isEmpty()) return false
        return matchesAnyHost(targetHost, allowSet)
    }

    /**
     * Memeriksa apakah target URL diizinkan menerima header Referer dari sesi saat ini.
     * Bila [allowedRefererHosts] kosong, media request diizinkan membawa referer embed;
     * bila terisi, referer hanya dikirim ke host yang terdaftar atau host credential yang sah.
     */
    fun isRefererAllowedForUrl(targetUrl: String): Boolean {
        if (allowedRefererHosts.isEmpty()) return true
        val targetHost = extractHost(targetUrl) ?: return false
        return matchesAnyHost(targetHost, allowedRefererHosts) ||
            matchesAnyHost(targetHost, effectiveAllowedHosts())
    }

    private fun effectiveAllowedHosts(): Set<String> {
        if (allowedCredentialHosts.isNotEmpty()) return allowedCredentialHosts
        val derived = linkedSetOf<String>()
        referer?.let { extractHost(it) }?.let { derived.add(it) }
        origin?.let { extractHost(it) }?.let { derived.add(it) }
        return derived
    }

    private fun matchesAnyHost(targetHost: String, hosts: Set<String>): Boolean {
        return hosts.any { allowed ->
            val clean = allowed.lowercase().trim()
            clean.isNotEmpty() && (
                targetHost.equals(clean, ignoreCase = true) ||
                    targetHost.endsWith(".$clean", ignoreCase = true)
                )
        }
    }

    private fun isSameOriginAs(originUrl: String?, targetUrl: String): Boolean {
        if (originUrl.isNullOrBlank()) return false
        return try {
            val o = URI(originUrl.trim())
            val t = URI(targetUrl.trim())
            o.scheme.equals(t.scheme, ignoreCase = true) &&
                o.host.equals(t.host, ignoreCase = true) &&
                effectivePort(o) == effectivePort(t)
        } catch (_: Exception) {
            false
        }
    }

    private fun effectivePort(uri: URI): Int = when {
        uri.port > 0 -> uri.port
        uri.scheme.equals("https", ignoreCase = true) -> 443
        uri.scheme.equals("http", ignoreCase = true) -> 80
        else -> -1
    }

    private fun buildHeadersFrom(
        stageHeaders: Map<String, String>,
        includeCredentials: Boolean,
        includeOrigin: Boolean,
        includeReferer: Boolean
    ): Map<String, String> {
        val map = linkedMapOf<String, String>()
        map["Accept"] = "*/*"

        stageHeaders.forEach { (k, v) ->
            if (!isSafeHeaderKey(k)) return@forEach
            if (!includeCredentials && isCredentialHeader(k)) return@forEach
            if (!includeOrigin && k.equals("Origin", ignoreCase = true)) return@forEach
            if (!includeReferer && k.equals("Referer", ignoreCase = true)) return@forEach
            if (v.isNotBlank()) map[k] = v
        }

        if (includeReferer) {
            referer?.takeIf { it.isNotBlank() }?.let { if (!map.containsKey("Referer")) map["Referer"] = it }
        } else {
            map.keys.removeAll { it.equals("Referer", ignoreCase = true) }
        }

        if (includeOrigin) {
            origin?.takeIf { it.isNotBlank() }?.let { if (!map.containsKey("Origin")) map["Origin"] = it }
        } else {
            map.keys.removeAll { it.equals("Origin", ignoreCase = true) }
        }

        userAgent?.takeIf { it.isNotBlank() }?.let { if (!map.containsKey("User-Agent")) map["User-Agent"] = it }

        if (includeCredentials) {
            cookie?.takeIf { it.isNotBlank() }?.let { if (!map.containsKey("Cookie")) map["Cookie"] = it }
        } else {
            map.keys.removeAll { isCredentialHeader(it) }
        }

        return map
    }

    /**
     * Menghasilkan fingerprint SHA-256 dari konteks header untuk cache key & deduplikasi
     * tanpa menyimpan nilai Cookie/Authorization mentah.
     */
    fun contextFingerprint(): String {
        val canonical = buildString {
            append("ref=").append(referer.orEmpty()).append(';')
            append("org=").append(origin.orEmpty()).append(';')
            append("ua=").append(userAgent.orEmpty()).append(';')
            append("ck=").append(cookie.orEmpty()).append(';')
            append("ach=").append(allowedCredentialHosts.sorted().joinToString(",")).append(';')
            append("arh=").append(allowedRefererHosts.sorted().joinToString(",")).append(';')
            manifestHeaders.toSortedMap().forEach { (k, v) -> append("m:").append(k).append('=').append(v).append(';') }
            segmentHeaders.toSortedMap().forEach { (k, v) -> append("s:").append(k).append('=').append(v).append(';') }
            keyHeaders.toSortedMap().forEach { (k, v) -> append("k:").append(k).append('=').append(v).append(';') }
            subtitleHeaders.toSortedMap().forEach { (k, v) -> append("sub:").append(k).append('=').append(v).append(';') }
            iframeHeaders.toSortedMap().forEach { (k, v) -> append("if:").append(k).append('=').append(v).append(';') }
            apiHeaders.toSortedMap().forEach { (k, v) -> append("api:").append(k).append('=').append(v).append(';') }
        }
        val digest = MessageDigest.getInstance("SHA-256").digest(canonical.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }.take(16)
    }

    /**
     * Menghasilkan representasi header yang disamarkan (redacted) untuk keperluan logging diagnostik tanpa membocorkan token.
     */
    fun toRedactedString(): String {
        val safe = toSafeHeaderMap().mapValues { (k, v) ->
            if (isCredentialHeader(k) ||
                k.contains("token", ignoreCase = true)
            ) {
                "[REDACTED_SECRET]"
            } else {
                v
            }
        }
        return safe.toString()
    }

    companion object {
        fun fromMap(headers: Map<String, String>, sourcePage: String? = null): RequestPolicy {
            val referer = headers["Referer"] ?: headers["referer"] ?: sourcePage
            val origin = headers["Origin"] ?: headers["origin"]
            val cookie = headers["Cookie"] ?: headers["cookie"]
            val userAgent = headers["User-Agent"] ?: headers["user-agent"]
            val allowedHosts = linkedSetOf<String>()
            sourcePage?.let { extractHost(it) }?.let { allowedHosts.add(it) }
            referer?.let { extractHost(it) }?.let { allowedHosts.add(it) }
            origin?.let { extractHost(it) }?.let { allowedHosts.add(it) }

            return RequestPolicy(
                manifestHeaders = headers,
                segmentHeaders = headers,
                keyHeaders = headers,
                subtitleHeaders = emptyMap(),
                iframeHeaders = headers,
                apiHeaders = headers,
                referer = referer,
                origin = origin,
                cookie = cookie,
                userAgent = userAgent,
                allowedCredentialHosts = allowedHosts
            )
        }

        fun extractHost(url: String): String? {
            if (url.isBlank()) return null
            return try {
                URI(url.trim()).host?.lowercase()
            } catch (_: Exception) {
                null
            }
        }

        private fun isCredentialHeader(key: String): Boolean {
            val lower = key.lowercase().trim()
            return lower == "cookie" || lower == "authorization" || lower == "proxy-authorization"
        }

        private fun isSafeHeaderKey(key: String): Boolean {
            val lower = key.lowercase().trim()
            return lower.isNotEmpty() &&
                !lower.startsWith("sec-fetch-") &&
                lower != "host" &&
                lower != "content-length"
        }
    }
}
