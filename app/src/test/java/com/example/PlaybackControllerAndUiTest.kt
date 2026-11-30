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
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.SubtitleTrack
import com.example.playback.PlaybackController
import com.example.playback.PlayerSubtitleTrack
import com.example.playback.PlayerTrackHelper
import com.example.ui.AnimeViewModel
import com.example.ui.PlaybackEngine
import com.example.ui.PlayerManager
import com.example.ui.player.controls.AutoPlayCountdownOverlay
import com.example.ui.player.controls.PlaybackErrorOverlay
import com.example.ui.player.controls.PlayerSettingsDialog
import com.example.ui.player.controls.ResolvingOverlay
import com.example.ui.player.web.WebPlayerCrashOverlay
import com.example.ui.player.web.WebPlayerSandboxPolicy
import com.example.ui.player.web.WebPlayerTopBar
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

    @Test
    fun `test player track helper builds media item with subtitles and normalizes quality`() {
        assertEquals("1080p", PlayerTrackHelper.normalizeQualityLabel("Full HD 1080"))
        assertEquals("Auto", PlayerTrackHelper.normalizeQualityLabel("Best"))

        val stream = ResolvedStream(
            url = "https://cdn.example.com/episode.m3u8?token=SECRET123",
            mediaType = StreamMediaType.HLS,
            protocol = StreamProtocol.HLS,
            subtitles = listOf(
                SubtitleTrack(
                    url = "https://cdn.example.com/subs/id.srt",
                    language = "id",
                    label = "Indonesia"
                )
            )
        )
        val item = PlayerTrackHelper.buildMediaItem(stream)
        assertEquals("application/x-mpegURL", item.localConfiguration?.mimeType)
        assertEquals(1, item.localConfiguration?.subtitleConfigurations?.size)
        assertEquals("Indonesia", item.localConfiguration?.subtitleConfigurations?.first()?.label)
        assertTrue(PlayerTrackHelper.redactUrl(stream.url).contains("token=REDACTED"))

        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerManager = PlayerManager.getInstance(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = PlaybackController(context, playerManager, scope)
            controller.dispose()
            assertFalse(controller.state.value.isResolving)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `test player settings dialog allows selecting speed, quality, and subtitle tracks`() {
        var selectedSpeed = 1.0f
        var selectedQuality = "Auto"
        var selectedSub: String? = "0_0"

        val subs = listOf(
            PlayerSubtitleTrack(
                id = "0_0",
                label = "Indonesia",
                language = "id",
                groupIndex = 0,
                trackIndex = 0,
                isSelected = true
            ),
            PlayerSubtitleTrack(
                id = "0_1",
                label = "English",
                language = "en",
                groupIndex = 0,
                trackIndex = 1,
                isSelected = false
            )
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                PlayerSettingsDialog(
                    playbackSpeed = selectedSpeed,
                    currentQuality = selectedQuality,
                    availableQualities = listOf("Auto", "1080p", "720p"),
                    availableSubtitles = subs,
                    selectedSubtitleId = selectedSub,
                    subtitlesDisabled = false,
                    onSpeedSelected = { selectedSpeed = it },
                    onQualitySelected = { selectedQuality = it },
                    onSubtitleSelected = { selectedSub = it },
                    onDismissRequest = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("speed_option_1.5").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("quality_option_720p").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("subtitle_option_0_1").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        assertEquals(1.5f, selectedSpeed, 0.01f)
        assertEquals("720p", selectedQuality)
        assertEquals("0_1", selectedSub)

        composeTestRule.onNodeWithTag("subtitle_option_off").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(null, selectedSub)
    }

    @Test
    fun `test web player sandbox policy enforces http allowlist, blocks ads, and strips sensitive HLS headers`() {
        assertTrue(WebPlayerSandboxPolicy.isAllowedNavigationUrl("https://cdn.example.com/embed/1"))
        assertFalse(WebPlayerSandboxPolicy.isAllowedNavigationUrl("javascript:alert(1)"))
        assertFalse(WebPlayerSandboxPolicy.isAllowedNavigationUrl("intent://scan/#Intent"))
        assertFalse(WebPlayerSandboxPolicy.isAllowedNavigationUrl("file:///etc/passwd"))

        assertTrue(
            WebPlayerSandboxPolicy.isAdOrTrackerUrl(
                "https://pagead2.googlesyndication.com/pagead/js/adsbygoogle.js",
                primaryHost = "cdn.example.com"
            )
        )
        assertFalse(
            WebPlayerSandboxPolicy.isAdOrTrackerUrl(
                "https://cdn.example.com/hls/segment01.ts",
                primaryHost = "cdn.example.com"
            )
        )

        val hlsHeaders = WebPlayerSandboxPolicy.sanitizeHlsXhrHeaders(
            mapOf(
                "Cookie" to "session=secret",
                "Authorization" to "Bearer secret",
                "Referer" to "https://embed.example.com/",
                "X-Stream-Token" to "ok-token"
            )
        )
        assertFalse(hlsHeaders.containsKey("Cookie"))
        assertFalse(hlsHeaders.containsKey("Authorization"))
        assertFalse(hlsHeaders.containsKey("Referer"))
        assertEquals("ok-token", hlsHeaders["X-Stream-Token"])

        val html = WebPlayerSandboxPolicy.buildHlsPlayerHtml(
            "https://cdn.example.com/master.m3u8",
            mapOf("Cookie" to "secret", "X-Custom" to "val")
        )
        assertTrue(html.contains("file:///android_asset/hls.min.js"))
        assertFalse(html.contains("cdn.jsdelivr.net"))
        assertFalse(html.contains("secret"))
    }

    @Test
    fun `test web player overlays expose accessible switch, reload, and crash recovery actions`() {
        var exoClicks = 0
        var reloadClicks = 0
        var crashReloadClicks = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                androidx.compose.foundation.layout.Box {
                    WebPlayerTopBar(
                        isFullscreen = false,
                        onBack = {},
                        onSwitchToExo = { exoClicks++ },
                        onReload = { reloadClicks++ },
                        onOpenServerSelector = {},
                        onToggleFullscreen = {}
                    )
                    WebPlayerCrashOverlay(
                        onReloadWeb = { crashReloadClicks++ },
                        onSwitchToExo = { exoClicks++ }
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("web_player_crash_reload_btn").performClick()
        composeTestRule.onNodeWithTag("web_player_crash_exo_btn").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, crashReloadClicks)
        assertEquals(1, exoClicks)
    }

    @Test
    fun `test nested HTTP error unwrapping, blank embed fast-fail, and aspect ratio controls`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerManager = PlayerManager.getInstance(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            // 1. Blank embed fast-fail
            val controller = PlaybackController(context, playerManager, scope)
            controller.startStream(embedUrl = "   ", serverName = "Mirror 1")
            assertFalse(controller.state.value.isResolving)
            assertTrue(controller.state.value.hasPlaybackError)

            // 2. Nested HTTP 404 inside wrapper IOException unwraps to FallbackToWeb / FatalError
            val dataSpec = androidx.media3.datasource.DataSpec(android.net.Uri.parse("https://cdn.example.com/v.mp4"))
            val http404 = androidx.media3.datasource.HttpDataSource.InvalidResponseCodeException(
                404,
                "Not Found",
                null,
                emptyMap(),
                dataSpec,
                ByteArray(0)
            )
            val wrappedError = PlaybackException(
                "Source error",
                IOException("Wrapper stream failure", http404),
                PlaybackException.ERROR_CODE_IO_UNSPECIFIED
            )
            val action = com.example.ui.PlaybackErrorClassifier.classify(
                error = wrappedError,
                session = com.example.ui.PlaybackSession(
                    streamUrl = "https://embed.example.com/1",
                    serverName = "Mirror 1"
                )
            )
            assertTrue(
                "Expected FallbackToWeb on nested HTTP 404, got $action",
                action is com.example.ui.PlaybackAction.FallbackToWeb
            )
        } finally {
            scope.cancel()
        }

        // 3. PlayerDeviceControlHelper aspect cycle
        val m1 = com.example.playback.PlayerDeviceControlHelper.nextResizeMode(
            androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        )
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM, m1)
        val m2 = com.example.playback.PlayerDeviceControlHelper.nextResizeMode(m1)
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FILL, m2)
        val m3 = com.example.playback.PlayerDeviceControlHelper.nextResizeMode(m2)
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT, m3)

        // 4. PlayerSettingsDialog aspect ratio & PlayerControlsOverlay quick CC button
        var selectedResizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
        var ccToggles = 0
        val showSettings = androidx.compose.runtime.mutableStateOf(true)

        composeTestRule.setContent {
            MyApplicationTheme {
                if (showSettings.value) {
                    PlayerSettingsDialog(
                        playbackSpeed = 1.0f,
                        currentQuality = "Auto",
                        resizeMode = selectedResizeMode,
                        currentServerName = "Blogger",
                        actualResolution = "1080p",
                        onSpeedSelected = {},
                        onQualitySelected = {},
                        onAspectRatioSelected = { selectedResizeMode = it },
                        onDismissRequest = {}
                    )
                } else {
                    com.example.ui.player.controls.PlayerControlsOverlay(
                        title = "Episode 10",
                        isPlaying = true,
                        currentPosition = 30_000L,
                        bufferedPosition = 90_000L,
                        duration = 600_000L,
                        playbackSpeed = 1.0f,
                        bandwidthSpeedText = "4.8 Mbps",
                        actualResolution = "1080p",
                        hasSubtitles = true,
                        subtitlesEnabled = true,
                        currentServerName = "Blogger",
                        resizeMode = selectedResizeMode,
                        isLocked = false,
                        isFullscreen = false,
                        batteryLevel = 80,
                        currentTimeString = "19:30",
                        currentEpisodeIndex = 0,
                        totalEpisodes = 12,
                        onPlayPauseToggle = {},
                        onSeek = {},
                        onRewind10 = {},
                        onForward10 = {},
                        onToggleSubtitle = { ccToggles++ },
                        onEpisodeChange = {},
                        onPlaybackSpeedCycle = {},
                        onLockToggle = {},
                        onSettingsClick = {},
                        onServerSelectorClick = {},
                        onSwitchToWeb = {},
                        onToggleAspectRatio = {},
                        onToggleFullscreen = {},
                        onBack = {},
                        onDismissControls = {}
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("aspect_option_zoom").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertEquals(androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_ZOOM, selectedResizeMode)

        showSettings.value = false
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("1080p").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_subtitle_btn").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, ccToggles)

        // 5. EpisodePlaybackChapters metadata & heuristic fallback
        val fallbackChapters = com.example.playback.EpisodePlaybackChapters()
        val heuristicIntro = fallbackChapters.activeSkippableSegment(positionMs = 15_000L, durationMs = 1_400_000L)
        assertEquals(com.example.playback.ChapterSegmentType.INTRO, heuristicIntro?.type)
        assertEquals(100_000L, heuristicIntro?.endMs)

        val backendChapters = com.example.playback.EpisodePlaybackChapters(
            markers = listOf(
                com.example.playback.EpisodeChapterMarker(
                    title = "Lagu Pembuka",
                    startMs = 60_000L,
                    endMs = 150_000L,
                    type = com.example.playback.ChapterSegmentType.INTRO
                )
            )
        )
        assertEquals(null, backendChapters.activeSkippableSegment(positionMs = 10_000L, durationMs = 1_400_000L))
        val explicitIntro = backendChapters.activeSkippableSegment(positionMs = 90_000L, durationMs = 1_400_000L)
        assertEquals("Lewati Intro", explicitIntro?.skipActionLabel())
        assertEquals(150_000L, explicitIntro?.endMs)
    }

    @Test
    fun `test chapter metadata repository cleans titles, extracts episode numbers, and parses AniSkip JSON`() {
        val repo = com.example.data.NetworkChapterMetadataRepository()

        assertEquals(
            "Sousou no Frieren",
            repo.cleanSearchTitle("Sousou no Frieren Episode 14 Subtitle Indonesia")
        )
        assertEquals(
            "Solo Leveling Season 2",
            repo.cleanSearchTitle("[Batch] Solo Leveling Season 2 Ep 05 Sub Indo")
        )
        assertEquals(
            14,
            repo.extractEpisodeNumber("Sousou no Frieren Episode 14 Subtitle Indonesia", "https://example.com/ep-14/")
        )
        assertEquals(
            8,
            repo.extractEpisodeNumber("Special Video", "https://example.com/renegade-episode-8/")
        )

        val jikanJson = """{"data":[{"mal_id":52991,"title":"Sousou no Frieren"}]}"""
        assertEquals(52991, repo.parseJikanMalId(jikanJson))
        assertEquals(null, repo.parseJikanMalId("""{"data":[]}"""))

        val aniSkipJson = """
            {
              "found": true,
              "results": [
                {"skipType":"ed","interval":{"startTime":1320.5,"endTime":1410.0}},
                {"skipType":"op","interval":{"startTime":45.0,"endTime":135.0}},
                {"skipType":"recap","interval":{"startTime":0.0,"endTime":30.0}}
              ]
            }
        """.trimIndent()
        val parsed = repo.parseAniSkipChapters(aniSkipJson)
        assertEquals(3, parsed.markers.size)
        assertEquals(com.example.playback.ChapterSegmentType.RECAP, parsed.markers[0].type)
        assertEquals(com.example.playback.ChapterSegmentType.INTRO, parsed.markers[1].type)
        assertEquals(45_000L, parsed.markers[1].startMs)
        assertEquals(135_000L, parsed.markers[1].endMs)
        assertEquals(com.example.playback.ChapterSegmentType.OUTRO, parsed.markers[2].type)
    }
}
