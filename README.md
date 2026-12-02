# NIMEKO — Anime & Donghua Streaming App (Android / Kotlin Compose)

Aplikasi streaming Anime & Donghua berbasis Kotlin dan Jetpack Compose dengan tema Material 3 **Editorial Midnight Cinema**, menggunakan **VideoLAN LibVLC** untuk pemutaran media direct dan **WebView Sandbox** untuk halaman iframe/embed provider.

---

## Arsitektur Utama

- **UI & Navigasi:** Jetpack Compose + Material 3 (`VlcVideoPlayer`, `VlcPlayerStage`, `HomeScreen` berbasis `LazyColumn`, `EpisodeScreen`, `DetailScreen`, `ScheduleScreen`, `CatalogScreen`, `SearchScreen`, `MyListScreen`, `ProfileScreen`) dengan dukungan edge-to-edge `WindowInsets` dan lifecycle-aware state (`collectAsStateWithLifecycle`).
- **Stream Resolution & Validation Pipeline:**
  - `HosterExtractorRegistry` (`BloggerExtractor`, `PackedHosterExtractor`, `GenericHtmlMediaExtractor`, serta unescape JSON `VIDEO_CONFIG` / `admin-ajax.php` & `atob(...)` di `ExtractorUtils`).
  - `StreamResolver` dengan `ResolutionContext` (pelacakan redirect cycle, batas kedalaman iframe `MAX_IFRAME_DEPTH = 4`, batas baca bodi 3 MB, dan alasan skip terstruktur).
  - `StreamValidator` memisahkan `StreamProtocol` dan `ContainerFormat`, memeriksa hingga 4 KB media signature di `ContainerSniffer`, menolak respons HTML challenge/Cloudflare, JSON/API, body kosong, HTTP 204, MIME non-media tanpa magic bytes, dan redirect login/error, serta mengisolasi TTL cache monotonic per konteks `RequestPolicy` + `RequestStage` tanpa men-cache HTTP 401/403 secara universal.
- **Direct Media Engine (LibVLC) & Playback State Machine:**
  - `PlaybackController` menggunakan state machine eksplisit (`IDLE`, `RESOLVING`, `VALIDATING`, `PREPARING_PLAYER`, `READY`, `BUFFERING`, `RECOVERING`, `FALLBACK_WEB`, `FATAL`), melacak `triedCandidateUrls` (maksimum 1 percobaan per kandidat, 1 re-resolve, 1 retry SW decoder, dan 1 fallback WebView), serta membatalkan pekerjaan lama via generation guard.
  - Dependency resmi `org.videolan.android:libvlc-all:3.6.3` (lisensi **LGPL-2.1**; ABI yang dibundel: `armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`).
  - `PlayerManager` mengembalikan `PreparedPlaybackResult` bertipe, menghormati pengaturan `graphicsProfile` / `hardwareAccel` / `dataSaver` (`network-caching` adaptif), `subtitleStyle`, dan mendeteksi kasus *black screen* (`vout == 0` atau *audio-only*).
- **Header Isolation & Local Stream Proxy:**
  - `LocalStreamProxy` (HTTP loopback `127.0.0.1` dengan token sesi per-jalankan, validasi anti-SSRF pada redirect hop, cookie jar per-host, forwarding `Range`, dan penulisan ulang playlist HLS `#EXTM3U`) menerapkan `RequestPolicy.headersForStage(...)` agar `Cookie`/`Authorization`/`Origin` hanya dikirim ke host asal yang diizinkan.
- **Persistence, Caching & Keamanan:**
  - `Room` (`AppDatabase` versi 2 dengan `MIGRATION_1_2`) + `LocalUserLibraryRepository` untuk bookmark & riwayat tontonan.
  - `LocalPreferencesRepository` untuk profil lokal (`akun@nimeko.local`), preferensi pemutaran, resume progress episode (kunci SHA-256 + migrasi aman key lama), dan pembersihan cache terukur (`CacheClearResult`).
  - `MultiSourceAnimeRepository` & `MultiSourceScheduleRepository` dengan `TtlMemoryCache` (clock monotonic `System.nanoTime()`), singleflight deduplication, dan isolasi timeout independen per sumber (`SourceFetchResult`).
  - `android:usesCleartextTraffic="false"` serta aturan backup eksplisit di `backup_rules.xml` & `data_extraction_rules.xml`.

---

## Ukuran APK & Catatan Distribusi Native LibVLC

- Baseline `app-debug.apk`: **~209 MB** (mayoritas berasal dari 4 ABI native `.so` `libvlc-all`: `x86_64` ~57.8 MB, `arm64-v8a` ~52.1 MB, `x86` ~47.9 MB, `armeabi-v7a` ~39.3 MB).
- Pembersihan aset duplikat (`img_app_icon_1781148460415.png`, ~591 KB), pemindahan ikon ke `drawable-nodpi`, penonaktifan dependency tak terpakai (`firebase-bom`, `retrofit`, `moshi`, `logging-interceptor`), serta pengaktifan R8 `isMinifyEnabled = true` + `isShrinkResources = true` pada build `release` mengurangi ukuran DEX & resource.
- Untuk rilis produksi di Google Play, disarankan membangun **Android App Bundle (`.aab`)** agar Play Delivery hanya mengirimkan native `.so` sesuai ABI perangkat (~40–58 MB per perangkat).

### Pemberitahuan Lisensi LibVLC
Aplikasi ini menggunakan **VideoLAN LibVLC for Android** (`org.videolan.android:libvlc-all:3.6.3`) yang dilisensikan di bawah **GNU Lesser General Public License v2.1 (LGPL-2.1)**.

---

## Pengujian & Build

Semua pengujian CI berjalan 100% offline tanpa emulator atau kredensial eksternal:

```bash
# Jalankan unit test & Robolectric test offline
gradle :app:testDebugUnitTest

# Jalankan Android Lint
gradle :app:lintDebug

# Build Debug APK
gradle assembleDebug
```

> Catatan: Pengujian scraper live (`ScraperLiveIntegrationTest`) ditandai `@Ignore` agar CI tetap deterministik tanpa bergantung pada jaringan/Cloudflare domain eksternal.

---

## Pelaporan Bug (Issue Template)

Saat melaporkan kendala pemutaran, sertakan:
1. Model perangkat & versi Android
2. Judul anime/donghua, nomor episode, dan sumber/server yang dipilih
3. Pengaturan aktif (`Profil Grafik`, `Akselerasi Hardware`, `Hemat Kuota`)
4. Ringkasan dari **Detail Diagnostik** di overlay error (jangan bagikan token/cookie mentah)

---

## Batasan yang Diketahui

- **Seleksi Resolusi HLS Adaptive pada LibVLC:** `LibVLC` 3.6.3 `MediaPlayer` Android melakukan negosiasi bitrate adaptif secara internal dan tidak mengekspos selector varian resolusi `.m3u8` secara terpisah di API track; preferensi kualitas bawaan tetap memengaruhi pemilihan server & kandidat stream terbaik.
- **Header Khusus pada WebView Fallback:** Saat fallback ke `WebPlayerView`, Chromium WebView & `hls.js` tidak dapat menyuntikkan header arbitrer terproteksi (`Cookie`/`Authorization`) pada setiap sub-request XHR cross-origin seperti `LocalStreamProxy`.
