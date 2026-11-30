package com.example.data.stream.model

import java.net.URI
import java.security.MessageDigest

/**
 * Kebijakan header jaringan granular per tahap request (manifest, media segment, encryption key, dan subtitle).
 * Menyediakan isolasi credential per origin, pemilihan header per jenis resource, serta sanitasi logging.
 */
data class RequestPolicy(
    val manifestHeaders: Map<String, String> = emptyMap(),
    val segmentHeaders: Map<String, String> = emptyMap(),
    val keyHeaders: Map<String, String> = emptyMap(),
    val subtitleHeaders: Map<String, String> = emptyMap(),
    val referer: String? = null,
    val origin: String? = null,
    val cookie: String? = null,
    val userAgent: String? = null,
    val allowedCredentialHosts: Set<String> = emptySet()
) {
    /**
     * Menggabungkan seluruh header default manifest yang aman untuk probe awal atau MediaSource default.
     */
    fun toSafeHeaderMap(): Map<String, String> = buildHeadersFrom(
        stageHeaders = manifestHeaders,
        includeCredentials = true
    )

    /**
     * Memilih header yang tepat berdasarkan target URL & jenis resource (manifest, segment, key, subtitle)
     * sekaligus membatasi header sensitif (Cookie / Authorization) hanya ke host yang diizinkan.
     */
    fun headersForRequest(
        targetUrl: String,
        isSubtitle: Boolean = false,
        isKey: Boolean = false,
        isManifest: Boolean = false
    ): Map<String, String> {
        val stageHeaders = when {
            isSubtitle -> subtitleHeaders
            isKey -> keyHeaders
            isManifest -> manifestHeaders
            else -> segmentHeaders
        }
        val allowCredentials = !isSubtitle && isCredentialAllowedForUrl(targetUrl)
        return buildHeadersFrom(
            stageHeaders = stageHeaders,
            includeCredentials = allowCredentials
        )
    }

    /**
     * Memeriksa apakah target URL berada dalam origin/host yang diizinkan menerima Cookie/Authorization.
     */
    fun isCredentialAllowedForUrl(targetUrl: String): Boolean {
        val targetHost = extractHost(targetUrl) ?: return false
        val allowSet = effectiveAllowedHosts()
        if (allowSet.isEmpty()) return false
        return allowSet.any { allowed ->
            targetHost.equals(allowed, ignoreCase = true) ||
                targetHost.endsWith(".$allowed", ignoreCase = true)
        }
    }

    private fun effectiveAllowedHosts(): Set<String> {
        if (allowedCredentialHosts.isNotEmpty()) return allowedCredentialHosts
        val derived = linkedSetOf<String>()
        referer?.let { extractHost(it) }?.let { derived.add(it) }
        origin?.let { extractHost(it) }?.let { derived.add(it) }
        return derived
    }

    private fun buildHeadersFrom(
        stageHeaders: Map<String, String>,
        includeCredentials: Boolean
    ): Map<String, String> {
        val map = linkedMapOf<String, String>()
        map["Accept"] = "*/*"

        stageHeaders.forEach { (k, v) ->
            if (!isSafeHeaderKey(k)) return@forEach
            if (!includeCredentials && isCredentialHeader(k)) return@forEach
            if (v.isNotBlank()) map[k] = v
        }

        referer?.takeIf { it.isNotBlank() }?.let { if (!map.containsKey("Referer")) map["Referer"] = it }
        origin?.takeIf { it.isNotBlank() }?.let { if (!map.containsKey("Origin")) map["Origin"] = it }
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
            manifestHeaders.toSortedMap().forEach { (k, v) -> append("m:").append(k).append('=').append(v).append(';') }
            segmentHeaders.toSortedMap().forEach { (k, v) -> append("s:").append(k).append('=').append(v).append(';') }
            keyHeaders.toSortedMap().forEach { (k, v) -> append("k:").append(k).append('=').append(v).append(';') }
            subtitleHeaders.toSortedMap().forEach { (k, v) -> append("sub:").append(k).append('=').append(v).append(';') }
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
