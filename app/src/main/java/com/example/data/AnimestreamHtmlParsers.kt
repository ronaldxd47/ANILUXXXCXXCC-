package com.example.data

import android.util.Log
import com.example.data.stream.extractor.ExtractorUtils
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element

/**
 * Helper modular untuk membedah HTML halaman list, detail seri, download mirror,
 * dan jadwal rilis pada situs tema Animestream / Eastplay.
 */
internal object AnimestreamHtmlParsers {
    private val VALID_INDONESIAN_DAYS = setOf(
        "Senin", "Selasa", "Rabu", "Kamis", "Jumat", "Sabtu", "Minggu", "Acak"
    )

    fun parseAnimeList(
        doc: Document,
        defaultType: String,
        tag: String,
        normalizeLink: (String) -> String
    ): List<ScrapedAnime> {
        val list = mutableListOf<ScrapedAnime>()
        val elements = doc.select(
            ".listupd .bs, .listupd .animepost, .listupd article, .post-show ul li, .post-show .animepost, .post-show article, .animepost, .utao, .bsx, .bs"
        )

        for (el in elements) {
            try {
                val ttEl = el.selectFirst(".tt")
                var title = if (ttEl != null) {
                    val headline = ttEl.selectFirst("h2, h3, h4")?.text()?.trim() ?: ""
                    headline.ifEmpty { ttEl.ownText().trim() }.ifEmpty { ttEl.text().trim() }
                } else {
                    el.selectFirst(".title, .entry-title, h2, h3, h4")?.text()?.trim() ?: ""
                }
                if (title.isEmpty()) {
                    title = el.selectFirst("a")?.attr("title")?.trim() ?: ""
                }

                val rawHref = el.selectFirst("a")?.attr("href") ?: ""
                val link = normalizeLink(rawHref)

                val imgEl = el.selectFirst("img")
                var imgUrl = ""
                if (imgEl != null) {
                    imgUrl = imgEl.attr("data-src")
                        .ifEmpty { imgEl.attr("data-lazy-src") }
                        .ifEmpty { imgEl.attr("src") }
                }
                imgUrl = BaseAnimestreamScraper.cleanProtocolUrl(imgUrl)

                val status = el.select(".status, .typez, .limit .type").firstOrNull()?.text()?.trim() ?: ""
                val score = el.select(".score, .rating, .limit .score").firstOrNull()?.text()?.trim() ?: ""
                val type = el.select(".typez, .type, .limit .type").firstOrNull()?.text()?.trim() ?: ""

                var episode = el.select(".epx, .limit .ep, .adds .ep, .dtla span:contains(Episode)").firstOrNull()?.text()?.trim() ?: ""
                if (episode.isEmpty()) {
                    episode = el.select(".limit span").firstOrNull()?.text()?.trim() ?: ""
                }

                if (title.isNotEmpty() && link.isNotEmpty()) {
                    list.add(
                        ScrapedAnime(
                            title = title,
                            link = link,
                            imageUrl = imgUrl,
                            status = status,
                            episode = episode.ifEmpty { "Episode ?" },
                            score = score,
                            type = type.ifEmpty { defaultType }
                        )
                    )
                }
            } catch (e: Exception) {
                Log.e(tag, "Error parsing single anime item: ${e.message}")
            }
        }
        return list.distinctBy { it.link }
    }

