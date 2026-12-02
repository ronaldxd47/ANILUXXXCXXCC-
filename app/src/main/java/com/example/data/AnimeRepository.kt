package com.example.data

import android.content.Context
import android.util.Log
import com.example.data.cache.TtlMemoryCache
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Interface Repository untuk abstraksi data anime & donghua.
 * Memenuhi arsitektur Clean Code & Repository Pattern, siap dimigrasi
 * ke backend REST API (NestJS/Express + PostgreSQL/MongoDB) di masa depan.
 */
interface AnimeRepository {
    /** Menginisialisasi konteks runtime yang diperlukan oleh data source (seperti WebView fallback). */
    fun initialize(context: Context)

    /** Mengambil update episode anime & donghua terbaru (Fase 1 Fast Load). */
    suspend fun getLatestUpdates(
        phase1Timeout: Long = 9000L,
        forceRefresh: Boolean = false
    ): List<ScrapedAnime>

    /** Mengambil data halaman tambahan / background pagination. */
    suspend fun getPageUpdates(
        page: Int,
        timeout: Long = 12000L,
        forceRefresh: Boolean = false
    ): List<ScrapedAnime>

    /** Mencari anime / donghua berdasarkan kata kunci. */
    suspend fun searchAnime(query: String, timeout: Long = 6000L): List<ScrapedAnime>

    /** Mengambil detail anime (deskripsi, episode list, genre, rating). */
    suspend fun getAnimeDetail(
        url: String,
        timeout: Long = 20000L,
        forceRefresh: Boolean = false
    ): AnimeDetail?

    /** Mengambil opsi server streaming dan link download episode. */
    suspend fun getEpisodeDetail(
        url: String,
        timeout: Long = 20000L,
        forceRefresh: Boolean = false
    ): EpisodeDetail?

    /** Menghapus seluruh cache in-memory repository. */
    fun invalidateCache()

    /** Mengembalikan snapshot kesehatan sumber terakhir (tanpa mengubah kontrak pemanggil lama). */
    fun getSourceHealthSnapshot(): Map<String, SourceHealthSnapshot> = emptyMap()
}

internal data class AnimeFeedSources(
    val samehadakuLatest: suspend (Int) -> List<ScrapedAnime> = { page -> SamehadakuScraper.fetchLatestUpdates(page) },
    val anichinLatest: suspend (Int) -> List<ScrapedAnime> = { page -> AnichinScraper.fetchLatestUpdates(page) },
    val donghubLatest: suspend (Int) -> List<ScrapedAnime> = { page -> DonghubScraper.fetchLatestUpdates(page) },
    val samehadakuSearch: suspend (String) -> List<ScrapedAnime> = { q -> SamehadakuScraper.searchAnime(q) },
    val anichinSearch: suspend (String) -> List<ScrapedAnime> = { q -> AnichinScraper.searchAnime(q) },
    val donghubSearch: suspend (String) -> List<ScrapedAnime> = { q -> DonghubScraper.searchAnime(q) }
)

/**
 * Implementasi MultiSource Repository yang menggabungkan dan mengagregasi
 * data dari Samehadaku, Anichin, dan Donghub/Donghive secara asynchronous
 * dengan TTL caching, in-flight request deduplication, dan isolasi timeout per sumber.
 */
