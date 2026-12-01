# Vibestream — Anime & Donghua Streaming App (Android / Kotlin Compose)

Aplikasi streaming Anime & Donghua berbasis Kotlin dan Jetpack Compose dengan tema Material 3 **Editorial Midnight Cinema**, menggunakan **VideoLAN LibVLC** untuk pemutaran media direct dan **WebView Sandbox** untuk halaman iframe/embed provider.

---

## Arsitektur Utama

- **UI & Navigasi:** Jetpack Compose + Material 3 (`VlcVideoPlayer`, `VlcPlayerStage`, `HomeScreen` berbasis `LazyColumn`, `EpisodeScreen`, `DetailScreen`, `ScheduleScreen`, `CatalogScreen`, `SearchScreen`, `LibraryScreen`, `ProfileScreen`) dengan dukungan edge-to-edge `WindowInsets`.
- **Direct Media Engine (LibVLC):**
  - Dependency resmi `org.videolan.android:libvlc-all:3.6.3` (lisensi LGPL-2.1; ABI yang dibundel: `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`).
  - `PlayerManager` mengelola satu instance `LibVLC` + `MediaPlayer` + `VLCVideoLayout` (mode `TextureView` untuk stabilitas overlay Compose & transisi fullscreen portrait/landscape).
  - Event diagnostik aktual (`Opening`, `Buffering`, `Playing`, `Paused`, `Stopped`, `EndReached`, `Vout`, `ESAdded/Deleted/Selected`, `TimeChanged`, `LengthChanged`, `EncounteredError`) mendeteksi kasus *black screen* (`vout == 0` atau *audio-only*), memulihkan posisi tontonan antar episode/lifecycle, dan mendukung retry ke decoder software tanpa menumpuk instance player.
- **Header Isolation & Local Stream Proxy:**
  - `LocalStreamProxy` (HTTP loopback `127.0.0.1` dengan token sesi per-jalankan, validasi host anti-SSRF, forwarding `Range`, serta penulisan ulang playlist HLS `#EXTM3U` terbatas 2 MB) meneruskan `Referer`, `Origin`, `User-Agent`, dan `Cookie`/`Authorization` (khusus host origin yang diizinkan di `RequestPolicy`) ke LibVLC tanpa membocorkan kredensial ke CDN pihak ketiga.
- **WebView Fallback (Embed Only):**
  - `WebPlayerView` + `WebPlayerSandboxPolicy` hanya dipakai untuk URL iframe/embed non-direct atau fallback manual/error. Skema non-`http(s)` dan domain iklan/popup diblokir.
- **Persistence & Caching:**
  - `Room` (`AppDatabase` versi 2 dengan migrasi eksplisit `MIGRATION_1_2` dan indeks `timestamp`) + `SavedAnimeDao` untuk bookmark & riwayat tontonan.
  - `LocalPreferencesRepository` untuk profil lokal, preferensi pemutaran, riwayat pencarian, dan resume progress episode.
  - `TtlMemoryCache` dengan singleflight deduplication untuk scraper & jadwal rilis.

---

## Struktur Direktori

```text
app/src/main/java/com/example/
├── MainActivity.kt
├── data/
│   ├── AppDatabase.kt / SavedAnime.kt / HistoryAnime.kt / SavedAnimeDao.kt
│   ├── BaseAnimestreamScraper.kt / SamehadakuScraper.kt / AnichinScraper.kt / DonghubScraper.kt / MalScraper.kt
│   ├── cache/TtlMemoryCache.kt
│   └── stream/
│       ├── StreamResolver.kt / StreamValidator.kt / HeadlessStreamExtractor.kt / ResolvedStream.kt
│       ├── detector/ (ProtocolDetector, ContainerSniffer)
│       ├── extractor/ (HosterExtractor, BloggerExtractor, PackedHosterExtractor, GenericHtmlMediaExtractor, Registry)
│       ├── model/ (StreamCandidate, RequestPolicy, SubtitleTrack, StreamProtocol, ContainerFormat)
│       └── ranking/CandidateRanker.kt
├── playback/
│   ├── PlaybackController.kt
│   ├── PlayerTrackHelper.kt
│   ├── PlayerDeviceControlHelper.kt
│   ├── proxy/LocalStreamProxy.kt
│   └── router/PlaybackRouter.kt
└── ui/
    ├── AnimeViewModel.kt
    ├── PlayerManager.kt
    ├── VlcVideoPlayer.kt
    ├── PlaybackSession.kt / PlaybackErrorClassifier.kt
    ├── player/ (WebPlayerView, controls/VlcPlayerStage, PlayerControlsOverlay, PlayerSettingsDialog, PlayerStatusOverlays, ...)
    └── screens/ (HomeScreen, EpisodeScreen, ProfileScreen, ...)
```

---

## Pengujian & Build

Semua pengujian CI berjalan offline tanpa emulator atau kredensial eksternal:

```bash
# Jalankan unit test & Robolectric test offline
./gradlew :app:testDebugUnitTest

# Jalankan Android Lint
./gradlew :app:lintDebug

# Build Debug APK
./gradlew assembleDebug
```

> Pengujian scraper live (`ScraperLiveIntegrationTest`) ditandai `@Ignore` agar CI tidak gagal akibat blokir jaringan atau Cloudflare pada domain eksternal.

---

## Batasan yang Diketahui

- **Seleksi Resolusi HLS Adaptive pada LibVLC:** Berbeda dengan ExoPlayer `TrackSelectionParameters`, `LibVLC` 3.6.3 `MediaPlayer` Android tidak mengekspos selector resolusi varian HLS secara terpisah di UI player; pilihan kualitas tetap mengikuti negosiasi adaptif LibVLC dan pemilihan server mirror episode.
- **Ukuran APK:** `libvlc-all` menyertakan native `.so` untuk 4 ABI (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`), sehingga ukuran APK universal lebih besar dibanding APK berbasis Media3; gunakan ABI split atau Android App Bundle (`.aab`) untuk rilis Play Store.
