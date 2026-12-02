package com.example.data

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest
import java.util.Locale

data class UserProfile(
    val name: String = "Penonton",
    val title: String = "Kolektor Anime",
    val email: String = "akun@nimeko.local",
    val avatarId: Int = 0
)

data class PlaybackPreferences(
    val preferredServer: String = "Auto (Tercepat & Terbaik)",
    val defaultQuality: String = "Auto",
    val autoPlayNext: Boolean = true,
    val hardwareAccel: Boolean = true,
    val notifyUpdates: Boolean = false,
    val dataSaver: Boolean = false,
    val subtitleStyle: String = "Kuning Sinematik",
    val graphicsProfile: String = "Performa Tinggi (Hardware)"
)

data class EpisodeProgress(
    val episodeUrl: String,
    val episodeTitle: String,
    val positionMs: Long,
    val durationMs: Long,
    val updatedAtMs: Long = System.currentTimeMillis()
)

data class CacheClearResult(
    val clearedBytes: Long,
    val remainingBytes: Long,
    val remainingLabel: String,
    val deletedFilesCount: Int,
    val failedPaths: List<String> = emptyList()
) {
    val clearedLabel: String
        get() = formatCacheBytes(clearedBytes)
}

internal fun formatCacheBytes(bytes: Long): String = when {
    bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
    bytes >= 1024L -> "${bytes / 1024L} KB"
    else -> "${bytes.coerceAtLeast(0L)} B"
}

interface PreferencesRepository {
    val userProfile: StateFlow<UserProfile>
    val playbackPreferences: StateFlow<PlaybackPreferences>
    val recentSearches: StateFlow<List<String>>

    fun updateProfile(profile: UserProfile)
    fun updatePlaybackPreferences(transform: (PlaybackPreferences) -> PlaybackPreferences)

    fun saveEpisodeProgress(animeUrl: String, progress: EpisodeProgress)
    fun getLastEpisodeProgress(animeUrl: String): EpisodeProgress?
    fun getPlaybackPosition(episodeUrl: String): Long

    fun addSearchHistory(query: String)
    fun clearSearchHistory()

    suspend fun calculateCacheSizeLabel(): String
    suspend fun clearAppCache(): String
    suspend fun clearAppCacheDetailed(): CacheClearResult {
        val label = clearAppCache()
        return CacheClearResult(
            clearedBytes = 0L,
            remainingBytes = 0L,
            remainingLabel = label,
            deletedFilesCount = 0
        )
    }
}

class LocalPreferencesRepository(context: Context) : PreferencesRepository {

    companion object {
        private const val LEGACY_DEFAULT_EMAIL = "akun@vibestream.local"
        private const val CURRENT_DEFAULT_EMAIL = "akun@nimeko.local"
    }

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("animestream_prefs", Context.MODE_PRIVATE)

    private val _userProfile = MutableStateFlow(loadProfile())
    override val userProfile: StateFlow<UserProfile> = _userProfile.asStateFlow()

    private val _playbackPreferences = MutableStateFlow(loadPlaybackPreferences())
    override val playbackPreferences: StateFlow<PlaybackPreferences> = _playbackPreferences.asStateFlow()

    private val _recentSearches = MutableStateFlow(loadRecentSearches())
    override val recentSearches: StateFlow<List<String>> = _recentSearches.asStateFlow()

    private fun loadProfile(): UserProfile {
        val rawEmail = prefs.getString("profile_email", CURRENT_DEFAULT_EMAIL) ?: CURRENT_DEFAULT_EMAIL
        val normalizedEmail = if (rawEmail.equals(LEGACY_DEFAULT_EMAIL, ignoreCase = true)) {
            prefs.edit().putString("profile_email", CURRENT_DEFAULT_EMAIL).apply()
            CURRENT_DEFAULT_EMAIL
        } else {
            rawEmail
        }
        return UserProfile(
            name = prefs.getString("profile_name", "Penonton") ?: "Penonton",
            title = prefs.getString("profile_title", "Kolektor Anime") ?: "Kolektor Anime",
            email = normalizedEmail,
            avatarId = prefs.getInt("profile_avatar_id", 0)
        )
    }

