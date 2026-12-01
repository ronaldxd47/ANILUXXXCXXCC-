package com.example.data.stream.extractor

import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.QualityInfo
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import org.json.JSONObject
import org.jsoup.Jsoup

/**
 * Extractor modular untuk hoster OK.ru (`ok.ru/videoembed/...`).
 * Membedah payload JSON `data-options` -> `flashvars.metadata` yang ter-escape HTML
 * untuk mengekstrak `hlsManifestUrl`, `ondemandHls`, serta daftar MP4 per kualitas.
 */
class OkRuExtractor : HosterExtractor {
    override val name: String = "OkRu"
    override val priority: Int = 15

    override fun canHandle(url: String, html: String): Boolean {
        val lower = url.lowercase()
        return lower.contains("ok.ru") ||
            lower.contains("odnoklassniki.ru") ||
            html.contains("OKVideo") ||
            html.contains("hlsManifestUrl")
    }

    override fun extract(
        pageUrl: String,
        html: String,
        serverName: String,
        requestPolicy: RequestPolicy
    ): List<StreamCandidate> {
        if (html.isBlank()) return emptyList()
        val results = mutableListOf<StreamCandidate>()
        val seen = hashSetOf<String>()

        fun addCandidate(rawUrl: String, qualityLabel: String, protocolHint: StreamProtocol) {
            val unescaped = unescapeJsonUrl(rawUrl)
            val resolved = ExtractorUtils.resolveAbsoluteUrl(pageUrl, unescaped)
            if (!resolved.startsWith("http") || ExtractorUtils.isAdOrTrackingUrl(resolved)) return
            if (!seen.add(resolved)) return

            val detected = ProtocolDetector.detect(resolved, "", "")
            val protocol = if (detected != StreamProtocol.UNKNOWN) detected else protocolHint
            val container = if (protocol == StreamProtocol.PROGRESSIVE) ContainerFormat.MP4 else ContainerFormat.UNKNOWN

            results.add(
                StreamCandidate(
                    url = resolved,
                    protocol = protocol,
                    container = container,
                    requestPolicy = requestPolicy,
                    quality = QualityInfo(label = qualityLabel),
                    isDirectVideo = true,
                    providerName = serverName,
                    originalPageUrl = pageUrl
                )
            )
        }

        // 1. Parse atribut data-options pada elemen OKVideo
        try {
            val doc = Jsoup.parse(html, pageUrl)
            val optionsRaw = doc.selectFirst("[data-options]")?.attr("data-options").orEmpty()
            if (optionsRaw.isNotBlank()) {
                val optionsJson = JSONObject(optionsRaw)
                val flashvars = optionsJson.optJSONObject("flashvars")
                val metadataRaw = flashvars?.optString("metadata").orEmpty()
                if (metadataRaw.isNotBlank()) {
                    val metadataJson = JSONObject(metadataRaw)
                    listOf("hlsManifestUrl", "ondemandHls", "hlsMasterPlaylistUrl").forEach { key ->
                        val hlsUrl = metadataJson.optString(key, "").trim()
                        if (hlsUrl.isNotEmpty()) {
                            addCandidate(hlsUrl, "Auto (HLS)", StreamProtocol.HLS)
                        }
                    }
                    val dashUrl = metadataJson.optString("ondemandDash", "").trim()
                    if (dashUrl.isNotEmpty()) {
                        addCandidate(dashUrl, "Auto (DASH)", StreamProtocol.DASH)
                    }
                    val videos = metadataJson.optJSONArray("videos")
                    if (videos != null) {
                        val parsedVideos = mutableListOf<Pair<Int, String>>()
                        for (i in 0 until videos.length()) {
                            val item = videos.optJSONObject(i) ?: continue
                            val url = item.optString("url", "").trim()
                            val name = item.optString("name", "").lowercase()
                            if (url.isNotEmpty()) {
                                val rank = mapOkRuQuality(name)
                                parsedVideos.add(rank to url)
                            }
                        }
                        parsedVideos.sortedByDescending { it.first }.forEach { (height, url) ->
                            val label = if (height > 0) "${height}p" else "Auto"
                            addCandidate(url, label, StreamProtocol.PROGRESSIVE)
                        }
                    }
                }
            }
        } catch (_: Exception) {
        }

        // 2. Regex fallback pada HTML/script yang sudah ter-unescape
        if (results.isEmpty()) {
            val unescapedHtml = html
                .replace("&quot;", "\"")
                .replace("&amp;", "&")
                .replace("\\/", "/")
                .replace("\\u0026", "&")

            val hlsRegex = Regex(
                """["'](?:hlsManifestUrl|ondemandHls|hlsMasterPlaylistUrl)["']\s*:\s*["'](https?://[^"']+)["']""",
                RegexOption.IGNORE_CASE
            )
            hlsRegex.findAll(unescapedHtml).forEach { m ->
                addCandidate(m.groupValues[1], "Auto (HLS)", StreamProtocol.HLS)
            }
        }

        return results
    }

    private fun unescapeJsonUrl(raw: String): String {
        return raw.trim()
            .replace("\\/", "/")
            .replace("\\u0026", "&")
            .replace("&amp;", "&")
    }

    private fun mapOkRuQuality(name: String): Int = when (name) {
        "ultra", "2160" -> 2160
        "quad", "1440" -> 1440
        "full", "1080" -> 1080
        "hd", "720" -> 720
        "sd", "480" -> 480
        "low", "360" -> 360
        "lowest", "240" -> 240
        "mobile", "144" -> 144
        else -> 0
    }
}
