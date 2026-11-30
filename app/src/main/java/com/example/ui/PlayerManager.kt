package com.example.ui

import android.content.Context
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.upstream.DefaultBandwidthMeter
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.ui.CaptionStyleCompat
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.playback.PlayerSubtitleTrack
import com.example.playback.PlayerTrackHelper
import com.example.playback.datasource.PolicyAwareHttpDataSourceFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.Locale

/**
 * Singleton [PlayerManager] sebagai single source of truth untuk siklus hidup Media3 [ExoPlayer].
 * Mengelola instance player tunggal, per-stage [PolicyAwareHttpDataSourceFactory],
 * pemilihan track kualitas & subtitle dinamis, serta pembaruan StateFlow reaktif untuk UI.
 */
@OptIn(UnstableApi::class)
class PlayerManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext

    private var exoPlayer: ExoPlayer? = null
    private var currentListener: Player.Listener? = null
    private var externalPlayerListener: Player.Listener? = null
    private var currentLifecycleOwner: LifecycleOwner? = null
    private var lifecycleObserver: DefaultLifecycleObserver? = null

    private var hardwareAccelEnabled: Boolean = true
    private var dataSaverEnabled: Boolean = false
    private var currentPlaybackSpeed: Float = 1.0f
    private var defaultTargetQuality: String = "Auto"
    private var activeStream: ResolvedStream? = null

    private val bandwidthMeter: DefaultBandwidthMeter by lazy {
        DefaultBandwidthMeter.Builder(appContext).build()
    }

    private val _playerFlow = MutableStateFlow<ExoPlayer?>(null)
    val playerFlow: StateFlow<ExoPlayer?> = _playerFlow.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _playbackState = MutableStateFlow(Player.STATE_IDLE)
    val playbackState: StateFlow<Int> = _playbackState.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    private val _bufferedPosition = MutableStateFlow(0L)
    val bufferedPosition: StateFlow<Long> = _bufferedPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _lastError = MutableStateFlow<PlaybackException?>(null)
    val lastError: StateFlow<PlaybackException?> = _lastError.asStateFlow()

    private val _currentQuality = MutableStateFlow("Auto")
    val currentQuality: StateFlow<String> = _currentQuality.asStateFlow()

    private val _actualVideoResolution = MutableStateFlow("")
    val actualVideoResolution: StateFlow<String> = _actualVideoResolution.asStateFlow()

    private val _availableQualities = MutableStateFlow(listOf("Auto"))
    val availableQualities: StateFlow<List<String>> = _availableQualities.asStateFlow()

    private val _availableSubtitles = MutableStateFlow<List<PlayerSubtitleTrack>>(emptyList())
    val availableSubtitles: StateFlow<List<PlayerSubtitleTrack>> = _availableSubtitles.asStateFlow()

    private val _subtitlesDisabled = MutableStateFlow(false)
    val subtitlesDisabled: StateFlow<Boolean> = _subtitlesDisabled.asStateFlow()

    private val _selectedSubtitleId = MutableStateFlow<String?>(null)
    val selectedSubtitleId: StateFlow<String?> = _selectedSubtitleId.asStateFlow()

    val player: ExoPlayer?
        get() = exoPlayer

    companion object {
        private const val TAG = "PlayerManager"
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

        @Volatile
        private var INSTANCE: PlayerManager? = null

        fun getInstance(context: Context): PlayerManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: PlayerManager(context).also { INSTANCE = it }
            }
        }

        fun redactUrl(url: String): String = PlayerTrackHelper.redactUrl(url)

        fun toCaptionStyleCompat(styleName: String): CaptionStyleCompat =
            PlayerTrackHelper.toCaptionStyleCompat(styleName)
    }

    fun initializePlayer(
        refererUrl: String,
        externalListener: Player.Listener? = null,
        hardwareAccel: Boolean = hardwareAccelEnabled
    ): ExoPlayer {
        val domainOrigin = try {
            val uri = Uri.parse(refererUrl)
            if (uri.scheme != null && uri.host != null) "${uri.scheme}://${uri.host}" else refererUrl
        } catch (_: Exception) {
            refererUrl
        }
        return initializePlayer(
            customHeaders = mapOf("Referer" to refererUrl, "Origin" to domainOrigin),
            externalListener = externalListener,
            hardwareAccel = hardwareAccel
        )
    }

    @Synchronized
    fun initializePlayer(
        customHeaders: Map<String, String> = emptyMap(),
        externalListener: Player.Listener? = null,
        hardwareAccel: Boolean = hardwareAccelEnabled
    ): ExoPlayer {
        val needsRebuildForAccel = exoPlayer != null && hardwareAccel != hardwareAccelEnabled
        hardwareAccelEnabled = hardwareAccel

        if (needsRebuildForAccel) {
            releasePlayer()
        }

        externalPlayerListener = externalListener

        exoPlayer?.let { existing ->
            Log.d(TAG, "Reusing existing healthy ExoPlayer instance")
            _playerFlow.value = existing
            return existing
        }

        Log.d(TAG, "Initializing fresh ExoPlayer instance (hwAccel=$hardwareAccelEnabled)...")

        val safeHeaders = PlayerTrackHelper.sanitizeHeaders(customHeaders)
        val userAgent = customHeaders["User-Agent"]?.takeIf { it.isNotBlank() } ?: DEFAULT_USER_AGENT

        val httpDataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(25000)
            .setReadTimeoutMs(25000)
            .setTransferListener(bandwidthMeter)
            .setDefaultRequestProperties(safeHeaders)

        val extractorsFactory = DefaultExtractorsFactory()
            .setConstantBitrateSeekingEnabled(true)

        val mediaSourceFactory = DefaultMediaSourceFactory(appContext, extractorsFactory)
            .setDataSourceFactory(httpDataSourceFactory)

        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15000, // minBufferMs
                50000, // maxBufferMs
                2500,  // bufferForPlaybackMs
                5000   // bufferForPlaybackAfterRebufferMs
            )
            .build()

        val renderersFactory = DefaultRenderersFactory(appContext)
            .setEnableDecoderFallback(true)
            .setExtensionRendererMode(
                if (hardwareAccelEnabled) DefaultRenderersFactory.EXTENSION_RENDERER_MODE_ON
                else DefaultRenderersFactory.EXTENSION_RENDERER_MODE_OFF
            )

        val newPlayer = ExoPlayer.Builder(appContext, renderersFactory)
            .setMediaSourceFactory(mediaSourceFactory)
            .setLoadControl(loadControl)
            .setBandwidthMeter(bandwidthMeter)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(C.USAGE_MEDIA)
                    .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                    .build(),
                true
            )
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
                playWhenReady = true
            }

        val internalListener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                _isPlaying.value = playing
                externalPlayerListener?.onIsPlayingChanged(playing)
            }

            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                _isPlaying.value = playWhenReady && _playbackState.value != Player.STATE_ENDED
                externalPlayerListener?.onPlayWhenReadyChanged(playWhenReady, reason)
            }

            override fun onPlaybackStateChanged(state: Int) {
                _playbackState.value = state
                _isBuffering.value = (state == Player.STATE_BUFFERING)
                if (state == Player.STATE_READY) {
                    _duration.value = newPlayer.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0L) ?: 0L
                    _currentPosition.value = newPlayer.currentPosition.coerceAtLeast(0L)
                    _bufferedPosition.value = newPlayer.bufferedPosition.coerceAtLeast(_currentPosition.value)
                } else if (state == Player.STATE_ENDED) {
                    _isPlaying.value = false
                }
                externalPlayerListener?.onPlaybackStateChanged(state)
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.height > 0) {
                    val h = videoSize.height
                    _actualVideoResolution.value = when {
                        h >= 2000 -> "2160p"
                        h >= 1400 -> "1440p"
                        h >= 1000 -> "1080p"
                        h >= 700 -> "720p"
                        h >= 460 -> "480p"
                        h >= 340 -> "360p"
                        else -> "${h}p"
                    }
                }
                externalPlayerListener?.onVideoSizeChanged(videoSize)
            }

            override fun onTracksChanged(tracks: Tracks) {
                _availableQualities.value = PlayerTrackHelper.extractAvailableQualities(tracks)
                val extractedSubs = PlayerTrackHelper.extractSubtitleTracks(tracks)
                _availableSubtitles.value = extractedSubs
                if (!_subtitlesDisabled.value) {
                    _selectedSubtitleId.value = extractedSubs.firstOrNull { it.isSelected }?.id
                        ?: _selectedSubtitleId.value
                }
                externalPlayerListener?.onTracksChanged(tracks)
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(TAG, "ExoPlayer error (${error.errorCodeName}): ${error.message}")
                _lastError.value = error
                _isPlaying.value = false
                _isBuffering.value = false
                externalPlayerListener?.onPlayerError(error)
            }
        }

        newPlayer.addListener(internalListener)
        currentListener = internalListener
        exoPlayer = newPlayer
        _playerFlow.value = newPlayer
        _lastError.value = null
        applyTrackConstraints()

        return newPlayer
    }

    @Synchronized
    fun configureOptions(
        hardwareAccel: Boolean,
        dataSaver: Boolean,
        defaultQuality: String
    ) {
        val accelChanged = hardwareAccel != hardwareAccelEnabled
        dataSaverEnabled = dataSaver
        defaultTargetQuality = PlayerTrackHelper.normalizeQualityLabel(defaultQuality)
        if (_currentQuality.value == "Auto" && defaultQuality.isNotBlank()) {
            _currentQuality.value = defaultTargetQuality
        }
        if (accelChanged && exoPlayer != null) {
            val savedStream = activeStream
            val savedPos = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
            val wasPlaying = exoPlayer?.playWhenReady ?: true
            val listener = externalPlayerListener
            releasePlayer()
            initializePlayer(emptyMap(), listener, hardwareAccel)
            if (savedStream != null) {
                prepareStream(savedStream, playWhenReady = wasPlaying, startPositionMs = savedPos)
            }
        } else {
            hardwareAccelEnabled = hardwareAccel
            applyTrackConstraints()
        }
    }

    @Synchronized
    fun prepareStream(
        stream: ResolvedStream,
        playWhenReady: Boolean = true,
        startPositionMs: Long = 0L
    ): Result<Unit> {
        val p = exoPlayer ?: initializePlayer(
            customHeaders = stream.headers,
            externalListener = externalPlayerListener,
            hardwareAccel = hardwareAccelEnabled
        )
        val safeStartMs = startPositionMs.coerceAtLeast(0L)
        activeStream = stream
        _lastError.value = null
        _availableQualities.value = listOf("Auto")
        _availableSubtitles.value = emptyList()
        _selectedSubtitleId.value = null
        _actualVideoResolution.value = ""
        _currentQuality.value = defaultTargetQuality
        _duration.value = 0L
        _currentPosition.value = safeStartMs
        _bufferedPosition.value = safeStartMs

        try {
            val safeLogUrl = redactUrl(stream.url)
            Log.d(
                TAG,
                "Preparing ResolvedStream: $safeLogUrl (protocol=${stream.protocol}, container=${stream.container}, startMs=$safeStartMs)"
            )
            p.stop()
            p.clearMediaItems()

            val mediaItem = PlayerTrackHelper.buildMediaItem(stream)
            val userAgent = stream.requestPolicy.userAgent?.takeIf { it.isNotBlank() }
                ?: stream.headers["User-Agent"]?.takeIf { it.isNotBlank() }
                ?: DEFAULT_USER_AGENT
            val subtitleUrls = stream.subtitles.map { it.url }.toSet()

            val baseHttpFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(userAgent)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(25000)
                .setReadTimeoutMs(25000)
                .setTransferListener(bandwidthMeter)

            val policyDataSourceFactory = PolicyAwareHttpDataSourceFactory(
                baseFactory = baseHttpFactory,
                requestPolicy = stream.requestPolicy,
                subtitleUrls = subtitleUrls
            )

            val extractorsFactory = DefaultExtractorsFactory()
                .setConstantBitrateSeekingEnabled(true)

            val mediaSource = DefaultMediaSourceFactory(appContext, extractorsFactory)
                .setDataSourceFactory(policyDataSourceFactory)
                .createMediaSource(mediaItem)

            p.setMediaSource(mediaSource, safeStartMs)
            p.prepare()
            p.setPlaybackSpeed(currentPlaybackSpeed)
            applyTrackConstraints()
            p.playWhenReady = playWhenReady
            if (playWhenReady) {
                p.play()
            }
            return Result.success(Unit)
        } catch (e: Exception) {
            Log.e(TAG, "Error preparing media source: ${e.message}", e)
            return Result.failure(e)
        }
    }

    @Synchronized
    fun prepareCandidate(
        candidate: StreamCandidate,
        playWhenReady: Boolean = true,
        startPositionMs: Long = 0L
    ): Result<Unit> {
        return prepareStream(candidate.toResolvedStream(), playWhenReady, startPositionMs)
    }

    fun prepareMedia(mediaUrl: String, playWhenReady: Boolean = true): Result<Unit> {
        val protocol = ProtocolDetector.detect(mediaUrl, "", "")
        val mediaType = when (protocol) {
            StreamProtocol.HLS -> StreamMediaType.HLS
            StreamProtocol.DASH -> StreamMediaType.DASH
            StreamProtocol.PROGRESSIVE -> StreamMediaType.PROGRESSIVE
            else -> StreamMediaType.UNKNOWN
        }
        val stream = ResolvedStream(
            url = mediaUrl,
            mediaType = mediaType,
            protocol = protocol,
            isDirectVideo = true
        )
        return prepareStream(stream, playWhenReady)
    }

    fun setVideoQuality(quality: String) {
        _currentQuality.value = PlayerTrackHelper.normalizeQualityLabel(quality)
        applyTrackConstraints()
        Log.d(TAG, "Applied video quality constraint: ${_currentQuality.value} (dataSaver=$dataSaverEnabled)")
    }

    fun selectSubtitle(trackId: String?) {
        val disable = trackId.isNullOrBlank() || trackId.equals("off", ignoreCase = true)
        _subtitlesDisabled.value = disable
        _selectedSubtitleId.value = if (disable) null else trackId
        applyTrackConstraints()
        Log.d(TAG, "Subtitle selection updated: disabled=$disable, trackId=$trackId")
    }

    private fun applyTrackConstraints() {
        val p = exoPlayer ?: return
        val currentTracks = runCatching { p.currentTracks }.getOrNull()
        p.trackSelectionParameters = PlayerTrackHelper.buildTrackSelectionParameters(
            current = p.trackSelectionParameters,
            qualityLabel = _currentQuality.value,
            dataSaverEnabled = dataSaverEnabled,
            subtitlesDisabled = _subtitlesDisabled.value,
            tracks = currentTracks,
            selectedSubtitleTrackId = _selectedSubtitleId.value
        )
    }

    fun getEstimatedBitrateMbps(): Float {
        val bps = bandwidthMeter.bitrateEstimate
        if (bps <= 0L) return 0f
        return bps.toFloat() / 1_000_000f
    }

    fun getFormattedBandwidthSpeed(): String {
        val mbps = getEstimatedBitrateMbps()
        return if (mbps > 0.05f) {
            String.format(Locale.US, "%.1f Mbps", mbps)
        } else {
            _currentQuality.value
        }
    }

    fun retryPlayback(onReResolveRequired: (() -> Unit)? = null) {
        val current = activeStream
        val lastErr = _lastError.value
        val isAuthError = lastErr?.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS

        if (isAuthError && onReResolveRequired != null) {
            Log.i(TAG, "Auth error detected on retry: triggering fresh re-resolve...")
            onReResolveRequired()
        } else if (current != null) {
            val pos = exoPlayer?.currentPosition?.coerceAtLeast(0L) ?: 0L
            prepareStream(current, playWhenReady = true, startPositionMs = pos)
        } else {
            exoPlayer?.prepare()
            exoPlayer?.play()
        }
    }

    fun togglePlayPause() {
        exoPlayer?.let { p ->
            if (p.isPlaying) p.pause() else p.play()
        }
    }

    fun pausePlayer() {
        try {
            exoPlayer?.pause()
            _isPlaying.value = false
        } catch (e: Exception) {
            Log.e(TAG, "Error pausing player: ${e.message}", e)
        }
    }

    fun pause() = pausePlayer()

    fun playPlayer() {
        try {
            exoPlayer?.play()
            _isPlaying.value = true
        } catch (e: Exception) {
            Log.e(TAG, "Error resuming player: ${e.message}", e)
        }
    }

    fun play() = playPlayer()

    fun seekTo(positionMs: Long) {
        val p = exoPlayer ?: return
        try {
            val rawDuration = p.duration
            val clampedPosition = if (rawDuration != C.TIME_UNSET && rawDuration > 0L) {
                positionMs.coerceIn(0L, rawDuration)
            } else {
                positionMs.coerceAtLeast(0L)
            }
            p.seekTo(clampedPosition)
            _currentPosition.value = clampedPosition
        } catch (e: Exception) {
            Log.e(TAG, "Error seeking player: ${e.message}", e)
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        currentPlaybackSpeed = speed.coerceIn(0.25f, 2.0f)
        exoPlayer?.let { p ->
            try {
                p.setPlaybackSpeed(currentPlaybackSpeed)
            } catch (e: Exception) {
                Log.e(TAG, "Error setting playback speed: ${e.message}", e)
            }
        }
    }

    fun syncPlaybackProgress(): Pair<Long, Long> {
        val p = exoPlayer ?: return _currentPosition.value to _duration.value
        val pos = p.currentPosition.coerceAtLeast(0L)
        val dur = p.duration.takeIf { it != C.TIME_UNSET }?.coerceAtLeast(0L) ?: _duration.value
        val buf = p.bufferedPosition.coerceAtLeast(pos)
        _currentPosition.value = pos
        _duration.value = dur
        _bufferedPosition.value = buf
        return pos to dur
    }

    fun updatePosition(): Long = syncPlaybackProgress().first

    fun attachLifecycle(lifecycleOwner: LifecycleOwner) {
        detachLifecycle()
        currentLifecycleOwner = lifecycleOwner

        val observer = object : DefaultLifecycleObserver {
            override fun onStop(owner: LifecycleOwner) {
                pausePlayer()
            }

            override fun onDestroy(owner: LifecycleOwner) {
                releasePlayer()
                detachLifecycle()
            }
        }

        lifecycleObserver = observer
        lifecycleOwner.lifecycle.addObserver(observer)
    }

    fun detachLifecycle() {
        currentLifecycleOwner?.let { owner ->
            lifecycleObserver?.let { obs ->
                owner.lifecycle.removeObserver(obs)
            }
        }
        currentLifecycleOwner = null
        lifecycleObserver = null
    }

    @Synchronized
    fun releasePlayer() {
        exoPlayer?.let { p ->
            try {
                Log.d(TAG, "Explicitly releasing ExoPlayer instance...")
                currentListener?.let { l -> p.removeListener(l) }
                currentListener = null
                p.stop()
                p.clearMediaItems()
                p.release()
                Log.d(TAG, "ExoPlayer instance cleanly released")
            } catch (e: Exception) {
                Log.e(TAG, "Error releasing ExoPlayer: ${e.message}", e)
            } finally {
                exoPlayer = null
                _playerFlow.value = null
                activeStream = null
                _isPlaying.value = false
                _isBuffering.value = false
                _playbackState.value = Player.STATE_IDLE
                _duration.value = 0L
                _currentPosition.value = 0L
                _bufferedPosition.value = 0L
                _actualVideoResolution.value = ""
                _availableQualities.value = listOf("Auto")
                _availableSubtitles.value = emptyList()
                _selectedSubtitleId.value = null
            }
        }
    }
}
