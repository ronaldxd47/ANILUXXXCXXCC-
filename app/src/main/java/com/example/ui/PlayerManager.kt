package com.example.ui

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.View
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.example.data.network.NetworkClientProvider
import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.detector.ProtocolDetector
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.playback.PlaybackEngineState
import com.example.playback.PlayerAspectRatio
import com.example.playback.PlayerAudioTrack
import com.example.playback.PlayerSubtitleTrack
import com.example.playback.PlayerTrackHelper
import com.example.playback.RealLibVlcBackend
import com.example.playback.RobolectricStubVlcBackend
import com.example.playback.VlcBackend
import com.example.playback.VlcBackendCallbacks
import com.example.playback.VlcTrackMetadata
import com.example.playback.proxy.LocalStreamProxy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Hasil terstruktur penyiapan media di [PlayerManager] agar controller menerima kegagalan bertipe
 * tanpa mengandalkan exception tak terklasifikasi.
 */
sealed class PreparedPlaybackResult {
    data class Success(val redactedUrl: String) : PreparedPlaybackResult()
    data class PrepareFailure(val reason: String, val cause: Throwable? = null) : PreparedPlaybackResult()
    data class UnsupportedFormat(
        val reason: String,
        val protocol: StreamProtocol,
        val container: com.example.data.stream.model.ContainerFormat
    ) : PreparedPlaybackResult()
    data class Timeout(val reason: String) : PreparedPlaybackResult()
    data class NetworkError(val reason: String, val httpStatusCode: Int? = null) : PreparedPlaybackResult()
    data class Cancelled(val reason: String = "Persiapan media dibatalkan") : PreparedPlaybackResult()
}

/**
 * Callback listener dari [PlayerManager] ke UI orchestrator & [PlaybackController].
 */
interface VlcPlaybackListener {
    fun onIsPlayingChanged(isPlaying: Boolean) {}
    fun onEngineStateChanged(state: PlaybackEngineState) {}
    fun onPlaybackEnded() {}
    fun onPlaybackFailure(failure: PlayerFailure) {}
}

/**
 * Singleton [PlayerManager] sebagai single source of truth untuk siklus hidup VideoLAN LibVLC ([VlcBackend]).
 *
 * Fitur utama:
 * - Rendering stabil pada [VLCVideoLayout] (TextureView mode) dengan proteksi window attach & transisi fullscreen.
 * - Header isolation & forwarding via [LocalStreamProxy] agar Origin, Cookie, Authorization, dan per-stage headers tidak hilang.
 * - Deteksi black screen berbasis event LibVLC (`Vout == 0`, `AudioOnly`, watchdog timeout 16s, video-output watchdog 3.5s).
 * - Pemulihan posisi tontonan, audio/subtitle track switching, playback speed, dan aspect ratio nyata LibVLC.
 */
class PlayerManager private constructor(context: Context) {

    private val appContext: Context = context.applicationContext
    private val localProxy = LocalStreamProxy()
    private val watchdogScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var backend: VlcBackend? = null
    private var currentVlcOptionsSignature: String = ""

    private var attachedLayout: VLCVideoLayout? = null
    private var pendingAttachListener: View.OnAttachStateChangeListener? = null
    private var pendingLayoutChangeListener: View.OnLayoutChangeListener? = null
    private var pendingLayoutForAttach: VLCVideoLayout? = null

    private var externalListener: VlcPlaybackListener? = null
    private var currentLifecycleOwner: LifecycleOwner? = null
    private var lifecycleObserver: DefaultLifecycleObserver? = null

    private var hardwareAccelEnabled: Boolean = true
    private var forceSoftwareDecoderForCurrentStream: Boolean = false
    private var dataSaverEnabled: Boolean = false
    private var subtitleStylePreference: String = "Kuning Sinematik"
    private var graphicsProfilePreference: String = "Seimbang"
    private var currentPlaybackSpeed: Float = 1.0f
    private var activeStream: ResolvedStream? = null
    private var pendingStartPositionMs: Long = 0L
    private var pendingPlayWhenAttached: Boolean = false

    private var loadingTimeoutJob: Job? = null
    private var voutWatchdogJob: Job? = null
    private var hasNotifiedEnded: Boolean = false
    @Volatile
    private var isPreparingStream: Boolean = false

    private val _engineState = MutableStateFlow(PlaybackEngineState.IDLE)
    val engineState: StateFlow<PlaybackEngineState> = _engineState.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _isBuffering = MutableStateFlow(false)
    val isBuffering: StateFlow<Boolean> = _isBuffering.asStateFlow()

    private val _bufferingPercent = MutableStateFlow(0)
    val bufferingPercent: StateFlow<Int> = _bufferingPercent.asStateFlow()

    private val _currentPosition = MutableStateFlow(0L)
    val currentPosition: StateFlow<Long> = _currentPosition.asStateFlow()

    private val _duration = MutableStateFlow(0L)
    val duration: StateFlow<Long> = _duration.asStateFlow()

    private val _voutCount = MutableStateFlow(0)
    val voutCount: StateFlow<Int> = _voutCount.asStateFlow()

    private val _hasVideoTrack = MutableStateFlow(false)
    val hasVideoTrack: StateFlow<Boolean> = _hasVideoTrack.asStateFlow()

