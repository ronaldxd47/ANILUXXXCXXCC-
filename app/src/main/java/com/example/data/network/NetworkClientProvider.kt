package com.example.data.network

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.util.Log
import android.webkit.CookieManager
import com.example.data.BaseAnimestreamScraper
import okhttp3.Cache
import okhttp3.ConnectionPool
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.Dispatcher
import okhttp3.Dns
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Klasifikasi kondisi jaringan perangkat agar konkurensi probe, ukuran buffer proxy,
 * dan `network-caching` LibVLC dapat beradaptasi otomatis antara WiFi cepat vs data seluler.
 */
enum class NetworkTier {
    WIFI_UNMETERED,
    CELLULAR_FAST,
    CONSTRAINED,
    OFFLINE
}

/**
 * Penyedia klien jaringan terpusat (OkHttp ConnectionPool, Dispatcher tinggi, SmartDoHDns,
 * CookieJar bersama + sinkronisasi CookieManager WebView, dan Disk HTTP Cache).
 */
object NetworkClientProvider {
    private const val TAG = "NetworkClientProvider"
    private const val DNS_CACHE_TTL_MS = 5 * 60 * 1000L
    private const val HTTP_DISK_CACHE_BYTES = 24L * 1024L * 1024L

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var httpCache: Cache? = null

    private fun monotonicNowMs(): Long = TimeUnit.NANOSECONDS.toMillis(System.nanoTime())

    /**
     * Pool koneksi bersama (16 idle sockets, keep-alive 5 menit) agar TCP/TLS handshake
     * tidak diulang saat scraping, probing multi-server, streaming proxy, maupun pemuatan gambar.
     */
    val sharedConnectionPool: ConnectionPool = ConnectionPool(16, 5, TimeUnit.MINUTES)

    /**
     * Dispatcher berkapasitas tinggi: menaikkan limit paralel per-host dari default 5 menjadi 12
     * agar fetch halaman + probe paralel + segmen HLS/gambar tidak antre.
     */
    val sharedDispatcher: Dispatcher = Dispatcher().apply {
        maxRequests = 64
        maxRequestsPerHost = 12
    }

    /**
     * CookieJar terpusat yang menyinkronkan cookie sesi antara scraper, resolver, validator,
     * LocalStreamProxy, serta CookieManager milik WebView saat berjalan di Android.
     */
    val sharedCookieJar: CookieJar = object : CookieJar {
        private val lock = Any()
        private val store = mutableListOf<Cookie>()

        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            if (cookies.isEmpty()) return
            val now = System.currentTimeMillis()
            synchronized(lock) {
                store.removeAll { it.expiresAt <= now }
                for (incoming in cookies) {
                    store.removeAll { existing ->
                        existing.name == incoming.name &&
                            existing.domain == incoming.domain &&
                            existing.path == incoming.path
                    }
                    if (incoming.expiresAt > now) {
                        store.add(incoming)
                    }
                }
            }
            // Sinkronkan cookie non-httpOnly ke WebView CookieManager bila tersedia (best-effort)
            runCatching {
                val cm = CookieManager.getInstance()
                val urlStr = url.toString()
                cookies.forEach { cookie ->
                    cm.setCookie(urlStr, "${cookie.name}=${cookie.value}; path=${cookie.path}")
                }
            }
        }

