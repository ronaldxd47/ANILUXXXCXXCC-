package com.example.data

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
 * Interface Repository yang mengabstraksi pengambilan jadwal rilis (release schedule).
 * Siap dimigrasi ke endpoint REST API backend di masa depan tanpa mengubah ViewModel/UI.
 */
interface ScheduleRepository {
    suspend fun getReleaseSchedule(forceRefresh: Boolean = false): List<ScheduleDay>
    fun invalidateCache()
    fun getSourceHealthSnapshot(): Map<String, SourceHealthSnapshot> = emptyMap()

    companion object {
        operator fun invoke(): ScheduleRepository = MultiSourceScheduleRepository()
    }
}

internal data class ScheduleSources(
    val samehadaku: suspend () -> List<ScheduleDay> = { SamehadakuScraper.fetchSchedule() },
    val anichin: suspend () -> List<ScheduleDay> = { AnichinScraper.fetchSchedule() },
    val donghub: suspend () -> List<ScheduleDay> = { DonghubScraper.fetchSchedule() },
    val mal: suspend () -> List<ScheduleDay> = { MalScraper.fetchSchedule() }
)

/**
 * Implementasi multi-source ScheduleRepository yang menggabungkan jadwal dari
 * Samehadaku, Anichin, Donghive/Donghub, dan MyAnimeList dengan TTL caching 10 menit
 * dan isolasi timeout independen per sumber.
 */
class MultiSourceScheduleRepository internal constructor(
    private val sources: ScheduleSources = ScheduleSources(),
    private val perSourceTimeoutMs: Long = DEFAULT_PER_SOURCE_TIMEOUT_MS
) : ScheduleRepository {

    constructor() : this(sources = ScheduleSources(), perSourceTimeoutMs = DEFAULT_PER_SOURCE_TIMEOUT_MS)

    companion object {
        private const val TAG = "ScheduleRepository"
        private const val SCHEDULE_CACHE_KEY = "combined_schedule"
        private const val SCHEDULE_TTL_MS = 10 * 60 * 1000L
        private const val DEFAULT_PER_SOURCE_TIMEOUT_MS = 9000L
    }

    private val cache = TtlMemoryCache<String, List<ScheduleDay>>(defaultTtlMs = SCHEDULE_TTL_MS, maxEntries = 2)
    private val healthSnapshots = ConcurrentHashMap<String, SourceHealthSnapshot>()

    override fun getSourceHealthSnapshot(): Map<String, SourceHealthSnapshot> =
        healthSnapshots.toMap()

    override suspend fun getReleaseSchedule(forceRefresh: Boolean): List<ScheduleDay> = withContext(Dispatchers.IO) {
        cache.getOrFetch(
            key = SCHEDULE_CACHE_KEY,
            forceRefresh = forceRefresh,
            shouldCache = { !it.isNullOrEmpty() }
        ) {
            fetchCombinedSchedule()
        } ?: emptyList()
    }

    override fun invalidateCache() {
        cache.clear()
    }

    private suspend fun fetchCombinedSchedule(): List<ScheduleDay> {
        val daysList = listOf("Senin", "Selasa", "Rabu", "Kamis", "Jumat", "Sabtu", "Minggu")
        val combinedMap = daysList.associateWith { mutableListOf<ScheduleAnime>() }.toMutableMap()

        try {
            supervisorScope {
                val anichinDef = async { safeScheduleSource("Anichin") { sources.anichin() } }
                val samehadakuDef = async { safeScheduleSource("Samehadaku") { sources.samehadaku() } }
                val donghubDef = async { safeScheduleSource("Donghub") { sources.donghub() } }
                val malDef = async { safeScheduleSource("MAL") { sources.mal() } }

                val results = awaitAll(samehadakuDef, anichinDef, donghubDef, malDef)
                results.forEach { schedules ->
                    mergeSchedules(schedules, daysList, combinedMap)
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "Error fetching combined schedule: ${e.message}")
        }

        val result = mutableListOf<ScheduleDay>()
        for (day in daysList) {
            val list = combinedMap[day] ?: emptyList()
            if (list.isNotEmpty()) {
                result.add(ScheduleDay(day = day, animeList = list))
            }
        }

        combinedMap.forEach { (day, list) ->
            if (!daysList.contains(day) && list.isNotEmpty()) {
                result.add(ScheduleDay(day = day, animeList = list))
            }
        }

        return result
    }

    private suspend inline fun safeScheduleSource(
        source: String,
        crossinline block: suspend () -> List<ScheduleDay>
    ): List<ScheduleDay> {
        val startNs = System.nanoTime()
        return try {
            val result = withTimeoutOrNull(perSourceTimeoutMs) { block() }
            val durationMs = (System.nanoTime() - startNs) / 1_000_000L
            if (result == null) {
                healthSnapshots[source] = SourceHealthSnapshot(
                    source = source,
                    result = SourceFetchResult.Timeout(perSourceTimeoutMs),
                    durationMs = durationMs
                )
                Log.w(TAG, "$source schedule timed out after ${perSourceTimeoutMs}ms (other sources unaffected)")
                emptyList()
            } else {
                val itemCount = result.sumOf { it.animeList.size }
                val status = if (itemCount == 0) {
                    SourceFetchResult.Empty()
                } else {
                    SourceFetchResult.Success(itemCount, itemCount)
                }
                healthSnapshots[source] = SourceHealthSnapshot(
                    source = source,
                    result = status,
                    durationMs = durationMs
                )
                result
            }
        } catch (e: CancellationException) {
            healthSnapshots[source] = SourceHealthSnapshot(
                source = source,
                result = SourceFetchResult.Cancelled,
                durationMs = (System.nanoTime() - startNs) / 1_000_000L
            )
            throw e
        } catch (e: Exception) {
            val durationMs = (System.nanoTime() - startNs) / 1_000_000L
            healthSnapshots[source] = SourceHealthSnapshot(
                source = source,
                result = classifySourceException(e),
                durationMs = durationMs
            )
            Log.w(TAG, "$source schedule failed: ${e.message}")
            emptyList()
        }
    }

    private fun mergeSchedules(
        schedules: List<ScheduleDay>,
        daysList: List<String>,
        combinedMap: MutableMap<String, MutableList<ScheduleAnime>>
    ) {
        for (scheduleDay in schedules) {
            val rawDay = scheduleDay.day.trim()
            val matchedDay = BaseAnimestreamScraper.normalizeDayName(rawDay)
                ?: daysList.find { it.equals(rawDay, ignoreCase = true) || rawDay.contains(it, ignoreCase = true) }
                ?: rawDay

            val targetList = combinedMap.getOrPut(matchedDay) { mutableListOf() }
            for (anime in scheduleDay.animeList) {
                val cleanTitle = anime.title.replace("[SVIP]", "").trim()
                if (targetList.none {
                        it.link == anime.link ||
                            it.title.equals(cleanTitle, ignoreCase = true) ||
                            (it.title.length > 5 && cleanTitle.length > 5 &&
                                (it.title.contains(cleanTitle, ignoreCase = true) || cleanTitle.contains(it.title, ignoreCase = true)))
                    }
                ) {
                    targetList.add(anime)
                }
            }
        }
    }
}