    private val _hasAudioTrack = MutableStateFlow(false)
    val hasAudioTrack: StateFlow<Boolean> = _hasAudioTrack.asStateFlow()

    private val _isAudioOnly = MutableStateFlow(false)
    val isAudioOnly: StateFlow<Boolean> = _isAudioOnly.asStateFlow()

    private val _noVideoOutputDetected = MutableStateFlow(false)
    val noVideoOutputDetected: StateFlow<Boolean> = _noVideoOutputDetected.asStateFlow()

    private val _trackMetadata = MutableStateFlow(VlcTrackMetadata())
    val trackMetadata: StateFlow<VlcTrackMetadata> = _trackMetadata.asStateFlow()

    private val _actualVideoResolution = MutableStateFlow("")
    val actualVideoResolution: StateFlow<String> = _actualVideoResolution.asStateFlow()

    private val _availableAudioTracks = MutableStateFlow<List<PlayerAudioTrack>>(emptyList())
    val availableAudioTracks: StateFlow<List<PlayerAudioTrack>> = _availableAudioTracks.asStateFlow()

    private val _selectedAudioTrackId = MutableStateFlow<Int?>(null)
    val selectedAudioTrackId: StateFlow<Int?> = _selectedAudioTrackId.asStateFlow()

    private val _availableSubtitles = MutableStateFlow<List<PlayerSubtitleTrack>>(emptyList())
    val availableSubtitles: StateFlow<List<PlayerSubtitleTrack>> = _availableSubtitles.asStateFlow()

    private val _selectedSubtitleId = MutableStateFlow<Int?>(null)
    val selectedSubtitleId: StateFlow<Int?> = _selectedSubtitleId.asStateFlow()

    private val _subtitlesDisabled = MutableStateFlow(false)
    val subtitlesDisabled: StateFlow<Boolean> = _subtitlesDisabled.asStateFlow()

    private val _aspectRatio = MutableStateFlow(PlayerAspectRatio.BEST_FIT)
    val aspectRatio: StateFlow<PlayerAspectRatio> = _aspectRatio.asStateFlow()

    private val _usingSoftwareDecoder = MutableStateFlow(false)
    val usingSoftwareDecoder: StateFlow<Boolean> = _usingSoftwareDecoder.asStateFlow()

    private val _lastError = MutableStateFlow<PlayerFailure?>(null)
    val lastError: StateFlow<PlayerFailure?> = _lastError.asStateFlow()

    companion object {
        private const val TAG = "PlayerManager"
        private const val LOADING_TIMEOUT_MS = 16_000L
        private const val VOUT_WATCHDOG_MS = 3_500L

        @Volatile
        private var INSTANCE: PlayerManager? = null

        @Volatile
        private var testBackendFactory: ((ArrayList<String>, VlcBackendCallbacks) -> VlcBackend)? = null

        fun getInstance(context: Context): PlayerManager {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: PlayerManager(context).also { INSTANCE = it }
            }
        }

        fun redactUrl(url: String): String = PlayerTrackHelper.redactUrl(url)

        internal fun setBackendFactoryForTest(factory: ((ArrayList<String>, VlcBackendCallbacks) -> VlcBackend)?) {
            testBackendFactory = factory
        }

