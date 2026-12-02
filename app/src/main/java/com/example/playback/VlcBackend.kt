package com.example.playback

import android.content.Context
import android.net.Uri
import android.util.Log
import org.videolan.libvlc.LibVLC
import org.videolan.libvlc.Media
import org.videolan.libvlc.MediaPlayer
import org.videolan.libvlc.interfaces.IMedia
import org.videolan.libvlc.util.VLCVideoLayout

/**
 * Callback event aktual yang dipetakan dari engine LibVLC ke [com.example.ui.PlayerManager].
 */
interface VlcBackendCallbacks {
    fun onOpening()
    fun onBuffering(percent: Int)
    fun onPlaying()
    fun onPaused()
    fun onStopped()
    fun onEndReached()
    fun onVout(count: Int)
    fun onEsChanged()
    fun onSurfacesReady() {}
    fun onTimeChanged(positionMs: Long, lengthMs: Long)
    fun onLengthChanged(lengthMs: Long)
    fun onEncounteredError()
}

/**
 * Abstraksi tipis di atas `LibVLC` + `MediaPlayer` agar [com.example.ui.PlayerManager]
 * dapat diuji secara deterministik di JVM/Robolectric tanpa memicu static `System.exit(1)`
 * milik native loader `LibVLC` ketika `.so` Android tidak tersedia di host.
 */
interface VlcBackend {
    fun attachViews(layout: VLCVideoLayout, aspectRatio: PlayerAspectRatio)
    fun detachViews()
    fun areViewsAttached(): Boolean
    fun areSurfacesReady(): Boolean

    fun prepare(
        playbackUrl: String,
        mediaOptions: List<String>,
        externalSubtitleUrls: List<String>,
        subtitlesEnabled: Boolean,
        useHardwareDecoder: Boolean,
        playbackSpeed: Float,
        aspectRatio: PlayerAspectRatio
    )

    fun play()
    fun pause()
    fun stop()
    val isPlaying: Boolean
    var time: Long
    val length: Long
    var rate: Float

    fun setVideoScale(aspectRatio: PlayerAspectRatio)
    fun setAudioTrack(trackId: Int)
    fun setSubtitleTrack(trackId: Int)
    fun extractAudioTracks(): List<PlayerAudioTrack>
    fun extractSubtitleTracks(): List<PlayerSubtitleTrack>
    fun extractVideoMetadata(): VlcTrackMetadata
    fun videoTrackCount(): Int
    fun release()
}

/**
 * Implementasi produksi menggunakan VideoLAN resmi [LibVLC] dan [MediaPlayer].
 */
