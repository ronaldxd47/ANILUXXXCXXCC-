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
import androidx.test.core.app.ApplicationProvider
import com.example.data.AnimeDetail
import com.example.data.AnimeRepository
import com.example.data.DownloadGroup
import com.example.data.DownloadLink
import com.example.data.EpisodeDetail
import com.example.data.LocalPreferencesRepository
import com.example.data.ReleaseNotificationManager
import com.example.data.ScrapedAnime
import com.example.data.StreamEmbed
import com.example.data.UserLibraryRepository
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.StreamResolver
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.SubtitleTrack
import com.example.playback.PlaybackController
import com.example.playback.PlaybackEngineState
import com.example.playback.PlayerAspectRatio
import com.example.playback.PlayerAudioTrack
import com.example.playback.PlayerDeviceControlHelper
import com.example.playback.PlayerSubtitleTrack
import com.example.playback.PlayerTrackHelper
import com.example.playback.VlcTrackMetadata
import com.example.ui.AnimeViewModel
import com.example.ui.PlaybackEngine
import com.example.ui.PlayerFailure
import com.example.ui.PlayerFailureKind
import com.example.ui.PlayerManager
import com.example.ui.VlcPlaybackListener
import com.example.ui.player.controls.AutoPlayCountdownOverlay
import com.example.ui.player.controls.BufferingOverlay
import com.example.ui.player.controls.PlaybackErrorOverlay
import com.example.ui.player.controls.PlayerControlsOverlay
import com.example.ui.player.controls.PlayerSettingsDialog
import com.example.ui.player.controls.ResolvingOverlay
import com.example.ui.player.controls.VideoOutputWarningBanner
import com.example.ui.player.web.WebPlayerCrashOverlay
import com.example.ui.player.web.WebPlayerSandboxPolicy
import com.example.ui.player.web.WebPlayerTopBar
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ProfileScreen
import com.example.ui.screens.UnifiedDownloadDialog
import com.example.ui.screens.UnifiedDownloadSection
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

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
    fun `test playback controller avoids duplicate resolution and cancels stale episode jobs via generation guard`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerManager = PlayerManager.getInstance(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            // 1. Empty candidates hanya memanggil resolver 1x dan fallback ke WEBVIEW
            var emptyResolveCalls = 0
            val singlePassController = PlaybackController(
                context = context,
                playerManager = playerManager,
                scope = scope,
                candidatesResolver = { _, _, _ ->
                    emptyResolveCalls++
                    emptyList()
                }
            )
            singlePassController.startStream("https://embed.example.com/ep1", "Mirror 1")
            assertEquals(1, emptyResolveCalls)
            assertEquals(PlaybackEngine.WEBVIEW, singlePassController.state.value.activeEngine)
            assertFalse(singlePassController.state.value.isResolving)

            // 2. Generation guard membatalkan episode lama saat user berpindah cepat ke episode baru
            val ep1Gate = CompletableDeferred<Unit>()
            val switchingController = PlaybackController(
                context = context,
                playerManager = playerManager,
                scope = scope,
                candidatesResolver = { _, url, _ ->
                    if (url.contains("ep1")) {
                        ep1Gate.await()
                        listOf(
                            StreamCandidate(
                                url = "https://embed.example.com/stale-ep1",
                                protocol = StreamProtocol.WEB_EMBED,
                                isDirectVideo = false
                            )
                        )
                    } else {
                        listOf(
                            StreamCandidate(
                                url = "https://cdn.example.com/ep2/master.m3u8",
                                protocol = StreamProtocol.HLS,
                                isDirectVideo = true
                            )
                        )
                    }
                }
            )

            switchingController.startStream("https://embed.example.com/ep1", "Server 1")
            switchingController.startStream("https://embed.example.com/ep2", "Server 2")
            ep1Gate.complete(Unit)

            assertEquals("https://embed.example.com/ep2", switchingController.state.value.activeEmbedUrl)
            assertEquals("Server 2", switchingController.state.value.currentServerName)
            assertEquals(
                "https://cdn.example.com/ep2/master.m3u8",
                switchingController.state.value.resolvedStream?.url
            )
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `test playback controller transitions from VLC to manual WEBVIEW and handles LibVLC failures`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerManager = PlayerManager.getInstance(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = PlaybackController(context, playerManager, scope)
            controller.switchToWebManual()
            assertEquals(PlaybackEngine.WEBVIEW, controller.state.value.activeEngine)
            assertTrue(controller.state.value.fallbackPreferIframe)
            assertFalse(controller.state.value.hasPlaybackError)

            val malformedFailure = PlayerFailure(
                kind = PlayerFailureKind.MALFORMED_OR_UNSUPPORTED,
                message = "Bad #EXTM3U"
            )
            val freshController = PlaybackController(context, playerManager, scope)
            freshController.handlePlayerFailure(malformedFailure, currentPositionMs = 5_000L)
            assertEquals(PlaybackEngine.WEBVIEW, freshController.state.value.activeEngine)
            assertFalse(freshController.state.value.hasPlaybackError)

            val cleartextController = PlaybackController(context, playerManager, scope)
            cleartextController.handlePlayerFailure(
                PlayerFailure(PlayerFailureKind.CLEARTEXT_BLOCKED, "Cleartext not permitted"),
                currentPositionMs = 0L
            )
            assertEquals(PlaybackEngine.WEBVIEW, cleartextController.state.value.activeEngine)

            val voutController = PlaybackController(context, playerManager, scope)
            voutController.handlePlayerFailure(
                PlayerFailure(PlayerFailureKind.NO_VIDEO_OUTPUT, "Audio running without video"),
                currentPositionMs = 1_500L
            )
            assertTrue(voutController.state.value.session.softwareFallbackAttempted)
            assertEquals(1, voutController.state.value.session.nativeAttempts)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `test player manager black screen diagnostics detects no vout, audio only, and recovers on valid vout`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val pm = PlayerManager.getInstance(context)
        val observedFailures = mutableListOf<PlayerFailure>()

        pm.initializePlayer(
            listener = object : VlcPlaybackListener {
                override fun onPlaybackFailure(failure: PlayerFailure) {
                    observedFailures.add(failure)
                }
            }
        )

        // 1. Playing tetapi vout == 0 dan hasVideo == true -> NO_VIDEO_OUTPUT
        pm.applyDiagnosticSnapshotForTest(
            state = PlaybackEngineState.PLAYING,
            vout = 0,
            hasVideo = true,
            hasAudio = true
        )
        assertTrue(pm.noVideoOutputDetected.value)
        assertFalse(pm.isAudioOnly.value)
        assertEquals(PlayerFailureKind.NO_VIDEO_OUTPUT, observedFailures.lastOrNull()?.kind)

        // 2. Playing dengan hasVideo == false dan hasAudio == true -> AUDIO_ONLY
        pm.applyDiagnosticSnapshotForTest(
            state = PlaybackEngineState.PLAYING,
            vout = 0,
            hasVideo = false,
            hasAudio = true
        )
        assertTrue(pm.isAudioOnly.value)
        assertTrue(pm.noVideoOutputDetected.value)
        assertEquals(PlayerFailureKind.AUDIO_ONLY, observedFailures.lastOrNull()?.kind)

        // 3. Vout aktif -> warning bersih & metadata resolusi terisi
        pm.applyDiagnosticSnapshotForTest(
            state = PlaybackEngineState.PLAYING,
            vout = 1,
            hasVideo = true,
            hasAudio = true,
            metadata = VlcTrackMetadata(
                videoWidth = 1920,
                videoHeight = 1080,
                videoCodec = "h264",
                audioCodec = "aac",
                fps = 23.976f,
                resolutionLabel = "1080p"
            )
        )
        assertFalse(pm.noVideoOutputDetected.value)
        assertFalse(pm.isAudioOnly.value)
        assertEquals("1080p", pm.actualVideoResolution.value)
        assertEquals("h264", pm.trackMetadata.value.videoCodec)

        pm.releasePlayer()
        assertEquals(PlaybackEngineState.IDLE, pm.engineState.value)
        assertFalse(pm.noVideoOutputDetected.value)
    }

    @Test
    fun `test player status overlays Compose UI displays resolving, buffering, vout warning, error, and autoplay`() {
        var retryClicks = 0
        var swDecoderClicks = 0
        var webClicks = 0
        var serverClicks = 0
        var playNowClicks = 0
        var cancelClicks = 0
        val stageState = androidx.compose.runtime.mutableIntStateOf(0)

        composeTestRule.setContent {
            MyApplicationTheme {
                when (stageState.intValue) {
                    0 -> ResolvingOverlay(stageLabel = "Memeriksa format stream...")
                    1 -> BufferingOverlay(bufferingPercent = 42)
                    2 -> VideoOutputWarningBanner(
                        isAudioOnly = false,
                        canTrySoftwareDecoder = true,
                        onRetrySoftwareDecoder = { swDecoderClicks++ }
                    )
                    3 -> PlaybackErrorOverlay(
                        errorMessage = "Audio berjalan tanpa video",
                        canTrySoftwareDecoder = true,
                        onRetry = { retryClicks++ },
                        onRetrySoftwareDecoder = { swDecoderClicks++ },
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

        // Stage 1: Buffering percent
        stageState.intValue = 1
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Memuat video (42%)...").assertIsDisplayed()

        // Stage 2: Vout warning banner
        stageState.intValue = 2
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("player_vout_warning_banner").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_banner_sw_decoder_btn").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, swDecoderClicks)

        // Stage 3: Error Overlay
        stageState.intValue = 3
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Audio berjalan tanpa video").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_error_retry_btn").performClick()
        composeTestRule.onNodeWithTag("player_error_sw_decoder_btn").performClick()
        composeTestRule.onNodeWithTag("player_error_web_btn").performClick()
        composeTestRule.onNodeWithTag("player_error_server_btn").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, retryClicks)
        assertEquals(2, swDecoderClicks)
        assertEquals(1, webClicks)
        assertEquals(1, serverClicks)

        // Stage 4: Auto-Play Countdown Overlay
        stageState.intValue = 4
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithText("Episode berikutnya dalam 4d").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_autoplay_now_btn").performClick()
        composeTestRule.onNodeWithTag("player_autoplay_cancel_btn").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, playNowClicks)
        assertEquals(1, cancelClicks)
    }

    @Test
    fun `test profile screen Compose UI renders LibVLC hardware accel label, interactive controls, and toggles preferences`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val viewModel = AnimeViewModel(app)
        val initialHardwareAccel = viewModel.playbackPreferences.value.hardwareAccel

        composeTestRule.setContent {
            MyApplicationTheme {
                ProfileScreen(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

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
    fun `test player track helper builds LibVLC options, media options, filters unsafe subtitles, and redacts urls`() {
        assertEquals("1080p", PlayerTrackHelper.normalizeQualityLabel("Full HD 1080"))
        assertEquals("Auto", PlayerTrackHelper.normalizeQualityLabel("Best"))
        assertEquals("720p", PlayerTrackHelper.formatResolutionLabel(720))
        assertEquals("1080p", PlayerTrackHelper.formatResolutionLabel(1080))

        val vlcOpts = PlayerTrackHelper.buildLibVlcOptions(
            subtitleStyle = "Putih Bersih",
            networkCachingMs = 2000,
            userAgent = "CustomAgent/1.0"
        )
        assertTrue(vlcOpts.contains("--http-reconnect"))
        assertTrue(vlcOpts.contains("--http-user-agent=CustomAgent/1.0"))
        assertTrue(vlcOpts.contains("--network-caching=2000"))

        val stream = ResolvedStream(
            url = "https://cdn.example.com/episode.m3u8?token=SECRET123",
            mediaType = StreamMediaType.HLS,
            protocol = StreamProtocol.HLS,
            headers = mapOf("Referer" to "https://anichin.vip/", "User-Agent" to "UA/2.0"),
            requestPolicy = RequestPolicy(referer = "https://anichin.vip/", userAgent = "UA/2.0", cookie = "sid=1"),
            subtitles = listOf(
                SubtitleTrack(url = "https://cdn.example.com/subs/id.srt", language = "id", label = "Indonesia"),
                SubtitleTrack(url = "javascript:alert(1)", language = "xx", label = "Bad")
            )
        )
        val mediaOptsDirect = PlayerTrackHelper.buildMediaOptions(
            stream = stream,
            effectivePlaybackUrl = stream.url,
            useHardwareDecoder = false,
            dataSaverEnabled = true
        )
        assertTrue(mediaOptsDirect.contains(":network-caching=2500"))
        assertTrue(mediaOptsDirect.contains(":http-referrer=https://anichin.vip/"))
        assertTrue(mediaOptsDirect.contains(":http-user-agent=UA/2.0"))
        assertTrue(mediaOptsDirect.contains(":http-forward-cookies"))
        assertTrue(mediaOptsDirect.contains(":avcodec-hw=none"))
        assertTrue(mediaOptsDirect.contains(":no-mediacodec-dr"))

        val mediaOptsProxy = PlayerTrackHelper.buildMediaOptions(
            stream = stream,
            effectivePlaybackUrl = "http://127.0.0.1:42000/s/tok?url=...",
            useHardwareDecoder = true,
            dataSaverEnabled = false
        )
        assertFalse(mediaOptsProxy.any { it.startsWith(":http-referrer=") })
        assertFalse(mediaOptsProxy.contains(":avcodec-hw=none"))

        val safeSubs = PlayerTrackHelper.filterSafeExternalSubtitles(stream.subtitles)
        assertEquals(1, safeSubs.size)
        assertEquals("Indonesia", safeSubs.first().label)
        assertTrue(PlayerTrackHelper.redactUrl(stream.url).contains("token=REDACTED"))

        val sanitized = PlayerTrackHelper.sanitizeHeaders(
            mapOf("Host" to "evil.com", "User-Agent" to "UA", "Referer" to "https://site.com")
        )
        assertFalse(sanitized.containsKey("Host"))
        assertFalse(sanitized.containsKey("User-Agent"))
        assertEquals("https://site.com", sanitized["Referer"])
    }

    @Test
    fun `test player settings dialog allows selecting speed, aspect ratio, audio tracks, subtitle tracks, and displays LibVLC diagnostics`() {
        var selectedSpeed = 1.0f
        var selectedRatio = PlayerAspectRatio.BEST_FIT
        var selectedAudioId = 1
        var selectedSubId: Int? = 10

        val audioTracks = listOf(
            PlayerAudioTrack(id = 1, label = "Japanese [aac]", isSelected = true),
            PlayerAudioTrack(id = 2, label = "Indonesian Dub", isSelected = false)
        )
        val subs = listOf(
            PlayerSubtitleTrack(id = 10, label = "Indonesia", language = "id", isSelected = true),
            PlayerSubtitleTrack(id = 11, label = "English", language = "en", isSelected = false)
        )

        composeTestRule.setContent {
            MyApplicationTheme {
                PlayerSettingsDialog(
                    playbackSpeed = selectedSpeed,
                    aspectRatio = selectedRatio,
                    availableAudioTracks = audioTracks,
                    selectedAudioTrackId = selectedAudioId,
                    availableSubtitles = subs,
                    selectedSubtitleId = selectedSubId,
                    subtitlesDisabled = false,
                    currentServerName = "Server Anichin",
                    trackMetadata = VlcTrackMetadata(1920, 1080, "h264", "Japanese [aac]", 24f, "1080p"),
                    engineState = PlaybackEngineState.PLAYING,
                    voutCount = 1,
                    usingSoftwareDecoder = true,
                    onSpeedSelected = { selectedSpeed = it },
                    onAspectRatioSelected = { selectedRatio = it },
                    onAudioTrackSelected = { selectedAudioId = it },
                    onSubtitleSelected = { selectedSubId = it },
                    onDismissRequest = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("speed_option_1.5").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("aspect_option_fit_screen").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("audio_option_2").performScrollTo().performClick()
        composeTestRule.onNodeWithTag("subtitle_option_11").performScrollTo().performClick()
        composeTestRule.waitForIdle()

        assertEquals(1.5f, selectedSpeed, 0.01f)
        assertEquals(PlayerAspectRatio.FIT_SCREEN, selectedRatio)
        assertEquals(2, selectedAudioId)
        assertEquals(11, selectedSubId)

        composeTestRule.onNodeWithTag("subtitle_option_off").performScrollTo().performClick()
        composeTestRule.waitForIdle()
        assertNull(selectedSubId)

        composeTestRule.onNodeWithTag("player_diagnostics_card").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("Engine: LibVLC (Software Decoder)", substring = true).assertIsDisplayed()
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
    fun `test web player overlays expose accessible switch to LibVLC, reload, and crash recovery actions`() {
        var nativeClicks = 0
        var reloadClicks = 0
        var crashReloadClicks = 0

        composeTestRule.setContent {
            MyApplicationTheme {
                androidx.compose.foundation.layout.Box {
                    WebPlayerTopBar(
                        isFullscreen = false,
                        onBack = {},
                        onSwitchToNative = { nativeClicks++ },
                        onReload = { reloadClicks++ },
                        onOpenServerSelector = {},
                        onToggleFullscreen = {}
                    )
                    WebPlayerCrashOverlay(
                        onReloadWeb = { crashReloadClicks++ },
                        onSwitchToNative = { nativeClicks++ }
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("web_player_crash_reload_btn").performClick()
        composeTestRule.onNodeWithTag("web_player_crash_native_btn").performClick()
        composeTestRule.waitForIdle()

        assertEquals(1, crashReloadClicks)
        assertEquals(1, nativeClicks)
    }

    @Test
    fun `test blank embed fast-fail, aspect ratio cycle, player controls badges, and chapters`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val playerManager = PlayerManager.getInstance(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val controller = PlaybackController(context, playerManager, scope)
            controller.startStream(embedUrl = "   ", serverName = "Mirror 1")
            assertFalse(controller.state.value.isResolving)
            assertTrue(controller.state.value.hasPlaybackError)
        } finally {
            scope.cancel()
        }

        // Aspect ratio cycle via PlayerDeviceControlHelper
        val r1 = PlayerDeviceControlHelper.nextAspectRatio(PlayerAspectRatio.BEST_FIT)
        assertEquals(PlayerAspectRatio.FIT_SCREEN, r1)
        val r2 = PlayerDeviceControlHelper.nextAspectRatio(r1)
        assertEquals(PlayerAspectRatio.FILL, r2)
        val r3 = PlayerDeviceControlHelper.nextAspectRatio(r2)
        assertEquals(PlayerAspectRatio.RATIO_16_9, r3)
        val r4 = PlayerDeviceControlHelper.nextAspectRatio(r3)
        assertEquals(PlayerAspectRatio.RATIO_4_3, r4)
        assertEquals(PlayerAspectRatio.BEST_FIT, PlayerDeviceControlHelper.nextAspectRatio(r4))

        // PlayerControlsOverlay badges + CC button
        var ccToggles = 0
        composeTestRule.setContent {
            MyApplicationTheme {
                PlayerControlsOverlay(
                    title = "Episode 10",
                    isPlaying = true,
                    currentPosition = 30_000L,
                    bufferedPosition = 90_000L,
                    duration = 600_000L,
                    playbackSpeed = 1.0f,
                    resolutionCodecBadge = "1080p • H264",
                    usingSoftwareDecoder = true,
                    hasSubtitles = true,
                    subtitlesEnabled = true,
                    audioTrackCount = 2,
                    currentServerName = "Blogger",
                    aspectRatio = PlayerAspectRatio.BEST_FIT,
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
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("player_resolution_badge").assertIsDisplayed()
        composeTestRule.onNodeWithText("1080p • H264").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_sw_decoder_badge").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_subtitle_btn").performClick()
        composeTestRule.waitForIdle()
        assertEquals(1, ccToggles)

        // EpisodePlaybackChapters metadata & heuristic fallback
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
        assertNull(backendChapters.activeSkippableSegment(positionMs = 10_000L, durationMs = 1_400_000L))
        val explicitIntro = backendChapters.activeSkippableSegment(positionMs = 90_000L, durationMs = 1_400_000L)
        assertEquals("Lewati Intro", explicitIntro?.skipActionLabel())
        assertEquals(150_000L, explicitIntro?.endMs)
    }

    @Test
    fun `test home screen renders LazyColumn list`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val viewModel = AnimeViewModel(app)

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(viewModel = viewModel)
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("home_lazy_list").assertIsDisplayed()
        composeTestRule.onNodeWithTag("home_search_btn").assertIsDisplayed()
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
        assertNull(repo.parseJikanMalId("""{"data":[]}"""))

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

    @Test
    fun `test VlcPlayerStage hides PlayerControlsOverlay while resolving stream`() {
        val resolvingState = com.example.playback.PlaybackUiState(
            activeEmbedUrl = "https://ok.ru/videoembed/123",
            currentServerName = "OK.ru",
            isResolving = true,
            pipelineStageLabel = "Memeriksa format stream..."
        )
        composeTestRule.setContent {
            MyApplicationTheme {
                com.example.ui.player.controls.VlcPlayerStage(
                    title = "Wu Dong Qian Kun Episode 1",
                    activeStreamUrl = "https://ok.ru/videoembed/123",
                    currentServerName = "OK.ru",
                    controllerState = resolvingState,
                    isPlaying = false,
                    isBuffering = false,
                    bufferingPercent = 0,
                    isAudioOnly = false,
                    noVideoOutputDetected = false,
                    usingSoftwareDecoder = false,
                    currentPosition = 0L,
                    bufferedPosition = 0L,
                    duration = 0L,
                    playbackSpeed = 1.0f,
                    isSpeedBoosted = false,
                    resolutionCodecBadge = "",
                    hasSubtitles = false,
                    subtitlesEnabled = false,
                    audioTrackCount = 0,
                    aspectRatio = PlayerAspectRatio.BEST_FIT,
                    aspectToastLabel = null,
                    showControls = true,
                    isLocked = false,
                    isFullscreen = false,
                    batteryLevel = 90,
                    currentTimeString = "15:49",
                    currentEpisodeIndex = 0,
                    totalEpisodes = 1,
                    hasPrevEpisode = false,
                    hasNextEpisode = false,
                    showSkipChapter = false,
                    skipChapterLabel = "+85d",
                    chapterMarkers = emptyList(),
                    showNextCountdown = false,
                    nextEpisodeTitle = null,
                    nextCountdownSeconds = 5,
                    doubleTapSeekSide = null,
                    doubleTapSeekAmount = 0,
                    adjustmentType = null,
                    adjustmentPercent = 0,
                    onAttachVideoLayout = {},
                    onDetachVideoLayout = {},
                    onTapSurface = {},
                    onDoubleTapSeek = {},
                    onBrightnessGesture = {},
                    onVolumeGesture = {},
                    onLongPressSpeedStart = {},
                    onLongPressSpeedEnd = {},
                    onPlayPauseToggle = {},
                    onSeek = {},
                    onScrubStateChanged = {},
                    onRewind10 = {},
                    onForward10 = {},
                    onSkipIntro = {},
                    onToggleSubtitle = {},
                    onPrevEpisode = {},
                    onNextEpisode = {},
                    onEpisodeChange = {},
                    onPlaybackSpeedCycle = {},
                    onLockToggle = {},
                    onSettingsClick = {},
                    onServerSelectorClick = {},
                    onSwitchToWeb = {},
                    onSwitchToNative = {},
                    onRetry = {},
                    onRetrySoftwareDecoder = {},
                    onToggleAspectRatio = {},
                    onToggleFullscreen = {},
                    onBack = {},
                    onDismissControls = {},
                    onAutoPlayNow = {},
                    onAutoPlayCancel = {}
                )
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Memeriksa format stream...").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_resolving_web_btn").assertIsDisplayed()
        composeTestRule.onNodeWithTag("player_play_pause_btn").assertDoesNotExist()
        composeTestRule.onNodeWithTag("player_seek_slider").assertDoesNotExist()
    }

    @Test
    fun `test PlaybackController FallbackToWeb prefers embed iframe over broken direct url`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val playerManager = PlayerManager.getInstance(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val directCandidate = StreamCandidate(
                url = "https://cdn.example.com/broken.mp4",
                protocol = StreamProtocol.PROGRESSIVE,
                isDirectVideo = true,
                providerName = "OK.ru",
                originalPageUrl = "https://ok.ru/videoembed/999"
            )
            val controller = PlaybackController(
                context = app,
                playerManager = playerManager,
                scope = scope,
                candidatesResolver = { _, _, _ -> listOf(directCandidate) }
            )
            controller.startStream("https://ok.ru/videoembed/999", "OK.ru")
            assertEquals("https://cdn.example.com/broken.mp4", controller.state.value.resolvedStream?.url)

            controller.handlePlayerFailure(
                PlayerFailure(PlayerFailureKind.MALFORMED_OR_UNSUPPORTED, "Unsupported format"),
                currentPositionMs = 0L
            )
            assertEquals(PlaybackEngine.WEBVIEW, controller.state.value.activeEngine)
            assertTrue(
                "FallbackToWeb should prefer original embed iframe URL",
                controller.state.value.fallbackPreferIframe
            )
        } finally {
            scope.cancel()
            playerManager.releasePlayer()
        }
    }

    @Test
    fun `test PlaybackController startAutoBestStream selects fastest server and promotes backup on failure`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val playerManager = PlayerManager.getInstance(app)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        try {
            val server1 = StreamEmbed("Server 1", "https://embed1.example/v/1")
            val server2 = StreamEmbed("Server 2", "https://embed2.example/v/2")
            val fastCand = StreamCandidate(
                url = "https://fast-cdn.example/master.m3u8",
                protocol = StreamProtocol.HLS,
                isDirectVideo = true,
                validationStatus = com.example.data.stream.model.ValidationStatus.IDENTIFIED,
                isValidated = true,
                providerName = "Server 2",
                probeDurationMs = 80L
            )
            val backupCand = StreamCandidate(
                url = "https://backup-cdn.example/video.mp4",
                protocol = StreamProtocol.PROGRESSIVE,
                isDirectVideo = true,
                validationStatus = com.example.data.stream.model.ValidationStatus.IDENTIFIED,
                isValidated = true,
                providerName = "Server 1",
                probeDurationMs = 240L
            )

            val controller = PlaybackController(
                context = app,
                playerManager = playerManager,
                scope = scope,
                candidatesResolver = { _, url, _ ->
                    if (url == server1.iframeUrl) listOf(backupCand) else listOf(fastCand)
                },
                multiServerResolver = { _, embeds, _, _, _ ->
                    StreamResolver.MultiServerResolutionResult(
                        selectedEmbed = server2,
                        rankedCandidates = listOf(fastCand),
                        orderedAlternativeEmbeds = listOf(server1),
                        serverSummaries = listOf(
                            StreamResolver.ServerProbeSummary("Server 2", server2.iframeUrl, fastCand, 80L, listOf(fastCand)),
                            StreamResolver.ServerProbeSummary("Server 1", server1.iframeUrl, backupCand, 240L, listOf(backupCand))
                        )
                    )
                }
            )

            controller.startAutoBestStream(
                embeds = listOf(server1, server2),
                preferredServer = "Auto (Tercepat & Terbaik)"
            )
            assertEquals("Server 2", controller.state.value.currentServerName)
            assertEquals(80L, controller.state.value.serverLatencyMs["Server 2"])
            assertEquals("https://fast-cdn.example/master.m3u8", controller.state.value.resolvedStream?.url)

            // Simulasikan Server 2 error di LibVLC -> controller otomatis failover ke Server 1
            controller.handlePlayerFailure(
                PlayerFailure(PlayerFailureKind.MALFORMED_OR_UNSUPPORTED, "Unsupported format"),
                currentPositionMs = 0L
            )
            assertEquals("Server 1", controller.state.value.currentServerName)
            assertEquals("https://backup-cdn.example/video.mp4", controller.state.value.resolvedStream?.url)
        } finally {
            scope.cancel()
            playerManager.releasePlayer()
        }
    }

    @Test
    fun `test UnifiedDownloadSection and UnifiedDownloadDialog consolidate downloads with resolution picker`() {
        val downloads = listOf(
            DownloadGroup(
                resolution = "480p",
                format = "MP4",
                links = listOf(DownloadLink("Pixeldrain", "https://pixeldrain.com/u/ep1_480"))
            ),
            DownloadGroup(
                resolution = "1080p",
                format = "MKV",
                links = listOf(DownloadLink("Krakenfiles", "https://krakenfiles.com/view/ep1_1080/file.html"))
            )
        )

        composeTestRule.setContent {
            val showDialog = androidx.compose.runtime.remember { androidx.compose.runtime.mutableStateOf(false) }
            MyApplicationTheme {
                UnifiedDownloadSection(
                    sourceDisplayName = "Samehadaku",
                    downloads = downloads,
                    onOpenDownloadDialog = { showDialog.value = true }
                )
                if (showDialog.value) {
                    UnifiedDownloadDialog(
                        downloads = downloads,
                        preferredQuality = "Auto",
                        onDismiss = { showDialog.value = false }
                    )
                }
            }
        }
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("episode_download_unified_btn")
            .assertIsDisplayed()
            .performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithTag("episode_download_dialog").assertIsDisplayed()
        composeTestRule.onNodeWithText("Mau resolusi berapa?").assertIsDisplayed()
        composeTestRule.onNodeWithText("Pixeldrain").assertIsDisplayed()

        // Pilih resolusi ke-2 (1080p)
        composeTestRule.onNodeWithTag("download_res_option_1").performClick()
        composeTestRule.waitForIdle()

        composeTestRule.onNodeWithText("Krakenfiles").assertIsDisplayed()
        composeTestRule.onNodeWithTag("download_mirror_copy_0").assertIsDisplayed()
        composeTestRule.onNodeWithTag("download_mirror_open_0").assertIsDisplayed()
    }
}
