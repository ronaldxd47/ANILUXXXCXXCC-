package com.example.data.stream.extractor

import android.net.Uri
import android.util.Base64
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.SubtitleTrack
import org.jsoup.Jsoup
import java.net.URI
import java.util.Locale
import java.util.regex.Pattern

/**
 * Kontrak modular extractor hoster video (terinspirasi pola plugin video extractor Mangayomi).
 * Memisahkan logika parsing spesifik per penyedia agar mudah ditambah, diuji, dan dipelihara.
 */
interface HosterExtractor {
    val name: String
    val priority: Int get() = 100

    fun canHandle(url: String, html: String = ""): Boolean

    fun extract(
        pageUrl: String,
        html: String,
        serverName: String,
        requestPolicy: RequestPolicy
    ): List<StreamCandidate>
}

object ExtractorUtils {
    private val AD_DOMAINS = listOf(
        "googleads", "analytics", "doubleclick", "googlesyndication", "popads", "adservice"
    )

    fun isAdOrTrackingUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return AD_DOMAINS.any { lower.contains(it) }
    }

    fun unescapeUrl(raw: String): String {
        return raw.trim()
            .replace("\\u0026", "&")
            .replace("\\u002F", "/", ignoreCase = true)
            .replace("\\u003D", "=", ignoreCase = true)
            .replace("\\u003F", "?", ignoreCase = true)
            .replace("\\u0025", "%", ignoreCase = true)
            .replace("\\/", "/")
            .replace("&amp;", "&")
            .replace("&quot;", "\"")
    }

    fun resolveAbsoluteUrl(baseUrl: String, candidate: String): String {
        val clean = unescapeUrl(candidate)
        if (clean.isEmpty()) return ""
        if (clean.startsWith("//")) return "https:$clean"
        if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
            return clean
        }

        return try {
            URI(baseUrl).resolve(clean).toString()
        } catch (_: Exception) {
            try {
                val uri = Uri.parse(baseUrl)
                val origin = if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else ""
                if (clean.startsWith("/") && origin.isNotEmpty()) "$origin$clean" else clean
            } catch (_: Exception) {
                clean
            }
        }
    }

    /**
     * Mendekode pemanggilan `atob("...")` yang sering dipakai embed Indonesia (Samehadaku / Wibufile / Ondesu).
     */
    fun decodeBase64AtObCalls(html: String): String {
        val atobRegex = Regex("""atob\s*\(\s*["']([A-Za-z0-9+/=_-]{12,})["']\s*\)""")
        val sb = StringBuilder()
        atobRegex.findAll(html).forEach { match ->
            val encoded = match.groupValues[1]
            runCatching {
                val decoded = String(Base64.decode(encoded, Base64.DEFAULT), Charsets.UTF_8)
                if (decoded.contains("http") || decoded.contains(".m3u8") || decoded.contains(".mp4") || decoded.contains("<")) {
                    sb.append(decoded).append('\n')
                }
            }
        }
        return sb.toString()
    }

    fun unpackPackedJs(html: String): String {
        val packedPattern = Pattern.compile(
            "eval\\(function\\(p,a,c,k,e,d\\).*?\\}\\('((?:[^'\\\\]|\\\\.)*)'\\s*,\\s*(\\d+)\\s*,\\s*(\\d+)\\s*,\\s*'([^']+)'\\.split\\('\\|'\\)",
            Pattern.DOTALL
        )

        fun unpackSinglePass(source: String): String {
            val matcher = packedPattern.matcher(source)
            val results = StringBuilder()
            while (matcher.find()) {
                try {
                    val rawP = matcher.group(1) ?: continue
                    val p = rawP.replace("\\'", "'").replace("\\\\", "\\")
                    val a = matcher.group(2)?.toIntOrNull() ?: 62
                    val k = matcher.group(4)?.split("|") ?: continue

                    var unpacked = p
                    for (i in (k.size - 1) downTo 0) {
                        val word = k[i]
                        if (word.isNotEmpty()) {
                            val token = toRadix(i, a)
                            unpacked = unpacked.replace(Regex("\\b$token\\b"), Regex.escapeReplacement(word))
                        }
                    }
                    results.append(unpacked).append("\n")
                } catch (_: Exception) {
                }
            }
            return results.toString()
        }

        val collected = StringBuilder()
        var current = html
        repeat(3) {
            val pass = unpackSinglePass(current)
            if (pass.isBlank()) return@repeat
            collected.append(pass).append('\n')
            current = pass
        }
        return collected.toString()
    }

    /**
     * Mengekstrak subtitle eksternal (.vtt, .srt, .ass) dari HTML5 <track> tag
     * maupun konfigurasi JSON player (JWPlayer/Plyr/ArtPlayer).
     */
    fun extractSubtitles(html: String, baseUrl: String): List<SubtitleTrack> {
        val found = linkedMapOf<String, SubtitleTrack>()

        // 1. HTML5 <track kind="subtitles|captions" src="...">
        try {
            val doc = Jsoup.parse(html, baseUrl)
            doc.select("track[src]").forEach { el ->
                val rawSrc = el.attr("src").trim()
                val kind = el.attr("kind").lowercase(Locale.US)
                if (rawSrc.isNotEmpty() && (kind.isEmpty() || kind == "subtitles" || kind == "captions")) {
                    val fullUrl = resolveAbsoluteUrl(baseUrl, rawSrc)
                    if (fullUrl.startsWith("http")) {
                        val label = el.attr("label").ifBlank { el.attr("srclang").uppercase(Locale.US).ifBlank { "Subtitle" } }
                        val lang = el.attr("srclang").ifBlank { guessLangCode(label) }
                        found[fullUrl] = SubtitleTrack(
                            url = fullUrl,
                            label = label,
                            language = lang,
                            mimeType = inferSubtitleMime(fullUrl)
                        )
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2. Regex JSON tracks/subtitles: "file":"https://.../sub.vtt" atau "src":".../sub.srt"
        val subRegex = Regex(
            """(https?(?::|\\/\\/)[^"'<>\s]+?\.(?:vtt|srt|ass|ssa)(?:\?[^"'<>\s]*)?)""",
            RegexOption.IGNORE_CASE
        )
        for (match in subRegex.findAll(html)) {
            val fullUrl = resolveAbsoluteUrl(baseUrl, match.value)
            if (fullUrl.startsWith("http") && !found.containsKey(fullUrl)) {
                val lang = guessLangCode(fullUrl)
                val label = when (lang) {
                    "id" -> "Indonesia"
                    "en" -> "English"
                    else -> "Subtitle"
                }
                found[fullUrl] = SubtitleTrack(
                    url = fullUrl,
                    label = label,
                    language = lang,
                    mimeType = inferSubtitleMime(fullUrl)
                )
            }
        }

        return found.values.toList()
    }

    fun inferSubtitleMime(url: String): String {
        val lower = url.lowercase(Locale.US)
        return when {
            lower.contains(".vtt") -> "text/vtt"
            lower.contains(".srt") -> "application/x-subrip"
            lower.contains(".ass") || lower.contains(".ssa") -> "text/x-ssa"
            else -> "text/vtt"
        }
    }

    private fun guessLangCode(text: String): String {
        val lower = text.lowercase(Locale.US)
        return when {
            lower.contains("indo") || lower.contains("_id") || lower.contains("-id") || lower == "id" -> "id"
            lower.contains("eng") || lower.contains("_en") || lower.contains("-en") || lower == "en" -> "en"
            else -> "id"
        }
    }

    fun buildCandidate(
        url: String,
        serverName: String,
        pageUrl: String,
        requestPolicy: RequestPolicy,
        subtitles: List<SubtitleTrack>,
        mimeHint: String = ""
    ): StreamCandidate {
        val protocol = ProtocolDetector.detect(url, mimeHint, "")
        val lowerMediaUrl = url.lowercase(Locale.US)
        val effectivePolicy = if (lowerMediaUrl.contains("googlevideo.com")) {
            requestPolicy
        } else {
            val currentRef = requestPolicy.referer.orEmpty()
            val pageHost = RequestPolicy.extractHost(pageUrl).orEmpty()
            val refHost = RequestPolicy.extractHost(currentRef).orEmpty()
            if (currentRef.isBlank() || (pageHost.isNotEmpty() && refHost != pageHost)) {
                requestPolicy.copy(referer = pageUrl)
            } else {
                requestPolicy
            }
        }
        return StreamCandidate(
            url = url,
            protocol = protocol,
            mimeType = mimeHint.ifEmpty { null },
            requestPolicy = effectivePolicy,
            subtitles = subtitles,
            isDirectVideo = true,
            providerName = serverName,
            originalPageUrl = pageUrl
        )
    }

    private fun toRadix(num: Int, radix: Int): String {
        val alphabet = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
        if (num == 0) return "0"
        var n = num
        val sb = StringBuilder()
        while (n > 0) {
            sb.append(alphabet[n % radix])
            n /= radix
        }
        return sb.reverse().toString()
    }
}