    private fun loadPlaybackPreferences(): PlaybackPreferences {
        val rawServer = prefs.getString("pref_server", "Auto (Tercepat & Terbaik)") ?: "Auto (Tercepat & Terbaik)"
        val normalizedServer = when {
            rawServer.startsWith("Auto", ignoreCase = true) -> "Auto (Tercepat & Terbaik)"
            rawServer.startsWith("Server ", ignoreCase = true) -> rawServer
            else -> "Auto (Tercepat & Terbaik)"
        }
        return PlaybackPreferences(
            preferredServer = normalizedServer,
            defaultQuality = prefs.getString("pref_quality", "Auto") ?: "Auto",
            autoPlayNext = prefs.getBoolean("pref_autoplay", true),
            hardwareAccel = prefs.getBoolean("pref_hardware_accel", true),
            notifyUpdates = prefs.getBoolean("pref_notify", false),
            dataSaver = prefs.getBoolean("pref_datasaver", false),
            subtitleStyle = prefs.getString("pref_subtitle", "Kuning Sinematik") ?: "Kuning Sinematik",
            graphicsProfile = prefs.getString("pref_graphics_profile", "Performa Tinggi (Hardware)") ?: "Performa Tinggi (Hardware)"
        )
    }

    private fun loadRecentSearches(): List<String> {
        val raw = prefs.getString("recent_searches", "") ?: ""
        return raw.split("||").map { it.trim() }.filter { it.isNotEmpty() }.take(8)
    }

    override fun updateProfile(profile: UserProfile) {
        _userProfile.value = profile
        prefs.edit()
            .putString("profile_name", profile.name)
            .putString("profile_title", profile.title)
            .putString("profile_email", profile.email)
            .putInt("profile_avatar_id", profile.avatarId)
            .apply()
    }

    override fun updatePlaybackPreferences(transform: (PlaybackPreferences) -> PlaybackPreferences) {
        val updated = transform(_playbackPreferences.value)
        _playbackPreferences.value = updated
        prefs.edit()
            .putString("pref_server", updated.preferredServer)
            .putString("pref_quality", updated.defaultQuality)
            .putBoolean("pref_autoplay", updated.autoPlayNext)
            .putBoolean("pref_hardware_accel", updated.hardwareAccel)
            .putBoolean("pref_notify", updated.notifyUpdates)
            .putBoolean("pref_datasaver", updated.dataSaver)
            .putString("pref_subtitle", updated.subtitleStyle)
            .putString("pref_graphics_profile", updated.graphicsProfile)
            .apply()
    }

    override fun saveEpisodeProgress(animeUrl: String, progress: EpisodeProgress) {
        if (progress.episodeUrl.isBlank()) return
        val epKey = "pos_sha_${sha256Key(progress.episodeUrl)}"
        val editor = prefs.edit().putLong(epKey, progress.positionMs.coerceAtLeast(0L))
        if (animeUrl.isNotBlank()) {
            val baseKey = "last_ep_sha_${sha256Key(animeUrl)}"
            editor
                .putString("${baseKey}_url", progress.episodeUrl)
                .putString("${baseKey}_title", progress.episodeTitle)
                .putLong("${baseKey}_pos", progress.positionMs)
                .putLong("${baseKey}_dur", progress.durationMs)
                .putLong("${baseKey}_ts", progress.updatedAtMs)
        }
        editor.apply()
    }

    override fun getLastEpisodeProgress(animeUrl: String): EpisodeProgress? {
        if (animeUrl.isBlank()) return null
        val shaBaseKey = "last_ep_sha_${sha256Key(animeUrl)}"
        val shaUrl = prefs.getString("${shaBaseKey}_url", null)
        if (shaUrl != null) {
            return EpisodeProgress(
                episodeUrl = shaUrl,
                episodeTitle = prefs.getString("${shaBaseKey}_title", "") ?: "",
                positionMs = prefs.getLong("${shaBaseKey}_pos", 0L),
                durationMs = prefs.getLong("${shaBaseKey}_dur", 0L),
                updatedAtMs = prefs.getLong("${shaBaseKey}_ts", 0L)
            )
        }

        // Legacy hashCode() fallback + idempotent migration
        val legacyBaseKey = "last_ep_${animeUrl.hashCode()}"
        val legacyUrl = prefs.getString("${legacyBaseKey}_url", null) ?: return null
        val legacyProgress = EpisodeProgress(
            episodeUrl = legacyUrl,
            episodeTitle = prefs.getString("${legacyBaseKey}_title", "") ?: "",
            positionMs = prefs.getLong("${legacyBaseKey}_pos", 0L),
            durationMs = prefs.getLong("${legacyBaseKey}_dur", 0L),
            updatedAtMs = prefs.getLong("${legacyBaseKey}_ts", 0L)
        )
        prefs.edit()
            .putString("${shaBaseKey}_url", legacyProgress.episodeUrl)
            .putString("${shaBaseKey}_title", legacyProgress.episodeTitle)
            .putLong("${shaBaseKey}_pos", legacyProgress.positionMs)
            .putLong("${shaBaseKey}_dur", legacyProgress.durationMs)
            .putLong("${shaBaseKey}_ts", legacyProgress.updatedAtMs)
            .apply()
        return legacyProgress
    }