class RealLibVlcBackend(
    context: Context,
    options: ArrayList<String>,
    private val callbacks: VlcBackendCallbacks
) : VlcBackend {

    companion object {
        private const val TAG = "RealLibVlcBackend"
    }

    private val libVlc: LibVLC = LibVLC(context.applicationContext, options)
    private val mediaPlayer: MediaPlayer = MediaPlayer(libVlc)
    private var currentMedia: Media? = null
    @Volatile
    private var surfacesReady: Boolean = false
    @Volatile
    private var attachedLayoutRef: VLCVideoLayout? = null
    @Volatile
    private var suppressingStopDuringPrepare: Boolean = false

    private fun isLayoutSurfaceReady(layout: VLCVideoLayout?): Boolean {
        if (layout == null || !layout.isAttachedToWindow || layout.width <= 0 || layout.height <= 0) {
            return false
        }
        return findTextureViewAvailable(layout)
    }

    private fun findTextureViewAvailable(group: android.view.ViewGroup): Boolean {
        for (i in 0 until group.childCount) {
            val child = group.getChildAt(i)
            if (child is android.view.TextureView && child.isAvailable) {
                return true
            }
            if (child is android.view.ViewGroup && findTextureViewAvailable(child)) {
                return true
            }
        }
        return false
    }

    private val voutCallback = object : org.videolan.libvlc.interfaces.IVLCVout.Callback {
        override fun onSurfacesCreated(vlcVout: org.videolan.libvlc.interfaces.IVLCVout) {
            surfacesReady = true
            val layout = attachedLayoutRef
            if (layout != null && layout.width > 0 && layout.height > 0) {
                runCatching { mediaPlayer.updateVideoSurfaces() }
            }
            callbacks.onSurfacesReady()
        }

        override fun onSurfacesDestroyed(vlcVout: org.videolan.libvlc.interfaces.IVLCVout) {
            surfacesReady = false
        }
    }

    init {
        mediaPlayer.setEventListener { event ->
            when (event.type) {
                MediaPlayer.Event.Opening -> {
                    suppressingStopDuringPrepare = false
                    callbacks.onOpening()
                }
                MediaPlayer.Event.Buffering -> callbacks.onBuffering(event.buffering.toInt().coerceIn(0, 100))
                MediaPlayer.Event.Playing -> {
                    suppressingStopDuringPrepare = false
                    callbacks.onPlaying()
                }
                MediaPlayer.Event.Paused -> callbacks.onPaused()
                MediaPlayer.Event.Stopped -> {
                    if (suppressingStopDuringPrepare) {
                        suppressingStopDuringPrepare = false
                    } else {
                        callbacks.onStopped()
                    }
                }
                MediaPlayer.Event.EndReached -> callbacks.onEndReached()
                MediaPlayer.Event.Vout -> callbacks.onVout(event.voutCount)
                MediaPlayer.Event.ESAdded,
                MediaPlayer.Event.ESDeleted,
                MediaPlayer.Event.ESSelected -> callbacks.onEsChanged()
                MediaPlayer.Event.TimeChanged -> {
                    val pos = event.timeChanged.coerceAtLeast(0L)
                    val len = runCatching { mediaPlayer.length }.getOrDefault(0L)
                    callbacks.onTimeChanged(pos, len)
                }
                MediaPlayer.Event.LengthChanged -> callbacks.onLengthChanged(event.lengthChanged.coerceAtLeast(0L))
                MediaPlayer.Event.EncounteredError -> {
                    suppressingStopDuringPrepare = false
                    callbacks.onEncounteredError()
                }
            }
        }
    }

    override fun attachViews(layout: VLCVideoLayout, aspectRatio: PlayerAspectRatio) {
        if (attachedLayoutRef === layout && areViewsAttached()) {
            mediaPlayer.setVideoScale(aspectRatio.scaleType)
            if (!surfacesReady && isLayoutSurfaceReady(layout)) {
                surfacesReady = true
                callbacks.onSurfacesReady()
            }
            return
        }
        attachedLayoutRef = layout
        surfacesReady = false
        runCatching {
            mediaPlayer.vlcVout.removeCallback(voutCallback)
            mediaPlayer.vlcVout.addCallback(voutCallback)
        }
        // Di mode TextureView (param ke-4 = true), VideoHelper tidak membuat surface subtitle terpisah;
        // subtitle tetap dirender LibVLC langsung ke frame video.
        mediaPlayer.attachViews(layout, null, false, true)
        mediaPlayer.setVideoScale(aspectRatio.scaleType)
        if (isLayoutSurfaceReady(layout)) {
            surfacesReady = true
            callbacks.onSurfacesReady()
        }
    }

    override fun detachViews() {
        surfacesReady = false
        attachedLayoutRef = null
        runCatching { mediaPlayer.vlcVout.removeCallback(voutCallback) }
        runCatching { mediaPlayer.detachViews() }
    }

    override fun areViewsAttached(): Boolean =
        runCatching { mediaPlayer.vlcVout.areViewsAttached() }.getOrDefault(false)

    override fun areSurfacesReady(): Boolean {
        val attached = areViewsAttached()
        if (!attached) return false
        if (surfacesReady) return true
        if (isLayoutSurfaceReady(attachedLayoutRef)) {
            surfacesReady = true
            return true
        }
        return false
    }

    override fun prepare(
        playbackUrl: String,
        mediaOptions: List<String>,
        externalSubtitleUrls: List<String>,
        subtitlesEnabled: Boolean,
        useHardwareDecoder: Boolean,
        playbackSpeed: Float,
        aspectRatio: PlayerAspectRatio
    ) {
        suppressingStopDuringPrepare = true
        runCatching { mediaPlayer.stop() }
        currentMedia?.let { old ->
            runCatching { old.release() }
            currentMedia = null
        }

        val media = Media(libVlc, Uri.parse(playbackUrl)).apply {
            setHWDecoderEnabled(useHardwareDecoder, !useHardwareDecoder)
            mediaOptions.forEach { addOption(it) }
        }
        currentMedia = media
        mediaPlayer.media = media
        media.release()
        currentMedia = null

        externalSubtitleUrls.forEachIndexed { idx, subUrl ->
            PlayerTrackHelper.parseSubtitleUri(subUrl)?.let { subUri ->
                runCatching {
                    mediaPlayer.addSlave(
                        IMedia.Slave.Type.Subtitle,
                        subUri,
                        idx == 0 && subtitlesEnabled
                    )
                }.onFailure { err ->
                    Log.w(TAG, "Failed adding subtitle slave: ${err.message}")
                }
            }
        }

        mediaPlayer.rate = playbackSpeed
        if (areViewsAttached()) {
            mediaPlayer.setVideoScale(aspectRatio.scaleType)
        }
        suppressingStopDuringPrepare = false
    }

    override fun play() {
        suppressingStopDuringPrepare = false
        mediaPlayer.play()
    }

    override fun pause() {
        mediaPlayer.pause()
    }

    override fun stop() {
        suppressingStopDuringPrepare = false
        mediaPlayer.stop()
    }

    override val isPlaying: Boolean
        get() = runCatching { mediaPlayer.isPlaying }.getOrDefault(false)

    override var time: Long
        get() = runCatching { mediaPlayer.time }.getOrDefault(0L)
        set(value) {
            runCatching { mediaPlayer.time = value }
        }

    override val length: Long
        get() = runCatching { mediaPlayer.length }.getOrDefault(0L)

    override var rate: Float
        get() = runCatching { mediaPlayer.rate }.getOrDefault(1.0f)
        set(value) {
            runCatching { mediaPlayer.rate = value }
        }

    override fun setVideoScale(aspectRatio: PlayerAspectRatio) {
        if (areViewsAttached()) {
            runCatching { mediaPlayer.setVideoScale(aspectRatio.scaleType) }
        }
    }

    override fun setAudioTrack(trackId: Int) {
        runCatching { mediaPlayer.audioTrack = trackId }
    }

    override fun setSubtitleTrack(trackId: Int) {
        runCatching { mediaPlayer.spuTrack = trackId }
    }

    override fun extractAudioTracks(): List<PlayerAudioTrack> =
        PlayerTrackHelper.extractAudioTracks(mediaPlayer)

    override fun extractSubtitleTracks(): List<PlayerSubtitleTrack> =
        PlayerTrackHelper.extractSubtitleTracks(mediaPlayer)

    override fun extractVideoMetadata(): VlcTrackMetadata =
        PlayerTrackHelper.extractVideoMetadata(mediaPlayer)

    override fun videoTrackCount(): Int =
        runCatching { mediaPlayer.videoTracks?.count { it.id >= 0 } ?: 0 }.getOrDefault(0)

    override fun release() {
        surfacesReady = false
        runCatching {
            mediaPlayer.setEventListener(null)
            mediaPlayer.vlcVout.removeCallback(voutCallback)
            mediaPlayer.stop()
            mediaPlayer.detachViews()
            mediaPlayer.media = null
            mediaPlayer.release()
        }.onFailure {
            Log.e(TAG, "Error releasing MediaPlayer: ${it.message}")
        }
        runCatching { currentMedia?.release() }
        currentMedia = null
        runCatching { libVlc.release() }
            .onFailure { Log.e(TAG, "Error releasing LibVLC: ${it.message}") }
    }
}

