package com.example.data.stream.extractor

import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.QualityInfo
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import org.json.JSONObject
import java.util.Locale
import java.util.regex.Pattern

/**
 * Extractor khusus untuk player Blogger / Blogspot (VIDEO_CONFIG streams).
 */
class BloggerExtractor : HosterExtractor {
    override val name: String = "Blogger"
    override val priority: Int = 10

    override fun canHandle(url: String, html: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return lower.contains("blogger.com") ||
            lower.contains("blogspot.com") ||
            html.contains("VIDEO_CONFIG")
    }

    override fun extract(
        pageUrl: String,
        html: String,
        serverName: String,
        requestPolicy: RequestPolicy
    ): List<StreamCandidate> {
        val results = mutableListOf<StreamCandidate>()
        try {
            val jsonString = extractVideoConfigJson(html) ?: return emptyList()
            val json = JSONObject(jsonString)
            val streams = json.optJSONArray("streams") ?: return emptyList()
            val subtitles = ExtractorUtils.extractSubtitles(html, pageUrl)

            val parsed = mutableListOf<Pair<Int, String>>()
            for (i in 0 until streams.length()) {
                val streamObj = streams.optJSONObject(i) ?: continue
                val playUrl = ExtractorUtils.unescapeUrl(streamObj.optString("play_url", ""))
                val formatId = streamObj.optInt("format_id", 0)
                if (playUrl.isNotEmpty()) {
                    parsed.add(formatId to playUrl)
                }
            }

            parsed.sortedByDescending { it.first }.forEach { (formatId, rawPlayUrl) ->
                val fullUrl = ExtractorUtils.resolveAbsoluteUrl(pageUrl, rawPlayUrl)
                if (fullUrl.startsWith("http")) {
                    val qualityLabel = when (formatId) {
                        37 -> "1080p"
                        22 -> "720p"
                        59 -> "480p"
                        18 -> "360p"
                        else -> "Auto"
                    }
                    // CDN Blogger (googlevideo.com) tidak memerlukan header Referer/Origin embed blogger.com
                    val bloggerPolicy = if (fullUrl.contains("googlevideo.com", ignoreCase = true)) {
                        RequestPolicy(
                            userAgent = requestPolicy.userAgent
                        )
                    } else {
                        requestPolicy
                    }
                    results.add(
                        StreamCandidate(
                            url = fullUrl,
                            protocol = ProtocolDetector.detect(fullUrl, "", ""),
                            requestPolicy = bloggerPolicy,
                            quality = QualityInfo(label = qualityLabel),
                            subtitles = subtitles,
                            isDirectVideo = true,
                            providerName = serverName,
                            originalPageUrl = pageUrl
                        )
                    )
                }
            }
        } catch (_: Exception) {
        }
        return results
    }

    private fun extractVideoConfigJson(html: String): String? {
        val anchorPattern = Pattern.compile("var\\s+VIDEO_CONFIG\\s*=\\s*\\{")
        val matcher = anchorPattern.matcher(html)
        if (!matcher.find()) return null

        val startIndex = matcher.end() - 1
        var depth = 0
        var inString = false
        var escaped = false

        for (i in startIndex until html.length) {
            val ch = html[i]
            if (escaped) {
                escaped = false
                continue
            }
            if (ch == '\\' && inString) {
                escaped = true
                continue
            }
            if (ch == '"') {
                inString = !inString
                continue
            }
            if (!inString) {
                when (ch) {
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            return html.substring(startIndex, i + 1)
                        }
                    }
                }
            }
        }
        return null
    }
}
