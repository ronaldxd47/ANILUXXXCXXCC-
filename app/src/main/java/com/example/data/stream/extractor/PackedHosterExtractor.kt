package com.example.data.stream.extractor

import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import java.util.Locale

/**
 * Extractor untuk hoster streaming yang menggunakan JavaScript obfuscation (Dean Edwards packer / atob)
 * atau pola JSON player populer (Streamwish, Vidhide, Filemoon, Dood, Mp4upload, Upbolt, Mixdrop, OK.ru, Wibufile, Ondesu).
 */
class PackedHosterExtractor : HosterExtractor {
    override val name: String = "PackedHoster"
    override val priority: Int = 20

    private val hostKeywords = listOf(
        "streamwish", "vidhide", "filemoon", "filelions", "earnvids", "dood", "mp4upload",
        "lulustream", "upbolt", "mixdrop", "ok.ru", "krakenfiles", "pixeldrain",
        "wibufile", "ondesu", "desustream", "filedon", "yourupload", "acefile", "streamtape"
    )

    override fun canHandle(url: String, html: String): Boolean {
        val lower = url.lowercase(Locale.US)
        return hostKeywords.any { lower.contains(it) } ||
            html.contains("eval(function(p,a,c,k,e,d)") ||
            html.contains("atob(") ||
            html.contains("\"hls2\"") ||
            html.contains("\"hls4\"")
    }

    override fun extract(
        pageUrl: String,
        html: String,
        serverName: String,
        requestPolicy: RequestPolicy
    ): List<StreamCandidate> {
        val unpacked = ExtractorUtils.unpackPackedJs(html)
        val atobDecoded = ExtractorUtils.decodeBase64AtObCalls(if (unpacked.isNotEmpty()) "$html\n$unpacked" else html)
        val combined = buildString {
            append(html)
            if (unpacked.isNotEmpty()) append('\n').append(unpacked)
            if (atobDecoded.isNotEmpty()) append('\n').append(atobDecoded)
        }
        val subtitles = ExtractorUtils.extractSubtitles(combined, pageUrl)
        val foundUrls = linkedMapOf<String, String>() // url -> mimeHint

        val directRegex = Regex(
            """(https?(?::|\\u002F|\\/\\/)[^"'<>\s]+?\.(?:m3u8|mp4|mpd|webm|mkv)(?:\?[^"'<>\s]*)?)""",
            RegexOption.IGNORE_CASE
        )
        directRegex.findAll(combined).forEach { match ->
            val resolved = ExtractorUtils.resolveAbsoluteUrl(pageUrl, match.value)
            if (resolved.startsWith("http") && !ExtractorUtils.isAdOrTrackingUrl(resolved)) {
                foundUrls.putIfAbsent(resolved, "")
            }
        }

        // Tangkap properti player JSON/JS populer (file, src, url, hls, hls2, hls3, hls4, mp4, videoUrl, stream)
        val propRegex = Regex(
            """["']?(?:file|src|url|hls\d*|mp4|stream|source|videoUrl)["']?\s*[:=]\s*["']((?:https?:|\\/\\/|/)[^"']+(?:\.(?:m3u8|mp4|mpd|webm|mkv)|/hls/|master|playlist|videoplayback)[^"']*)["']""",
            RegexOption.IGNORE_CASE
        )
        propRegex.findAll(combined).forEach { match ->
            val resolved = ExtractorUtils.resolveAbsoluteUrl(pageUrl, match.groupValues[1])
            if (resolved.startsWith("http") && !ExtractorUtils.isAdOrTrackingUrl(resolved)) {
                val hint = if (match.groupValues[0].contains("hls", ignoreCase = true)) {
                    "application/vnd.apple.mpegurl"
                } else {
                    ""
                }
                foundUrls.putIfAbsent(resolved, hint)
            }
        }

        // Pixeldrain API direct media fallback (`/u/{id}` -> `/api/file/{id}`)
        if (pageUrl.contains("pixeldrain.com/u/", ignoreCase = true)) {
            val fileId = pageUrl.substringAfter("pixeldrain.com/u/").substringBefore("?").substringBefore("/")
            if (fileId.isNotBlank()) {
                foundUrls.putIfAbsent("https://pixeldrain.com/api/file/$fileId", "")
            }
        }

        return foundUrls.map { (mediaUrl, mimeHint) ->
            ExtractorUtils.buildCandidate(
                url = mediaUrl,
                serverName = serverName,
                pageUrl = pageUrl,
                requestPolicy = requestPolicy,
                subtitles = subtitles,
                mimeHint = mimeHint
            )
        }
    }
}