    fun parseAnimeDetail(
        doc: Document,
        cleanSeoBoilerplate: Boolean,
        normalizeLink: (String) -> String
    ): AnimeDetail? {
        val title = doc.select(".info-anime h1, .entry-title").firstOrNull()?.text()?.trim() ?: ""

        var posterUrl = ""
        val posterEl = doc.select(".thumb img, .poster img").firstOrNull()
        if (posterEl != null) {
            posterUrl = posterEl.attr("data-src")
                .ifEmpty { posterEl.attr("data-lazy-src") }
                .ifEmpty { posterEl.attr("src") }
        }
        posterUrl = BaseAnimestreamScraper.cleanProtocolUrl(posterUrl)

        var synopsis = doc.select(".desc, .sinopsis, .entry-content p, .entry-content").text().trim()
        if (cleanSeoBoilerplate) {
            val seoPattern = Regex(
                "Watch streaming.*?(video\\.|quota,).*?(\\.|\\n|\\r)|You can also download.*?(\\.|\\n|\\r)|Nonton anime.*?(\\.|\\n|\\r)|Jangan lupa menonton.*?(\\.|\\n|\\r)|Download gratis.*?(\\.|\\n|\\r)|Streaming anime.*?(\\.|\\n|\\r)|.*berbagai macam resolusi.*?(video\\.|\\.)",
                RegexOption.IGNORE_CASE
            )
            synopsis = synopsis.replace(seoPattern, "").trim()
        }

        var rating = "N/A"
        var status = "Unknown"
        var studio = "Unknown"
        var released = "Unknown"
        var duration = "Unknown"
        val genres = mutableListOf<String>()

        val specs = doc.select(".info-content span, .spe span, .info-anime span")
        for (spec in specs) {
            val text = spec.text()
            when {
                text.contains("Rating", ignoreCase = true) -> rating = text.replace("Rating", "", ignoreCase = true).replace(":", "").trim()
                text.contains("Status", ignoreCase = true) -> status = text.replace("Status", "", ignoreCase = true).replace(":", "").trim()
                text.contains("Studio", ignoreCase = true) -> studio = text.replace("Studio", "", ignoreCase = true).replace(":", "").trim()
                text.contains("Released", ignoreCase = true) || text.contains("Rilis", ignoreCase = true) ->
                    released = text.replace("Released", "", ignoreCase = true).replace("Rilis", "", ignoreCase = true).replace(":", "").trim()
                text.contains("Duration", ignoreCase = true) -> duration = text.replace("Duration", "", ignoreCase = true).replace(":", "").trim()
            }
        }

        doc.select(".genre-info a, .genres a, .genbody a, .genxed a").forEach {
            val g = it.text().trim()
            if (g.isNotEmpty() && !genres.contains(g)) genres.add(g)
        }

        val episodesList = mutableListOf<EpisodeItem>()
        val epsElements = doc.select(".eplister ul li, .listeps ul li, .lstep ul li, .lstepsiode ul li, .episodelist ul li")
        for (epsEl in epsElements) {
            val linkEl = epsEl.select(".eps a, .episodetitle a, a").firstOrNull()
            if (linkEl != null) {
                val epsLink = normalizeLink(linkEl.attr("href"))
                val epsTitle = linkEl.text().trim()
                    .ifEmpty { epsEl.select(".epl-title, .eps, .episodetitle").text().trim() }
                    .ifEmpty { epsEl.select(".epl-num").text().trim().let { if (it.isNotEmpty()) "Episode $it" else "" } }
                val date = epsEl.select(".epl-date, .date").text().trim()
                if (epsLink.isNotEmpty()) {
                    episodesList.add(EpisodeItem(title = epsTitle.ifEmpty { "Episode" }, link = epsLink, date = date))
                }
            }
        }

        if (title.isEmpty() && synopsis.isEmpty()) return null

        return AnimeDetail(
            title = title,
            posterUrl = posterUrl,
            synopsis = synopsis.ifEmpty { "No synopsis available." },
            rating = rating.ifEmpty { "N/A" },
            status = status.ifEmpty { "Unknown" },
            studio = studio.ifEmpty { "Unknown" },
            released = released.ifEmpty { "Unknown" },
            duration = duration.ifEmpty { "Unknown" },
            genres = genres,
            episodes = episodesList
        )
    }

    fun parseDownloads(doc: Document): MutableList<DownloadGroup> {
        val downloadList = mutableListOf<DownloadGroup>()
        val downloadBlocks = doc.select(".download-eps, .download-link, .download-area, .dl-box, .mctnx, .soraddlx")
        for (block in downloadBlocks) {
            val resolutions = block.select("ul li, div.dl, .soraurlx")
            for (resEl in resolutions) {
                try {
                    val links = mutableListOf<DownloadLink>()
                    resEl.select("a").forEach { linkEl ->
                        val url = BaseAnimestreamScraper.cleanProtocolUrl(ExtractorUtils.unescapeUrl(linkEl.attr("href")))
                        val label = linkEl.text().trim()
                        if (url.isNotEmpty() && url != "#" && label.isNotEmpty()) {
                            links.add(DownloadLink(host = label, url = url))
                        }
                    }
                    if (links.isNotEmpty()) {
                        val resolutionText = resEl.select("strong, span, b").firstOrNull()?.text()?.trim() ?: "Direct Download"
                        downloadList.add(DownloadGroup(resolution = resolutionText.ifEmpty { "Various" }, links = links))
                    }
                } catch (_: Exception) {
                }
            }
        }
        return downloadList.distinctBy { it.resolution + it.links.joinToString { l -> l.url } }.toMutableList()
    }

