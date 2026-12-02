package com.example

import android.content.Context
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.example.data.AppDatabase
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.StreamValidator
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.data.stream.model.ValidationStatus
import com.example.playback.proxy.LocalStreamProxy
import com.example.playback.router.PlaybackRouter
import com.example.ui.PlaybackAction
import com.example.ui.PlaybackEngine
import com.example.ui.PlaybackErrorClassifier
import com.example.ui.PlaybackSession
import com.example.ui.PlayerFailure
import com.example.ui.PlayerFailureKind
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackPipelineTest {

    @Test
    fun `test initial playback session state`() {
        val session = PlaybackSession(
            streamUrl = "https://example.com/master.m3u8",
            serverName = "Server 1"
        )
        assertEquals(PlaybackEngine.VLC, session.activeEngine)
        assertTrue(session.canReResolve)
        assertTrue(session.canRetryNative)
        assertTrue(session.canFallbackToWeb)
        assertFalse(session.softwareFallbackAttempted)
    }

    @Test
    fun `test error classifier recommends ReResolve on HTTP 403`() {
        val session = PlaybackSession(
            streamUrl = "https://example.com/stream?token=expired",
            serverName = "Server 1"
        )
        val failure = PlayerFailure(
            kind = PlayerFailureKind.HTTP_ERROR,
            message = "HTTP 403 Forbidden",
            httpStatusCode = 403
        )

        val action = PlaybackErrorClassifier.classify(failure, session)
        assertTrue("Expected ReResolve action on HTTP 403", action is PlaybackAction.ReResolve)
    }

    @Test
    fun `test error classifier recommends FallbackToWeb on malformed manifest`() {
        val session = PlaybackSession(
            streamUrl = "https://example.com/nonstandard.stream",
            serverName = "Server 2"
        )
        val failure = PlayerFailure(
            kind = PlayerFailureKind.MALFORMED_OR_UNSUPPORTED,
            message = "Input does not start with the #EXTM3U header"
        )

        val action = PlaybackErrorClassifier.classify(failure, session)
        assertTrue("Expected FallbackToWeb action on malformed manifest", action is PlaybackAction.FallbackToWeb)
    }

    @Test
    fun `test error classifier recommends FallbackToWeb on CleartextNotPermitted`() {
        val session = PlaybackSession(
            streamUrl = "http://ok.ru/video/123",
            serverName = "OK.ru"
        )
        val failure = PlayerFailure(
            kind = PlayerFailureKind.CLEARTEXT_BLOCKED,
            message = "Cleartext HTTP traffic to ok.ru not permitted"
        )

        val action = PlaybackErrorClassifier.classify(failure, session)
        assertTrue("Expected FallbackToWeb action on cleartext error", action is PlaybackAction.FallbackToWeb)
    }

    @Test
    fun `test error classifier handles NO_VIDEO_OUTPUT, AUDIO_ONLY, and LOADING_TIMEOUT`() {
        val session = PlaybackSession(
            streamUrl = "https://cdn.example.com/ep1.mp4",
            serverName = "Server 1"
        )

        // 1. NO_VIDEO_OUTPUT -> RetryNative(forceSoftwareDecoder = true)
        val voutAction = PlaybackErrorClassifier.classify(
            PlayerFailure(PlayerFailureKind.NO_VIDEO_OUTPUT, "No vout"),
            session
        )
        assertTrue(voutAction is PlaybackAction.RetryNative)
        assertTrue((voutAction as PlaybackAction.RetryNative).forceSoftwareDecoder)

        // 2. NO_VIDEO_OUTPUT setelah software fallback sudah dicoba -> FallbackToWeb
        val afterSwSession = session.recordNativeAttempt(softwareDecoderUsed = true)
        val afterSwAction = PlaybackErrorClassifier.classify(
            PlayerFailure(PlayerFailureKind.NO_VIDEO_OUTPUT, "Still no vout"),
            afterSwSession
        )
        assertTrue(afterSwAction is PlaybackAction.FallbackToWeb)

        // 3. AUDIO_ONLY tanpa candidate lain -> FatalError
        val audioOnlyAction = PlaybackErrorClassifier.classify(
            PlayerFailure(PlayerFailureKind.AUDIO_ONLY, "Audio only stream"),
            session
        )
        assertTrue(audioOnlyAction is PlaybackAction.FatalError)

        // 4. LOADING_TIMEOUT -> RetryNative
        val timeoutAction = PlaybackErrorClassifier.classify(
            PlayerFailure(PlayerFailureKind.LOADING_TIMEOUT, "Timeout"),
            session
        )
        assertTrue(timeoutAction is PlaybackAction.RetryNative)
    }

    @Test
    fun `test session prevents infinite fallback loops`() {
        val initialSession = PlaybackSession(
            streamUrl = "https://example.com/stream.m3u8",
            serverName = "Server 1"
        )
        val webSession = initialSession.switchToWeb()
        assertEquals(PlaybackEngine.WEBVIEW, webSession.activeEngine)
        assertEquals(1, webSession.webAttempts)
        assertFalse(webSession.canFallbackToWeb)
    }

    @Test
    fun `test record fresh stream resets native attempts and software flag`() {
        val session = PlaybackSession(
            streamUrl = "https://example.com/stream.m3u8",
            serverName = "Server 1",
            nativeAttempts = 2,
            softwareFallbackAttempted = true
        )
        val freshStream = ResolvedStream(
            url = "https://example.com/fresh.m3u8",
            mediaType = StreamMediaType.HLS,
            headers = mapOf("Referer" to "https://anichin.vip")
        )
        val updated = session.recordReResolve(freshStream)
        assertEquals(1, updated.reResolveCount)
        assertEquals(0, updated.nativeAttempts)
        assertFalse(updated.softwareFallbackAttempted)
        assertEquals("https://example.com/fresh.m3u8", updated.resolvedStream?.url)
    }

    @Test
    fun `test protocol detector identifies HLS manifest signature and URL`() {
        val sampleHls = "#EXTM3U\n#EXT-X-VERSION:3\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nchunklist.m3u8"
        val detected = com.example.data.stream.detector.ProtocolDetector.detect(
            url = "https://cdn.example.com/live/playlist.m3u8",
            sampleContent = sampleHls
        )
        assertEquals(StreamProtocol.HLS, detected)
    }

    @Test
    fun `test container sniffer recognizes MP4 ftyp box`() {
        val fakeMp4Header = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D)
        val format = com.example.data.stream.detector.ContainerSniffer.sniff(fakeMp4Header, "https://cdn.example.com/video")
        assertEquals(ContainerFormat.MP4, format)
    }

    @Test
    fun `test container sniffer recognizes Matroska EBML header`() {
        val ebmlHeader = byteArrayOf(0x1A.toByte(), 0x45.toByte(), 0xDF.toByte(), 0xA3.toByte(), 0x01, 0x00)
        val format = com.example.data.stream.detector.ContainerSniffer.sniff(ebmlHeader, "https://cdn.example.com/video.mkv")
        assertEquals(ContainerFormat.MATROSKA, format)
    }

    @Test
    fun `test candidate ranker penalizes ads and prioritizes direct HLS`() {
        val adCandidate = StreamCandidate(
            url = "https://googleads.g.doubleclick.net/pagead/ads?video=1",
            protocol = StreamProtocol.PROGRESSIVE
        )
        val hlsCandidate = StreamCandidate(
            url = "https://stream.anichin.vip/hls/master.m3u8",
            protocol = StreamProtocol.HLS,
            isDirectVideo = true,
            isValidated = true
        )
        val ranked = com.example.data.stream.ranking.CandidateRanker.rankCandidates(listOf(adCandidate, hlsCandidate))
        assertEquals(1, ranked.size)
        assertEquals(hlsCandidate.url, ranked.first().url)
    }

    @Test
    fun `test error classifier suggests NextCandidate before re-resolving or web fallback`() {
        val cand1 = StreamCandidate(
            url = "https://server1.com/stream.m3u8",
            protocol = StreamProtocol.HLS
        )
        val cand2 = StreamCandidate(
            url = "https://server2.com/backup.m3u8",
            protocol = StreamProtocol.HLS
        )
        val session = PlaybackSession(
            streamUrl = cand1.url,
            serverName = "Server 1",
            candidates = listOf(cand1, cand2),
            currentCandidateIndex = 0
        )
        val failure = PlayerFailure(PlayerFailureKind.HTTP_ERROR, "HTTP 403", httpStatusCode = 403)

        val action = PlaybackErrorClassifier.classify(failure, session)
        assertTrue("Expected NextCandidate action", action is PlaybackAction.NextCandidate)
        assertEquals(cand2.url, (action as PlaybackAction.NextCandidate).candidate.url)
    }

    @Test
    fun `test candidate ranker disqualifies dead links with 404 or 410`() {
        val deadCandidate = StreamCandidate(
            url = "https://cdn.example.com/dead.m3u8",
            protocol = StreamProtocol.HLS,
            lastStatusCode = 404
        )
        val validCandidate = StreamCandidate(
            url = "https://cdn.example.com/alive.m3u8",
            protocol = StreamProtocol.HLS,
            isValidated = true,
            lastStatusCode = 200
        )
        val ranked = com.example.data.stream.ranking.CandidateRanker.rankCandidates(listOf(deadCandidate, validCandidate))
        assertEquals(1, ranked.size)
        assertEquals("https://cdn.example.com/alive.m3u8", ranked.first().url)
    }

    @Test
    fun `test error classifier handles 404 specifically by advancing candidate`() {
        val cand1 = StreamCandidate(
            url = "https://server1.com/dead.m3u8",
            protocol = StreamProtocol.HLS
        )
        val cand2 = StreamCandidate(
            url = "https://server2.com/backup.m3u8",
            protocol = StreamProtocol.HLS
        )
        val session = PlaybackSession(
            streamUrl = cand1.url,
            serverName = "Server 1",
            candidates = listOf(cand1, cand2),
            currentCandidateIndex = 0
        )
        val failure = PlayerFailure(PlayerFailureKind.HTTP_ERROR, "HTTP 404", httpStatusCode = 404)

        val action = PlaybackErrorClassifier.classify(failure, session)
        assertTrue("Expected NextCandidate action on 404", action is PlaybackAction.NextCandidate)
        assertEquals(cand2.url, (action as PlaybackAction.NextCandidate).candidate.url)
    }

    @Test
    fun `test stream candidate preserves container and protocol across conversions`() {
        val candidate = StreamCandidate(
            url = "https://cdn.example.com/video.webm",
            protocol = StreamProtocol.PROGRESSIVE,
            container = ContainerFormat.WEBM,
            mimeType = "video/webm",
            isDirectVideo = true
        )
        val resolved = candidate.toResolvedStream()
        assertEquals(StreamMediaType.PROGRESSIVE, resolved.mediaType)
        assertEquals(StreamProtocol.PROGRESSIVE, resolved.protocol)
        assertEquals(ContainerFormat.WEBM, resolved.container)
        assertTrue(resolved.isProgressive)
        assertTrue(resolved.isDirect)

        val reconstructed = StreamCandidate.fromResolvedStream(resolved)
        assertEquals(StreamProtocol.PROGRESSIVE, reconstructed.protocol)
        assertEquals(ContainerFormat.WEBM, reconstructed.container)
    }

    @Test
    fun `test url token redaction masks sensitive credentials`() {
        val rawUrl = "https://cdn.example.com/stream.m3u8?token=SECRET_ABCD1234&expires=1726000000&id=42"
        val redacted = com.example.ui.PlayerManager.redactUrl(rawUrl)
        assertTrue("Token should be masked", redacted.contains("token=REDACTED"))
        assertTrue("Expires should be masked", redacted.contains("expires=REDACTED"))
        assertTrue("Normal query params should remain", redacted.contains("id=42"))
    }

    @Test
    fun `test playback router selects VLC for direct protocols and WEBVIEW for embeds`() {
        val hlsCandidate = StreamCandidate(
            url = "https://cdn.example.com/master.m3u8",
            protocol = StreamProtocol.HLS,
            isDirectVideo = true
        )
        val embedCandidate = StreamCandidate(
            url = "https://stream.example.com/embed/abc",
            protocol = StreamProtocol.WEB_EMBED,
            isDirectVideo = false
        )
        assertEquals(PlaybackEngine.VLC, PlaybackRouter.route(hlsCandidate))
        assertEquals(PlaybackEngine.WEBVIEW, PlaybackRouter.route(embedCandidate))

        val resolvedIframe = ResolvedStream(
            url = "https://stream.example.com/embed/abc",
            mediaType = StreamMediaType.IFRAME
        )
        val resolvedProgressive = ResolvedStream(
            url = "https://cdn.example.com/video.mp4",
            mediaType = StreamMediaType.PROGRESSIVE,
            protocol = StreamProtocol.PROGRESSIVE
        )
        assertEquals(PlaybackEngine.WEBVIEW, PlaybackRouter.route(resolvedIframe))
        assertEquals(PlaybackEngine.VLC, PlaybackRouter.route(resolvedProgressive))
    }

    @Test
    fun `test playback router symmetry across candidate and resolved stream`() {
        val sampleCandidates = listOf(
            StreamCandidate(
                url = "https://cdn.example.com/master.m3u8",
                protocol = StreamProtocol.HLS,
                isDirectVideo = true
            ),
            StreamCandidate(
                url = "https://cdn.example.com/manifest.mpd",
                protocol = StreamProtocol.DASH,
                isDirectVideo = true
            ),
            StreamCandidate(
                url = "https://cdn.example.com/video.mp4",
                protocol = StreamProtocol.PROGRESSIVE,
                container = ContainerFormat.MP4,
                isDirectVideo = true
            ),
            StreamCandidate(
                url = "rtsp://stream.example.com/live",
                protocol = StreamProtocol.RTSP,
                isDirectVideo = true
            ),
            StreamCandidate(
                url = "https://hoster.example.com/embed/123",
                protocol = StreamProtocol.WEB_EMBED,
                isDirectVideo = false
            )
        )

        for (candidate in sampleCandidates) {
            val resolved = candidate.toResolvedStream()
            assertEquals(
                "Router mismatch between StreamCandidate and ResolvedStream for ${candidate.protocol}",
                PlaybackRouter.route(candidate),
                PlaybackRouter.route(resolved)
            )
        }
        assertEquals(PlaybackEngine.WEBVIEW, PlaybackRouter.route(sampleCandidates.last()))
        assertEquals(PlaybackEngine.VLC, PlaybackRouter.route(sampleCandidates[3]))
    }

    @Test
    fun `test local stream proxy detects proxy needs, blocks SSRF, enforces session token, and rewrites HLS`() {
        val simpleStream = ResolvedStream(
            url = "https://cdn.example.com/video.mp4",
            mediaType = StreamMediaType.PROGRESSIVE,
            protocol = StreamProtocol.PROGRESSIVE,
            requestPolicy = RequestPolicy(referer = "https://anichin.vip", userAgent = "Mozilla/5.0")
        )
        assertFalse(LocalStreamProxy.requiresProxy(simpleStream))

        val cookieStream = simpleStream.copy(
            requestPolicy = RequestPolicy(origin = "https://anichin.vip", cookie = "cf_clearance=abc")
        )
        assertTrue(LocalStreamProxy.requiresProxy(cookieStream))

        // SSRF checks
        assertFalse(LocalStreamProxy.isSafePublicUpstreamUrl("http://127.0.0.1/secret"))
        assertFalse(LocalStreamProxy.isSafePublicUpstreamUrl("http://localhost:8080/internal"))
        assertFalse(LocalStreamProxy.isSafePublicUpstreamUrl("http://10.0.0.5/video.mp4"))
        assertFalse(LocalStreamProxy.isSafePublicUpstreamUrl("http://192.168.1.2/video.mp4"))
        assertFalse(LocalStreamProxy.isSafePublicUpstreamUrl("http://172.16.0.10/video.mp4"))
        assertFalse(LocalStreamProxy.isSafePublicUpstreamUrl("file:///etc/passwd"))
        assertTrue(LocalStreamProxy.isSafePublicUpstreamUrl("https://cdn.example.com/video.mp4"))

        // HLS manifest rewriting
        val samplePlaylist = """
            #EXTM3U
            #EXT-X-VERSION:3
            #EXT-X-MEDIA:TYPE=SUBTITLES,GROUP-ID="subs",NAME="Indo",URI="subs/id.vtt"
            #EXT-X-KEY:METHOD=AES-128,URI="keys/enc.key"
            #EXTINF:4.0,
            seg_001.ts
            720p/chunklist.m3u8
        """.trimIndent()
        val rewritten = LocalStreamProxy.rewriteHlsManifest(
            manifestContent = samplePlaylist,
            manifestFinalUrl = "https://cdn.example.com/hls/master.m3u8",
            proxyBaseUrl = "http://127.0.0.1:44555",
            sessionToken = "tok123"
        )
        assertTrue(rewritten.contains("http://127.0.0.1:44555/s/tok123?"))
        assertTrue(rewritten.contains("stage=subtitle"))
        assertTrue(rewritten.contains("stage=key"))
        assertTrue(rewritten.contains("stage=segment"))
        assertTrue(rewritten.contains("stage=manifest"))

        // Real loopback socket security check
        val proxy = LocalStreamProxy()
        try {
            val baseUrl = proxy.startIfNeeded()
            val validProxied = proxy.proxyUrlFor("https://cdn.example.com/ep1.mp4", "segment")
            val token = validProxied.substringAfter("/s/").substringBefore("?")
            val client = OkHttpClient()

            // Wrong token -> 403
            val wrongTokenResp = client.newCall(
                Request.Builder().url("$baseUrl/s/wrongtoken?url=https%3A%2F%2Fcdn.example.com%2Fv.mp4&stage=segment").build()
            ).execute()
            wrongTokenResp.use { assertEquals(403, it.code) }

            // Valid token but loopback upstream target -> 403 SSRF block
            val ssrfResp = client.newCall(
                Request.Builder().url("$baseUrl/s/$token?url=http%3A%2F%2F127.0.0.1%3A9999%2Fsecret&stage=segment").build()
            ).execute()
            ssrfResp.use { assertEquals(403, it.code) }
        } finally {
            proxy.stop()
        }
    }

    @Test
    fun `test room database migration 1 to 2 preserves saved anime and history rows and adds timestamp indices`() = runBlocking {
        val context: Context = RuntimeEnvironment.getApplication()
        val dbFile = File(context.cacheDir, "test_migration_v1_v2_${System.nanoTime()}.db")
        if (dbFile.exists()) dbFile.delete()

        try {
            // 1. Buat skema v1 tanpa index timestamp lalu isi data awal
            val helper = FrameworkSQLiteOpenHelperFactory().create(
                SupportSQLiteOpenHelper.Configuration.builder(context)
                    .name(dbFile.absolutePath)
                    .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                        override fun onCreate(db: SupportSQLiteDatabase) {
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `saved_animes` (
                                    `link` TEXT NOT NULL,
                                    `title` TEXT NOT NULL,
                                    `imageUrl` TEXT NOT NULL,
                                    `status` TEXT NOT NULL,
                                    `episode` TEXT NOT NULL,
                                    `score` TEXT NOT NULL,
                                    `type` TEXT NOT NULL,
                                    `timestamp` INTEGER NOT NULL,
                                    PRIMARY KEY(`link`)
                                )
                                """.trimIndent()
                            )
                            db.execSQL(
                                """
                                CREATE TABLE IF NOT EXISTS `history_animes` (
                                    `link` TEXT NOT NULL,
                                    `title` TEXT NOT NULL,
                                    `imageUrl` TEXT NOT NULL,
                                    `timestamp` INTEGER NOT NULL,
                                    PRIMARY KEY(`link`)
                                )
                                """.trimIndent()
                            )
                            db.execSQL(
                                "INSERT INTO `saved_animes` VALUES ('https://anichin.cafe/ri/', 'Renegade Immortal', 'https://img/ri.jpg', 'Ongoing', 'Ep 50', '9.1', 'Donghua', 1700000000)"
                            )
                            db.execSQL(
                                "INSERT INTO `history_animes` VALUES ('https://samehadaku.email/op/', 'One Piece', 'https://img/op.jpg', 1700000123)"
                            )
                        }

                        override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
                    })
                    .build()
            )
            helper.writableDatabase.close()
            helper.close()

            // 2. Buka lewat Room dengan MIGRATION_1_2
            val roomDb = Room.databaseBuilder(context, AppDatabase::class.java, dbFile.absolutePath)
                .addMigrations(AppDatabase.MIGRATION_1_2)
                .allowMainThreadQueries()
                .build()

            try {
                val saved = roomDb.savedAnimeDao().getAllSavedAnimes().first()
                val history = roomDb.savedAnimeDao().getAllHistory().first()

                assertEquals(1, saved.size)
                assertEquals("Renegade Immortal", saved.first().title)
                assertEquals(1, history.size)
                assertEquals("One Piece", history.first().title)

                val indexNames = mutableListOf<String>()
                roomDb.openHelper.writableDatabase
                    .query("SELECT name FROM sqlite_master WHERE type='index'")
                    .use { cursor ->
                        while (cursor.moveToNext()) {
                            indexNames.add(cursor.getString(0))
                        }
                    }
                assertTrue(
                    "index_saved_animes_timestamp missing in $indexNames",
                    indexNames.contains("index_saved_animes_timestamp")
                )
                assertTrue(
                    "index_history_animes_timestamp missing in $indexNames",
                    indexNames.contains("index_history_animes_timestamp")
                )
            } finally {
                roomDb.close()
            }
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun `test anime source detects donghive samehadaku anichin and unknown urls`() {
        assertEquals(
            com.example.data.AnimeSource.ANICHIN,
            com.example.data.AnimeSource.fromUrl("https://anichin.cafe/renegade-immortal")
        )
        assertEquals(
            com.example.data.AnimeSource.DONGHUB,
            com.example.data.AnimeSource.fromUrl("https://donghive.com/soul-land")
        )
        assertEquals(
            com.example.data.AnimeSource.DONGHUB,
            com.example.data.AnimeSource.fromUrl("https://donghub.org/btth")
        )
        assertEquals(
            com.example.data.AnimeSource.SAMEHADAKU,
            com.example.data.AnimeSource.fromUrl("https://samehadaku.email/one-piece")
        )
        assertEquals(
            com.example.data.AnimeSource.UNKNOWN,
            com.example.data.AnimeSource.fromUrl("https://example.org/other")
        )
    }

    @Test
    fun `test ttl memory cache reuses cached value and respects forceRefresh`() = runBlocking {
        val cache = com.example.data.cache.TtlMemoryCache<String, String>(defaultTtlMs = 60_000L)
        var fetchCount = 0

        val first = cache.getOrFetch("home") {
            fetchCount++
            "payload-1"
        }
        val second = cache.getOrFetch("home") {
            fetchCount++
            "payload-2"
        }
        assertEquals("payload-1", first)
        assertEquals("payload-1", second)
        assertEquals(1, fetchCount)

        val refreshed = cache.getOrFetch("home", forceRefresh = true) {
            fetchCount++
            "payload-3"
        }
        assertEquals("payload-3", refreshed)
        assertEquals(2, fetchCount)
    }

    @Test
    fun `test blogger extractor sorts highest quality first and attaches subtitles`() {
        val html = """
            <html>
              <script>
                var VIDEO_CONFIG = {
                  "streams": [
                    {"format_id": 18, "play_url": "https://cdn.example.com/video_360.mp4"},
                    {"format_id": 22, "play_url": "https://cdn.example.com/video_720.mp4"}
                  ]
                };
              </script>
              <video>
                <track kind="subtitles" src="/subs/ep1_id.vtt" srclang="id" label="Indonesia" />
              </video>
            </html>
        """.trimIndent()
        val policy = RequestPolicy(referer = "https://www.blogger.com/video.g")
        val extractor = com.example.data.stream.extractor.BloggerExtractor()
        assertTrue(extractor.canHandle("https://www.blogger.com/video.g", html))

        val candidates = extractor.extract(
            pageUrl = "https://www.blogger.com/video.g",
            html = html,
            serverName = "Blogger 720p",
            requestPolicy = policy
        )
        assertEquals(2, candidates.size)
        assertEquals("720p", candidates[0].quality.label)
        assertEquals("360p", candidates[1].quality.label)
        assertEquals(1, candidates[0].subtitles.size)
        assertEquals("https://www.blogger.com/subs/ep1_id.vtt", candidates[0].subtitles.first().url)
        assertEquals("text/vtt", candidates[0].subtitles.first().mimeType)
    }

    @Test
    fun `test packed hoster extractor unpacks obfuscated script and extracts hls stream`() {
        val html = """
            <script>
            eval(function(p,a,c,k,e,d){return p}('0://1.2/3.4',10,5,'https|cdn|streamwish|master|m3u8'.split('|'),0,{}))
            </script>
        """.trimIndent()
        val policy = RequestPolicy(referer = "https://streamwish.to/e/abc")
        val extractor = com.example.data.stream.extractor.PackedHosterExtractor()
        assertTrue(extractor.canHandle("https://streamwish.to/e/abc", html))

        val candidates = extractor.extract(
            pageUrl = "https://streamwish.to/e/abc",
            html = html,
            serverName = "Streamwish",
            requestPolicy = policy
        )
        assertTrue(candidates.any { it.url == "https://cdn.streamwish/master.m3u8" })
        assertEquals(
            StreamProtocol.HLS,
            candidates.first { it.url == "https://cdn.streamwish/master.m3u8" }.protocol
        )
    }

    @Test
    fun `test hoster registry extracts html5 media and preserves subtitle tracks across conversions`() {
        val html = """
            <html>
              <body>
                <video controls>
                  <source src="/streams/episode10.mp4" type="video/mp4" />
                  <track kind="subtitles" src="/subs/ep10_indo.srt" srclang="id" label="Indonesia" />
                  <track kind="captions" src="https://cdn.example.com/subs/ep10_en.vtt" srclang="en" label="English" />
                </video>
              </body>
            </html>
        """.trimIndent()
        val policy = RequestPolicy(referer = "https://player.example.com/watch/10")

        val candidates = com.example.data.stream.extractor.HosterExtractorRegistry.extractAll(
            pageUrl = "https://player.example.com/watch/10",
            html = html,
            serverName = "Direct MP4",
            requestPolicy = policy
        )
        assertEquals(1, candidates.size)
        val candidate = candidates.first()
        assertEquals("https://player.example.com/streams/episode10.mp4", candidate.url)
        assertEquals(2, candidate.subtitles.size)
        assertEquals("application/x-subrip", candidate.subtitles[0].mimeType)
        assertEquals("text/vtt", candidate.subtitles[1].mimeType)

        val resolved = candidate.toResolvedStream()
        assertEquals(2, resolved.subtitles.size)
        assertEquals("Indonesia", resolved.subtitles[0].label)

        val restored = StreamCandidate.fromResolvedStream(resolved)
        assertEquals(2, restored.subtitles.size)
        assertEquals("https://cdn.example.com/subs/ep10_en.vtt", restored.subtitles[1].url)
    }

    @Test
    fun `test container sniffer handles MPEG-TS boundary sizes without crashing`() {
        val empty = byteArrayOf()
        assertEquals(
            ContainerFormat.UNKNOWN,
            com.example.data.stream.detector.ContainerSniffer.sniff(empty, "https://cdn.example.com/stream")
        )

        val size1 = byteArrayOf(0x47)
        assertEquals(
            ContainerFormat.UNKNOWN,
            com.example.data.stream.detector.ContainerSniffer.sniffMagicOnly(size1, "")
        )

        val size187 = ByteArray(187).apply { this[0] = 0x47 }
        assertEquals(
            ContainerFormat.UNKNOWN,
            com.example.data.stream.detector.ContainerSniffer.sniffMagicOnly(size187, "")
        )

        val size188 = ByteArray(188).apply { this[0] = 0x47 }
        assertEquals(
            ContainerFormat.UNKNOWN,
            com.example.data.stream.detector.ContainerSniffer.sniffMagicOnly(size188, "")
        )

        val size189 = ByteArray(189).apply {
            this[0] = 0x47
            this[188] = 0x47
        }
        assertEquals(
            ContainerFormat.MPEG_TS,
            com.example.data.stream.detector.ContainerSniffer.sniffMagicOnly(size189, "")
        )

        val size376 = ByteArray(376).apply {
            this[0] = 0x47
            this[188] = 0x47
        }
        assertEquals(
            ContainerFormat.MPEG_TS,
            com.example.data.stream.detector.ContainerSniffer.sniff(size376, "https://cdn.example.com/seg")
        )
    }

    @Test
    fun `test stream validator distinguishes real media evidence, 206, 204, html, and caps cache size`() {
        fun buildResponse(
            url: String,
            code: Int,
            contentType: String?,
            body: ByteArray
        ): okhttp3.Response {
            val req = okhttp3.Request.Builder().url(url).build()
            val mediaType = contentType?.toMediaTypeOrNull()
            return okhttp3.Response.Builder()
                .request(req)
                .protocol(okhttp3.Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .apply {
                    if (contentType != null) header("Content-Type", contentType)
                }
                .body(body.toResponseBody(mediaType))
                .build()
        }

        // 1. Valid HLS manifest (HTTP 200)
        val hlsResp = buildResponse(
            url = "https://cdn.example.com/master.m3u8",
            code = 200,
            contentType = "application/vnd.apple.mpegurl",
            body = "#EXTM3U\n#EXT-X-VERSION:3\n".toByteArray()
        )
        val hlsResult = StreamValidator.evaluateResponse(
            url = "https://cdn.example.com/master.m3u8",
            safeHeaders = emptyMap(),
            resp = hlsResp
        )
        assertTrue(hlsResult is StreamValidator.ValidationResult.Valid)
        val validHls = hlsResult as StreamValidator.ValidationResult.Valid
        assertEquals(200, validHls.statusCode)
        assertEquals(ValidationStatus.IDENTIFIED, validHls.validationStatus)

        // 2. Valid MP4 Partial Content (HTTP 206) even under application/octet-stream
        val mp4Header = byteArrayOf(0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D)
        val mp4Resp = buildResponse(
            url = "https://cdn.example.com/video.mp4",
            code = 206,
            contentType = "application/octet-stream",
            body = mp4Header
        )
        val mp4Result = StreamValidator.evaluateResponse(
            url = "https://cdn.example.com/video.mp4",
            safeHeaders = emptyMap(),
            resp = mp4Resp
        )
        assertTrue(mp4Result is StreamValidator.ValidationResult.Valid)
        val validMp4 = mp4Result as StreamValidator.ValidationResult.Valid
        assertEquals(206, validMp4.statusCode)
        assertEquals(ContainerFormat.MP4, validMp4.container)

        // 3. Ambiguous application/octet-stream without magic bytes -> Inconclusive
        val fakeMp4Resp = buildResponse(
            url = "https://cdn.example.com/video.mp4",
            code = 200,
            contentType = "application/octet-stream",
            body = "plain-garbage-payload-not-mp4".toByteArray()
        )
        val fakeMp4Result = StreamValidator.evaluateResponse(
            url = "https://cdn.example.com/video.mp4",
            safeHeaders = emptyMap(),
            resp = fakeMp4Resp
        )
        assertTrue(fakeMp4Result is StreamValidator.ValidationResult.Inconclusive)

        // 4. HTTP 204 -> Invalid
        val empty204Resp = buildResponse(
            url = "https://cdn.example.com/video.mp4",
            code = 204,
            contentType = null,
            body = byteArrayOf()
        )
        val empty204Result = StreamValidator.evaluateResponse(
            url = "https://cdn.example.com/video.mp4",
            safeHeaders = emptyMap(),
            resp = empty204Resp
        )
        assertTrue(empty204Result is StreamValidator.ValidationResult.Invalid)
        assertEquals(204, (empty204Result as StreamValidator.ValidationResult.Invalid).statusCode)

        // 5. HTML masquerading as stream -> Invalid
        val htmlResp = buildResponse(
            url = "https://cdn.example.com/stream.m3u8",
            code = 200,
            contentType = "text/html; charset=utf-8",
            body = "<!DOCTYPE html><html><title>Just a moment...</title></html>".toByteArray()
        )
        val htmlResult = StreamValidator.evaluateResponse(
            url = "https://cdn.example.com/stream.m3u8",
            safeHeaders = emptyMap(),
            resp = htmlResp
        )
        assertTrue(htmlResult is StreamValidator.ValidationResult.Invalid)

        // 6. Distinct header contexts -> distinct cache keys
        val keyA = StreamValidator.buildCacheKey(
            "https://cdn.example.com/stream.m3u8",
            mapOf("Referer" to "https://a.example/", "Cookie" to "sid=111")
        )
        val keyB = StreamValidator.buildCacheKey(
            "https://cdn.example.com/stream.m3u8",
            mapOf("Referer" to "https://b.example/", "Cookie" to "sid=222")
        )
        assertTrue(keyA != keyB)

        // 7. Bounded cache eviction (> 200 entries remains capped at <= 200)
        StreamValidator.clearCache()
        val dummyInvalid = StreamValidator.ValidationResult.Invalid(404, "dead", isTokenExpired = false)
        repeat(235) { idx ->
            StreamValidator.recordCacheForTest("https://cdn.example.com/item_$idx.mp4", emptyMap(), dummyInvalid)
        }
        assertTrue(
            "Cache size should stay bounded <= 200, actual=${StreamValidator.cacheSizeForTest()}",
            StreamValidator.cacheSizeForTest() <= 200
        )
        StreamValidator.clearCache()
    }

    @Test
    fun `test request policy isolates credentials across origins and selects stage headers`() {
        val policy = RequestPolicy(
            manifestHeaders = mapOf("X-Stage" to "manifest", "Cookie" to "session=secret", "Authorization" to "Bearer abc"),
            segmentHeaders = mapOf("X-Stage" to "segment", "Cookie" to "session=secret"),
            keyHeaders = mapOf("X-Stage" to "key", "Authorization" to "Bearer key-token"),
            subtitleHeaders = mapOf("X-Stage" to "subtitle", "Cookie" to "session=secret"),
            referer = "https://origin-player.example/embed/1",
            cookie = "session=secret",
            allowedCredentialHosts = setOf("origin-player.example", "cdn.origin-player.example")
        )

        val sameOriginManifest = policy.headersForRequest(
            targetUrl = "https://cdn.origin-player.example/hls/master.m3u8",
            isManifest = true
        )
        assertEquals("manifest", sameOriginManifest["X-Stage"])
        assertEquals("session=secret", sameOriginManifest["Cookie"])
        assertEquals("Bearer abc", sameOriginManifest["Authorization"])

        val thirdPartySegment = policy.headersForRequest(
            targetUrl = "https://thirdparty-cdn.otherdomain.net/seg1.ts",
            isManifest = false
        )
        assertEquals("segment", thirdPartySegment["X-Stage"])
        assertEquals("https://origin-player.example/embed/1", thirdPartySegment["Referer"])
        assertFalse(thirdPartySegment.containsKey("Cookie"))
        assertFalse(thirdPartySegment.containsKey("Authorization"))

        val subtitleReq = policy.headersForRequest(
            targetUrl = "https://cdn.origin-player.example/subs/id.vtt",
            isSubtitle = true
        )
        assertEquals("subtitle", subtitleReq["X-Stage"])
        assertFalse(subtitleReq.containsKey("Cookie"))
    }

    @Test
    fun `test candidate ranker respects dataSaver, validation status, and avoids artificial header inflation`() {
        val identified480 = StreamCandidate(
            url = "https://cdn.example.com/480.m3u8",
            protocol = StreamProtocol.HLS,
            quality = com.example.data.stream.model.QualityInfo("480p", 480),
            validationStatus = ValidationStatus.IDENTIFIED,
            isValidated = true,
            isDirectVideo = true
        )
        val inconclusive1080 = StreamCandidate(
            url = "https://cdn.example.com/1080.m3u8",
            protocol = StreamProtocol.HLS,
            quality = com.example.data.stream.model.QualityInfo("1080p", 1080),
            validationStatus = ValidationStatus.INCONCLUSIVE,
            isValidated = false,
            isDirectVideo = true
        )

        val rankedDataSaver = com.example.data.stream.ranking.CandidateRanker.rankWithDiagnostics(
            listOf(inconclusive1080, identified480),
            dataSaver = true
        )
        assertEquals(identified480.url, rankedDataSaver.first().candidate.url)
        assertTrue(rankedDataSaver.first().reasons.isNotEmpty())

        val bareCandidate = StreamCandidate(
            url = "https://cdn.example.com/bare.m3u8",
            protocol = StreamProtocol.HLS,
            isDirectVideo = true
        )
        val headeredCandidate = bareCandidate.copy(
            requestPolicy = RequestPolicy(referer = "https://anichin.vip")
        )
        assertEquals(
            com.example.data.stream.ranking.CandidateRanker.calculateScore(bareCandidate),
            com.example.data.stream.ranking.CandidateRanker.calculateScore(headeredCandidate)
        )
    }

    @Test
    fun `test ttl memory cache clear prevents stale in-flight fetch from repopulating cache`() = runBlocking<Unit> {
        val cache = com.example.data.cache.TtlMemoryCache<String, String>(defaultTtlMs = 60_000L)
        val started = kotlinx.coroutines.CompletableDeferred<Unit>()
        val release = kotlinx.coroutines.CompletableDeferred<Unit>()

        val inFlightJob = launch {
            cache.getOrFetch("key-1") {
                started.complete(Unit)
                release.await()
                "stale-value"
            }
        }
        started.await()
        cache.clear()
        release.complete(Unit)
        inFlightJob.join()

        var secondFetchCount = 0
        val afterClear = cache.getOrFetch("key-1") {
            secondFetchCount++
            "fresh-after-clear"
        }
        assertEquals(1, secondFetchCount)
        assertEquals("fresh-after-clear", afterClear)
    }

    @Test
    fun `test local preferences repository uses sha256 progress keys, migrates legacy keys, and reports real cache size`() = runBlocking {
        val appContext = RuntimeEnvironment.getApplication()
        val prefs = appContext.getSharedPreferences("animestream_prefs", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        val legacyAnimeUrl = "https://anichin.cafe/renegade-immortal/"
        val legacyEpUrl = "https://anichin.cafe/renegade-immortal-episode-55/"
        prefs.edit()
            .putLong("pos_${legacyEpUrl.hashCode()}", 123_456L)
            .putString("last_ep_${legacyAnimeUrl.hashCode()}_url", legacyEpUrl)
            .putString("last_ep_${legacyAnimeUrl.hashCode()}_title", "Episode 55")
            .putLong("last_ep_${legacyAnimeUrl.hashCode()}_pos", 123_456L)
            .putLong("last_ep_${legacyAnimeUrl.hashCode()}_dur", 1_200_000L)
            .putLong("last_ep_${legacyAnimeUrl.hashCode()}_ts", 9_999L)
            .commit()

        val repo = com.example.data.LocalPreferencesRepository(appContext)
        assertEquals(123_456L, repo.getPlaybackPosition(legacyEpUrl))
        val migratedProgress = repo.getLastEpisodeProgress(legacyAnimeUrl)
        assertEquals(legacyEpUrl, migratedProgress?.episodeUrl)
        assertTrue(prefs.all.keys.any { it.startsWith("pos_sha_") })
        assertTrue(prefs.all.keys.any { it.startsWith("last_ep_sha_") })

        val newAnime = "https://samehadaku.email/one-piece/"
        val newEp = "https://samehadaku.email/one-piece-episode-1100/"
        repo.saveEpisodeProgress(
            newAnime,
            com.example.data.EpisodeProgress(newEp, "Episode 1100", 45_000L, 1_400_000L)
        )
        assertEquals(45_000L, repo.getPlaybackPosition(newEp))

        val tempFile = File(appContext.cacheDir, "probe_cache.tmp").apply {
            writeBytes(ByteArray(2048))
        }
        val webViewDir = File(appContext.cacheDir, "WebView").apply { mkdirs() }
        val webViewFile = File(webViewDir, "cookies.bin").apply {
            writeBytes(ByteArray(3072))
        }
        val remainingLabel = repo.clearAppCache()
        assertFalse("Regular cache file should be deleted", tempFile.exists())
        assertTrue("WebView cache file should be preserved", webViewFile.exists())
        assertTrue("clearAppCache should return non-zero remaining size label, got: $remainingLabel", remainingLabel != "0 B" && remainingLabel != "0 KB")
    }

    @Test
    fun `test OkRuExtractor parses data-options metadata HLS and MP4 qualities`() {
        val okHtml = """
            <div data-module="OKVideo" data-options="{&quot;flashvars&quot;:{&quot;metadata&quot;:&quot;{\&quot;hlsManifestUrl\&quot;:\&quot;https:\\/\\/vd123.okcdn.ru\\/hls?token=abc\\u0026type=3\&quot;,\&quot;videos\&quot;:[{\&quot;name\&quot;:\&quot;sd\&quot;,\&quot;url\&quot;:\&quot;https:\\/\\/vd123.okcdn.ru\\/?type=2\&quot;},{\&quot;name\&quot;:\&quot;hd\&quot;,\&quot;url\&quot;:\&quot;https:\\/\\/vd123.okcdn.ru\\/?type=3\&quot;}]}&quot;}}"></div>
        """.trimIndent()
        val extracted = com.example.data.stream.extractor.HosterExtractorRegistry.extractAll(
            pageUrl = "https://ok.ru/videoembed/987654321",
            html = okHtml,
            serverName = "OK.ru",
            requestPolicy = RequestPolicy(referer = "https://ok.ru/videoembed/987654321")
        )
        assertTrue("Expected OK.ru candidates extracted", extracted.isNotEmpty())
        assertTrue(extracted.any { it.protocol == StreamProtocol.HLS && it.url.contains("okcdn.ru/hls") })
        assertTrue(extracted.any { it.quality.label == "720p" && it.url.contains("type=3") })
        assertTrue(extracted.any { it.quality.label == "480p" && it.url.contains("type=2") })
    }

    @Test
    fun `test LocalStreamProxy marks master playlist variant URLs without m3u8 extension as manifest stage`() {
        val masterManifest = """
            #EXTM3U
            #EXT-X-STREAM-INF:BANDWIDTH=2000000,RESOLUTION=1280x720
            https://vd123.okcdn.ru/hls?type=3&token=xyz
        """.trimIndent()
        val rewritten = LocalStreamProxy.rewriteHlsManifest(
            manifestContent = masterManifest,
            manifestFinalUrl = "https://vd123.okcdn.ru/master",
            proxyBaseUrl = "http://127.0.0.1:8080",
            sessionToken = "tok123"
        )
        assertTrue(
            "Variant playlist line without .m3u8 should use stage=manifest",
            rewritten.contains("stage=manifest")
        )
    }

    @Test
    fun `test FormatUtils normalizeServerEmbeds standardizes labels and removes blank or duplicate URLs`() {
        val raw = listOf(
            com.example.data.StreamEmbed("Vidhide 1080p", "https://vidhidepro.com/v/abc"),
            com.example.data.StreamEmbed("Blank Mirror", ""),
            com.example.data.StreamEmbed("P2P Duplicate", "https://vidhidepro.com/v/abc"),
            com.example.data.StreamEmbed("KrakenFiles HD", "https://krakenfiles.com/view/xyz/file.html")
        )
        val normalized = com.example.utils.FormatUtils.normalizeServerEmbeds(raw)
        assertEquals(2, normalized.size)
        assertEquals("Server 1", normalized[0].serverName)
        assertEquals("https://vidhidepro.com/v/abc", normalized[0].iframeUrl)
        assertEquals("Server 2", normalized[1].serverName)
        assertEquals("https://krakenfiles.com/view/xyz/file.html", normalized[1].iframeUrl)
    }

    @Test
    fun `test LocalStreamProxy shouldUseProxyForVlc routes external http streams while preserving requiresProxy`() {
        val simpleExternal = ResolvedStream(
            url = "https://cdn.example.com/video/master.m3u8",
            mediaType = StreamMediaType.HLS,
            protocol = StreamProtocol.HLS,
            isDirectVideo = true,
            headers = mapOf(
                "Referer" to "https://vidhidepro.com/v/abc",
                "User-Agent" to "Mozilla/5.0"
            )
        )
        assertFalse("Simple headered stream must keep requiresProxy == false", LocalStreamProxy.requiresProxy(simpleExternal))
        assertTrue("External HTTPS stream should use LocalStreamProxy for LibVLC", LocalStreamProxy.shouldUseProxyForVlc(simpleExternal))

        val alreadyProxied = simpleExternal.copy(url = "http://127.0.0.1:42000/s/tok?url=x")
        assertFalse("Loopback proxy URL must not be double-proxied", LocalStreamProxy.shouldUseProxyForVlc(alreadyProxied))
    }

    @Test
    fun `test PackedHosterExtractor extracts hls2 from packed JS and enforces page referer for third-party embed`() {
        val packedHtml = """
            <html><head><title>Vidhide Player</title></head><body>
            <script>
            eval(function(p,a,c,k,e,d){while(c--)if(k[c])p=p.replace(new RegExp('\\b'+c.toString(a)+'\\b','g'),k[c]);return p}('0={"1":"2://3.4/5/6.7?8=9"};',10,10,'sources|hls2|https|cdn|vidhide|hls|master|m3u8|t|abc'.split('|'),0,{}))
            </script>
            </body></html>
        """.trimIndent()

        val pageUrl = "https://vidhidepro.com/e/episode12"
        val extracted = com.example.data.stream.extractor.HosterExtractorRegistry.extractAll(
            pageUrl = pageUrl,
            html = packedHtml,
            serverName = "Server 1",
            requestPolicy = RequestPolicy(referer = "https://anichin.cafe/ep-12/")
        )
        val hlsCandidate = extracted.firstOrNull { it.url.contains("master.m3u8") }
        assertTrue("Expected packed JS hls2 URL to be extracted", hlsCandidate != null)
        assertEquals(StreamProtocol.HLS, hlsCandidate!!.protocol)
        assertEquals(
            "Third-party hoster stream must carry embed page URL as referer",
            pageUrl,
            hlsCandidate.requestPolicy.referer
        )
    }

    @Test
    fun `test CandidateRanker favors faster verified server when probeDurationMs differs`() {
        val slowServer = StreamCandidate(
            url = "https://slow-cdn.example.com/720p.m3u8",
            protocol = StreamProtocol.HLS,
            quality = com.example.data.stream.model.QualityInfo("720p", 720),
            validationStatus = ValidationStatus.IDENTIFIED,
            isValidated = true,
            isDirectVideo = true,
            providerName = "Server 1",
            probeDurationMs = 950L
        )
        val fastServer = slowServer.copy(
            url = "https://fast-cdn.example.com/720p.m3u8",
            providerName = "Server 2",
            probeDurationMs = 75L
        )
        val ranked = com.example.data.stream.ranking.CandidateRanker.rankCandidates(listOf(slowServer, fastServer))
        assertEquals("Server 2", ranked.first().providerName)
    }

    @Test
    fun `test NetworkClientProvider adaptive network tuning returns positive bounds`() {
        val appContext = RuntimeEnvironment.getApplication()
        com.example.data.network.NetworkClientProvider.initialize(appContext)
        val wifiCacheMs = com.example.data.network.NetworkClientProvider.recommendedLibVlcNetworkCachingMs(
            context = appContext,
            dataSaverEnabled = false,
            graphicsProfile = "Performa Tinggi (Hardware)"
        )
        val saverCacheMs = com.example.data.network.NetworkClientProvider.recommendedLibVlcNetworkCachingMs(
            context = appContext,
            dataSaverEnabled = true,
            graphicsProfile = "Performa Tinggi (Hardware)"
        )
        assertTrue("High-performance LibVLC cache should be <= 1600ms, was $wifiCacheMs", wifiCacheMs in 800..1600)
        assertEquals(2500, saverCacheMs)
        assertTrue(com.example.data.network.NetworkClientProvider.recommendedProbeConcurrency(appContext, false) >= 2)
        assertTrue(com.example.data.network.NetworkClientProvider.recommendedProxyBufferBytes(appContext) >= 32 * 1024)
    }
}
