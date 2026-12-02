package com.example.playback.proxy

import android.util.Log
import com.example.data.BaseAnimestreamScraper
import com.example.data.network.NetworkClientProvider
import com.example.data.stream.ResolvedStream
import com.example.data.stream.model.RequestPolicy
import com.example.data.stream.model.RequestStage
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Proxy HTTP loopback terautentikasi (`127.0.0.1`) untuk menjembatani keterbatasan opsi HTTP native LibVLC.
 *
 * LibVLC (`access_http`) hanya meneruskan `:http-user-agent`, `:http-referrer`, dan `:http-forward-cookies`
 * secara langsung, sehingga header `Origin`, `Cookie`, `Authorization`, maupun header per-tahap
 * (`manifestHeaders`, `segmentHeaders`, `keyHeaders`, `subtitleHeaders`) akan hilang jika tidak diproksi.
 *
 * Keamanan & Isolasi:
 * - Hanya bind ke `127.0.0.1` dengan port ephemeral dan token sesi acak per sesi.
 * - Menggunakan [RequestPolicy.headersForStage] di setiap hop redirect agar credential tidak bocor ke CDN pihak ketiga.
 * - Memblokir target loopback/private upstream (termasuk redirect) untuk mencegah SSRF.
 */
class LocalStreamProxy(
    private val httpClient: OkHttpClient = defaultClient()
) {
    companion object {
        private const val TAG = "LocalStreamProxy"
        private const val MAX_PLAYLIST_BYTES = 2 * 1024 * 1024 // 2 MB cap untuk manifest HLS/DASH
        private const val MAX_REDIRECT_HOPS = 5

        private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

        private fun defaultClient(): OkHttpClient = NetworkClientProvider.streamClient

        /**
         * Menentukan apakah [ResolvedStream] WAJIB diproksi untuk keutuhan header sensitif (`Origin`, `Cookie`, custom stage headers).
         */
        fun requiresProxy(stream: ResolvedStream): Boolean {
            if (!stream.url.startsWith("http://", ignoreCase = true) &&
                !stream.url.startsWith("https://", ignoreCase = true)
            ) {
                return false
            }
            val policy = stream.requestPolicy
            if (!policy.origin.isNullOrBlank() ||
                !policy.cookie.isNullOrBlank()
            ) {
                return true
            }

            val allCustomKeys = (policy.manifestHeaders.keys +
                policy.segmentHeaders.keys +
                policy.keyHeaders.keys +
                policy.subtitleHeaders.keys +
                stream.headers.keys)
                .map { it.trim().lowercase(Locale.US) }
                .filter { it.isNotEmpty() }
                .toSet()

            val nativelyHandledKeys = setOf("user-agent", "referer", "accept", "host", "content-length")
            return allCustomKeys.any { it !in nativelyHandledKeys && !it.startsWith("sec-fetch-") }
        }

        /**
         * Menentukan apakah stream sebaiknya melalui [LocalStreamProxy] saat diputar oleh LibVLC.
         * Semua stream HTTP/HTTPS eksternal (Anichin/Samehadaku/CDN) memanfaatkan HTTP/2 ConnectionPool,
         * SmartDoHDns, CookieJar bersama WebView, continuity Referer lintas redirect 302, dan buffer 64 KB.
         */
        fun shouldUseProxyForVlc(stream: ResolvedStream): Boolean {
            val url = stream.url.trim()
            if (!url.startsWith("http://", ignoreCase = true) &&
                !url.startsWith("https://", ignoreCase = true)
            ) {
                return false
            }
            val host = runCatching { URI(url).host?.lowercase(Locale.US) }.getOrNull().orEmpty()
            return host != "127.0.0.1" && host != "localhost"
        }

        internal fun isSafePublicUpstreamUrl(rawUrl: String): Boolean {
            val uri = runCatching { URI(rawUrl.trim()) }.getOrNull() ?: return false
            val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
            if (scheme != "http" && scheme != "https") return false
            val host = uri.host?.lowercase(Locale.US) ?: return false
            if (host.isBlank()) return false
            if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0.0.0.0") {
                return false
            }
            if (host.startsWith("10.") || host.startsWith("192.168.") || host.startsWith("169.254.")) {
                return false
            }
            if (host.startsWith("172.")) {
                val second = host.removePrefix("172.").substringBefore('.').toIntOrNull()
                if (second != null && second in 16..31) return false
            }
            return true
        }

        internal fun rewriteHlsManifest(
            manifestContent: String,
            manifestFinalUrl: String,
            proxyBaseUrl: String,
            sessionToken: String
        ): String {
            val baseUri = runCatching { URI(manifestFinalUrl) }.getOrNull()
            val out = StringBuilder(manifestContent.length + 256)
            val lines = manifestContent.lines()
            val isMasterPlaylist = lines.any {
                val t = it.trim()
                t.startsWith("#EXT-X-STREAM-INF", ignoreCase = true) ||
                    t.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true)
            }

            lines.forEachIndexed { index, rawLine ->
                val trimmed = rawLine.trim()
                val rewritten = when {
                    trimmed.isEmpty() -> rawLine
                    trimmed.startsWith("#") -> {
                        val stage = when {
                            trimmed.startsWith("#EXT-X-KEY", ignoreCase = true) ||
                                trimmed.startsWith("#EXT-X-SESSION-KEY", ignoreCase = true) -> "key"
                            trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) &&
                                trimmed.contains("TYPE=SUBTITLES", ignoreCase = true) -> "subtitle"
                            trimmed.startsWith("#EXT-X-MEDIA", ignoreCase = true) ||
                                trimmed.startsWith("#EXT-X-I-FRAME-STREAM-INF", ignoreCase = true) -> "manifest"
                            else -> "segment"
                        }
                        rewriteUriAttributesInTag(rawLine, baseUri, proxyBaseUrl, sessionToken, stage)
                    }
                    else -> {
                        val abs = resolveUri(baseUri, trimmed)
                        if (abs != null && isSafePublicUpstreamUrl(abs)) {
                            val stage = if (isMasterPlaylist || abs.lowercase(Locale.US).contains(".m3u8")) {
                                "manifest"
                            } else {
                                "segment"
                            }
                            buildProxyUrl(proxyBaseUrl, sessionToken, abs, stage)
                        } else {
                            rawLine
                        }
                    }
                }
                out.append(rewritten)
                if (index < lines.lastIndex) out.append('\n')
            }
            return out.toString()
        }

        private fun rewriteUriAttributesInTag(
            line: String,
            baseUri: URI?,
            proxyBaseUrl: String,
            sessionToken: String,
            stage: String
        ): String {
            val regex = Regex("""URI="([^"]+)"""")
            return regex.replace(line) { match ->
                val rawAttrUrl = match.groupValues[1]
                val abs = resolveUri(baseUri, rawAttrUrl)
                if (abs != null && isSafePublicUpstreamUrl(abs)) {
                    """URI="${buildProxyUrl(proxyBaseUrl, sessionToken, abs, stage)}""""
                } else {
                    match.value
                }
            }
        }

        private fun resolveUri(baseUri: URI?, candidate: String): String? {
            if (candidate.startsWith("http://", ignoreCase = true) ||
                candidate.startsWith("https://", ignoreCase = true)
            ) {
                return candidate
            }
            if (baseUri == null) return null
            return runCatching { baseUri.resolve(candidate).toString() }.getOrNull()
        }

        fun buildProxyUrl(
            proxyBaseUrl: String,
            sessionToken: String,
            targetUrl: String,
            stage: String
        ): String {
            val encodedTarget = URLEncoder.encode(targetUrl, "UTF-8")
            val encodedStage = URLEncoder.encode(stage, "UTF-8")
            return "$proxyBaseUrl/s/$sessionToken?url=$encodedTarget&stage=$encodedStage"
        }
    }

    data class UpstreamFailureRecord(
        val statusCode: Int,
        val redactedUrl: String,
        val timestampMs: Long = monotonicNowMs()
    )

    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool: ExecutorService? = null
    private var port: Int = -1

    private val sessionToken = UUID.randomUUID().toString().replace("-", "")
    private val activePolicy = AtomicReference(RequestPolicy())
    private val lastUpstreamFailure = AtomicReference<UpstreamFailureRecord?>(null)

    @Synchronized
    fun startIfNeeded(): String {
        if (running.get() && serverSocket != null && !serverSocket!!.isClosed && port > 0) {
            return baseUrl()
        }
        stop()

        val socket = ServerSocket(0, 32, InetAddress.getByName("127.0.0.1"))
        serverSocket = socket
        port = socket.localPort
        val pool = Executors.newCachedThreadPool()
        workerPool = pool
        running.set(true)

        acceptThread = Thread({
            while (running.get() && !socket.isClosed) {
                try {
                    val client = socket.accept()
                    pool.execute { handleClient(client) }
                } catch (_: IOException) {
                    if (running.get()) {
                        Log.d(TAG, "Proxy accept loop closed")
                    }
                    break
                }
            }
        }, "Nimeko-LocalProxy").apply {
            isDaemon = true
            start()
        }

        Log.d(TAG, "LocalStreamProxy listening on 127.0.0.1:$port")
        return baseUrl()
    }

    fun registerPolicy(policy: RequestPolicy) {
        activePolicy.set(policy)
        lastUpstreamFailure.set(null)
    }

    fun proxyUrlFor(targetUrl: String, stage: String): String {
        val base = startIfNeeded()
        return buildProxyUrl(base, sessionToken, targetUrl, stage)
    }

    fun consumeLastUpstreamFailure(maxAgeMs: Long = 10_000L): UpstreamFailureRecord? {
        val rec = lastUpstreamFailure.get() ?: return null
        return if (monotonicNowMs() - rec.timestampMs <= maxAgeMs) rec else null
    }

    private fun baseUrl(): String = "http://127.0.0.1:$port"

    @Synchronized
    fun stop() {
        running.set(false)
        runCatching { serverSocket?.close() }
        serverSocket = null
        port = -1
        acceptThread?.interrupt()
        acceptThread = null
        runCatching { workerPool?.shutdownNow() }
        workerPool = null
        lastUpstreamFailure.set(null)
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            runCatching {
                client.soTimeout = 25_000
                client.tcpNoDelay = true
                client.sendBufferSize = 128 * 1024
            }
            val input = BufferedInputStream(client.getInputStream())
            val output = BufferedOutputStream(client.getOutputStream(), 32 * 1024)

            val requestLines = readHttpHeaderLines(input) ?: return
            if (requestLines.isEmpty()) return

            val parts = requestLines[0].split(" ")
            if (parts.size < 2) {
                writeSimpleResponse(output, 400, "Bad Request", "Invalid request line")
                return
            }
            val method = parts[0].uppercase(Locale.US)
            if (method != "GET" && method != "HEAD") {
                writeSimpleResponse(output, 405, "Method Not Allowed", "Unsupported method")
                return
            }

            val rawPathAndQuery = parts[1]
            val pathPart = rawPathAndQuery.substringBefore("?")
            val queryPart = rawPathAndQuery.substringAfter("?", "")

            if (pathPart != "/s/$sessionToken") {
                writeSimpleResponse(output, 403, "Forbidden", "Invalid session token")
                return
            }

            val params = parseQueryParams(queryPart)
            val targetUrl = params["url"]?.trim().orEmpty()
            val stage = params["stage"]?.lowercase(Locale.US)?.trim() ?: "segment"

            if (!isSafePublicUpstreamUrl(targetUrl)) {
                writeSimpleResponse(output, 403, "Forbidden", "Disallowed upstream target")
                return
            }

            val clientHeaders = parseClientHeaders(requestLines.drop(1))
            val policy = activePolicy.get()
            val isManifest = stage == "manifest" || targetUrl.lowercase(Locale.US).contains(".m3u8")
            val stageEnum = when {
                stage == "subtitle" -> RequestStage.SUBTITLE
                stage == "key" -> RequestStage.KEY
                isManifest -> RequestStage.MANIFEST
                stage == "iframe" -> RequestStage.IFRAME
                stage == "api" -> RequestStage.API
                else -> RequestStage.SEGMENT
            }

            val upstreamResponse: Response = try {
                executeWithSafeRedirects(
                    initialUrl = targetUrl,
                    method = method,
                    policy = policy,
                    stage = stageEnum,
                    clientHeaders = clientHeaders
                ) ?: run {
                    writeSimpleResponse(output, 403, "Forbidden", "Blocked unsafe redirect target")
                    return
                }
            } catch (e: Exception) {
                Log.w(TAG, "Upstream proxy fetch failed for ${BaseAnimestreamScraper.redactForLog(targetUrl)}: ${e.message}")
                writeSimpleResponse(output, 502, "Bad Gateway", "Upstream error")
                return
            }

            upstreamResponse.use { resp ->
                if (resp.code >= 400) {
                    lastUpstreamFailure.set(
                        UpstreamFailureRecord(
                            statusCode = resp.code,
                            redactedUrl = BaseAnimestreamScraper.redactForLog(targetUrl)
                        )
                    )
                }

                val contentType = resp.header("Content-Type") ?: "application/octet-stream"
                val isHlsContentType = contentType.contains("mpegurl", ignoreCase = true)
                val isHlsText = isHlsContentType || (isManifest && (
                    contentType.contains("text/plain", ignoreCase = true) ||
                        contentType.contains("octet-stream", ignoreCase = true) ||
                        targetUrl.lowercase(Locale.US).contains(".m3u8")
                    ))
                val resolvedContentLength = resp.header("Content-Length")?.toLongOrNull()
                    ?: resp.body?.contentLength()?.takeIf { it >= 0L }

                if (method == "HEAD") {
                    val headers = buildHeaderBlock(resp.code, resp.message, contentType, resolvedContentLength, resp)
                    runCatching {
                        output.write(headers.toByteArray(Charsets.UTF_8))
                        output.flush()
                    }
                    return
                }

                if (isHlsText && resp.isSuccessful) {
                    val bodyBytes = readBoundedBytes(resp.body?.byteStream(), MAX_PLAYLIST_BYTES)
                    if (bodyBytes != null) {
                        val text = String(bodyBytes, Charsets.UTF_8)
                        if (text.trimStart().startsWith("#EXTM3U")) {
                            val rewritten = rewriteHlsManifest(
                                manifestContent = text,
                                manifestFinalUrl = resp.request.url.toString(),
                                proxyBaseUrl = baseUrl(),
                                sessionToken = sessionToken
                            )
                            val outBytes = rewritten.toByteArray(Charsets.UTF_8)
                            val headerBlock = buildHeaderBlock(
                                statusCode = 200,
                                statusMessage = "OK",
                                contentType = "application/vnd.apple.mpegurl; charset=utf-8",
                                contentLength = outBytes.size.toLong(),
                                upstreamResp = null
                            )
                            runCatching {
                                output.write(headerBlock.toByteArray(Charsets.UTF_8))
                                output.write(outBytes)
                                output.flush()
                            }
                            return
                        }
                        // Bukan #EXTM3U: teruskan byte asli bounded
                        val headerBlock = buildHeaderBlock(
                            statusCode = resp.code,
                            statusMessage = resp.message,
                            contentType = contentType,
                            contentLength = bodyBytes.size.toLong(),
                            upstreamResp = resp
                        )
                        runCatching {
                            output.write(headerBlock.toByteArray(Charsets.UTF_8))
                            output.write(bodyBytes)
                            output.flush()
                        }
                        return
                    }
                }

                // Streaming langsung (MP4 / MKV / WebM / Segmen TS / Key / Subtitle / Error body)
                val headerBlock = buildHeaderBlock(
                    statusCode = resp.code,
                    statusMessage = resp.message,
                    contentType = contentType,
                    contentLength = resolvedContentLength,
                    upstreamResp = resp
                )
                try {
                    output.write(headerBlock.toByteArray(Charsets.UTF_8))
                    output.flush()

                    val bodyStream = resp.body?.byteStream() ?: return
                    val bufSize = NetworkClientProvider.recommendedProxyBufferBytes()
                    val buffer = ByteArray(bufSize)
                    while (running.get()) {
                        val read = bodyStream.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                } catch (_: IOException) {
                    // Klien (LibVLC) menutup koneksi lebih awal saat seek/probe moov atom — normal.
                }
            }
        }
    }

    private fun executeWithSafeRedirects(
        initialUrl: String,
        method: String,
        policy: RequestPolicy,
        stage: RequestStage,
        clientHeaders: Map<String, String>
    ): Response? {
        var currentUrl = initialUrl
        var hops = 0
        while (true) {
            val effectiveHeaders = policy.headersForStage(currentUrl, stage)
            val upstreamReqBuilder = Request.Builder().url(currentUrl)
            if (method == "HEAD") upstreamReqBuilder.head() else upstreamReqBuilder.get()

            effectiveHeaders.forEach { (k, v) ->
                if (k.isNotBlank() && v.isNotBlank() &&
                    !k.equals("Host", ignoreCase = true) &&
                    !k.equals("Content-Length", ignoreCase = true)
                ) {
                    upstreamReqBuilder.header(k, v)
                }
            }
            clientHeaders["range"]?.let { rangeHeader ->
                upstreamReqBuilder.header("Range", rangeHeader)
            }
            clientHeaders["if-range"]?.let { ifRange ->
                upstreamReqBuilder.header("If-Range", ifRange)
            }
            if (stage == RequestStage.SEGMENT) {
                upstreamReqBuilder.header("Accept-Encoding", "identity")
            }

            val resp = httpClient.newCall(upstreamReqBuilder.build()).execute()
            if (resp.code in listOf(301, 302, 303, 307, 308)) {
                val location = resp.header("Location")
                resp.close()
                if (location.isNullOrBlank() || hops >= MAX_REDIRECT_HOPS) {
                    return null
                }
                val nextUrl = resolveUri(runCatching { URI(currentUrl) }.getOrNull(), location) ?: return null
                if (!isSafePublicUpstreamUrl(nextUrl)) {
                    Log.w(TAG, "Blocked unsafe proxy redirect target")
                    return null
                }
                currentUrl = nextUrl
                hops++
                continue
            }
            return resp
        }
    }

    private fun buildHeaderBlock(
        statusCode: Int,
        statusMessage: String,
        contentType: String,
        contentLength: Long?,
        upstreamResp: Response?
    ): String {
        val sb = StringBuilder()
        val msg = statusMessage.ifBlank {
            when (statusCode) {
                200 -> "OK"
                206 -> "Partial Content"
                403 -> "Forbidden"
                404 -> "Not Found"
                else -> "OK"
            }
        }
        sb.append("HTTP/1.1 ").append(statusCode).append(' ').append(msg).append("\r\n")
        sb.append("Content-Type: ").append(contentType).append("\r\n")
        if (contentLength != null && contentLength >= 0L) {
            sb.append("Content-Length: ").append(contentLength).append("\r\n")
        }
        upstreamResp?.header("Accept-Ranges")?.let {
            sb.append("Accept-Ranges: ").append(it).append("\r\n")
        } ?: sb.append("Accept-Ranges: bytes\r\n")
        upstreamResp?.header("Content-Range")?.let {
            sb.append("Content-Range: ").append(it).append("\r\n")
        }
        sb.append("Connection: close\r\n\r\n")
        return sb.toString()
    }

    private fun writeSimpleResponse(output: BufferedOutputStream, code: Int, reason: String, body: String) {
        val payload = body.toByteArray(Charsets.UTF_8)
        val headers = "HTTP/1.1 $code $reason\r\nContent-Type: text/plain; charset=utf-8\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
        runCatching {
            output.write(headers.toByteArray(Charsets.UTF_8))
            output.write(payload)
            output.flush()
        }
    }

    private fun readHttpHeaderLines(input: BufferedInputStream): List<String>? {
        val lines = mutableListOf<String>()
        val lineBuf = ByteArrayOutputStream()
        var totalBytes = 0
        while (totalBytes < 16_384) {
            val b = input.read()
            if (b == -1) return null
            totalBytes++
            if (b == '\n'.code) {
                val line = String(lineBuf.toByteArray(), Charsets.UTF_8).trimEnd('\r')
                lineBuf.reset()
                if (line.isEmpty()) break
                lines.add(line)
                if (lines.size > 64) break
            } else {
                lineBuf.write(b)
            }
        }
        return lines
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = linkedMapOf<String, String>()
        query.split('&').forEach { pair ->
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val k = URLDecoder.decode(pair.substring(0, idx), "UTF-8")
                val v = URLDecoder.decode(pair.substring(idx + 1), "UTF-8")
                result[k] = v
            }
        }
        return result
    }

    private fun parseClientHeaders(lines: List<String>): Map<String, String> {
        val map = linkedMapOf<String, String>()
        lines.forEach { line ->
            val idx = line.indexOf(':')
            if (idx > 0) {
                map[line.substring(0, idx).trim().lowercase(Locale.US)] =
                    line.substring(idx + 1).trim()
            }
        }
        return map
    }

    private fun readBoundedBytes(stream: java.io.InputStream?, maxBytes: Int): ByteArray? {
        if (stream == null) return null
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }
}