    fun parseSchedule(
        doc: Document,
        sourceName: String,
        normalizeLink: (String) -> String
    ): List<ScheduleDay> {
        val list = mutableListOf<ScheduleDay>()

        val bixBoxes = doc.select(".bixbox")
        for (box in bixBoxes) {
            val headerRaw = box.select(".releases h2, .releases h3, h2, h3").firstOrNull()?.text()?.trim() ?: ""
            val dayName = BaseAnimestreamScraper.normalizeDayName(headerRaw) ?: continue
            val animeLinks = extractScheduleItems(box, dayName, sourceName, normalizeLink)
            if (animeLinks.isNotEmpty()) {
                list.add(ScheduleDay(day = dayName, animeList = animeLinks))
            }
        }
        if (list.isNotEmpty()) return list

        val boxes = doc.select("div.listSchh, .schedule-box, .schedulepage .tab-pane, .jadwal-box")
        for (box in boxes) {
            val headerRaw = box.select("h2, h3, .day-title, .schedule-day").firstOrNull()?.text()?.trim()
                ?: box.attr("data-day").trim()
                    .ifEmpty { box.attr("id").replace("tab-", "").replace("day-", "") }
            val dayName = BaseAnimestreamScraper.normalizeDayName(headerRaw) ?: continue
            if (dayName !in VALID_INDONESIAN_DAYS) continue

            val animeLinks = extractScheduleItems(box, dayName, sourceName, normalizeLink)
            if (animeLinks.isNotEmpty()) {
                list.add(ScheduleDay(day = dayName, animeList = animeLinks))
            }
        }
        return list
    }

    private fun extractScheduleItems(
        container: Element,
        dayName: String,
        sourceName: String,
        normalizeLink: (String) -> String
    ): List<ScheduleAnime> {
        val items = mutableListOf<ScheduleAnime>()
        val cards = container.select("div.subSchh, .schedule-item, .bs, article")
        if (cards.isNotEmpty()) {
            for (el in cards) {
                val aEl = if (el.tagName() == "a") el else el.selectFirst("a") ?: continue
                val cleanLink = normalizeLink(aEl.attr("href"))
                if (cleanLink.isEmpty()) continue

                val ttEl = el.selectFirst(".tt")
                val rawTitle = if (ttEl != null) {
                    (ttEl.selectFirst("h2, h3, h4")?.text()?.trim() ?: "")
                        .ifEmpty { ttEl.ownText().trim() }
                        .ifEmpty { ttEl.text().trim() }
                } else {
                    el.selectFirst(".title, h2, h3, .entry-title")?.text()?.trim()
                        ?: aEl.attr("title").trim()
                            .ifEmpty { aEl.text().trim() }
                }
                val epSpan = el.select(".epx, .ep, .eps, .bt span").firstOrNull()?.text()?.trim() ?: ""
                var epText = epSpan
                if (epText.isEmpty()) {
                    val epMatch = Regex("(?i)(episode|eps|ep)\\s*(\\d+)").find(rawTitle)
                    if (epMatch != null) epText = epMatch.value
                }
                val cleanTitle = rawTitle.replace(Regex("(?i)\\s*episode\\s*\\d+.*"), "").trim()
                val imgEl = el.selectFirst("img")
                val imgUrl = imgEl?.let {
                    BaseAnimestreamScraper.cleanProtocolUrl(
                        it.attr("data-src").ifEmpty { it.attr("data-lazy-src") }.ifEmpty { it.attr("src") }
                    )
                } ?: ""

                if (cleanTitle.isNotEmpty() || rawTitle.isNotEmpty()) {
                    items.add(
                        ScheduleAnime(
                            title = cleanTitle.ifEmpty { rawTitle },
                            link = cleanLink,
                            episode = epText.ifEmpty { "Episode ?" },
                            releaseDay = dayName,
                            imageUrl = imgUrl,
                            source = sourceName
                        )
                    )
                }
            }
        } else {
            container.select("a").forEach { aEl ->
                val cleanLink = normalizeLink(aEl.attr("href"))
                val rawTitle = aEl.text().trim()
                if (rawTitle.isNotEmpty() && cleanLink.isNotEmpty()) {
                    items.add(
                        ScheduleAnime(
                            title = rawTitle,
                            link = cleanLink,
                            episode = "Episode ?",
                            releaseDay = dayName,
                            source = sourceName
                        )
                    )
                }
            }
        }
        return items.distinctBy { it.link }
    }
}