        override fun loadForRequest(url: HttpUrl): List<Cookie> {
            val now = System.currentTimeMillis()
            val memoryCookies = synchronized(lock) {
                store.removeAll { it.expiresAt <= now }
                store.filter { it.matches(url) }
            }.toMutableList()

            // Tarik cookie clearance/sesi dari WebView (jika sebelumnya dibuka di WebView fallback)
            runCatching {
                val rawWebCookies = CookieManager.getInstance()?.getCookie(url.toString())
                if (!rawWebCookies.isNullOrBlank()) {
                    val existingNames = memoryCookies.map { it.name }.toHashSet()
                    rawWebCookies.split(";").forEach { pair ->
                        val idx = pair.indexOf('=')
                        if (idx > 0) {
                            val name = pair.substring(0, idx).trim()
                            val value = pair.substring(idx + 1).trim()
                            if (name.isNotEmpty() && existingNames.add(name)) {
                                Cookie.Builder()
                                    .name(name)
                                    .value(value)
                                    .domain(url.host)
                                    .path("/")
                                    .build()
                                    .let { memoryCookies.add(it) }
                            }
                        }
                    }
                }
            }

            return memoryCookies
        }
    }

    private val dnsCache = ConcurrentHashMap<String, Pair<List<InetAddress>, Long>>()

    /**
     * DNS cepat: prioritaskan cache -> DNS sistem -> fallback otomatis DoH (Google/Cloudflare)
     * untuk domain yang terblokir ISP atau gagal resolusi lokal.
     */
    val smartDohDns: Dns = object : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val now = monotonicNowMs()
            val cached = dnsCache[hostname]
            if (cached != null && (now - cached.second) < DNS_CACHE_TTL_MS) {
                return cached.first
            }

            return try {
                val systemAddrs = Dns.SYSTEM.lookup(hostname)
                if (systemAddrs.isNotEmpty()) {
                    dnsCache[hostname] = systemAddrs to now
                }
                systemAddrs
            } catch (_: Exception) {
                val dohAddrs = BaseAnimestreamScraper.DohDns.lookup(hostname)
                if (dohAddrs.isNotEmpty()) {
                    dnsCache[hostname] = dohAddrs to monotonicNowMs()
                }
                dohAddrs
            }
        }
    }

    @Synchronized
    fun initialize(context: Context) {
        val app = context.applicationContext ?: return
        appContext = app
        if (httpCache == null) {
            runCatching {
                val cacheDir = File(app.cacheDir, "http_cache").apply { if (!exists()) mkdirs() }
                httpCache = Cache(cacheDir, HTTP_DISK_CACHE_BYTES)
            }.onFailure {
                Log.w(TAG, "HTTP disk cache skipped: ${it.message}")
            }
        }
    }

    /**
     * Klien untuk scraping HTML/AJAX (otomatis follow redirects, DoH opsional).
     */
    fun createScraperClient(useDoh: Boolean): OkHttpClient {
        return OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .dispatcher(sharedDispatcher)
            .cookieJar(sharedCookieJar)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .apply {
                if (useDoh) {
                    dns(BaseAnimestreamScraper.DohDns)
                } else {
                    dns(smartDohDns)
                }
            }
            .build()
    }

    /**
     * Klien teroptimasi untuk resolusi embed, probing 4 KB, dan streaming via [LocalStreamProxy].
     * Redirect ditangani manual per hop agar [RequestPolicy] & proteksi SSRF tetap terjaga.
     */
    val streamClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .dispatcher(sharedDispatcher)
            .cookieJar(sharedCookieJar)
            .dns(smartDohDns)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Klien probe ringan untuk mengukur kecepatan respons setiap server.
     */
    val probeClient: OkHttpClient by lazy {
        streamClient.newBuilder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(6, TimeUnit.SECONDS)
            .build()
    }

    /**
     * Klien pemuat poster/gambar Coil dengan HTTP disk cache & connection reuse.
     */
    fun getImageClient(context: Context? = appContext): OkHttpClient {
        if (context != null && httpCache == null) {
            initialize(context)
        }
        return OkHttpClient.Builder()
            .connectionPool(sharedConnectionPool)
            .dispatcher(sharedDispatcher)
            .dns(smartDohDns)
            .followRedirects(true)
            .followSslRedirects(true)
            .retryOnConnectionFailure(true)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(12, TimeUnit.SECONDS)
            .apply {
                httpCache?.let { cache(it) }
            }
            .build()
    }

    fun detectNetworkTier(context: Context? = appContext): NetworkTier {
        val ctx = context ?: return NetworkTier.WIFI_UNMETERED
        return runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return NetworkTier.WIFI_UNMETERED
            val network = cm.activeNetwork ?: return NetworkTier.OFFLINE
            val caps = cm.getNetworkCapabilities(network) ?: return NetworkTier.OFFLINE

            val hasInternet = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            if (!hasInternet) return NetworkTier.OFFLINE

            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ||
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> NetworkTier.WIFI_UNMETERED
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> {
                    val notMetered = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
                    val downKbps = caps.linkDownstreamBandwidthKbps
                    if (notMetered || downKbps >= 5_000) NetworkTier.CELLULAR_FAST else NetworkTier.CONSTRAINED
                }
                else -> NetworkTier.CELLULAR_FAST
            }
        }.getOrDefault(NetworkTier.WIFI_UNMETERED)
    }

    fun recommendedProbeConcurrency(context: Context? = appContext, dataSaver: Boolean = false): Int {
        if (dataSaver) return 2
        return when (detectNetworkTier(context)) {
            NetworkTier.WIFI_UNMETERED -> 4
            NetworkTier.CELLULAR_FAST -> 3
            NetworkTier.CONSTRAINED, NetworkTier.OFFLINE -> 2
        }
    }

    fun recommendedProxyBufferBytes(context: Context? = appContext): Int {
        return when (detectNetworkTier(context)) {
            NetworkTier.WIFI_UNMETERED -> 64 * 1024
            NetworkTier.CELLULAR_FAST -> 48 * 1024
            NetworkTier.CONSTRAINED, NetworkTier.OFFLINE -> 32 * 1024
        }
    }

    fun recommendedLibVlcNetworkCachingMs(
        context: Context? = appContext,
        dataSaverEnabled: Boolean,
        graphicsProfile: String
    ): Int {
        if (dataSaverEnabled) return 2500
        if (graphicsProfile.contains("Kompatibilitas", ignoreCase = true)) return 2400
        val tier = detectNetworkTier(context)
        return when {
            graphicsProfile.contains("Performa", ignoreCase = true) -> when (tier) {
                NetworkTier.WIFI_UNMETERED -> 950
                NetworkTier.CELLULAR_FAST -> 1200
                else -> 1600
            }
            else -> when (tier) {
                NetworkTier.WIFI_UNMETERED -> 1350
                NetworkTier.CELLULAR_FAST -> 1650
                else -> 1950
            }
        }
    }
}
