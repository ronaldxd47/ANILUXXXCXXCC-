package com.example

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.data.AnimeFeedSources
import com.example.data.LocalPreferencesRepository
import com.example.data.MultiSourceAnimeRepository
import com.example.data.MultiSourceScheduleRepository
import com.example.data.SamehadakuScraper
import com.example.data.ScheduleAnime
import com.example.data.ScheduleDay
import com.example.data.ScheduleSources
import com.example.data.ScrapedAnime
import com.example.data.SourceFetchResult
import com.example.data.StreamEmbed
import com.example.data.stream.StreamResolver
import com.example.data.stream.StreamValidator
import com.example.data.stream.detector.ContainerSniffer
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.extractor.HosterExtractorRegistry
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.QualityInfo
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.RequestStage
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.ValidationStatus
import com.example.playback.ControllerState
import com.example.playback.PlaybackController
import com.example.playback.PlaybackEngineState
import com.example.playback.PlaybackUiState
import com.example.playback.PlayerTrackHelper
import com.example.ui.AnimeViewModel
import com.example.ui.PlaybackEngine
import com.example.ui.PlaybackSession
import com.example.ui.PlayerFailure
import com.example.ui.PlayerFailureKind
import com.example.ui.PlayerManager
import com.example.ui.player.controls.PlaybackErrorOverlay
import com.example.ui.player.controls.ServerSelectorDialog
import com.example.ui.screens.HomeScreen
import com.example.ui.screens.ProfileScreen
import com.example.ui.theme.MyApplicationTheme
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.jsoup.Jsoup
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PhaseStabilizationTest {

    @get:Rule
    val composeTestRule = createComposeRule()

    // =========================================================================
    // PHASE 1: ContainerSniffer & StreamValidator
    // =========================================================================

    @Test
    fun `test container sniffer handles boundary buffer lengths 0 1 187 188 189 376 without out-of-bounds`() {
        assertEquals(ContainerFormat.UNKNOWN, ContainerSniffer.sniffMagicOnly(ByteArray(0)))
        assertEquals(ContainerFormat.UNKNOWN, ContainerSniffer.sniffMagicOnly(ByteArray(1) { 0x47 }))
        assertEquals(ContainerFormat.UNKNOWN, ContainerSniffer.sniffMagicOnly(ByteArray(187) { 0x47 }))
        assertEquals(ContainerFormat.UNKNOWN, ContainerSniffer.sniffMagicOnly(ByteArray(188) { 0x47 }))

        // Panjang 189 dengan sync byte 0x47 pada offset 0 dan 188 -> MPEG-TS valid
        val ts189 = ByteArray(189)
        ts189[0] = 0x47
        ts189[188] = 0x47
        assertEquals(ContainerFormat.MPEG_TS, ContainerSniffer.sniffMagicOnly(ts189))

        // Panjang 376 dengan sync byte 0x47 pada offset 0 dan 188 -> MPEG-TS valid
        val ts376 = ByteArray(376)
        ts376[0] = 0x47
        ts376[188] = 0x47
        assertEquals(ContainerFormat.MPEG_TS, ContainerSniffer.sniffMagicOnly(ts376))

        // Panjang 376 tanpa sync byte kedua pada offset 188 -> bukan MPEG-TS
        val invalidTs = ByteArray(376)
        invalidTs[0] = 0x47
        invalidTs[188] = 0x00
        assertEquals(ContainerFormat.UNKNOWN, ContainerSniffer.sniffMagicOnly(invalidTs))
    }

    @Test
    fun `test container sniffer distinguishes MP4 WebM HLS DASH without coercing to MP4`() {
        val mp4 = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'i'.code.toByte(), 's'.code.toByte(), 'o'.code.toByte(), 'm'.code.toByte())
        assertEquals(ContainerFormat.MP4, ContainerSniffer.sniffMagicOnly(mp4))

        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x42, 0x82.toByte(), 'w'.code.toByte(), 'e'.code.toByte(), 'b'.code.toByte(), 'm'.code.toByte())
        assertEquals(ContainerFormat.WEBM, ContainerSniffer.sniffMagicOnly(webm))

        val mkv = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte(), 0x42, 0x82.toByte(), 'm'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 'r'.code.toByte(), 'o'.code.toByte(), 's'.code.toByte(), 'k'.code.toByte(), 'a'.code.toByte())
        assertEquals(ContainerFormat.MATROSKA, ContainerSniffer.sniffMagicOnly(mkv))

        val hls = "#EXTM3U\n#EXT-X-VERSION:3\n"
        assertEquals(StreamProtocol.HLS, ProtocolDetector.detect("https://cdn.example.com/playlist", sampleContent = hls))
        assertEquals(ContainerFormat.UNKNOWN, ContainerSniffer.sniff(ByteArray(0), "https://cdn.example.com/unknown"))

        val dash = "<?xml version=\"1.0\"?><MPD xmlns=\"urn:mpeg:dash:schema:mpd:2011\"></MPD>"
        assertEquals(StreamProtocol.DASH, ProtocolDetector.detect("https://cdn.example.com/manifest", sampleContent = dash))
    }

    @Test
    fun `test stream validator rejects 204 HTML challenge JSON empty body login redirect and does not cache 401 or 403`() = runBlocking<Unit> {
        StreamValidator.clearCache()
        val mp4Bytes = byteArrayOf(0x00, 0x00, 0x00, 0x18, 'f'.code.toByte(), 't'.code.toByte(), 'y'.code.toByte(), 'p'.code.toByte(), 'm'.code.toByte(), 'p'.code.toByte(), '4'.code.toByte(), '2'.code.toByte())
        val authHits = AtomicInteger(0)

        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                val req = chain.request()
                val urlStr = req.url.toString()
                fun resp(code: Int, contentType: String?, bodyBytes: ByteArray, location: String? = null): Response {
                    val builder = Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(code)
                        .message("HTTP $code")
                        .body(bodyBytes.toResponseBody(contentType?.toMediaType()))
                    if (location != null) builder.header("Location", location)
                    return builder.build()
                }
                when {
                    urlStr.endsWith("/ok.mp4") -> resp(206, "video/mp4", mp4Bytes)
                    urlStr.endsWith("/nocontent.mp4") -> resp(204, null, ByteArray(0))
                    urlStr.endsWith("/empty.mp4") -> resp(200, "video/mp4", ByteArray(0))
                    urlStr.endsWith("/challenge.mp4") -> resp(200, "text/html", "<html><title>Just a moment...</title><body>cf-browser-verification</body></html>".toByteArray())
                    urlStr.endsWith("/api.mp4") -> resp(200, "application/json", """{"error":"blocked","code":403}""".toByteArray())
                    urlStr.endsWith("/unknown.bin") -> resp(200, "application/octet-stream", "plain-junk-not-media".toByteArray())
                    urlStr.endsWith("/redir-login.mp4") -> resp(302, "text/html", ByteArray(0), location = "https://cdn.example.com/login?next=/video")
                    urlStr.endsWith("/forbidden.mp4") -> {
                        authHits.incrementAndGet()
                        resp(403, "text/html", "Forbidden".toByteArray())
                    }
                    urlStr.endsWith("/unauth.mp4") -> {
                        authHits.incrementAndGet()
                        resp(401, "text/html", "Unauthorized".toByteArray())
                    }
                    urlStr.endsWith("/notfound.mp4") -> resp(404, "text/html", "Not Found".toByteArray())
                    urlStr.endsWith("/ratelimit.mp4") -> resp(429, "text/plain", "Too Many Requests".toByteArray())
                    urlStr.endsWith("/timeout.m3u8") -> throw SocketTimeoutException("Read timed out")
                    urlStr.endsWith("/dnsfail.mp4") -> throw UnknownHostException("cdn-offline.invalid")
                    else -> resp(404, "text/plain", ByteArray(0))
                }
            }
            .build()

        val valid = StreamValidator.validateStream("https://cdn.example.com/ok.mp4", client = client)
        assertTrue("Expected Valid result, got $valid", valid is StreamValidator.ValidationResult.Valid)
        valid as StreamValidator.ValidationResult.Valid
        assertEquals(ValidationStatus.IDENTIFIED, valid.validationStatus)
        assertEquals(206, valid.statusCode)
        assertEquals(ContainerFormat.MP4, valid.container)
        assertTrue(valid.detectorEvidence.isNotEmpty())

        val res204 = StreamValidator.validateStream("https://cdn.example.com/nocontent.mp4", client = client)
        assertTrue(res204 is StreamValidator.ValidationResult.Invalid)

        val resEmpty = StreamValidator.validateStream("https://cdn.example.com/empty.mp4", client = client)
        assertTrue(resEmpty is StreamValidator.ValidationResult.Invalid)

        val resHtml = StreamValidator.validateStream("https://cdn.example.com/challenge.mp4", client = client)
        assertTrue(resHtml is StreamValidator.ValidationResult.Invalid)

        val resJson = StreamValidator.validateStream("https://cdn.example.com/api.mp4", client = client)
        assertTrue(resJson is StreamValidator.ValidationResult.Invalid)

        val resUnknown = StreamValidator.validateStream("https://cdn.example.com/unknown.bin", client = client)
        assertTrue(resUnknown is StreamValidator.ValidationResult.Invalid)

        val resLogin = StreamValidator.validateStream("https://cdn.example.com/redir-login.mp4", client = client)
        assertTrue(resLogin is StreamValidator.ValidationResult.Invalid)

        val res404 = StreamValidator.validateStream("https://cdn.example.com/notfound.mp4", client = client)
        assertTrue(res404 is StreamValidator.ValidationResult.Invalid && res404.isDeadLink)

        val res429 = StreamValidator.validateStream("https://cdn.example.com/ratelimit.mp4", client = client)
        assertFalse(res429 is StreamValidator.ValidationResult.Valid)

        // 401 & 403 tidak boleh di-cache sebagai hasil universal -> kedua panggilan tetap hit jaringan
        val r403a = StreamValidator.validateStream("https://cdn.example.com/forbidden.mp4", client = client)
        val r403b = StreamValidator.validateStream("https://cdn.example.com/forbidden.mp4", client = client)
        val r401a = StreamValidator.validateStream("https://cdn.example.com/unauth.mp4", client = client)
        val r401b = StreamValidator.validateStream("https://cdn.example.com/unauth.mp4", client = client)
        assertTrue(r403a is StreamValidator.ValidationResult.Invalid && r403b is StreamValidator.ValidationResult.Invalid)
        assertTrue(r401a is StreamValidator.ValidationResult.Invalid && r401b is StreamValidator.ValidationResult.Invalid)
        assertEquals(4, authHits.get())

        // Timeout & DNS failure pada URL media harus INCONCLUSIVE (bukan Valid / Invalid permanen)
        val resTimeout = StreamValidator.validateStream("https://cdn.example.com/timeout.m3u8", client = client)
        assertTrue(resTimeout is StreamValidator.ValidationResult.Inconclusive)

        val resDns = StreamValidator.validateStream("https://cdn.example.com/dnsfail.mp4", client = client)
        assertTrue(resDns is StreamValidator.ValidationResult.Inconclusive)
    }

    @Test
    fun `test stream validator cache key isolates request context headers and stage`() {
        val url = "https://cdn.example.com/video/stream.m3u8"
        val keyA = StreamValidator.buildCacheKey(
            url = url,
            headers = mapOf("Referer" to "https://site-a.example", "Cookie" to "sid=111"),
            stage = RequestStage.MANIFEST,
            method = "GET",
            rangeSpec = "bytes=0-4095",
            followRedirects = true,
            policyFingerprint = "fpA"
        )
        val keyB = StreamValidator.buildCacheKey(
            url = url,
            headers = mapOf("Referer" to "https://site-b.example", "Cookie" to "sid=222"),
            stage = RequestStage.MANIFEST,
            method = "GET",
            rangeSpec = "bytes=0-4095",
            followRedirects = true,
            policyFingerprint = "fpB"
        )
        val keySegment = StreamValidator.buildCacheKey(
            url = url,
            headers = mapOf("Referer" to "https://site-a.example", "Cookie" to "sid=111"),
            stage = RequestStage.SEGMENT,
            method = "GET",
            rangeSpec = "bytes=0-4095",
            followRedirects = true,
            policyFingerprint = "fpA"
        )
        assertNotEquals(keyA, keyB)
        assertNotEquals(keyA, keySegment)
        assertFalse(keyA.contains("sid=111"))
    }

    // =========================================================================
    // PHASE 2 & 3: RequestPolicy, SSRF Redirect Guard & Samehadaku JSON/Extractors
    // =========================================================================

    @Test
    fun `test request policy isolates stages and strips sensitive credentials on third-party origins`() {
        val policy = RequestPolicy(
            referer = "https://origin-host.example/embed/1",
            origin = "https://origin-host.example",
            cookie = "session=secret-cookie",
            manifestHeaders = mapOf("X-Manifest" to "1", "Authorization" to "Bearer top-secret"),
            segmentHeaders = mapOf("X-Seg" to "1", "Authorization" to "Bearer top-secret"),
            keyHeaders = mapOf("X-Key" to "1", "Authorization" to "Bearer top-secret"),
            subtitleHeaders = mapOf("X-Sub" to "1"),
            iframeHeaders = mapOf("X-Iframe" to "1"),
            apiHeaders = mapOf("X-Api" to "1")
        )

        val sameOriginKey = policy.headersForStage("https://origin-host.example/keys/enc.key", RequestStage.KEY)
        assertEquals("1", sameOriginKey["X-Key"])
        assertEquals("session=secret-cookie", sameOriginKey["Cookie"])
        assertEquals("Bearer top-secret", sameOriginKey["Authorization"])

        val externalSegment = policy.headersForStage("https://thirdparty-cdn.example.net/seg.ts", RequestStage.SEGMENT)
        assertEquals("1", externalSegment["X-Seg"])
        assertFalse(externalSegment.containsKey("Cookie"))
        assertFalse(externalSegment.containsKey("Authorization"))
        assertFalse(externalSegment.containsKey("Origin"))

        val sameOriginSub = policy.headersForStage("https://origin-host.example/subs/id.vtt", RequestStage.SUBTITLE)
        assertEquals("1", sameOriginSub["X-Sub"])
        assertFalse(sameOriginSub.containsKey("Cookie"))
        assertFalse(sameOriginSub.containsKey("Authorization"))
    }

    @Test
    fun `test stream validator blocks loopback redirect SSRF`() = runBlocking<Unit> {
        StreamValidator.clearCache()
        val client = OkHttpClient.Builder()
            .followRedirects(false)
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(302)
                    .message("Found")
                    .header("Location", "http://127.0.0.1:9999/secret.mp4")
                    .body(ByteArray(0).toResponseBody(null))
                    .build()
            }
            .build()

        val result = StreamValidator.validateStream("https://public-cdn.example.com/start.mp4", client = client)
        assertTrue(result is StreamValidator.ValidationResult.Invalid)
        result as StreamValidator.ValidationResult.Invalid
        assertTrue(result.reason.contains("privat", ignoreCase = true) || result.reason.contains("redirect", ignoreCase = true))
    }

    @Test
    fun `test samehadaku admin-ajax json and blogger escaped play_url and atob extraction`() = runBlocking<Unit> {
        // 1. Uji ekstraksi VIDEO_CONFIG Blogger dengan escaped \u0026 & unicode slashes
        val bloggerHtml = """
            <script>
            var VIDEO_CONFIG = {"streams":[{"play_url":"https:\/\/redirector.googlevideo.com\/videoplayback?id=123\u0026itag=22","format_id":22}]};
            </script>
        """.trimIndent()
        val bloggerCandidates = HosterExtractorRegistry.extractAll(
            pageUrl = "https://www.blogger.com/video.g?token=abc",
            html = bloggerHtml,
            serverName = "Blogger",
            requestPolicy = RequestPolicy(referer = "https://www.blogger.com/")
        )
        assertTrue(bloggerCandidates.any { it.url.contains("https://redirector.googlevideo.com/videoplayback?id=123&itag=22") })

        // 2. Uji ekstraksi atob(...) di PackedHosterExtractor
        val rawUrl = "https://cdn.example.com/video/1080p.mp4"
        val b64 = android.util.Base64.encodeToString(rawUrl.toByteArray(StandardCharsets.UTF_8), android.util.Base64.NO_WRAP)
        val packedHtml = """<script>var u = atob("$b64"); player.setup({file: u});</script>"""
        val packedCandidates = HosterExtractorRegistry.extractAll(
            pageUrl = "https://wibufile.com/embed/abc",
            html = packedHtml,
            serverName = "Wibufile",
            requestPolicy = RequestPolicy()
        )
        assertTrue(packedCandidates.any { it.url == rawUrl })

        // 3. Uji ResolutionContext skipReasons & body limit
        val ctx = StreamResolver.ResolutionContext(maxBodyBytes = 1024)
        ctx.recordSkip("https://huge.example.com/page", "BODY_TOO_LARGE")
        assertTrue(ctx.skipReasons.values.any { it == "BODY_TOO_LARGE" })

        // 4. Uji parsing JSON admin-ajax.php Samehadaku + Base64 mirror tanpa jaringan
        val ajaxEmbedJson = """{"embed_url":"https:\/\/wibufile.com\/embed\/abc\u0026id=1","type":"schtml"}"""
        assertEquals(
            "https://wibufile.com/embed/abc&id=1",
            SamehadakuScraper.normalizeAjaxEmbedResponse(ajaxEmbedJson, "https://samehadaku.li")
        )
        val ajaxIframeJson = """{"data":"<iframe src=\"https:\/\/www.blogger.com\/video.g?token=xyz\"><\/iframe>"}"""
        assertEquals(
            "https://www.blogger.com/video.g?token=xyz",
            SamehadakuScraper.normalizeAjaxEmbedResponse(ajaxIframeJson, "https://samehadaku.li")
        )

        val encodedIframe = android.util.Base64.encodeToString(
            """<iframe src="https://filedon.co/embed/ep10"></iframe>""".toByteArray(StandardCharsets.UTF_8),
            android.util.Base64.NO_WRAP
        )
        val epHtml = """
            <h1 class="entry-title">Episode 10</h1>
            <select class="mirror">
              <option value="$encodedIframe">Filedon 720p</option>
            </select>
        """.trimIndent()
        val doc = Jsoup.parse(epHtml, "https://samehadaku.li/ep-10/")
        val ep = SamehadakuScraper.parseEpisodeDetailFromDoc(doc, "https://samehadaku.li/ep-10/")
        assertNotNull(ep)
        assertEquals(1, ep!!.streamEmbeds.size)
        assertEquals("https://filedon.co/embed/ep10", ep.streamEmbeds[0].iframeUrl)
    }

    // =========================================================================
    // PHASE 4: PlaybackController State Machine & Loop Prevention
    // =========================================================================

    @Test
    fun `test playback controller never loops retries tried candidate once and handles rapid episode switch`() = runBlocking<Unit> {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val playerManager = PlayerManager.getInstance(app)
        playerManager.releasePlayer()

        val c1 = StreamCandidate(
            url = "https://cdn.example.com/one.mp4",
            protocol = StreamProtocol.PROGRESSIVE,
            container = ContainerFormat.MP4,
            quality = QualityInfo("1080p", 1080),
            validationStatus = ValidationStatus.IDENTIFIED,
            isValidated = true,
            isDirectVideo = true
        )
        val c2 = StreamCandidate(
            url = "https://cdn.example.com/two.mp4",
            protocol = StreamProtocol.PROGRESSIVE,
            container = ContainerFormat.MP4,
            quality = QualityInfo("720p", 720),
            validationStatus = ValidationStatus.IDENTIFIED,
            isValidated = true,
            isDirectVideo = true
        )

        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val controller = PlaybackController(
            context = app,
            playerManager = playerManager,
            scope = scope,
            candidatesResolver = { _, url, _ ->
                if (url.contains("slow")) {
                    delay(400)
                }
                listOf(c1, c2)
            }
        )

        try {
            // Simulasikan rapid switch: start slow -> langsung pindah ke fast
            controller.startStream("https://embed.example.com/slow", "Slow Server")
            controller.startStream("https://embed.example.com/fast", "Fast Server")

            val waitDeadline = System.nanoTime() + 4_000_000_000L
            while (controller.state.value.isResolving && System.nanoTime() < waitDeadline) {
                delay(20)
            }

            assertEquals("Fast Server", controller.state.value.currentServerName)
            assertEquals(ControllerState.PREPARING_PLAYER, controller.state.value.controllerState)
            assertEquals(c1.url, controller.state.value.resolvedStream?.url)
            assertEquals(1, controller.state.value.triedCandidateCount)

            // Paksa onEngineStateChanged(PLAYING) -> transisi ke READY
            controller.onEngineStateChanged(PlaybackEngineState.PLAYING)
            assertEquals(ControllerState.READY, controller.state.value.controllerState)

            // Simulasikan kegagalan beruntun -> harus bergeser ke c2, lalu SW retry, lalu Web fallback, lalu FATAL tanpa loop tak berujung
            val seenCandidateUrls = mutableListOf<String>()
            repeat(6) { step ->
                controller.state.value.resolvedStream?.url?.let { seenCandidateUrls.add(it) }
                controller.handlePlayerFailure(
                    PlayerFailure(PlayerFailureKind.DECODER_FAILURE, "Decoder failure step $step"),
                    currentPositionMs = 1_000L
                )
                val d = System.nanoTime() + 2_000_000_000L
                while (controller.state.value.isResolving && System.nanoTime() < d) {
                    delay(20)
                }
            }

            val finalState = controller.state.value
            assertTrue(
                "Controller should terminate in FALLBACK_WEB or FATAL cleanly, was=${finalState.controllerState}",
                finalState.controllerState == ControllerState.FALLBACK_WEB || finalState.controllerState == ControllerState.FATAL
            )
            assertTrue("Re-resolve count must remain <= 1, got=${finalState.reResolveCount}", finalState.reResolveCount <= 1)
            assertTrue(seenCandidateUrls.distinct().size <= 2)
        } finally {
            controller.dispose()
            playerManager.releasePlayer()
            scope.cancel()
        }
    }

    // =========================================================================
    // PHASE 5 & 6: Repository Timeout Isolation, CacheClearResult, Network Cache
    // =========================================================================

    @Test
    fun `test anime and schedule repositories isolate slow hanging sources without blocking healthy sources`() = runBlocking<Unit> {
        val gate = CompletableDeferred<Unit>()
        val animeRepo = MultiSourceAnimeRepository(
            context = null,
            sources = AnimeFeedSources(
                samehadakuLatest = {
                    listOf(ScrapedAnime("Naruto", "https://samehadaku.li/naruto/", "", "Ongoing", "Ep 1"))
                },
                anichinLatest = {
                    gate.await() // sumber menggantung
                    emptyList()
                },
                donghubLatest = {
                    throw IOException("Connection reset")
                }
            )
        )

        val feed = animeRepo.getPageUpdates(page = 1, timeout = 250L, forceRefresh = true)
        assertEquals(1, feed.size)
        assertEquals("Naruto", feed[0].title)

        val animeHealth = animeRepo.getSourceHealthSnapshot()
        assertTrue(animeHealth["Samehadaku"]?.result is SourceFetchResult.Success)
        assertTrue(animeHealth["Anichin"]?.result is SourceFetchResult.Timeout)
        assertTrue(animeHealth["Donghub"]?.result is SourceFetchResult.NetworkError)

        val scheduleRepo = MultiSourceScheduleRepository(
            sources = ScheduleSources(
                samehadaku = {
                    listOf(ScheduleDay("Senin", listOf(ScheduleAnime("Bleach", "https://samehadaku.li/bleach/"))))
                },
                anichin = { emptyList() },
                donghub = {
                    listOf(ScheduleDay("Selasa", listOf(ScheduleAnime("Soul Land", "https://donghub.vip/sl/"))))
                },
                mal = {
                    gate.await() // sumber lambat
                    emptyList()
                }
            ),
            perSourceTimeoutMs = 250L
        )

        val schedule = scheduleRepo.getReleaseSchedule(forceRefresh = true)
        assertEquals(2, schedule.size)
        val schedHealth = scheduleRepo.getSourceHealthSnapshot()
        assertTrue(schedHealth["Samehadaku"]?.result is SourceFetchResult.Success)
        assertTrue(schedHealth["MAL"]?.result is SourceFetchResult.Timeout)
        assertTrue(schedHealth["Anichin"]?.result is SourceFetchResult.Empty)

        gate.complete(Unit)
    }

    @Test
    fun `test detailed cache clear counts deleted bytes preserves webview and graphics profile adjusts buffering`() = runBlocking<Unit> {
        val appContext = RuntimeEnvironment.getApplication()
        val repo = LocalPreferencesRepository(appContext)

        val f1 = File(appContext.cacheDir, "thumb_1.bin").apply { writeBytes(ByteArray(4096)) }
        val f2 = File(appContext.cacheDir, "thumb_2.bin").apply { writeBytes(ByteArray(2048)) }
        val wvDir = File(appContext.cacheDir, "WebView").apply { mkdirs() }
        val wvFile = File(wvDir, "state.bin").apply { writeBytes(ByteArray(1024)) }

        val result = repo.clearAppCacheDetailed()
        assertFalse(f1.exists())
        assertFalse(f2.exists())
        assertTrue(wvFile.exists())
        assertTrue("Expected deletedFilesCount >= 2, got ${result.deletedFilesCount}", result.deletedFilesCount >= 2)
        assertTrue("Expected clearedBytes >= 6144, got ${result.clearedBytes}", result.clearedBytes >= 6144L)
        assertTrue(result.remainingBytes >= 1024L)
        assertTrue(result.failedPaths.isEmpty())

        assertEquals(2500, PlayerTrackHelper.resolveNetworkCachingMs(dataSaverEnabled = true, graphicsProfile = "Performa Tinggi (Hardware)"))
        assertEquals(1200, PlayerTrackHelper.resolveNetworkCachingMs(dataSaverEnabled = false, graphicsProfile = "Performa Tinggi (Hardware)"))
        assertEquals(2400, PlayerTrackHelper.resolveNetworkCachingMs(dataSaverEnabled = false, graphicsProfile = "Kompatibilitas Penuh (Software)"))
    }

    // =========================================================================
    // PHASE 8 & 9: Compose UI Tests (Branding, Server Selector, Diagnostics, Profile)
    // =========================================================================

    @Test
    fun `test server selector shows honest protocol and status badges`() {
        var selectedServer = ""
        composeTestRule.setContent {
            MyApplicationTheme {
                ServerSelectorDialog(
                    streamEmbeds = listOf(
                        StreamEmbed("Server 1080p", "https://cdn.example.com/1080.m3u8"),
                        StreamEmbed("Mirror AJAX", "samehadaku-ajax:123:1:schtml")
                    ),
                    currentServerName = "Server 1080p",
                    controllerState = PlaybackUiState(
                        activeEmbedUrl = "https://cdn.example.com/1080.m3u8",
                        currentServerName = "Server 1080p",
                        activeEngine = PlaybackEngine.VLC,
                        candidateCount = 2,
                        triedCandidateCount = 1,
                        session = PlaybackSession(
                            streamUrl = "https://cdn.example.com/1080.m3u8",
                            serverName = "Server 1080p",
                            candidates = listOf(
                                StreamCandidate(
                                    url = "https://cdn.example.com/1080.m3u8",
                                    protocol = StreamProtocol.HLS,
                                    quality = QualityInfo("1080p", 1080),
                                    validationStatus = ValidationStatus.IDENTIFIED,
                                    isDirectVideo = true
                                )
                            )
                        )
                    ),
                    onServerSelected = { selectedServer = it.serverName },
                    onDismissRequest = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("server_status_badge_0", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithText("Terverifikasi", useUnmergedTree = true).assertIsDisplayed()
        composeTestRule.onNodeWithTag("server_option_1").performClick()
        assertEquals("Mirror AJAX", selectedServer)
    }

    @Test
    fun `test error overlay collapses diagnostics until toggled`() {
        composeTestRule.setContent {
            MyApplicationTheme {
                PlaybackErrorOverlay(
                    errorMessage = "Server gagal dihubungi.",
                    diagnosticsSummary = "Stage: FATAL • Status: 403",
                    onRetry = {},
                    onSwitchToWeb = {},
                    onOpenServerSelector = {}
                )
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("player_error_diagnostics_toggle").performClick()
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("player_error_diagnostics_card").assertIsDisplayed()
    }

    @Test
    fun `test HomeScreen reflects NIMEKO brand`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = AnimeViewModel(app)

        composeTestRule.setContent {
            MyApplicationTheme {
                HomeScreen(viewModel = vm)
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("home_brand_title").assertIsDisplayed()
        composeTestRule.onNodeWithText("NIMEKO").assertIsDisplayed()
    }

    @Test
    fun `test ProfileScreen reflects NIMEKO brand footer`() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val vm = AnimeViewModel(app)

        composeTestRule.setContent {
            MyApplicationTheme {
                ProfileScreen(viewModel = vm)
            }
        }
        composeTestRule.waitForIdle()
        composeTestRule.onNodeWithTag("profile_brand_footer").performScrollTo().assertIsDisplayed()
        composeTestRule.onNodeWithText("NIMEKO").assertIsDisplayed()
    }
}
