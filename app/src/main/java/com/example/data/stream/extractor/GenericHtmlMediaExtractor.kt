package com.example.data.stream.extractor

import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import org.jsoup.Jsoup

/**
 * Extractor generik untuk halaman HTML5 (<video>, <source>), konfigurasi player JWPlayer/Plyr/ArtPlayer,
 * serta tautan media absolut (.m3u8, .mpd, .mp4, .webm, .mkv) beserta subtitle eksternalnya.
 */
class GenericHtmlMediaExtractor : HosterExtractor {
    override val name: String = "GenericHtml"
    override val priority: Int = 100

    override fun canHandle(url: String, html: String): Boolean = html.isNotBlank()

    override fun extract(
        pageUrl: String,
        html: String,
        serverName: String,
        requestPolicy: RequestPolicy
    ): List<StreamCandidate> {
        val candidates = mutableListOf<StreamCandidate>()
        val seenUrls = hashSetOf<String>()
        val decoded = ExtractorUtils.decodeBase64AtObCalls(html)
        val combinedHtml = if (decoded.isNotEmpty()) "$html\n$decoded" else html
        val subtitles = ExtractorUtils.extractSubtitles(combinedHtml, pageUrl)

        fun addIfNew(url: String, mimeHint: String = "") {
            if (url.startsWith("http") && !ExtractorUtils.isAdOrTrackingUrl(url) && seenUrls.add(url)) {
                candidates.add(
                    ExtractorUtils.buildCandidate(
                        url = url,
                        serverName = serverName,
                        pageUrl = pageUrl,
                        requestPolicy = requestPolicy,
                        subtitles = subtitles,
                        mimeHint = mimeHint
                    )
                )
            }
        }

        // 1. Tag HTML5 <video> / <source>
        try {
            val doc = Jsoup.parse(combinedHtml, pageUrl)
            doc.select("video source, video").forEach { videoEl ->
                val src = videoEl.attr("src").trim().ifEmpty { videoEl.attr("data-src").trim() }
                if (src.isNotEmpty() && !src.startsWith("blob:")) {
                    addIfNew(ExtractorUtils.resolveAbsoluteUrl(pageUrl, src), videoEl.attr("type"))
                }
            }
        } catch (_: Exception) {
        }

        // 2. Tautan langsung (.m3u8, .mpd, .mp4, .webm, .mkv) termasuk unicode-escaped JSON
        val directRegex = Regex(
            """(https?(?::|\\/\\/|\\u002F\\u002F)[^"'<>\s]+?\.(?:m3u8|mp4|mpd|webm|mkv)(?:\?[^"'<>\s]*)?)""",
            RegexOption.IGNORE_CASE
        )
        directRegex.findAll(combinedHtml).forEach { match ->
            addIfNew(ExtractorUtils.resolveAbsoluteUrl(pageUrl, match.value))
        }

        // 3. Properti JS player (file / src / url / source)
        val fileRegex = Regex(
            """["']?(?:file|src|url|source)["']?\s*[:=]\s*["']([^"']+\.(?:m3u8|mp4|mpd|webm|mkv)[^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        fileRegex.findAll(combinedHtml).forEach { match ->
            addIfNew(ExtractorUtils.resolveAbsoluteUrl(pageUrl, match.groupValues[1]))
        }

        return candidates
    }
}
