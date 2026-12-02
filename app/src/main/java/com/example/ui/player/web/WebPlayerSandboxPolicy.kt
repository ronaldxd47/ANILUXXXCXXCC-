package com.example.ui.player.web

import android.net.Uri
import android.webkit.WebResourceResponse
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.Locale

/**
 * Kebijakan keamanan, anti-iklan/popup, sanitasi header, dan builder runtime HLS.js
 * untuk [com.example.ui.player.WebPlayerView].
 */
object WebPlayerSandboxPolicy {

    const val DEFAULT_MOBILE_USER_AGENT =
        "Mozilla/5.0 (Linux; Android 13; Mobile) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    private val BLOCKED_AD_HOST_KEYWORDS = listOf(
        "doubleclick.net",
        "googlesyndication.com",
        "googleadservices.com",
        "popads.net",
        "popcash.net",
        "exoclick.com",
        "adsterra.com",
        "propellerads.com",
        "juicyads.com",
        "mgid.com",
        "taboola.com",
        "outbrain.com",
        "histats.com",
        "adskeeper.com",
        "onclickalgo.com",
        "acscdn.com",
        "mc.yandex.ru"
    )

    val CLEANUP_AND_AUTOPLAY_JS = """
        (function() {
            try {
                var style = document.createElement('style');
                style.innerHTML = 'body, html { margin:0; padding:0; background:#000!important; overflow:hidden!important; width:100%!important; height:100%!important; } video, iframe, #player, .player, .jwplayer, .video-js { position:absolute!important; top:0!important; left:0!important; width:100%!important; height:100%!important; object-fit:contain!important; } .header, .footer, .sidebar, .comments, #disqus_thread, [class*="ad-"], [id*="ad-"], [class*="banner"] { display:none!important; }';
                document.head.appendChild(style);

                setTimeout(function() {
                    var v = document.querySelector('video');
                    if (v) { v.play().catch(function(){}); }
                    var btns = document.querySelectorAll('.jw-display-icon-container, .vjs-big-play-button, .play-button, [aria-label="Play"], #play');
                    btns.forEach(function(b) { b.click(); });
                }, 600);
            } catch(e){}
        })();
    """.trimIndent()

    fun normalizeStreamUrl(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        return if (trimmed.startsWith("//")) "https:$trimmed" else trimmed
    }

    /**
     * Allowlist ketat: hanya navigasi skema http/https dengan host valid yang diizinkan di WebView.
     */
    fun isAllowedNavigationUrl(targetUrl: String): Boolean {
        val clean = targetUrl.trim()
        if (clean.isEmpty()) return false
        val uri = runCatching { Uri.parse(clean) }.getOrNull() ?: return false
        val scheme = uri.scheme?.lowercase(Locale.US) ?: return false
        if (scheme != "http" && scheme != "https") return false
        return !uri.host.isNullOrBlank()
    }

    /**
     * Memblokir domain iklan/popup/tracker pihak ketiga tanpa mengganggu host stream utama.
     */
    fun isAdOrTrackerUrl(targetUrl: String, primaryHost: String?): Boolean {
        val uri = runCatching { Uri.parse(targetUrl) }.getOrNull() ?: return false
        val host = uri.host?.lowercase(Locale.US) ?: return false
        val normalizedPrimary = primaryHost?.lowercase(Locale.US)
        if (normalizedPrimary != null && (host == normalizedPrimary || host.endsWith(".$normalizedPrimary"))) {
            return false
        }
        return BLOCKED_AD_HOST_KEYWORDS.any { keyword ->
            host == keyword || host.endsWith(".$keyword")
        }
    }

    fun createEmptyBlockedResponse(): WebResourceResponse =
        WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))

    fun sanitizeHeadersForWebView(headers: Map<String, String>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        headers.forEach { (rawKey, rawVal) ->
            val key = rawKey.trim()
            val value = rawVal.trim()
            if (key.isNotEmpty() && value.isNotEmpty() &&
                !key.equals("Host", ignoreCase = true) &&
                !key.equals("Content-Length", ignoreCase = true) &&
                !key.startsWith("Sec-Fetch-", ignoreCase = true)
            ) {
                result[key] = value
            }
        }
        return result
    }

    /**
     * Header untuk `hls.js` `xhrSetup`: buang header browser-restricted (`Referer`, `Origin`, `User-Agent`)
     * serta header sensitif (`Cookie`/`Authorization`) agar credential tidak pernah bocor lintas-origin di JS.
     * Catatan keterbatasan WebView: sub-request media di `hls.js` maupun HTML5 `<video>` tunduk pada
     * batasan XHR/CORS browser dan tidak dapat memaksa header `Referer`/`Origin`/`Cookie` khusus;
     * stream yang wajib memakai header khusus per-tahap diputar lewat `LocalStreamProxy` -> LibVLC.
     */
    fun sanitizeHlsXhrHeaders(headers: Map<String, String>): Map<String, String> {
        val result = linkedMapOf<String, String>()
        headers.forEach { (rawKey, rawVal) ->
            val key = rawKey.trim()
            val value = rawVal.trim()
            val lower = key.lowercase(Locale.US)
            if (key.isNotEmpty() && value.isNotEmpty() &&
                lower != "referer" &&
                lower != "user-agent" &&
                lower != "origin" &&
                lower != "host" &&
                lower != "cookie" &&
                lower != "authorization" &&
                lower != "content-length" &&
                !lower.startsWith("sec-fetch-")
            ) {
                result[key] = value
            }
        }
        return result
    }

    fun resolveEffectiveBaseUrl(
        streamUrl: String,
        baseUrl: String?,
        headers: Map<String, String>
    ): String {
        val candidates = listOfNotNull(
            baseUrl?.takeIf { isAllowedNavigationUrl(it) },
            headers["Referer"]?.takeIf { isAllowedNavigationUrl(it) },
            headers["Origin"]?.takeIf { isAllowedNavigationUrl(it) }
        )
        candidates.firstOrNull()?.let { return it }

        if (isAllowedNavigationUrl(streamUrl)) {
            val uri = runCatching { Uri.parse(streamUrl) }.getOrNull()
            if (uri?.scheme != null && !uri.host.isNullOrBlank()) {
                return "${uri.scheme}://${uri.host}"
            }
        }
        return "https://localhost"
    }

    fun buildHlsPlayerHtml(
        streamUrl: String,
        headers: Map<String, String>
    ): String {
        val safeHeaders = sanitizeHlsXhrHeaders(headers)
        val headersJson = JSONObject(safeHeaders as Map<*, *>).toString()
        val quotedUrl = JSONObject.quote(streamUrl)
        val streamHost = runCatching { Uri.parse(streamUrl).host?.lowercase(Locale.US) }.getOrNull().orEmpty()
        val quotedHost = JSONObject.quote(streamHost)

        return """
            <!DOCTYPE html>
            <html>
            <head>
                <meta name="viewport" content="width=device-width, initial-scale=1.0, maximum-scale=1.0, user-scalable=no">
                <style>
                    html, body { margin:0; padding:0; width:100%; height:100%; background:#000; overflow:hidden; display:flex; justify-content:center; align-items:center; }
                    video { width:100%; height:100%; object-fit:contain; }
                </style>
                <script src="file:///android_asset/hls.min.js"></script>
            </head>
            <body>
                <video id="video" controls autoplay playsinline></video>
                <script>
                    function initHls() {
                        var video = document.getElementById('video');
                        var videoSrc = $quotedUrl;
                        var customHeaders = $headersJson;
                        var primaryHost = $quotedHost;
                        if (typeof Hls !== 'undefined' && Hls.isSupported()) {
                            if (window.__nimekoHls) { try { window.__nimekoHls.destroy(); } catch(e){} }
                            var hls = new Hls({
                                xhrSetup: function(xhr, url) {
                                    xhr.withCredentials = false;
                                    try {
                                        var reqHost = new URL(url, videoSrc).hostname.toLowerCase();
                                        if (primaryHost && reqHost !== primaryHost && !reqHost.endsWith('.' + primaryHost)) {
                                            return;
                                        }
                                    } catch(e) {}
                                    for (var k in customHeaders) {
                                        if (Object.prototype.hasOwnProperty.call(customHeaders, k)) {
                                            try { xhr.setRequestHeader(k, customHeaders[k]); } catch(e){}
                                        }
                                    }
                                }
                            });
                            window.__nimekoHls = hls;
                            hls.loadSource(videoSrc);
                            hls.attachMedia(video);
                            hls.on(Hls.Events.MANIFEST_PARSED, function() {
                                video.play().catch(function(){});
                            });
                        } else if (video.canPlayType('application/vnd.apple.mpegurl')) {
                            video.src = videoSrc;
                            video.addEventListener('loadedmetadata', function() {
                                video.play().catch(function(){});
                            });
                        }
                    }
                    if (typeof Hls !== 'undefined') {
                        initHls();
                    } else {
                        window.addEventListener('load', function() { setTimeout(initHls, 250); });
                    }
                </script>
            </body>
            </html>
        """.trimIndent()
    }
}
