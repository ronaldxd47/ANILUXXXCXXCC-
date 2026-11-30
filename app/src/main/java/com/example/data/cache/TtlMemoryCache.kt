package com.example.data.cache

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe in-memory TTL cache dengan monotonic clock (System.nanoTime),
 * generation-guarded clear(), serta forceRefresh bypass untuk in-flight request deduplication.
 */
class TtlMemoryCache<K : Any, V : Any>(
    private val defaultTtlMs: Long,
    private val maxEntries: Int = 128
) {
    private data class Entry<V>(
        val value: V,
        val expiresAtNanoMs: Long
    )

    private data class InFlightEntry<V>(
        val deferred: Deferred<V?>,
        val generation: Long
    )

    private val entries = ConcurrentHashMap<K, Entry<V>>()
    private val inFlight = ConcurrentHashMap<K, InFlightEntry<V>>()
    private val mutex = Mutex()
    private val generation = AtomicLong(0L)

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    suspend fun getOrFetch(
        key: K,
        ttlMs: Long = defaultTtlMs,
        forceRefresh: Boolean = false,
        shouldCache: (V?) -> Boolean = { it != null },
        fetcher: suspend () -> V?
    ): V? {
        val now = monotonicNowMs()
        if (!forceRefresh) {
            val cached = entries[key]
            if (cached != null && now < cached.expiresAtNanoMs) {
                return cached.value
            }
        }

        val (flightEntry, isOwner) = mutex.withLock {
            val currentGen = generation.get()
            if (!forceRefresh) {
                val cached = entries[key]
                if (cached != null && monotonicNowMs() < cached.expiresAtNanoMs) {
                    return cached.value
                }
                val existing = inFlight[key]
                if (existing != null && existing.generation == currentGen && existing.deferred.isActive) {
                    return@withLock existing to false
                }
            }
            val created = InFlightEntry(
                deferred = CompletableDeferred<V?>(),
                generation = currentGen
            )
            inFlight[key] = created
            created to true
        }

        if (!isOwner) {
            return flightEntry.deferred.await()
        }

        val ownedDeferred = flightEntry.deferred as CompletableDeferred<V?>
        return try {
            val result = fetcher()
            if (result != null && shouldCache(result) && generation.get() == flightEntry.generation) {
                evictIfNeeded()
                entries[key] = Entry(result, monotonicNowMs() + ttlMs)
            }
            ownedDeferred.complete(result)
            result
        } catch (t: Throwable) {
            ownedDeferred.completeExceptionally(t)
            throw t
        } finally {
            inFlight.remove(key, flightEntry)
        }
    }

    private fun evictIfNeeded() {
        val now = monotonicNowMs()
        entries.entries.removeIf { now >= it.value.expiresAtNanoMs }
        while (entries.size >= maxEntries) {
            val oldestKey = entries.entries.minByOrNull { it.value.expiresAtNanoMs }?.key ?: break
            entries.remove(oldestKey)
        }
    }

    fun clear() {
        generation.incrementAndGet()
        entries.clear()
    }
}