class MultiSourceAnimeRepository internal constructor(
    context: Context? = null,
    private val sources: AnimeFeedSources = AnimeFeedSources()
) : AnimeRepository {

    constructor(context: Context? = null) : this(context = context, sources = AnimeFeedSources())

    companion object {
        private const val TAG = "AnimeRepository"
        private const val FEED_CACHE_TTL_MS = 3 * 60 * 1000L
        private const val DETAIL_CACHE_TTL_MS = 10 * 60 * 1000L
        private const val EPISODE_CACHE_TTL_MS = 2 * 60 * 1000L
    }

    init {
        context?.let { initialize(it) }
    }

    private val pageCache = TtlMemoryCache<Int, List<ScrapedAnime>>(defaultTtlMs = FEED_CACHE_TTL_MS, maxEntries = 16)
    private val detailCache = TtlMemoryCache<String, AnimeDetail>(defaultTtlMs = DETAIL_CACHE_TTL_MS, maxEntries = 64)
    private val episodeCache = TtlMemoryCache<String, EpisodeDetail>(defaultTtlMs = EPISODE_CACHE_TTL_MS, maxEntries = 64)
    private val healthSnapshots = ConcurrentHashMap<String, SourceHealthSnapshot>()

    override fun getSourceHealthSnapshot(): Map<String, SourceHealthSnapshot> =
        healthSnapshots.toMap()

    override fun initialize(context: Context) {
        val appCtx = context.applicationContext
        SamehadakuScraper.appContext = appCtx
        AnichinScraper.appContext = appCtx
        DonghubScraper.appContext = appCtx
    }

    override suspend fun getLatestUpdates(
        phase1Timeout: Long,
        forceRefresh: Boolean
    ): List<ScrapedAnime> = getPageUpdates(page = 1, timeout = phase1Timeout, forceRefresh = forceRefresh)

    override suspend fun getPageUpdates(
        page: Int,
        timeout: Long,
        forceRefresh: Boolean
    ): List<ScrapedAnime> = withContext(Dispatchers.IO) {
        pageCache.getOrFetch(
            key = page,
            forceRefresh = forceRefresh,
            shouldCache = { !it.isNullOrEmpty() }
        ) {
            var b1 = emptyList<ScrapedAnime>()
            var b2 = emptyList<ScrapedAnime>()
            var b3 = emptyList<ScrapedAnime>()

            supervisorScope {
                val bg1 = async { safeFetchList("Samehadaku", timeout) { sources.samehadakuLatest(page) } }
                val bg2 = async { safeFetchList("Anichin", timeout) { sources.anichinLatest(page) } }
                val bg3 = async { safeFetchList("Donghub", timeout) { sources.donghubLatest(page) } }

                b1 = bg1.await()
                b2 = bg2.await()
                b3 = bg3.await()
            }

            deduplicateAnimeList(interleaveLists(b1, b2, b3))
        } ?: emptyList()
    }

    override suspend fun searchAnime(query: String, timeout: Long): List<ScrapedAnime> = withContext(Dispatchers.IO) {
        val cleanQuery = query.trim()
        if (cleanQuery.isEmpty()) return@withContext emptyList()

        val rawScraped = mutableListOf<ScrapedAnime>()
        try {
            supervisorScope {
                val d1 = async { safeFetchList("Samehadaku", timeout) { sources.samehadakuSearch(cleanQuery) } }
                val d2 = async { safeFetchList("Anichin", timeout) { sources.anichinSearch(cleanQuery) } }
                val d3 = async { safeFetchList("Donghub", timeout) { sources.donghubSearch(cleanQuery) } }

                val results = awaitAll(d1, d2, d3)
                for (res in results) {
                    rawScraped.addAll(res)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Search supervisor error: ${e.message}")
        }
        deduplicateAnimeList(rawScraped)
    }

    override suspend fun getAnimeDetail(
        url: String,
        timeout: Long,
        forceRefresh: Boolean
    ): AnimeDetail? = withContext(Dispatchers.IO) {
        val normalizedKey = url.trim()
        if (normalizedKey.isEmpty()) return@withContext null

        detailCache.getOrFetch(
            key = normalizedKey,
            forceRefresh = forceRefresh,
            shouldCache = { it != null && it.title.isNotBlank() && it.title != "Title Missing" }
        ) {
            val source = AnimeSource.fromUrl(normalizedKey)
            val sourceLabel = "${source.name}-Detail"
            val startNs = System.nanoTime()
            try {
                val detail = withTimeoutOrNull(timeout) {
                    when (source) {
                        AnimeSource.ANICHIN -> AnichinScraper.fetchAnimeDetail(normalizedKey)
                        AnimeSource.DONGHUB -> DonghubScraper.fetchAnimeDetail(normalizedKey)
                        else -> SamehadakuScraper.fetchAnimeDetail(normalizedKey)
                    }
                }
                val durationMs = (System.nanoTime() - startNs) / 1_000_000L
                val status = when {
                    detail == null -> SourceFetchResult.Timeout(timeout)
                    detail.title.isBlank() || detail.title == "Title Missing" ->
                        SourceFetchResult.Empty("Detail judul tidak ditemukan")
                    else -> SourceFetchResult.Success(detail.episodes.size, detail.episodes.size)
                }
                healthSnapshots[sourceLabel] = SourceHealthSnapshot(sourceLabel, status, durationMs)
                detail
            } catch (e: CancellationException) {
                healthSnapshots[sourceLabel] = SourceHealthSnapshot(sourceLabel, SourceFetchResult.Cancelled, 0L)
                throw e
            } catch (e: Exception) {
                val durationMs = (System.nanoTime() - startNs) / 1_000_000L
                healthSnapshots[sourceLabel] = SourceHealthSnapshot(sourceLabel, classifySourceException(e), durationMs)
                Log.w(TAG, "$sourceLabel failed: ${e.message}")
                null
            }
        }
    }

    override suspend fun getEpisodeDetail(
        url: String,
        timeout: Long,
        forceRefresh: Boolean
    ): EpisodeDetail? = withContext(Dispatchers.IO) {
        val normalizedKey = url.trim()
        if (normalizedKey.isEmpty()) return@withContext null

        episodeCache.getOrFetch(
            key = normalizedKey,
            forceRefresh = forceRefresh,
            shouldCache = { it != null && (it.streamEmbeds.isNotEmpty() || it.downloads.isNotEmpty()) }
        ) {
            val source = AnimeSource.fromUrl(normalizedKey)
            val sourceLabel = "${source.name}-Episode"
            val startNs = System.nanoTime()
            try {
                val episode = withTimeoutOrNull(timeout) {
                    when (source) {
                        AnimeSource.ANICHIN -> AnichinScraper.fetchEpisodeDetail(normalizedKey)
                        AnimeSource.DONGHUB -> DonghubScraper.fetchEpisodeDetail(normalizedKey)
                        else -> SamehadakuScraper.fetchEpisodeDetail(normalizedKey)
                    }
                }
                val durationMs = (System.nanoTime() - startNs) / 1_000_000L
                val status = when {
                    episode == null -> SourceFetchResult.Timeout(timeout)
                    episode.streamEmbeds.isEmpty() && episode.downloads.isEmpty() ->
                        SourceFetchResult.Empty("Tidak ada mirror stream/download")
                    else -> {
                        val total = episode.streamEmbeds.size + episode.downloads.size
                        SourceFetchResult.Success(total, total)
                    }
                }
                healthSnapshots[sourceLabel] = SourceHealthSnapshot(sourceLabel, status, durationMs)
                episode
            } catch (e: CancellationException) {
                healthSnapshots[sourceLabel] = SourceHealthSnapshot(sourceLabel, SourceFetchResult.Cancelled, 0L)
                throw e
            } catch (e: Exception) {
                val durationMs = (System.nanoTime() - startNs) / 1_000_000L
                healthSnapshots[sourceLabel] = SourceHealthSnapshot(sourceLabel, classifySourceException(e), durationMs)
                Log.w(TAG, "$sourceLabel failed: ${e.message}")
                null
            }
        }
    }

    override fun invalidateCache() {
        pageCache.clear()
        detailCache.clear()
        episodeCache.clear()
    }

    private suspend inline fun safeFetchList(
        sourceName: String,
        timeoutMs: Long,
        crossinline block: suspend () -> List<ScrapedAnime>
    ): List<ScrapedAnime> {
        val startNs = System.nanoTime()
        return try {
            val timedResult = withTimeoutOrNull(timeoutMs) { block() }
            val durationMs = (System.nanoTime() - startNs) / 1_000_000L
            if (timedResult == null) {
                healthSnapshots[sourceName] = SourceHealthSnapshot(
                    source = sourceName,
                    result = SourceFetchResult.Timeout(timeoutMs),
                    durationMs = durationMs
                )
                Log.w(TAG, "$sourceName timed out after ${timeoutMs}ms (other sources unaffected)")
                emptyList()
            } else {
                val status = if (timedResult.isEmpty()) {
                    SourceFetchResult.Empty()
                } else {
                    SourceFetchResult.Success(timedResult.size, timedResult.size)
                }
                healthSnapshots[sourceName] = SourceHealthSnapshot(
                    source = sourceName,
                    result = status,
                    durationMs = durationMs
                )
                timedResult
            }
        } catch (e: CancellationException) {
            healthSnapshots[sourceName] = SourceHealthSnapshot(
                source = sourceName,
                result = SourceFetchResult.Cancelled,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L
            )
            throw e
        } catch (e: Exception) {
            val durationMs = (System.nanoTime() - startNs) / 1_000_000L
            healthSnapshots[sourceName] = SourceHealthSnapshot(
                source = sourceName,
                result = classifySourceException(e),
                durationMs = durationMs
            )
            Log.w(TAG, "$sourceName failed: ${e.message}")
            emptyList()
        }
    }

    private fun interleaveLists(
        l1: List<ScrapedAnime>,
        l2: List<ScrapedAnime>,
        l3: List<ScrapedAnime>
    ): List<ScrapedAnime> {
        val result = mutableListOf<ScrapedAnime>()
        val maxLen = maxOf(l1.size, maxOf(l2.size, l3.size))
        for (i in 0 until maxLen) {
            if (i < l1.size) result.add(l1[i])
            if (i < l2.size) result.add(l2[i])
            if (i < l3.size) result.add(l3[i])
        }
        return result
    }

    private fun deduplicateAnimeList(list: List<ScrapedAnime>): List<ScrapedAnime> {
        val seenLinks = HashSet<String>()
        val seenNormalizedTitles = HashSet<String>()
        val result = mutableListOf<ScrapedAnime>()

        for (item in list) {
            if (seenLinks.contains(item.link)) continue

            val normTitle = item.title
                .replace(Regex("(?i)\\s*subtitle\\s*indonesia.*"), "")
                .replace(Regex("(?i)\\s*sub\\s*indo.*"), "")
                .replace(Regex("(?i)\\s*episode\\s*\\d+.*"), "")
                .replace(Regex("[^a-zA-Z0-9]"), "")
                .lowercase()

            val uniqueKey = if (normTitle.length > 4) normTitle + "_" + item.episode else item.link
            if (seenNormalizedTitles.contains(uniqueKey)) continue

            seenLinks.add(item.link)
            seenNormalizedTitles.add(uniqueKey)
            result.add(item)
        }
        return result
    }
}
