package com.example.playback.router

import com.example.data.stream.ResolvedStream
import com.example.data.stream.StreamMediaType
import com.example.data.stream.model.ContainerFormat
import com.example.data.stream.model.StreamCandidate
import com.example.data.stream.model.StreamProtocol
import com.example.ui.PlaybackEngine

/**
 * Router terpusat untuk menentukan engine playback terbaik (Media3 ExoPlayer vs WebView Sandbox).
 * Menggunakan satu fungsi kanonik [routeDescriptor] agar keputusan routing untuk
 * [StreamCandidate] dan [ResolvedStream] selalu identik dan konsisten.
 */
object PlaybackRouter {

    fun route(candidate: StreamCandidate): PlaybackEngine {
        return routeDescriptor(
            protocol = candidate.protocol,
            container = candidate.container,
            url = candidate.url,
            isDirectVideo = candidate.isDirectVideo
        )
    }

    fun route(stream: ResolvedStream): PlaybackEngine {
        val protocol = if (stream.protocol != StreamProtocol.UNKNOWN) {
            stream.protocol
        } else {
            when (stream.mediaType) {
                StreamMediaType.HLS -> StreamProtocol.HLS
                StreamMediaType.DASH -> StreamProtocol.DASH
                StreamMediaType.PROGRESSIVE, StreamMediaType.MP4 -> StreamProtocol.PROGRESSIVE
                StreamMediaType.IFRAME -> StreamProtocol.WEB_EMBED
                StreamMediaType.UNKNOWN -> StreamProtocol.UNKNOWN
            }
        }
        return routeDescriptor(
            protocol = protocol,
            container = stream.container,
            url = stream.url,
            isDirectVideo = stream.isDirectVideo
        )
    }

    fun routeDescriptor(
        protocol: StreamProtocol,
        container: ContainerFormat,
        url: String,
        isDirectVideo: Boolean
    ): PlaybackEngine {
        val lowerUrl = url.lowercase()

        if (protocol == StreamProtocol.WEB_EMBED) {
            return PlaybackEngine.WEBVIEW
        }

        // Protokol yang modul Media3-nya tidak terpasang tidak boleh diklaim didukung native ExoPlayer
        if (protocol == StreamProtocol.RTSP || protocol == StreamProtocol.SMOOTH_STREAMING) {
            return PlaybackEngine.WEBVIEW
        }

        if (lowerUrl.startsWith("blob:") ||
            lowerUrl.contains("/embed/") ||
            lowerUrl.contains("/player/") ||
            lowerUrl.contains("youtube.com") ||
            lowerUrl.contains("youtu.be") ||
            lowerUrl.contains("blogger.com/video")
        ) {
            return if (isDirectVideo && protocol.isNativeExoCompatible) PlaybackEngine.EXO else PlaybackEngine.WEBVIEW
        }

        if (protocol.isNativeExoCompatible || container.isDirectVideo) {
            return PlaybackEngine.EXO
        }

        return if (isDirectVideo) PlaybackEngine.EXO else PlaybackEngine.WEBVIEW
    }
}
