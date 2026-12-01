package com.example.ui.player

import android.annotation.SuppressLint
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Message
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.ui.player.web.WebPlayerCrashOverlay
import com.example.ui.player.web.WebPlayerLoadingOverlay
import com.example.ui.player.web.WebPlayerSandboxPolicy
import com.example.ui.player.web.WebPlayerTopBar
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Sandboxed Web Player dengan allowlist skema URL, pemblokir domain iklan/popup,
 * lifecycle pause/resume otomatis, serta runtime HLS.js lokal untuk URL .m3u8.
 */
@SuppressLint("SetJavaScriptEnabled")
@Composable
fun WebPlayerView(
    url: String,
    title: String,
    onBack: () -> Unit,
    onSwitchToNative: () -> Unit,
    onOpenServerSelector: () -> Unit,
    onToggleFullscreen: () -> Unit,
    isFullscreen: Boolean,
    headers: Map<String, String> = emptyMap(),
    baseUrl: String? = null,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val normalizedUrl = remember(url) { WebPlayerSandboxPolicy.normalizeStreamUrl(url) }
    val primaryHost = remember(normalizedUrl) {
        runCatching { Uri.parse(normalizedUrl).host }.getOrNull()
    }

    var webViewInstance by remember { mutableStateOf<WebView?>(null) }
    var isLoading by remember(normalizedUrl) { mutableStateOf(true) }
    var loadProgress by remember(normalizedUrl) { mutableIntStateOf(0) }
    var renderEpoch by remember(normalizedUrl) { mutableIntStateOf(0) }
    var rendererCrashed by remember(normalizedUrl) { mutableStateOf(false) }
    val destroyedFlag = remember(normalizedUrl, renderEpoch) { AtomicBoolean(false) }

    fun safelyDestroyWebView(wv: WebView?) {
        if (wv == null || !destroyedFlag.compareAndSet(false, true)) return
        webViewInstance = null
        runCatching {
            wv.keepScreenOn = false
            wv.stopLoading()
            wv.webChromeClient = null
            wv.webViewClient = object : WebViewClient() {}
            (wv.parent as? ViewGroup)?.removeView(wv)
            wv.removeAllViews()
            wv.onPause()
            wv.postDelayed({
                runCatching { wv.destroy() }
                    .onFailure { Log.w("WebPlayerView", "Error destroying WebView: ${it.message}") }
            }, 150)
        }.onFailure {
            Log.w("WebPlayerView", "Error tearing down WebView: ${it.message}")
        }
    }

    DisposableEffect(lifecycleOwner, webViewInstance) {
        val observer = LifecycleEventObserver { _, event ->
            val wv = webViewInstance ?: return@LifecycleEventObserver
            when (event) {
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> wv.onPause()
                Lifecycle.Event.ON_RESUME -> wv.onResume()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(normalizedUrl, renderEpoch) {
        onDispose {
            safelyDestroyWebView(webViewInstance)
        }
    }

    fun loadTargetIntoWebView(webView: WebView, rawTarget: String) {
        val cleanUrl = WebPlayerSandboxPolicy.normalizeStreamUrl(rawTarget)
        if (!WebPlayerSandboxPolicy.isAllowedNavigationUrl(cleanUrl)) {
            Log.w("WebPlayerView", "Blocked non-http(s) stream URL in WebPlayerView")
            isLoading = false
            return
        }

        val loadSignature = "$cleanUrl|${headers.hashCode()}|${baseUrl.orEmpty()}"
        webView.tag = loadSignature
        isLoading = true

        if (cleanUrl.contains(".m3u8", ignoreCase = true)) {
            val hlsHtml = WebPlayerSandboxPolicy.buildHlsPlayerHtml(cleanUrl, headers)
            val effectiveBaseUrl = WebPlayerSandboxPolicy.resolveEffectiveBaseUrl(cleanUrl, baseUrl, headers)
            webView.loadDataWithBaseURL(effectiveBaseUrl, hlsHtml, "text/html", "UTF-8", null)
        } else {
            val safeHeaders = WebPlayerSandboxPolicy.sanitizeHeadersForWebView(headers)
            if (safeHeaders.isNotEmpty()) {
                webView.loadUrl(cleanUrl, safeHeaders)
            } else {
                webView.loadUrl(cleanUrl)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black)
            .testTag("web_player_container")
    ) {
        key(normalizedUrl, renderEpoch) {
            AndroidView(
                factory = { ctx ->
                    WebView(ctx).apply {
                        // Software layer mencegah crash GPU rendernode pada environment emulator/perangkat tertentu
                        setLayerType(View.LAYER_TYPE_SOFTWARE, null)
                        layoutParams = ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT
                        )
                        setBackgroundColor(AndroidColor.BLACK)
                        keepScreenOn = true
                        settings.apply {
                            javaScriptEnabled = true
                            domStorageEnabled = true
                            mediaPlaybackRequiresUserGesture = false
                            allowFileAccess = false
                            allowContentAccess = false
                            @Suppress("DEPRECATION")
                            allowFileAccessFromFileURLs = false
                            @Suppress("DEPRECATION")
                            allowUniversalAccessFromFileURLs = false
                            javaScriptCanOpenWindowsAutomatically = false
                            setSupportMultipleWindows(true)
                            loadWithOverviewMode = true
                            useWideViewPort = true
                            setSupportZoom(false)
                            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                safeBrowsingEnabled = true
                            }
                            userAgentString = headers["User-Agent"]?.takeIf { it.isNotBlank() }
                                ?: WebPlayerSandboxPolicy.DEFAULT_MOBILE_USER_AGENT
                        }

                        webChromeClient = object : WebChromeClient() {
                            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                                loadProgress = newProgress
                                if (newProgress >= 85) {
                                    isLoading = false
                                }
                            }

                            override fun onCreateWindow(
                                view: WebView?,
                                isDialog: Boolean,
                                isUserGesture: Boolean,
                                resultMsg: Message?
                            ): Boolean = false // Blokir semua popup/tab iklan window.open
                        }

                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): Boolean {
                                val targetUrl = request?.url?.toString().orEmpty()
                                if (!WebPlayerSandboxPolicy.isAllowedNavigationUrl(targetUrl)) {
                                    return true
                                }
                                if (WebPlayerSandboxPolicy.isAdOrTrackerUrl(targetUrl, primaryHost)) {
                                    return true
                                }
                                return false
                            }

                            override fun shouldInterceptRequest(
                                view: WebView?,
                                request: WebResourceRequest?
                            ): WebResourceResponse? {
                                val targetUrl = request?.url?.toString().orEmpty()
                                if (targetUrl.isNotBlank() &&
                                    WebPlayerSandboxPolicy.isAdOrTrackerUrl(targetUrl, primaryHost)
                                ) {
                                    return WebPlayerSandboxPolicy.createEmptyBlockedResponse()
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onRenderProcessGone(
                                view: WebView?,
                                detail: RenderProcessGoneDetail?
                            ): Boolean {
                                val didCrash = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                    detail?.didCrash()
                                } else {
                                    null
                                }
                                Log.w("WebPlayerView", "Render process gone (didCrash=$didCrash)")
                                isLoading = false
                                safelyDestroyWebView(view)
                                if (renderEpoch == 0) {
                                    renderEpoch = 1
                                } else {
                                    rendererCrashed = true
                                }
                                return true
                            }

                            override fun onPageFinished(view: WebView?, pageUrl: String?) {
                                super.onPageFinished(view, pageUrl)
                                isLoading = false
                                rendererCrashed = false
                                view?.evaluateJavascript(WebPlayerSandboxPolicy.CLEANUP_AND_AUTOPLAY_JS, null)
                            }
                        }

                        loadTargetIntoWebView(this, normalizedUrl)
                        webViewInstance = this
                    }
                },
                update = { webView ->
                    webView.keepScreenOn = !isLoading && !rendererCrashed
                    val expectedSig = "$normalizedUrl|${headers.hashCode()}|${baseUrl.orEmpty()}"
                    val lastLoaded = webView.tag as? String
                    if (normalizedUrl.isNotEmpty() && lastLoaded != expectedSig) {
                        loadTargetIntoWebView(webView, normalizedUrl)
                    }
                },
                onReset = { wv -> safelyDestroyWebView(wv) },
                onRelease = { wv -> safelyDestroyWebView(wv) },
                modifier = Modifier.fillMaxSize()
            )
        }

        WebPlayerTopBar(
            isFullscreen = isFullscreen,
            onBack = onBack,
            onSwitchToNative = onSwitchToNative,
            onReload = {
                if (rendererCrashed) {
                    rendererCrashed = false
                    renderEpoch++
                } else {
                    webViewInstance?.reload()
                }
            },
            onOpenServerSelector = onOpenServerSelector,
            onToggleFullscreen = onToggleFullscreen,
            modifier = Modifier.align(Alignment.TopCenter)
        )

        if (rendererCrashed) {
            WebPlayerCrashOverlay(
                onReloadWeb = {
                    rendererCrashed = false
                    renderEpoch++
                },
                onSwitchToNative = onSwitchToNative
            )
        } else if (isLoading) {
            WebPlayerLoadingOverlay(loadProgress = loadProgress)
        }
    }
}