/**
 * Backend stub khusus pengujian unit JVM/Robolectric saat native `libvlc.so` tidak tersedia.
 */
internal class RobolectricStubVlcBackend : VlcBackend {
    private var playing = false
    private var viewsAttached = false
    private var currentScale = PlayerAspectRatio.BEST_FIT
    private var currentAudioTrack = -1
    private var currentSubTrack = -1
    override var time: Long = 0L
    override val length: Long = 0L
    override var rate: Float = 1.0f

    override fun attachViews(layout: VLCVideoLayout, aspectRatio: PlayerAspectRatio) {
        viewsAttached = true
        currentScale = aspectRatio
    }

    override fun detachViews() {
        viewsAttached = false
    }

    override fun areViewsAttached(): Boolean = viewsAttached

    override fun areSurfacesReady(): Boolean = viewsAttached

    override fun prepare(
        playbackUrl: String,
        mediaOptions: List<String>,
        externalSubtitleUrls: List<String>,
        subtitlesEnabled: Boolean,
        useHardwareDecoder: Boolean,
        playbackSpeed: Float,
        aspectRatio: PlayerAspectRatio
    ) {
        rate = playbackSpeed
        currentScale = aspectRatio
        playing = false
    }

    override fun play() {
        playing = true
    }

    override fun pause() {
        playing = false
    }

    override fun stop() {
        playing = false
    }

    override val isPlaying: Boolean
        get() = playing

    override fun setVideoScale(aspectRatio: PlayerAspectRatio) {
        currentScale = aspectRatio
    }

    override fun setAudioTrack(trackId: Int) {
        currentAudioTrack = trackId
    }

    override fun setSubtitleTrack(trackId: Int) {
        currentSubTrack = trackId
    }

    override fun extractAudioTracks(): List<PlayerAudioTrack> = emptyList()

    override fun extractSubtitleTracks(): List<PlayerSubtitleTrack> = emptyList()

    override fun extractVideoMetadata(): VlcTrackMetadata = VlcTrackMetadata()

    override fun videoTrackCount(): Int = 0

    override fun release() {
        playing = false
        viewsAttached = false
    }
}