        private fun isRobolectricEnvironment(): Boolean =
            Build.FINGERPRINT.equals("robolectric", ignoreCase = true)
    }

    private fun createCallbacks(): VlcBackendCallbacks = object : VlcBackendCallbacks {
        override fun onOpening() {
            isPreparingStream = false
            _engineState.value = PlaybackEngineState.OPENING
            _isBuffering.value = true
            _bufferingPercent.value = 0
            externalListener?.onEngineStateChanged(PlaybackEngineState.OPENING)
        }

        override fun onBuffering(percent: Int) {
            val pct = percent.coerceIn(0, 100)
            _bufferingPercent.value = pct
            val buffering = pct < 100
            _isBuffering.value = buffering
            if (buffering && _engineState.value != PlaybackEngineState.PLAYING) {
                _engineState.value = PlaybackEngineState.BUFFERING
                externalListener?.onEngineStateChanged(PlaybackEngineState.BUFFERING)
            } else if (!buffering && _isPlaying.value) {
                _engineState.value = PlaybackEngineState.PLAYING
                externalListener?.onEngineStateChanged(PlaybackEngineState.PLAYING)
            }
        }

        override fun onPlaying() {
            isPreparingStream = false
            loadingTimeoutJob?.cancel()
            _engineState.value = PlaybackEngineState.PLAYING
            _isPlaying.value = true
            _isBuffering.value = false
            _bufferingPercent.value = 100
            hasNotifiedEnded = false

            backend?.let { b ->
                if (pendingStartPositionMs > 0L) {
                    val target = pendingStartPositionMs
                    pendingStartPositionMs = 0L
                    runCatching { b.time = target }
                }
                b.rate = currentPlaybackSpeed
                refreshTrackSnapshot(b)
            }

            // Jangan anggap Playing == frame tampil: pantau vout dalam 3.5 detik
            if (_voutCount.value == 0) {
                startVoutWatchdog()
            }
            externalListener?.onIsPlayingChanged(true)
            externalListener?.onEngineStateChanged(PlaybackEngineState.PLAYING)
        }

        override fun onPaused() {
            _engineState.value = PlaybackEngineState.PAUSED
            _isPlaying.value = false
            _isBuffering.value = false
            voutWatchdogJob?.cancel()
            externalListener?.onIsPlayingChanged(false)
            externalListener?.onEngineStateChanged(PlaybackEngineState.PAUSED)
        }

        override fun onStopped() {
            if (isPreparingStream) return
            cancelWatchdogs()
            _engineState.value = PlaybackEngineState.STOPPED
            _isPlaying.value = false
            _isBuffering.value = false
            externalListener?.onIsPlayingChanged(false)
            externalListener?.onEngineStateChanged(PlaybackEngineState.STOPPED)
        }

        override fun onEndReached() {
            cancelWatchdogs()
            _engineState.value = PlaybackEngineState.ENDED
            _isPlaying.value = false
            _isBuffering.value = false
            val dur = _duration.value
            if (dur > 0L) {
                _currentPosition.value = dur
            }
            if (!hasNotifiedEnded) {
                hasNotifiedEnded = true
                externalListener?.onIsPlayingChanged(false)
                externalListener?.onEngineStateChanged(PlaybackEngineState.ENDED)
                externalListener?.onPlaybackEnded()
            }
        }

        override fun onVout(count: Int) {
            _voutCount.value = count
            if (count > 0) {
                voutWatchdogJob?.cancel()
                loadingTimeoutJob?.cancel()
                _noVideoOutputDetected.value = false
                _isAudioOnly.value = false
                _hasVideoTrack.value = true
                backend?.let { refreshTrackSnapshot(it) }
            }
        }

        override fun onEsChanged() {
            backend?.let { refreshTrackSnapshot(it) }
        }

        override fun onSurfacesReady() {
            synchronized(this@PlayerManager) {
                if (pendingPlayWhenAttached && activeStream != null) {
                    val activeBackend = backend
                    if (activeBackend != null && activeBackend.areSurfacesReady()) {
                        pendingPlayWhenAttached = false
                        startMediaPlayerAndRestorePosition()
                    }
                }
            }
        }

        override fun onTimeChanged(positionMs: Long, lengthMs: Long) {
            _currentPosition.value = positionMs.coerceAtLeast(0L)
            if (lengthMs > 0L) _duration.value = lengthMs
        }

        override fun onLengthChanged(lengthMs: Long) {
            if (lengthMs > 0L) _duration.value = lengthMs
        }

        override fun onEncounteredError() {
            cancelWatchdogs()
            _engineState.value = PlaybackEngineState.ERROR
            _isPlaying.value = false
            _isBuffering.value = false

            val upstreamFailure = localProxy.consumeLastUpstreamFailure()
            val failure = if (upstreamFailure != null) {
                PlayerFailure(
                    kind = PlayerFailureKind.HTTP_ERROR,
                    message = "Server mengembalikan HTTP ${upstreamFailure.statusCode} pada ${upstreamFailure.redactedUrl}",
                    httpStatusCode = upstreamFailure.statusCode
                )
            } else {
                PlayerFailure(
                    kind = PlayerFailureKind.UNKNOWN,
                    message = "LibVLC gagal memutar stream media ini."
                )
            }
            _lastError.value = failure
            externalListener?.onIsPlayingChanged(false)
            externalListener?.onEngineStateChanged(PlaybackEngineState.ERROR)
            externalListener?.onPlaybackFailure(failure)
        }
    }

    @Synchronized
    fun initializePlayer(
        customHeaders: Map<String, String> = emptyMap(),
        listener: VlcPlaybackListener? = null,
        hardwareAccel: Boolean = hardwareAccelEnabled,
        dataSaver: Boolean = dataSaverEnabled,
        subtitleStyle: String = subtitleStylePreference,
        graphicsProfile: String = graphicsProfilePreference
    ): Boolean {
        hardwareAccelEnabled = hardwareAccel
        dataSaverEnabled = dataSaver
        subtitleStylePreference = subtitleStyle
        graphicsProfilePreference = graphicsProfile
        externalListener = listener

        val userAgent = customHeaders["User-Agent"]?.takeIf { it.isNotBlank() }
            ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
        val options = PlayerTrackHelper.buildLibVlcOptions(
            subtitleStyle = subtitleStylePreference,
            networkCachingMs = NetworkClientProvider.recommendedLibVlcNetworkCachingMs(
                context = appContext,
                dataSaverEnabled = dataSaverEnabled,
                graphicsProfile = graphicsProfilePreference
            ),
            userAgent = userAgent
        )
        val sig = options.joinToString("|")

        val existing = backend
        if (existing != null && currentVlcOptionsSignature == sig) {
            return true
        }

        if (existing != null) {
            releasePlayer(keepExternalListener = true)
        }

        return try {
            Log.d(TAG, "Initializing LibVLC backend (hwAccel=$hardwareAccelEnabled, profile=$graphicsProfilePreference)")
            val callbacks = createCallbacks()
            val created = testBackendFactory?.invoke(options, callbacks)
                ?: if (isRobolectricEnvironment()) {
                    RobolectricStubVlcBackend()
                } else {
                    RealLibVlcBackend(appContext, options, callbacks)
                }

            created.setVideoScale(_aspectRatio.value)
            backend = created
            currentVlcOptionsSignature = sig
            _lastError.value = null
            _engineState.value = PlaybackEngineState.IDLE

            attachedLayout?.let { layout ->
                if (layout.isAttachedToWindow && layout.width > 0 && layout.height > 0) {
                    runCatching {
                        created.attachViews(layout, _aspectRatio.value)
                    }.onFailure {
                        Log.w(TAG, "Deferred attachViews failed: ${it.message}")
                    }
                } else {
                    attachedLayout = null
                    attachVideoLayout(layout)
                }
            }
            if (pendingPlayWhenAttached && activeStream != null && created.areSurfacesReady()) {
                pendingPlayWhenAttached = false
                startMediaPlayerAndRestorePosition()
            }
            true
        } catch (e: Throwable) {
            Log.e(TAG, "Failed to initialize LibVLC: ${e.message}")
            val failure = PlayerFailure(
                kind = PlayerFailureKind.DECODER_FAILURE,
                message = "Gagal menginisialisasi engine video LibVLC: ${e.message ?: "native error"}",
                cause = e
            )
            _engineState.value = PlaybackEngineState.ERROR
            _lastError.value = failure
            false
        }
    }

    @Synchronized
    fun configureOptions(
        hardwareAccel: Boolean,
        dataSaver: Boolean,
        subtitleStyle: String = subtitleStylePreference,
        graphicsProfile: String = graphicsProfilePreference
    ) {
        val prevAccel = hardwareAccelEnabled
        val prevStyle = subtitleStylePreference
        val prevProfile = graphicsProfilePreference
        val prevDataSaver = dataSaverEnabled
        hardwareAccelEnabled = hardwareAccel
        dataSaverEnabled = dataSaver
        subtitleStylePreference = subtitleStyle
        graphicsProfilePreference = graphicsProfile

        val optionsChanged = prevStyle != subtitleStyle ||
            prevAccel != hardwareAccel ||
            prevProfile != graphicsProfile ||
            prevDataSaver != dataSaver
        if (optionsChanged && backend != null) {
            val savedLayout = attachedLayout ?: pendingLayoutForAttach
            val savedStream = activeStream
            val savedPos = _currentPosition.value.coerceAtLeast(0L)
            val wasPlaying = _isPlaying.value
            val listener = externalListener
            releasePlayer(keepExternalListener = true)
            initializePlayer(
                customHeaders = savedStream?.headers ?: emptyMap(),
                listener = listener,
                hardwareAccel = hardwareAccel,
                dataSaver = dataSaver,
                subtitleStyle = subtitleStyle,
                graphicsProfile = graphicsProfile
            )
            savedLayout?.let { attachVideoLayout(it) }
            if (savedStream != null) {
                prepareStream(
                    stream = savedStream,
                    playWhenReady = wasPlaying,
                    startPositionMs = savedPos,
                    forceSoftwareDecoder = !hardwareAccel
                )
            }
        }
    }

    /**
     * Mengikat [VLCVideoLayout] dengan aman hanya setelah view terpasang di window
     * dan memiliki ukuran terukur (`width > 0 && height > 0`) untuk menghindari `Invalid surface size`.
     */
    @Synchronized
    fun attachVideoLayout(layout: VLCVideoLayout) {
        val activeBackend = backend
        if (attachedLayout === layout && activeBackend != null && activeBackend.areViewsAttached()) {
            if (pendingPlayWhenAttached && activeStream != null && activeBackend.areSurfacesReady()) {
                pendingPlayWhenAttached = false
                startMediaPlayerAndRestorePosition()
            }
            return
        }

        if (!layout.isAttachedToWindow) {
            if (pendingLayoutForAttach === layout && pendingAttachListener != null) {
                return
            }
            clearPendingAttachListener()
            val listener = object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {
                    v.removeOnAttachStateChangeListener(this)
                    if (pendingLayoutForAttach === layout) {
                        pendingAttachListener = null
                        pendingLayoutForAttach = null
                        attachVideoLayout(layout)
                    }
                }

                override fun onViewDetachedFromWindow(v: View) = Unit
            }
            pendingLayoutForAttach = layout
            pendingAttachListener = listener
            layout.addOnAttachStateChangeListener(listener)
            return
        }

        if (layout.width <= 0 || layout.height <= 0) {
            if (pendingLayoutForAttach === layout && pendingLayoutChangeListener != null) {
                return
            }
            clearPendingAttachListener()
            val layoutListener = object : View.OnLayoutChangeListener {
                override fun onLayoutChange(
                    v: View,
                    left: Int,
                    top: Int,
                    right: Int,
                    bottom: Int,
                    oldLeft: Int,
                    oldTop: Int,
                    oldRight: Int,
                    oldBottom: Int
                ) {
                    val w = right - left
                    val h = bottom - top
                    if (v.isAttachedToWindow && w > 0 && h > 0) {
                        v.removeOnLayoutChangeListener(this)
                        if (pendingLayoutForAttach === layout) {
                            pendingLayoutChangeListener = null
                            pendingLayoutForAttach = null
                            attachVideoLayout(layout)
                        }
                    }
                }
            }
            pendingLayoutForAttach = layout
            pendingLayoutChangeListener = layoutListener
            layout.addOnLayoutChangeListener(layoutListener)
            return
        }

        clearPendingAttachListener()
        if (activeBackend == null) {
            attachedLayout = layout
            return
        }
        if (attachedLayout !== layout || !activeBackend.areViewsAttached()) {
            runCatching { activeBackend.detachViews() }
            runCatching {
                activeBackend.attachViews(layout, _aspectRatio.value)
                attachedLayout = layout
                Log.d(TAG, "Attached VLCVideoLayout (${layout.width}x${layout.height}, TextureView mode)")
            }.onFailure { err ->
                Log.e(TAG, "attachViews failed: ${err.message}")
            }
        }

        if (pendingPlayWhenAttached && activeStream != null) {
            if (activeBackend.areSurfacesReady()) {
                pendingPlayWhenAttached = false
                startMediaPlayerAndRestorePosition()
            } else {
                Log.d(TAG, "Views attached, waiting for SurfaceTexture creation before play()")
            }
        }
    }

    /**
     * Melepaskan [VLCVideoLayout] secara aman HANYA jika layout tersebut adalah pemilik attachment aktif
     * (mencegah layar hitam saat transisi portrait <-> fullscreen Dialog).
     */
    @Synchronized
    fun detachVideoLayout(layout: VLCVideoLayout) {
        if (pendingLayoutForAttach === layout) {
            clearPendingAttachListener()
        }
        if (attachedLayout === layout) {
            runCatching { backend?.detachViews() }
            attachedLayout = null
            Log.d(TAG, "Detached VLCVideoLayout cleanly")
        }
    }

    private fun clearPendingAttachListener() {
        val layout = pendingLayoutForAttach
        val attachListener = pendingAttachListener
        if (layout != null && attachListener != null) {
            layout.removeOnAttachStateChangeListener(attachListener)
        }
        val layoutListener = pendingLayoutChangeListener
        if (layout != null && layoutListener != null) {
            layout.removeOnLayoutChangeListener(layoutListener)
        }
        pendingLayoutForAttach = null
        pendingAttachListener = null
        pendingLayoutChangeListener = null
    }

    @Synchronized
    fun prepareStreamTyped(
        stream: ResolvedStream,
        playWhenReady: Boolean = true,
        startPositionMs: Long = 0L,
        forceSoftwareDecoder: Boolean = false
    ): PreparedPlaybackResult {
        if (stream.url.isBlank() ||
            (!stream.url.startsWith("http://", ignoreCase = true) && !stream.url.startsWith("https://", ignoreCase = true))
        ) {
            return PreparedPlaybackResult.UnsupportedFormat(
                reason = "Skema URL stream tidak didukung LibVLC",
                protocol = stream.protocol,
                container = stream.container
            )
        }
        val profileForcesSw = graphicsProfilePreference.contains("Kompatibilitas", ignoreCase = true)
        val useHw = hardwareAccelEnabled && !forceSoftwareDecoder && !profileForcesSw
        forceSoftwareDecoderForCurrentStream = forceSoftwareDecoder || profileForcesSw
        _usingSoftwareDecoder.value = !useHw

        if (backend == null) {
            val initialized = initializePlayer(
                customHeaders = stream.headers,
                listener = externalListener,
                hardwareAccel = useHw,
                dataSaver = dataSaverEnabled,
                subtitleStyle = subtitleStylePreference,
                graphicsProfile = graphicsProfilePreference
            )
            if (!initialized) {
                return PreparedPlaybackResult.PrepareFailure(
                    reason = _lastError.value?.message ?: "LibVLC belum siap"
                )
            }
        }

        val activeBackend = backend ?: return PreparedPlaybackResult.PrepareFailure("LibVLC backend null")

        cancelWatchdogs()
        hasNotifiedEnded = false
        activeStream = stream
        pendingStartPositionMs = startPositionMs.coerceAtLeast(0L)
        pendingPlayWhenAttached = false

        _lastError.value = null
        _isPlaying.value = false
        _isBuffering.value = true
        _bufferingPercent.value = 0
        _engineState.value = PlaybackEngineState.OPENING
        _voutCount.value = 0
        _hasVideoTrack.value = false
        _hasAudioTrack.value = false
        _isAudioOnly.value = false
        _noVideoOutputDetected.value = false
        _trackMetadata.value = VlcTrackMetadata()
        _actualVideoResolution.value = ""
        _availableAudioTracks.value = emptyList()
        _selectedAudioTrackId.value = null
        _availableSubtitles.value = emptyList()
        _selectedSubtitleId.value = null
        _duration.value = 0L
        _currentPosition.value = pendingStartPositionMs

        return try {
            isPreparingStream = true
            val useProxy = LocalStreamProxy.shouldUseProxyForVlc(stream) || LocalStreamProxy.requiresProxy(stream)
            val playbackUrl = if (useProxy) {
                val effectivePolicy = if (stream.requestPolicy == RequestPolicy() && stream.headers.isNotEmpty()) {
                    RequestPolicy.fromMap(stream.headers, stream.originalIframeUrl ?: stream.url)
                } else {
                    stream.requestPolicy
                }
                localProxy.registerPolicy(effectivePolicy)
                val stage = if (stream.isHls) "manifest" else "segment"
                localProxy.proxyUrlFor(stream.url, stage)
            } else {
                stream.url
            }

            Log.d(
                TAG,
                "Preparing LibVLC stream: ${redactUrl(stream.url)} (proxy=$useProxy, hw=$useHw, protocol=${stream.protocol}, startMs=$pendingStartPositionMs)"
            )

            val mediaOptions = PlayerTrackHelper.buildMediaOptions(
                stream = stream,
                effectivePlaybackUrl = playbackUrl,
                useHardwareDecoder = useHw,
                dataSaverEnabled = dataSaverEnabled,
                graphicsProfile = graphicsProfilePreference
            )
            val externalSubtitles = PlayerTrackHelper.filterSafeExternalSubtitles(stream.subtitles)
                .map { sub ->
                    if (useProxy) localProxy.proxyUrlFor(sub.url, "subtitle") else sub.url
                }

            activeBackend.prepare(
                playbackUrl = playbackUrl,
                mediaOptions = mediaOptions,
                externalSubtitleUrls = externalSubtitles,
                subtitlesEnabled = !_subtitlesDisabled.value,
                useHardwareDecoder = useHw,
                playbackSpeed = currentPlaybackSpeed,
                aspectRatio = _aspectRatio.value
            )
            isPreparingStream = false

            startLoadingTimeoutWatchdog()

            if (playWhenReady) {
                if ((attachedLayout != null || activeBackend.areViewsAttached()) && activeBackend.areSurfacesReady()) {
                    startMediaPlayerAndRestorePosition()
                } else {
                    pendingPlayWhenAttached = true
                    Log.d(TAG, "Deferring play() until VLCVideoLayout surface is ready")
                }
            }
            PreparedPlaybackResult.Success(redactUrl(stream.url))
        } catch (e: kotlinx.coroutines.CancellationException) {
            isPreparingStream = false
            cancelWatchdogs()
            PreparedPlaybackResult.Cancelled()
        } catch (e: java.net.SocketTimeoutException) {
            isPreparingStream = false
            cancelWatchdogs()
            PreparedPlaybackResult.Timeout(e.message ?: "Timeout menyiapkan stream LibVLC")
        } catch (e: java.io.IOException) {
            isPreparingStream = false
            cancelWatchdogs()
            PreparedPlaybackResult.NetworkError(e.message ?: "Kendala jaringan menyiapkan stream")
        } catch (e: Exception) {
            isPreparingStream = false
            cancelWatchdogs()
            Log.e(TAG, "Error preparing LibVLC media: ${e.message}")
            val failure = PlayerFailure(
                kind = PlayerFailureKind.MALFORMED_OR_UNSUPPORTED,
                message = e.message ?: "Gagal menyiapkan sumber media LibVLC",
                cause = e
            )
            _engineState.value = PlaybackEngineState.ERROR
            _isBuffering.value = false
            _lastError.value = failure
            PreparedPlaybackResult.PrepareFailure(failure.message, e)
        }
    }

    @Synchronized
    fun prepareStream(
        stream: ResolvedStream,
        playWhenReady: Boolean = true,
        startPositionMs: Long = 0L,
        forceSoftwareDecoder: Boolean = false
    ): Result<Unit> {
        return when (val res = prepareStreamTyped(stream, playWhenReady, startPositionMs, forceSoftwareDecoder)) {
            is PreparedPlaybackResult.Success -> Result.success(Unit)
            is PreparedPlaybackResult.PrepareFailure -> Result.failure(res.cause ?: IllegalStateException(res.reason))
            is PreparedPlaybackResult.UnsupportedFormat -> Result.failure(IllegalArgumentException(res.reason))
            is PreparedPlaybackResult.Timeout -> Result.failure(java.net.SocketTimeoutException(res.reason))
            is PreparedPlaybackResult.NetworkError -> Result.failure(java.io.IOException(res.reason))
            is PreparedPlaybackResult.Cancelled -> Result.failure(kotlinx.coroutines.CancellationException(res.reason))
        }
    }

    private fun startMediaPlayerAndRestorePosition() {
        val activeBackend = backend ?: return
        val layout = attachedLayout
        if (!activeBackend.areViewsAttached() &&
            layout != null &&
            layout.isAttachedToWindow &&
            layout.width > 0 &&
            layout.height > 0
        ) {
            runCatching { activeBackend.attachViews(layout, _aspectRatio.value) }
        }
        if (!activeBackend.areSurfacesReady()) {
            pendingPlayWhenAttached = true
            return
        }
        activeBackend.play()
        activeBackend.rate = currentPlaybackSpeed
        if (pendingStartPositionMs > 0L) {
            val target = pendingStartPositionMs
            runCatching { activeBackend.time = target }
        }
    }

    @Synchronized
    fun prepareCandidateTyped(
        candidate: StreamCandidate,
        playWhenReady: Boolean = true,
        startPositionMs: Long = 0L
    ): PreparedPlaybackResult = prepareStreamTyped(candidate.toResolvedStream(), playWhenReady, startPositionMs)

    @Synchronized
    fun prepareCandidate(
        candidate: StreamCandidate,
        playWhenReady: Boolean = true,
        startPositionMs: Long = 0L
    ): Result<Unit> = prepareStream(candidate.toResolvedStream(), playWhenReady, startPositionMs)

    fun prepareMedia(mediaUrl: String, playWhenReady: Boolean = true): Result<Unit> {
        val protocol = ProtocolDetector.detect(mediaUrl, "", "")
        val mediaType = when (protocol) {
            StreamProtocol.HLS -> StreamMediaType.HLS
            StreamProtocol.DASH -> StreamMediaType.DASH
            StreamProtocol.PROGRESSIVE -> StreamMediaType.PROGRESSIVE
            else -> StreamMediaType.UNKNOWN
        }
        return prepareStream(
            ResolvedStream(
                url = mediaUrl,
                mediaType = mediaType,
                protocol = protocol,
                isDirectVideo = true
            ),
            playWhenReady = playWhenReady
        )
    }

    /**
     * Dipakai internal dan juga untuk unit-test deterministik terhadap state machine diagnostik
     * black-screen (Vout == 0, Audio-Only, Track metadata) tanpa membutuhkan native .so.
     */
    internal fun applyDiagnosticSnapshotForTest(
        state: PlaybackEngineState,
        vout: Int,
        hasVideo: Boolean,
        hasAudio: Boolean,
        metadata: VlcTrackMetadata = VlcTrackMetadata()
    ) {
        _engineState.value = state
        _voutCount.value = vout
        _hasVideoTrack.value = hasVideo
        _hasAudioTrack.value = hasAudio
        _trackMetadata.value = metadata
        _actualVideoResolution.value = metadata.resolutionLabel
        evaluateVideoOutputAnomaly(emitFailure = true)
    }

    private fun refreshTrackSnapshot(activeBackend: VlcBackend) {
        val audioTracks = activeBackend.extractAudioTracks()
        val subTracks = activeBackend.extractSubtitleTracks()
        val meta = activeBackend.extractVideoMetadata()
        val videoTrackCount = activeBackend.videoTrackCount()

        _availableAudioTracks.value = audioTracks
        _selectedAudioTrackId.value = audioTracks.firstOrNull { it.isSelected }?.id
            ?: _selectedAudioTrackId.value
        _availableSubtitles.value = subTracks
        if (!_subtitlesDisabled.value) {
            _selectedSubtitleId.value = subTracks.firstOrNull { it.isSelected }?.id
                ?: _selectedSubtitleId.value
        }

        _hasAudioTrack.value = audioTracks.isNotEmpty()
        _hasVideoTrack.value = videoTrackCount > 0 || meta.videoHeight > 0 || _voutCount.value > 0
        _trackMetadata.value = meta
        if (meta.resolutionLabel.isNotBlank()) {
            _actualVideoResolution.value = meta.resolutionLabel
        }
    }

    private fun startLoadingTimeoutWatchdog() {
        loadingTimeoutJob?.cancel()
        loadingTimeoutJob = watchdogScope.launch {
            delay(LOADING_TIMEOUT_MS)
            val state = _engineState.value
            val stillLoading = state == PlaybackEngineState.OPENING || state == PlaybackEngineState.BUFFERING
            if (stillLoading && _voutCount.value == 0) {
                val upstreamFailure = localProxy.consumeLastUpstreamFailure()
                val failure = if (upstreamFailure != null) {
                    PlayerFailure(
                        kind = PlayerFailureKind.HTTP_ERROR,
                        message = "Server mengembalikan HTTP ${upstreamFailure.statusCode}",
                        httpStatusCode = upstreamFailure.statusCode
                    )
                } else {
                    PlayerFailure(
                        kind = PlayerFailureKind.LOADING_TIMEOUT,
                        message = "Timeout memuat stream video setelah ${LOADING_TIMEOUT_MS / 1000} detik."
                    )
                }
                Log.w(TAG, "Loading timeout watchdog triggered: ${failure.message}")
                _engineState.value = PlaybackEngineState.ERROR
                _isBuffering.value = false
                _isPlaying.value = false
                _lastError.value = failure
                runCatching { backend?.stop() }
                externalListener?.onPlaybackFailure(failure)
            }
        }
    }

    private fun startVoutWatchdog() {
        voutWatchdogJob?.cancel()
        voutWatchdogJob = watchdogScope.launch {
            delay(VOUT_WATCHDOG_MS)
            if (_engineState.value == PlaybackEngineState.PLAYING && _voutCount.value == 0) {
                backend?.let { refreshTrackSnapshot(it) }
                evaluateVideoOutputAnomaly(emitFailure = true)
            }
        }
    }

    private fun evaluateVideoOutputAnomaly(emitFailure: Boolean) {
        val vout = _voutCount.value
        val hasVideo = _hasVideoTrack.value
        val hasAudio = _hasAudioTrack.value

        if (vout > 0) {
            _noVideoOutputDetected.value = false
            _isAudioOnly.value = false
            return
        }

        if (!hasVideo && hasAudio) {
            _isAudioOnly.value = true
            _noVideoOutputDetected.value = true
            Log.w(TAG, "Detected AUDIO_ONLY stream (hasVideo=false, hasAudio=true, vout=0)")
            if (emitFailure) {
                val failure = PlayerFailure(
                    kind = PlayerFailureKind.AUDIO_ONLY,
                    message = "Stream hanya berisi track audio tanpa gambar video."
                )
                _lastError.value = failure
                externalListener?.onPlaybackFailure(failure)
            }
        } else {
            _noVideoOutputDetected.value = true
            Log.w(TAG, "Detected NO_VIDEO_OUTPUT (Playing with vout=0, hasVideo=$hasVideo, hasAudio=$hasAudio)")
            if (emitFailure) {
                val failure = PlayerFailure(
                    kind = PlayerFailureKind.NO_VIDEO_OUTPUT,
                    message = "Audio berjalan tetapi gambar video tidak tampil (No Video Output)."
                )
                _lastError.value = failure
                externalListener?.onPlaybackFailure(failure)
            }
        }
    }

    private fun cancelWatchdogs() {
        loadingTimeoutJob?.cancel()
        loadingTimeoutJob = null
        voutWatchdogJob?.cancel()
        voutWatchdogJob = null
    }

    fun selectAudioTrack(trackId: Int) {
        val activeBackend = backend ?: return
        runCatching {
            activeBackend.setAudioTrack(trackId)
            _selectedAudioTrackId.value = trackId
            refreshTrackSnapshot(activeBackend)
        }.onFailure {
            Log.w(TAG, "Failed selecting audio track $trackId: ${it.message}")
        }
    }

    fun selectSubtitle(trackId: Int?) {
        val activeBackend = backend
        val disable = trackId == null || trackId < 0
        _subtitlesDisabled.value = disable
        _selectedSubtitleId.value = if (disable) null else trackId
        if (activeBackend != null) {
            runCatching {
                activeBackend.setSubtitleTrack(if (disable) -1 else trackId!!)
                refreshTrackSnapshot(activeBackend)
            }.onFailure {
                Log.w(TAG, "Failed selecting subtitle track $trackId: ${it.message}")
            }
        }
    }

    fun setAspectRatio(ratio: PlayerAspectRatio) {
        _aspectRatio.value = ratio
        runCatching { backend?.setVideoScale(ratio) }
    }

    fun cycleAspectRatio(): PlayerAspectRatio {
        val next = _aspectRatio.value.next()
        setAspectRatio(next)
        return next
    }

    fun togglePlayPause() {
        val activeBackend = backend ?: return
        if (activeBackend.isPlaying) pausePlayer() else playPlayer()
    }

    fun pausePlayer() {
        runCatching {
            backend?.pause()
            _isPlaying.value = false
            if (_engineState.value == PlaybackEngineState.PLAYING) {
                _engineState.value = PlaybackEngineState.PAUSED
            }
        }.onFailure {
            Log.e(TAG, "Error pausing LibVLC player: ${it.message}")
        }
    }

    fun pause() = pausePlayer()

    fun playPlayer() {
        val activeBackend = backend ?: return
        runCatching {
            if ((attachedLayout != null || activeBackend.areViewsAttached()) && activeBackend.areSurfacesReady()) {
                activeBackend.play()
                _isPlaying.value = true
            } else {
                pendingPlayWhenAttached = true
            }
        }.onFailure {
            Log.e(TAG, "Error resuming LibVLC player: ${it.message}")
        }
    }

    fun play() = playPlayer()

    fun seekTo(positionMs: Long) {
        val activeBackend = backend ?: return
        runCatching {
            val dur = _duration.value
            val clamped = if (dur > 0L) positionMs.coerceIn(0L, dur) else positionMs.coerceAtLeast(0L)
            activeBackend.time = clamped
            _currentPosition.value = clamped
        }.onFailure {
            Log.e(TAG, "Error seeking LibVLC player: ${it.message}")
        }
    }

    fun setPlaybackSpeed(speed: Float) {
        currentPlaybackSpeed = speed.coerceIn(0.25f, 2.0f)
        runCatching { backend?.rate = currentPlaybackSpeed }
            .onFailure { Log.e(TAG, "Error setting playback speed: ${it.message}") }
    }

    fun syncPlaybackProgress(): Pair<Long, Long> {
        val activeBackend = backend ?: return _currentPosition.value to _duration.value
        val pos = runCatching { activeBackend.time.coerceAtLeast(0L) }.getOrDefault(_currentPosition.value)
        val dur = runCatching { activeBackend.length.takeIf { it > 0L } }.getOrNull() ?: _duration.value
        _currentPosition.value = pos
        _duration.value = dur
        return pos to dur
    }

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
            lifecycleObserver?.let { obs -> owner.lifecycle.removeObserver(obs) }
        }
        currentLifecycleOwner = null
        lifecycleObserver = null
    }

    @Synchronized
    fun releasePlayer(keepExternalListener: Boolean = false) {
        cancelWatchdogs()
        clearPendingAttachListener()
        pendingPlayWhenAttached = false
        pendingStartPositionMs = 0L

        backend?.let { activeBackend ->
            Log.d(TAG, "Releasing LibVLC backend...")
            activeBackend.release()
        }
        attachedLayout = null
        backend = null
        currentVlcOptionsSignature = ""

        localProxy.stop()

        if (!keepExternalListener) {
            externalListener = null
        }

        activeStream = null
        _engineState.value = PlaybackEngineState.IDLE
        _isPlaying.value = false
        _isBuffering.value = false
        _bufferingPercent.value = 0
        _duration.value = 0L
        _currentPosition.value = 0L
        _voutCount.value = 0
        _hasVideoTrack.value = false
        _hasAudioTrack.value = false
        _isAudioOnly.value = false
        _noVideoOutputDetected.value = false
        _trackMetadata.value = VlcTrackMetadata()
        _actualVideoResolution.value = ""
        _availableAudioTracks.value = emptyList()
        _selectedAudioTrackId.value = null
        _availableSubtitles.value = emptyList()
        _selectedSubtitleId.value = null
    }
}
