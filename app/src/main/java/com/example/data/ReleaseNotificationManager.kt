package com.example.data

import android.Manifest
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.security.MessageDigest

/**
 * Pengelola penjadwalan latar belakang berbasis JobScheduler untuk memeriksa rilis episode terbaru
 * dari daftar favorit pengguna tanpa memerlukan worker library eksternal tambahan.
 */
object ReleaseNotificationManager {
    private const val TAG = "ReleaseNotifManager"
    const val JOB_ID = 4201
    const val CHANNEL_ID = "vibestream_release_updates"
    private const val NOTIFICATION_ID = 4202
    private const val CHECK_INTERVAL_MS = 6L * 60L * 60L * 1000L
    private const val PREFS_NAME = "vibestream_release_notif"
    private const val KEY_NOTIFIED_HASHES = "notified_hashes"

    fun hasNotificationPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun ensureNotificationChannel(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            val existing = manager.getNotificationChannel(CHANNEL_ID)
            if (existing == null) {
                val channel = NotificationChannel(
                    CHANNEL_ID,
                    "Pemberitahuan Rilis Episode",
                    NotificationManager.IMPORTANCE_DEFAULT
                ).apply {
                    description = "Memberitahu saat episode baru dari anime atau donghua favorit tersedia"
                }
                manager.createNotificationChannel(channel)
            }
        }
    }

    fun schedule(context: Context): Boolean {
        val appContext = context.applicationContext
        ensureNotificationChannel(appContext)
        val scheduler = appContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
        val component = ComponentName(appContext, ReleaseCheckJobService::class.java)
        val jobInfo = JobInfo.Builder(JOB_ID, component)
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPeriodic(CHECK_INTERVAL_MS)
            .setPersisted(false)
            .build()
        return scheduler.schedule(jobInfo) == JobScheduler.RESULT_SUCCESS
    }

    fun cancel(context: Context) {
        val scheduler = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
        scheduler?.cancel(JOB_ID)
    }

    fun isScheduled(context: Context): Boolean {
        val scheduler = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return false
        return scheduler.allPendingJobs.any { it.id == JOB_ID }
    }

    internal fun normalizeSeriesTitle(rawTitle: String): String {
        return rawTitle
            .replace(Regex("(?i)\\s*subtitle\\s*indonesia.*"), "")
            .replace(Regex("(?i)\\s*sub\\s*indo.*"), "")
            .replace(Regex("(?i)\\s*(episode|eps|ep)\\s*\\d+.*"), "")
            .replace(Regex("[^a-zA-Z0-9]"), "")
            .lowercase()
            .trim()
    }

    internal fun detectNewBookmarkedReleases(
        bookmarks: List<ScrapedAnime>,
        latestUpdates: List<ScrapedAnime>,
        alreadyNotifiedHashes: Set<String>
    ): List<ScrapedAnime> {
        if (bookmarks.isEmpty() || latestUpdates.isEmpty()) return emptyList()
        val bookmarkedTitles = bookmarks
            .map { normalizeSeriesTitle(it.title) }
            .filter { it.length >= 3 }
            .toSet()
        if (bookmarkedTitles.isEmpty()) return emptyList()

        return latestUpdates
            .filter { item ->
                val linkHash = sha256(item.link)
                if (linkHash in alreadyNotifiedHashes) return@filter false
                val itemSeriesTitle = normalizeSeriesTitle(item.title)
                itemSeriesTitle.length >= 3 && bookmarkedTitles.any { saved ->
                    itemSeriesTitle == saved || itemSeriesTitle.contains(saved) || saved.contains(itemSeriesTitle)
                }
            }
            .distinctBy { it.link }
    }

    @SuppressLint("MissingPermission")
    suspend fun checkAndNotify(
        context: Context,
        animeRepository: AnimeRepository? = null,
        libraryRepository: UserLibraryRepository? = null,
        prefsRepository: PreferencesRepository? = null
    ): Int {
        val appContext = context.applicationContext
        val effectivePrefsRepo = prefsRepository ?: LocalPreferencesRepository(appContext)
        if (!effectivePrefsRepo.playbackPreferences.value.notifyUpdates || !hasNotificationPermission(appContext)) {
            return 0
        }

        val effectiveLibRepo = libraryRepository
            ?: LocalUserLibraryRepository(AppDatabase.getDatabase(appContext).savedAnimeDao())
        val bookmarks = effectiveLibRepo.bookmarksFlow.first()
        if (bookmarks.isEmpty()) return 0

        val effectiveAnimeRepo = animeRepository ?: MultiSourceAnimeRepository(appContext)
        val latestUpdates = effectiveAnimeRepo.getLatestUpdates(phase1Timeout = 9000L, forceRefresh = true)

        val notifPrefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedHashes = notifPrefs.getStringSet(KEY_NOTIFIED_HASHES, emptySet())?.toMutableSet() ?: mutableSetOf()

        val newReleases = detectNewBookmarkedReleases(bookmarks, latestUpdates, savedHashes)
        if (newReleases.isEmpty()) return 0

        ensureNotificationChannel(appContext)
        val intent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            appContext,
            0,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val first = newReleases.first()
        val titleText = if (newReleases.size == 1) {
            "Rilis Baru: ${first.title}"
        } else {
            "${newReleases.size} Episode Favorit Baru Tersedia"
        }
        val bodyText = if (newReleases.size == 1) {
            "${first.episode} sudah tersedia untuk ditonton."
        } else {
            newReleases.take(3).joinToString(", ") { "${it.title} (${it.episode})" }
        }

        val notification = NotificationCompat.Builder(appContext, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher_round)
            .setContentTitle(titleText)
            .setContentText(bodyText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        try {
            NotificationManagerCompat.from(appContext).notify(NOTIFICATION_ID, notification)
            newReleases.forEach { savedHashes.add(sha256(it.link)) }
            val trimmed = savedHashes.toList().takeLast(200).toSet()
            notifPrefs.edit().putStringSet(KEY_NOTIFIED_HASHES, trimmed).apply()
            return newReleases.size
        } catch (se: SecurityException) {
            Log.w(TAG, "Notification permission denied: ${se.message}")
            return 0
        }
    }

    internal fun sha256(value: String): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(value.trim().toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
    }
}

class ReleaseCheckJobService : JobService() {
    private var serviceScope: CoroutineScope? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        serviceScope = scope
        scope.launch {
            var reschedule = false
            try {
                ReleaseNotificationManager.checkAndNotify(applicationContext)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("ReleaseCheckJobService", "Background release check failed: ${e.message}")
                reschedule = true
            } finally {
                jobFinished(params, reschedule)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        serviceScope?.cancel()
        serviceScope = null
        return true
    }
}