    override fun getPlaybackPosition(episodeUrl: String): Long {
        if (episodeUrl.isBlank()) return 0L
        val shaKey = "pos_sha_${sha256Key(episodeUrl)}"
        if (prefs.contains(shaKey)) {
            return prefs.getLong(shaKey, 0L)
        }
        val legacyKey = "pos_${episodeUrl.hashCode()}"
        if (prefs.contains(legacyKey)) {
            val legacyPos = prefs.getLong(legacyKey, 0L)
            prefs.edit().putLong(shaKey, legacyPos).apply()
            return legacyPos
        }
        return 0L
    }

    override fun addSearchHistory(query: String) {
        val clean = query.trim()
        if (clean.length < 2) return
        val updated = (listOf(clean) + _recentSearches.value.filterNot { it.equals(clean, ignoreCase = true) }).take(8)
        _recentSearches.value = updated
        prefs.edit().putString("recent_searches", updated.joinToString("||")).apply()
    }

    override fun clearSearchHistory() {
        _recentSearches.value = emptyList()
        prefs.edit().remove("recent_searches").apply()
    }

    override suspend fun calculateCacheSizeLabel(): String = withContext(Dispatchers.IO) {
        measureTotalCacheBytes()?.let { formatCacheBytes(it) } ?: "Tidak dapat dihitung"
    }

    override suspend fun clearAppCache(): String = clearAppCacheDetailed().remainingLabel

    override suspend fun clearAppCacheDetailed(): CacheClearResult = withContext(Dispatchers.IO) {
        val beforeBytes = measureTotalCacheBytes() ?: 0L
        var deletedCount = 0
        val failedPaths = mutableListOf<String>()

        try {
            appContext.cacheDir?.let { dir ->
                val stats = clearDirectoryContents(dir, preserveNames = setOf("WebView"))
                deletedCount += stats.deletedCount
                failedPaths.addAll(stats.failedNames)
            }
            appContext.externalCacheDir?.let { dir ->
                val stats = clearDirectoryContents(dir, preserveNames = emptySet())
                deletedCount += stats.deletedCount
                failedPaths.addAll(stats.failedNames)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            failedPaths.add(e.message ?: "cache_error")
        }

        val afterBytes = measureTotalCacheBytes()
        val remainingBytes = afterBytes ?: 0L
        val remainingLabel = afterBytes?.let { formatCacheBytes(it) } ?: "Tidak dapat dihitung"
        val clearedBytes = (beforeBytes - remainingBytes).coerceAtLeast(0L)

        CacheClearResult(
            clearedBytes = clearedBytes,
            remainingBytes = remainingBytes,
            remainingLabel = remainingLabel,
            deletedFilesCount = deletedCount,
            failedPaths = failedPaths.take(10)
        )
    }

    private fun measureTotalCacheBytes(): Long? {
        return try {
            var totalBytes = 0L
            appContext.cacheDir?.walkTopDown()?.forEach { if (it.isFile) totalBytes += it.length() }
            appContext.externalCacheDir?.walkTopDown()?.forEach { if (it.isFile) totalBytes += it.length() }
            totalBytes
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private data class DirClearStats(val deletedCount: Int, val failedNames: List<String>)

    private fun clearDirectoryContents(dir: File, preserveNames: Set<String>): DirClearStats {
        val children = dir.listFiles() ?: return DirClearStats(0, emptyList())
        var deletedCount = 0
        val failedNames = mutableListOf<String>()
        for (child in children) {
            if (child.name in preserveNames) continue
            try {
                val filesInside = if (child.isDirectory) {
                    child.walkTopDown().count { it.isFile }
                } else {
                    1
                }
                val ok = if (child.isDirectory) child.deleteRecursively() else child.delete()
                if (ok) {
                    deletedCount += filesInside
                } else {
                    failedNames.add(child.name)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failedNames.add(child.name)
            }
        }
        return DirClearStats(deletedCount, failedNames)
    }

    private fun sha256Key(raw: String): String {
        val canonical = raw.trim().substringBefore("#")
        return MessageDigest.getInstance("SHA-256")
            .digest(canonical.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
    }
}
