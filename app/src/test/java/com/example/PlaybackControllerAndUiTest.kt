package com.example

import android.app.Application
import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.media3.common.PlaybackException
import androidx.test.core.app.ApplicationProvider
import com.example.data.AnimeDetail
import com.example.data.AnimeRepository
import com.example.data.EpisodeDetail
import com.example.data.LocalPreferencesRepository
import com.example.data.ReleaseNotificationManager
import com.example.data.ScrapedAnime
import com.example.data.UserLibraryRepository
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.playback.PlaybackController
import com.example.ui.AnimeViewModel
import com.example.ui.PlaybackEngine
import com.example.ui.PlayerManager
import com.example.ui.player.controls.AutoPlayCountdownOverlay
import com.example.ui.player.controls.PlaybackErrorOverlay
import com.example.ui.player.controls.ResolvingOverlay
import com.example.ui.screens.ProfileScreen
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackControllerAndUiTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    @Test
    fun `test release notification manager detects bookmarked new releases and deduplicates sent links`() {
        val bookmarks = listOf(
            ScrapedAnime(
                title = "Soul Land 2: The Peerless Tang Clan",
                link = "https://anichin.cafe/soul-land-2/",
                imageUrl = "",
                status = "Ongoing",
                episode = "Episode 79"
            )
        )
        val latestUpdates = listOf(
            ScrapedAnime(
                title = "Soul Land 2 Episode 80 Subtitle Indonesia",
                link = "https://anichin.cafe/soul-land-2-episode-80/",
                imageUrl = "",
                status = "Ongoing",
                episode = "Ep 80"
            ),
            ScrapedAnime(
                title = "Unrelated Show Episode 3 Sub Indo",
                link = "https://anichin.cafe/unrelated-episode-3/",
                imageUrl = "",
                status = "Ongoing",
                episode = "Ep 3"
            )
        )

        val firstPass = ReleaseNotificationManager.detectNewBookmarkedReleases(
            bookmarks = bookmarks,
            latestUpdates = latestUpdates,
            alreadyNotifiedHashes = emptySet()
        )
        assertEquals(1, firstPass.size)
        assertEquals("https://anichin.cafe/soul-land-2-episode-80/", firstPass.first().link)

        val secondPass = ReleaseNotificationManager.detectNewBookmarkedReleases(
            bookmarks = bookmarks,
            latestUpdates = latestUpdates,
            alreadyNotifiedHashes = setOf(ReleaseNotificationManager.sha256("https://anichin.cafe/soul-land-2-episode-80/"))
        )
        assertTrue("Already notified episode should not alert again", secondPass.isEmpty())
    }

    @Test
    fun `test release notification manager schedules and cancels periodic JobScheduler job`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        ReleaseNotificationManager.cancel(context)
        assertFalse(ReleaseNotificationManager.isScheduled(context))

        val scheduled = ReleaseNotificationManager.schedule(context)
        assertTrue("JobScheduler.schedule should succeed", scheduled)
        assertTrue(ReleaseNotificationManager.isScheduled(context))

        val jobScheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
        assertTrue(jobScheduler.allPendingJobs.any { it.id == ReleaseNotificationManager.JOB_ID })

        ReleaseNotificationManager.cancel(context)
        assertFalse(ReleaseNotificationManager.isScheduled(context))
    }

    @Test
    fun `test release notification checkAndNotify posts notification once per episode with fake repositories`() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(app).grantPermissions(android.Manifest.permission.POST_NOTIFICATIONS)
        app.getSharedPreferences("vibestream_release_notif", Context.MODE_PRIVATE).edit().clear().commit()

        val prefsRepo = LocalPreferencesRepository(app)
        prefsRepo.updatePlaybackPreferences { it.copy(notifyUpdates = true) }

        val fakeLibraryRepo = object : UserLibraryRepository {
            override val bookmarksFlow: Flow<List<ScrapedAnime>> = MutableStateFlow(
                listOf(
                    ScrapedAnime(
                        title = "Renegade Immortal",
                        link = "https://anichin.cafe/renegade-immortal/",
                        imageUrl = "",
                        status = "Ongoing",
                        episode = "Episode 60"
                    )
                )
            )
            override val historyFlow: Flow<List<ScrapedAnime>> = MutableStateFlow(emptyList())
            override suspend fun saveBookmark(anime: ScrapedAnime) = Unit
            override suspend fun removeBookmark(link: String) = Unit
            override suspend fun clearBookmarks() = Unit
            override suspend fun recordHistory(link: String, title: String, imageUrl: String) = Unit
            override suspend fun removeHistoryItem(link: String) = Unit
            override suspend fun clearHistory() = Unit
            override suspend fun clearAll() = Unit
        }

        val fakeAnimeRepo = object : AnimeRepository {
            override fun initialize(context: Context) = Unit
            override suspend fun getLatestUpdates(phase1Timeout: Long, forceRefresh: Boolean): List<ScrapedAnime> {
                return listOf(
                    ScrapedAnime(
                        title = "Renegade Immortal Episode 61 Sub Indo",
                        link = "https://anichin.cafe/renegade-immortal-episode-61/",
                        imageUrl = "",
                        status = "Ongoing",
                        episode = "Episode 61"
                    )
                )
            }
            override suspend fun getPageUpdates(page: Int, timeout: Long, forceRefresh: Boolean): List<ScrapedAnime> = emptyList()
            override suspend fun searchAnime(query: String, timeout: Long): List<ScrapedAnime> = emptyList()
            override suspend fun getAnimeDetail(url: String, timeout: Long, forceRefresh: Boolean): AnimeDetail? = null
            override suspend fun getEpisodeDetail(url: String, timeout: Long, forceRefresh: Boolean): EpisodeDetail? = null
            override fun invalidateCache() = Unit
        }

        val notifManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val firstNotifCount = ReleaseNotificationManager.checkAndNotify(
            context = app,
            animeRepository = fakeAnimeRepo,
            libraryRepository = fakeLibraryRepo,
            prefsRepository = prefsRepo
        )
        assertEquals(1, firstNotifCount)
        assertTrue(shadowOf(notifManager).allNotifications.isNotEmpty())

        val secondNotifCount = ReleaseNotificationManager.checkAndNotify(
            context = app,
            animeRepository = fakeAnimeRepo,
            libraryRepository = fakeLibraryRepo,
            prefsRepository = prefsRepo
        )
        assertEquals(0, secondNotifCount)
    }

    @Test
    fun `test playback controller transitions from EXO to manual WEBVIEW and handles errors`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerManager = PlayerManager.getInstance(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = PlaybackController(context, playerManager, scope)

            controller.switchToWebManual()
            assertEquals(PlaybackEngine.WEBVIEW, controller.state.value.activeEngine)
            assertTrue(controller.state.value.fallbackPreferIframe)
            assertFalse(controller.state.value.hasPlaybackError)

            val malformedError = PlaybackException(
                "Malformed manifest",
                IllegalArgumentException("Bad #EXTM3U"),
                PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED
            )
            val freshController = PlaybackController(context, playerManager, scope)
            freshController.handlePlayerError(malformedError, currentPositionMs = 5_000L)
            assertEquals(PlaybackEngine.WEBVIEW, freshController.state.value.activeEngine)
            assertFalse(freshController.state.value.hasPlaybackError)

            val thirdController = PlaybackController(context, playerManager, scope)
            val cleartextError = PlaybackException(
                "Cleartext blocked",
                IOException("Cleartext not permitted"),
                PlaybackException.ERROR_CODE_IO_CLEARTEXT_NOT_PERMITTED
            )
            thirdController.handlePlayerError(cleartextError, currentPositionMs = 0L)
            assertEquals(PlaybackEngine.WEBVIEW, thirdController.state.value.activeEngine)

            val cand = StreamCandidate(
                url = "https://cdn.example.com/master.m3u8",
                protocol = StreamProtocol.HLS,
                isDirectVideo = true
            )
            assertEquals(StreamProtocol.HLS, cand.protocol)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `test player status overlays Compose UI displays resolving stage, error actions, and autoplay controls`() {
        var retryClicks = 0
        var webClicks = 0
        var serverClicks = 0
        var playNowClicks = 0
        var cancelClicks = 0
        val stageState = androidx.compose.runtime.mutableIntStateOf(0)

        composeTestRule.setContent {
            MyApplicationTheme {
                when (stageState.intValue) {
                    0 -> ResolvingOverlay(stageLabel = "Memeriksa format stream...")
                    1 -> PlaybackErrorOverlay(
                        errorMessage = "Server menolak koneksi (HTTP 403)",
                        onRetry = { retryClicks++ },
                        onSwitchToWeb = { webClicks++ },
                        onOpenServerSelector = { serverClicks++ }
                    )
                    else -> AutoPlayCountdownOverlay(
                        nextEpisodeTitle = "Episode 12",
                        secondsRemaining = 4,
                        onPlayNow = { playNowClicks++ },
                        onCancel = { cancelClicks++ }
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        // Stage 0: Resolving
        composeTestRule.onNodeWithText("Memeriksa format stream...").assertIsDisplayed()

        // Stage 1: Error Overlay
        stageState.intValue = 1
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Server menolak koneksi (HTTP 403)").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_error_retry_btn").performClick()
        composeTestRule.onNodeWithTag("player_error_web_btn").performClick()
        composeTestRule.onNodeWithTag("player_error_server_btn").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, retryClicks)
        assertEquals(1, webClicks)
        assertEquals(1, serverClicks)

        // Stage 2: Auto-Play Countdown Overlay
        stageState.intValue = 2
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Episode berikutnya dalam 4d").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_autoplay_now_btn").performClick()
        composeTestRule.onNodeWithTag("player_autoplay_cancel_btn").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, playNowClicks)
        assertEquals(1, cancelClicks)
    }

    @Test
    fun `test profile screen Compose UI renders honest decoder label, interactive controls, and toggles preferences`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val viewModel = AnimeViewModel(app)
        val initialHardwareAccel = viewModel.playbackPreferences.value.hardwareAccel

        composeTestRule.setContent {
            MyApplicationTheme {
                ProfileScreen(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Decoder Ekstensi Media3")
            .performScrollTo()
            .assertIsDisplayed()

        composeTestRule.onNodeWithText("Pemberitahuan Rilis")
            .performScrollTo()
            .assertIsDisplayed()

        composeTestRule.onNodeWithTag("profile_extension_decoder_switch")
            .performScrollTo()
            .performClick()
        composeTestRule.waitForIdle()

        assertEquals(!initialHardwareAccel, viewModel.playbackPreferences.value.hardwareAccel)

        composeTestRule.onNodeWithTag("profile_clear_cache_btn")
            .performScrollTo()
            .assertIsDisplayed()
    }
}
