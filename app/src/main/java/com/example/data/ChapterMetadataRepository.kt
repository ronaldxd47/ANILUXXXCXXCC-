package com.example.data

import android.util.Log
import com.example.data.cache.TtlMemoryCache
import com.example.playback.ChapterSegmentType
import com.example.playback.EpisodeChapterMarker
import com.example.playback.EpisodePlaybackChapters
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * Abstraksi Repository untuk metadata chapter/skip-segment episode (Intro, Rekap, Outro).
 * Siap disuplai langsung oleh backend REST API maupun sumber publik AniSkip + Jikan.
 */
interface ChapterMetadataRepository {
    suspend fun getEpisodeChapters(
        animeTitle: String,
        episodeTitle: String,
        episodeUrl: String
    ): EpisodePlaybackChapters
}

class NetworkChapterMetadataRepository : ChapterMetadataRepository {

    companion object {
        private const val TAG = "ChapterMetadataRepo"
        private const val MAX_JSON_BYTES = 128 * 1024L
        private const val MAL_CACHE_TTL_MS = 30 * 60 * 1000L
        private const val CHAPTER_CACHE_TTL_MS = 15 * 60 * 1000L
    }

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3500, TimeUnit.MILLISECONDS)
            .readTimeout(4500, TimeUnit.MILLISECONDS)
            .followRedirects(true)
            .build()
    }

    private val malIdCache = TtlMemoryCache<String, Int>(defaultTtlMs = MAL_CACHE_TTL_MS, maxEntries = 64)
    private val chapterCache = TtlMemoryCache<String, EpisodePlaybackChapters>(defaultTtlMs = CHAPTER_CACHE_TTL_MS, maxEntries = 128)

    override suspend fun getEpisodeChapters(
        animeTitle: String,
        episodeTitle: String,
        episodeUrl: String
    ): EpisodePlaybackChapters = withContext(Dispatchers.IO) {
        val cleanTitle = cleanSearchTitle(animeTitle.ifBlank { episodeTitle })
        val episodeNum = extractEpisodeNumber(episodeTitle, episodeUrl)
        if (cleanTitle.length < 2 || episodeNum == null || episodeNum <= 0) {
            return@withContext EpisodePlaybackChapters()
        }

        val cacheKey = "${cleanTitle.lowercase()}_ep_$episodeNum"
        chapterCache.getOrFetch(
            key = cacheKey,
            shouldCache = { it != null }
        ) {
            try {
                val malId = malIdCache.getOrFetch(
                    key = cleanTitle.lowercase(),
                    shouldCache = { it != null && it > 0 }
                ) {
                    val encoded = URLEncoder.encode(cleanTitle, "UTF-8")
                    val jikanUrl = "https://api.jikan.moe/v4/anime?q=$encoded&limit=1&sfw=true"
                    val json = fetchBoundedJson(jikanUrl) ?: return@getOrFetch null
                    parseJikanMalId(json)
                } ?: return@getOrFetch EpisodePlaybackChapters()

                val aniSkipUrl =
                    "https://api.aniskip.com/v2/skip-times/$malId/$episodeNum?types[]=op&types[]=ed&types[]=recap&episodeLength=0"
                val skipJson = fetchBoundedJson(aniSkipUrl) ?: return@getOrFetch EpisodePlaybackChapters()
                parseAniSkipChapters(skipJson)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.d(TAG, "Chapter lookup skipped ($cleanTitle ep $episodeNum): ${e.message}")
                EpisodePlaybackChapters()
            }
        } ?: EpisodePlaybackChapters()
    }

    private fun fetchBoundedJson(url: String): String? {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", BaseAnimestreamScraper.CHROME_USER_AGENT)
            .header("Accept", "application/json")
            .build()

        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val source = response.body?.source() ?: return null
            val peeked = source.peek()
            peeked.request(MAX_JSON_BYTES + 1)
            val bytes = peeked.buffer.readByteArray(minOf(peeked.buffer.size, MAX_JSON_BYTES))
            return bytes.toString(Charsets.UTF_8)
        }
    }

    internal fun cleanSearchTitle(rawTitle: String): String {
        return rawTitle
            .replace(Regex("""\[[^\]]*]"""), " ")
            .replace(Regex("""(?i)\b(?:subtitle\s+indonesia|sub\s+indo|tamat|end)\b.*"""), "")
            .replace(Regex("""(?i)\b(?:episode|ep|eps)\s*[-:_#]?\s*\d+.*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim(' ', '-', ':', '|')
    }

    internal fun extractEpisodeNumber(episodeTitle: String, episodeUrl: String): Int? {
        val fromTitle = Regex("""(?i)(?:episode|ep|eps)\s*[-:_#]?\s*(\d{1,4})""")
            .find(episodeTitle)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (fromTitle != null) return fromTitle

        val fromUrl = Regex("""(?i)(?:episode|ep)[-_](\d{1,4})""")
            .find(episodeUrl)?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (fromUrl != null) return fromUrl

        return Regex("""\b(\d{1,4})\b$""").find(episodeTitle.trim())?.groupValues?.getOrNull(1)?.toIntOrNull()
    }

    internal fun parseJikanMalId(rawJson: String): Int? {
        val root = JSONObject(rawJson)
        val data = root.optJSONArray("data") ?: return null
        if (data.length() == 0) return null
        val malId = data.optJSONObject(0)?.optInt("mal_id", -1) ?: -1
        return malId.takeIf { it > 0 }
    }

    internal fun parseAniSkipChapters(rawJson: String): EpisodePlaybackChapters {
        val root = JSONObject(rawJson)
        if (!root.optBoolean("found", false)) return EpisodePlaybackChapters()
        val results = root.optJSONArray("results") ?: return EpisodePlaybackChapters()

        val markers = mutableListOf<EpisodeChapterMarker>()
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val interval = item.optJSONObject("interval") ?: continue
            val startSec = interval.optDouble("startTime", -1.0)
            val endSec = interval.optDouble("endTime", -1.0)
            if (startSec < 0.0 || endSec <= startSec) continue

            val rawType = item.optString("skipType", "").lowercase()
            val (type, title) = when {
                rawType.contains("op") -> ChapterSegmentType.INTRO to "Intro"
                rawType.contains("ed") -> ChapterSegmentType.OUTRO to "Outro"
                rawType.contains("recap") -> ChapterSegmentType.RECAP to "Rekap"
                else -> continue
            }

            markers.add(
                EpisodeChapterMarker(
                    title = title,
                    startMs = (startSec * 1000.0).toLong(),
                    endMs = (endSec * 1000.0).toLong(),
                    type = type
                )
            )
        }

        return EpisodePlaybackChapters(markers.sortedBy { it.startMs })
    }
}
