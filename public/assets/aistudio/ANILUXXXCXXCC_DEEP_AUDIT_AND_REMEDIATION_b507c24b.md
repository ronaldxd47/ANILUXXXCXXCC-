# ANILUXXXCXXCC / VIBESTREAM — Deep Technical Audit & Remediation Plan

**Dokumen:** audit statis + instruksi perbaikan untuk AI coding agent  
**Basis audit:** `ANILUXXXCXXCC--main (1).zip` yang diunggah pada percakapan ini  
**Tanggal snapshot di arsip:** 23 November 2026  
**Status audit:** `PARTIAL — STATIC REVIEW ONLY`  
**Status kesiapan produk:** `BELUM LAYAK DINYATAKAN RELEASE-READY`

> Dokumen ini menilai source yang benar-benar ada di ZIP. Ini bukan klaim bahwa aplikasi sudah berhasil dibangun, diuji pada emulator/perangkat, atau diuji terhadap semua server streaming. Tidak ada file aplikasi yang diubah dalam audit ini.

---

## 1. Ringkasan eksekutif

Snapshot ini sudah memiliki fondasi arsitektur yang lebih terpisah dibandingkan implementasi streaming yang hanya mengandalkan satu resolver. Komponen seperti `ProtocolDetector`, `ContainerSniffer`, `HosterExtractorRegistry`, `CandidateRanker`, `PlaybackRouter`, `PlaybackController`, serta test `PlaybackPipelineTest` merupakan arah yang benar.

Namun, **banyak kontrak antarkomponen belum benar-benar dijalankan sesuai desainnya**. Beberapa data pipeline hilang saat berpindah model, validasi terlalu mudah menganggap URL sebagai stream yang valid, dan beberapa fitur UI menyimpan preferensi yang tidak terlihat digunakan oleh runtime. Pipeline juga belum memiliki observability yang memadai untuk menjelaskan *mengapa* kandidat dipilih, *di tahap mana* stream gagal, atau *berapa lama* setiap tahap berlangsung.

### Temuan prioritas tertinggi

| Prioritas | Temuan | Dampak utama |
|---|---|---|
| P0 | Validator menyatakan hampir setiap respons 2xx non-HTML sebagai `Valid` | Kandidat tidak playable dapat lolos dan mendapat status tervalidasi |
| P0 | `ContainerSniffer` membaca indeks `bytes[188]` saat hanya mensyaratkan `size >= 188` | Crash pada sampel tepat 188 byte |
| P0 | `RequestPolicy` granular, tetapi hanya `manifestHeaders` yang dibawa ke player | Header segmen/key/subtitle hilang; header sensitif bisa salah scope |
| P0 | Cache validasi hanya menggunakan URL sebagai key | Hasil dari konteks header berbeda bisa saling mencemari |
| P1 | Direct URL non-HLS dipaksa menjadi MP4 | DASH/WebM/MKV/format tidak dikenal salah klasifikasi |
| P1 | Headless WebView dipanggil bila belum ada HLS tervalidasi, bukan bila belum ada kandidat playable | Latensi dan kerja jaringan tambahan yang tidak selalu perlu |
| P1 | `PlayerManager` menelan exception saat menyiapkan media source | Controller/UI berpotensi tidak menerima kegagalan yang sebenarnya |
| P1 | RTSP dan SmoothStreaming di-route ke ExoPlayer, tetapi dependensi modul Media3 terkait tidak tercantum | Klaim dukungan protokol tidak konsisten dengan dependency graph |
| P1 | Tes live scraping mengakses situs eksternal; CI tidak menjalankan test/lint | Hasil CI tidak membuktikan pipeline berfungsi |
| P1 | Penghapusan cache selalu mengembalikan `0 KB`; key bookmark lama dihapus tanpa migrasi yang terlihat | Status UI menyesatkan dan berpotensi menghilangkan data lama |
| P2 | Preferensi subtitle dan notifikasi belum terlihat terhubung ke fitur runtime | Pengaturan tampak aktif tetapi tidak berefek |
| P2 | `hardwareAccel` mengubah extension renderer mode, bukan hardware acceleration | Label/ekspektasi pengaturan tidak sesuai perilaku |
| P2 | Beberapa layar dan komponen sangat besar; testTag/semantics tidak merata | Sulit dirawat, diuji, dan diakses |
| P2 | `AGENTS.md` hanya mendefinisikan satu persona TechLead | Belum ada sistem multi-agent/orchestration yang sungguh dijalankan |

**Keputusan audit:** jangan melakukan rewrite total. Pertahankan fondasi yang sudah baik, tutup bug P0 terlebih dahulu, lalu perbaiki alur data, kegagalan playback, pengujian deterministik, dan konsistensi UI/UX secara bertahap.

---

## 2. Ruang lingkup dan batas audit

### Yang diperiksa

- Struktur project Android, Gradle catalog, manifest, network security config, workflow CI.
- `AGENTS.md` dan klaim arsitektur pada README.
- Pipeline scraper/repository/cache dan fallback jaringan.
- Stream extraction, protocol/container detection, validation, candidate ranking, routing.
- Header policy, model `StreamCandidate`/`ResolvedStream`, `PlaybackController`, `PlayerManager`, ExoPlayer dan WebView.
- Theme, navigasi, layar, player overlay, preferensi, persistence, test source.

### Yang belum diverifikasi

- Build APK dari environment Android/Gradle yang lengkap.
- Hasil seluruh unit test, instrumented test, lint, dependency scan, dan CI aktual.
- Playback end-to-end pada perangkat fisik untuk HLS, DASH, progressive, subtitle, rotasi layar, background/foreground, jaringan lambat, serta server yang memerlukan cookie/header.
- Ukuran APK, cold start, frame jank, memory peak, battery drain, thermal throttling, dan benchmark perangkat low-end.
- Ketersediaan/struktur terkini situs scraper eksternal.
- Pengalaman TalkBack, font scaling, landscape/tablet, dan visual runtime hasil screenshot.

### Batas eksekusi

Pada environment audit ini, Java 21 tersedia tetapi perintah `gradle` tidak tersedia dan `ANDROID_HOME`/`ANDROID_SDK_ROOT` tidak terisi. ZIP juga tidak membawa Gradle Wrapper. Karena itu **tidak ada build/test runtime yang diklaim berhasil atau gagal**; semua temuan kode di bawah adalah hasil pembacaan statis.

---

## 3. Peta arsitektur saat ini

### A. Data katalog / scraping

```text
Compose Screen
   ↓
AnimeViewModel
   ↓
AnimeRepository / ScheduleRepository
   ↓
MultiSourceAnimeRepository
   ├── SamehadakuScraper
   ├── AnichinScraper
   ├── DonghubScraper
   └── MAL/Jikan fallback
         ↓
BaseAnimestreamScraper
   ├── OkHttp + CookieJar
   ├── system DNS / DoH resolver
   ├── mirror/domain fallback
   └── optional WebView fallback
         ↓
HTML/JSON parser → domain model → cache → UI state
```

### B. Pipeline streaming

```text
EpisodeScreen
   ↓
ExoVideoPlayer / PlaybackController
   ↓
StreamResolver.resolveCandidates()
   ├── URL sanity + standard RequestPolicy
   ├── direct-extension candidate
   ├── static HTTP fetch + HosterExtractorRegistry
   │      ├── BloggerExtractor
   │      ├── PackedHosterExtractor
   │      └── GenericHtmlMediaExtractor
   ├── nested iframe (maksimal satu lapis pada static path)
   ├── HeadlessStreamExtractor (WebView dinamis, bersyarat)
   └── WEB_EMBED fallback candidate
         ↓
StreamValidator
   ├── HTTP Range probe
   ├── status/error classification
   ├── sample body ≤ 4 KB
   ├── ProtocolDetector
   └── ContainerSniffer
         ↓
CandidateRanker
         ↓
PlaybackRouter
   ├── Media3 / ExoPlayer → PlayerManager
   └── WebView Sandbox → WebPlayerView / HLS.js
         ↓
PlaybackController state + recovery + UI overlay
```

### C. Arsitektur target yang disarankan

```text
Playback Request
  → Input/URL Policy
  → Source Fetch (bounded, timeout, redirect policy)
  → Extractor Registry
  → Candidate Normalization
  → Canonical Deduplication (URL + request profile)
  → Protocol Detection
  → Evidence-based Validation
  → Container / Codec / Device Capability Assessment
  → Candidate Ranking (explainable)
  → Engine Routing
  → Player Preparation (typed result)
  → Playback Confirmation
  → Runtime Monitoring + bounded Recovery
  → Sanitized Diagnostics
```

**Penting:** `HTTP reachable`, `format identified`, `decoder-supported`, dan `playback confirmed` harus menjadi status berbeda. Jangan menyamakan respons HTTP 200/206 dengan bukti bahwa video dapat dimainkan.

---

## 4. Temuan teknis rinci

Severity:
- **Critical:** bisa menyebabkan crash, salah routing, kredensial salah scope, atau klaim validasi keliru.
- **High:** berdampak nyata pada keberhasilan playback, data, performa, atau kualitas release.
- **Medium:** ketidakkonsistenan fitur, maintainability, UX, atau observability.
- **Low:** perbaikan kosmetik/struktur yang tidak memblokir fungsi utama.

### 4.1 Stream validation dan container detection

#### [CRITICAL] Off-by-one pada deteksi MPEG-TS

**Lokasi:** `app/src/main/java/com/example/data/stream/detector/ContainerSniffer.kt:52-60`

Kode mengecek `bytes.size >= 188`, tetapi kemudian membaca `bytes[188]`. Array dengan panjang tepat 188 byte hanya memiliki indeks `0..187`. Ini dapat memicu `IndexOutOfBoundsException` pada jalur sniffing. Karena pemanggilan sniffing berada dalam validator, exception tersebut dapat masuk ke catch umum dan berakhir pada fallback berbasis ekstensi URL, sehingga bug bisa berubah menjadi klasifikasi palsu alih-alih terlihat jelas.

**Perbaikan wajib:**
1. Untuk memeriksa sync byte kedua pada offset 188, syarat minimum harus `bytes.size > 188` (minimal 189 byte).
2. Tambahkan test untuk panjang 0, 1, 187, 188, 189, 376 byte.
3. Uji data dengan sync byte pertama dan kedua benar, serta salah satu byte tidak `0x47`.
4. Jangan biarkan exception detektor dianggap sebagai validasi berhasil.

#### [CRITICAL] HTTP 2xx non-HTML dianggap valid walau bukan bukti media

**Lokasi:** `StreamValidator.kt:183-245`

Sesudah pengecekan HTML, respons 2xx yang bukan halaman HTML dibuat menjadi `ValidationResult.Valid` dengan confidence `0.95`, termasuk kemungkinan MIME kosong, body kosong, format tidak dikenal, atau respons tanpa bukti media yang cukup. Ini mengacaukan semantik `isValidated`.

**Perbaikan wajib:**
- Ganti model hasil validasi menjadi status eksplisit, misalnya:
  - `REACHABLE`: endpoint merespons.
  - `IDENTIFIED`: protocol/container dikenali dengan bukti.
  - `SUPPORTED`: format dan codec berada dalam kemampuan player/device yang dipilih.
  - `PLAYBACK_CONFIRMED`: player sudah mencapai state `READY` dan menghasilkan track/video yang masuk akal.
  - `INCONCLUSIVE`: probe gagal/terbatas; kandidat boleh dipertahankan dengan penalti, tetapi bukan `isValidated=true`.
  - `REJECTED`: bukti kuat bahwa kandidat tidak relevan/tidak dapat digunakan.
- Simpan HTTP status aktual, MIME, byte evidence, detector result, dan alasan pada object hasil.
- Respons 204/body kosong tidak boleh otomatis menjadi `Valid`.
- MIME `application/octet-stream` saja tidak cukup untuk mengklaim format video.
- Jangan menghapus kandidat yang hanya belum bisa diprobe; tandai sebagai `INCONCLUSIVE` dan biarkan ranking memutuskan dengan penalti.

#### [HIGH] Kegagalan probe dapat dikonversi menjadi `Valid` berdasarkan ekstensi

**Lokasi:** `StreamValidator.kt:247-295`

Catch jaringan membuat fallback `Valid` untuk ekstensi seperti `.m3u8`, `.mpd`, `.mp4`, `.webm`, atau `.mkv`. Ini bisa menjadi strategi toleransi untuk CDN yang menolak Range probe, tetapi statusnya tidak boleh sama dengan hasil validasi jaringan.

**Perbaikan:** keluarkan hasil `INCONCLUSIVE_EXTENSION_HINT`; `isValidated` tetap false. Ranking boleh memberi peluang kecil berdasar jenis URL, tetapi harus menjelaskan alasan dan menurunkan confidence. Tambahkan tes untuk timeout, DNS failure, TLS failure, HTTP 403, HTTP 416, dan range ignored.

#### [HIGH] Status HTTP yang disimpan selalu 200

**Lokasi:** `StreamValidator.kt:302-318`

Saat hasil `Valid`, `validateCandidate()` selalu mengisi `lastStatusCode = 200`, padahal respons bisa 206. Status aktual juga tidak disimpan dalam `ValidationResult.Valid`.

**Perbaikan:** tambahkan `statusCode` di `Valid` dan teruskan nilai sebenarnya ke candidate. Jangan normalisasi status sukses ke 200.

#### [HIGH] Cache validasi hanya memakai URL

**Lokasi:** `StreamValidator.kt:47-53, 89-93`

Key cache hanya `url`, padahal request dapat berbeda karena `Referer`, `Origin`, `Cookie`, `User-Agent`, Range, dan konteks host. Request yang ditolak tanpa cookie bisa menyimpan invalid result untuk request berikutnya yang memiliki cookie, atau sebaliknya.

**Perbaikan:** key cache dari kombinasi:
- URL canonical (hapus fragment, tetapi jangan membuang query token yang memengaruhi resource),
- metode/range probe,
- fingerprint header yang relevan dan disamarkan/di-hash (jangan menyimpan nilai rahasia sebagai key log),
- kebijakan redirect atau profile yang memengaruhi request.

Gunakan TTL berbasis monotonic clock (`SystemClock.elapsedRealtime()` atau `System.nanoTime()` sesuai layer). Bedakan TTL success, 404, rate-limit, dan inconclusive. Jangan cache hasil `INCONCLUSIVE` selama hasil valid.

#### [HIGH] Direct URL non-HLS dipaksa ke container MP4

**Lokasi:** `StreamResolver.kt:92-107`

Semua direct URL selain HLS langsung ditetapkan `MP4`. DASH, WebM, Matroska, MPEG-TS, format tidak dikenal, dan progressive non-MP4 bisa salah diberi container MP4. `validateCandidate()` hanya mengisi container bila nilai awal `UNKNOWN` (`StreamValidator.kt:305-308`), jadi hasil sniffing tidak dapat memperbaiki kesalahan yang sudah dipaksakan.

**Perbaikan:**
1. Awali container dengan `UNKNOWN`.
2. Protocol dan container adalah dua dimensi berbeda. HLS tidak otomatis selalu MPEG-TS; playlist bisa berisi fMP4/CMAF. DASH tidak otomatis selalu satu container.
3. Gunakan MIME + manifest + byte signature + URL sebagai evidence berjenjang.
4. Bila bukti belum cukup, pertahankan `UNKNOWN`, jangan menebak MP4.
5. Terapkan prinsip yang sama pada `HeadlessStreamExtractor` dan `StreamCandidate.fromResolvedStream()`.

### 4.2 Header policy dan keamanan request

#### [CRITICAL] RequestPolicy mengaku granular, tetapi kehilangan header per tahap

**Lokasi:**
- `stream/model/RequestPolicy.kt:7-34, 54-67`
- `stream/model/StreamCandidate.kt:82-95`
- `ui/PlayerManager.kt:362-375`

`RequestPolicy` menyediakan `manifestHeaders`, `segmentHeaders`, `keyHeaders`, dan `subtitleHeaders`, tetapi `toSafeHeaderMap()` hanya menggabungkan `manifestHeaders` dan header umum. `StreamCandidate.toResolvedStream()` lalu mengubah policy menjadi satu `Map<String,String>`. `PlayerManager` menggunakan map yang sama sebagai default request properties untuk semua request media.

**Dampak:** header khusus segment/key/subtitle hilang; cookie/referer bisa ikut terkirim ke resource/host yang seharusnya tidak menerimanya. Klaim bahwa policy sudah granular tidak benar pada jalur runtime ini.

**Perbaikan arsitektur:**
1. Jangan menurunkan `RequestPolicy` menjadi satu map generik sebelum player.
2. Simpan policy lengkap dalam objek konfigurasi request/player, bukan hanya `ResolvedStream.headers`.
3. Implementasikan `DataSource.Factory`/request interceptor yang memilih header berdasarkan tipe request dan origin tujuan.
4. Terapkan origin allowlist untuk credential-bearing headers: jangan kirim cookie atau authorization ke host berbeda hanya karena manifest merujuk ke segmen lain.
5. Subtitle harus memiliki policy sendiri.
6. Tulis test dengan manifest, segment, key, dan subtitle dari host berbeda. Assert setiap request hanya membawa header yang diizinkan.
7. Redaksi seluruh secret, signed query, dan URL lengkap pada log diagnostik.

#### [HIGH] Klasifikasi 401/403 terlalu percaya diri

**Lokasi:** `StreamValidator.kt:119-140`

Tidak adanya Referer/Origin/Cookie dipakai untuk menyimpulkan header tertentu dibutuhkan. Keberadaan header itu juga bukan bukti token kedaluwarsa. CDN, WAF, cookie kedaluwarsa, geo restriction, rate-limit, dan aturan origin dapat menghasilkan status serupa.

**Perbaikan:** namai hasil sebagai `FORBIDDEN_UNKNOWN` atau `FORBIDDEN_WAF_HINT` kecuali ada bukti yang cukup. Jangan menampilkan pesan “Referer diperlukan” sebagai fakta hanya dari header tidak ada. Pisahkan `evidence` dari `suggestedNextAction`.

#### [MEDIUM] HLS.js tidak dapat menerima semua header yang sama dengan ExoPlayer

**Lokasi:** `ui/player/WebPlayerView.kt:126-145`

`xhrSetup` mengecualikan `Referer`, `Origin`, `User-Agent`, dan `Host`; `xhr.withCredentials=false`. Browser mengelola header tertentu dan JavaScript tidak bebas mengatur semuanya. Cookie lintas origin dan CORS juga memiliki aturan browser sendiri. Karena itu README tidak boleh menjanjikan semua header “handoff presisi” ke WebView.

**Perbaikan:** dokumentasikan batas ini; gunakan cookie/session browser secara eksplisit dan aman; jangan menganggap `xhrSetup` setara dengan `DefaultHttpDataSource`. Uji berdasarkan konfigurasi server yang sah dan browser rules, bukan dengan memaksa header terlarang.

### 4.3 Resolving, extraction dan latency pipeline

#### [HIGH] Headless WebView dijalankan saat HLS belum valid, bukan saat tidak ada kandidat playable

**Lokasi:** `StreamResolver.kt:128-147`

Jika static resolver telah menemukan kandidat DASH/MP4/progressive yang valid tetapi belum ada HLS valid, kode tetap menjalankan `HeadlessStreamExtractor`. Ini dapat menambah waktu tunggu dan request yang tidak diperlukan.

**Perbaikan:** tentukan kriteria `usableDirectCandidate` berdasarkan protocol, status evidence, device support dan ranking. Jalankan dynamic WebView hanya saat static extraction tidak menghasilkan kandidat layak, atau sesuai policy per-host yang memang memerlukan rendering JavaScript. Tambahkan budget waktu per stage dan total deadline resolution.

#### [HIGH] Respons HTML dibaca tanpa batas ukuran

**Lokasi:** `StreamResolver.kt:180-206, 236-253`; `BaseAnimestreamScraper.kt:322-337`

`response.body?.string()` membaca seluruh body. Validator media sudah membatasi sample 4 KB, tetapi halaman HTML resolver/scraper belum memiliki batas byte yang eksplisit.

**Perbaikan:** periksa `Content-Length` bila ada, baca stream dengan cap terukur (misalnya konfigurasi maksimum HTML yang masuk akal), hentikan jika melebihi batas, dan catat `BODY_TOO_LARGE`. Buat batas ini configurable per kelas response. Jangan memproses body tak terbatas hanya karena server mengabaikan content length.

#### [MEDIUM] Nested iframe hanya satu tingkat dan tidak ada lifecycle traversal eksplisit

**Lokasi:** `StreamResolver.kt:216-229`

Static path membuka satu iframe nested saat daftar ekstraksi kosong. Itu sederhana, tetapi tidak ada kontrak traversal, max depth, cycle detection, origin policy, atau timeout spesifik per hop.

**Perbaikan:** buat `ExtractionContext` berisi `visitedUrls`, `depth`, `maxDepth`, `deadline`, `sourcePage`, `requestPolicy`, serta alasan stop. Batasi jumlah hop dan host origin; jangan membuat crawler tanpa batas.

#### [MEDIUM] WebView fallback diserialisasi namun biaya dan batas waktu global perlu eksplisit

**Lokasi:** `BaseAnimestreamScraper.kt:342-441`; `HeadlessStreamExtractor.kt`

Mutex dan cancellation handling adalah fondasi baik. Namun, pipeline perlu membedakan timeout fetch, timeout render, halaman kosong, blokir, dan cancellation. Jangan menambahkan retry WebView otomatis tanpa batas.

**Perbaikan:** timeout per host/hop, cleanup WebView pada semua jalur, batasi jumlah fallback, simpan hanya diagnostic non-sensitif, dan jangan mengubah kegagalan render menjadi `null` yang tak bisa dibedakan dari “tidak ada konten”.

### 4.4 Ranking, routing dan playback

#### [HIGH] CandidateRanker belum menggunakan sebagian besar metadata kandidat

**Lokasi:** `stream/ranking/CandidateRanker.kt:16-105`

`StreamCandidate` punya `QualityInfo`, `CodecInfo`, dan field lain, tetapi score terutama memakai protocol, isValidated, MIME, referer/user-agent dan direct flag. Kualitas/resolusi/bitrate/codec, source reliability, age/expiry, serta dukungan perangkat tidak berpengaruh langsung. `score > 0` juga membuang kandidat bernilai 0.

**Perbaikan:**
- Ranking harus punya preferensi eksplisit: stabilitas/playability, kompatibilitas device, resolusi yang diminta, bitrate/jaringan, format, freshness/token, dan fallback.
- `isValidated` diganti status evidence bertingkat.
- Kembalikan `RankedCandidate(score, reasons, penalties)`; jangan hanya angka.
- Tambahkan tes tabel untuk kombinasi HLS/DASH/progressive, unsupported codec, 720p/1080p, expired/inconclusive, dan WebView fallback.
- Jangan memberi skor bonus hanya karena Referer/User-Agent terisi; nilai apakah header itu benar-benar dibutuhkan dan benar konteksnya.
- Bedakan “terdeteksi 1080p” dari “dapat diputar 1080p”; label server bukan bukti resolusi aktual.

#### [HIGH] Routing StreamCandidate dan ResolvedStream tidak sepenuhnya konsisten

**Lokasi:** `playback/router/PlaybackRouter.kt:15-50`

`route(StreamCandidate)` mengecek protocol/container dan URL embed. `route(ResolvedStream)` hanya mengecek iframe/web embed lalu `isDirect`. Jika model dikonversi atau dipanggil melalui overload berbeda, hasil routing bisa berbeda.

**Perbaikan:** satu fungsi routing atas canonical `PlaybackDescriptor` yang mempertahankan protocol/container/directness/codec/engine capability. Semua caller harus melewati fungsi yang sama. Tambahkan property test bahwa `route(candidate) == route(candidate.toResolvedStream())` untuk semua kombinasi valid.

#### [HIGH] RTSP/SmoothStreaming dianggap didukung tanpa dependency module yang terlihat

**Lokasi:** `PlaybackRouter.kt:33-40`; `gradle/libs.versions.toml` bagian Media3

Router dan model protocol memasukkan RTSP/SmoothStreaming sebagai jalur EXO, sementara katalog dependency hanya menunjukkan `media3-exoplayer`, `media3-exoplayer-hls`, `media3-exoplayer-dash`, dan `media3-ui`. Modul RTSP/SmoothStreaming tidak tercantum.

**Perbaikan:** putuskan apakah protokol tersebut benar-benar produk requirement. Jika ya, tambahkan dependency resmi yang cocok dan tes build/playback; jika tidak, hapus klaim support dan route ke `UNSUPPORTED_PROTOCOL` dengan pesan yang benar. Jangan mengiklankan fitur yang tidak dibuktikan dependency/runtime.

#### [HIGH] PlayerManager menelan exception saat prepare

**Lokasi:** `ui/PlayerManager.kt:287-389`, terutama `386-388`

`prepareStream()` menangkap exception, hanya log, lalu kembali. Controller tidak menerima typed failure dari jalur ini. UI bisa terlihat buffering tanpa pesan error yang mencerminkan penyebab.

**Perbaikan:** `prepareStream`/`prepareCandidate` mengembalikan `Result<PreparedPlayback>` atau mengirim sealed event ke controller; error harus terhubung ke `PlaybackSession` dan UI. Jangan menyimpan error hanya di logcat.

#### [MEDIUM] Buffer policy berpotensi berat untuk perangkat terbatas

**Lokasi:** `ui/PlayerManager.kt:160-167`

Default buffer `15s` minimum, `50s` maksimum, startup `2.5s` dan rebuffer `5s`. Nilai tersebut belum terbukti salah, tetapi belum ada benchmark memory/start latency pada perangkat low-end. Jangan menyebut app ringan/cepat hanya berdasarkan konfigurasi.

**Perbaikan:** buat baseline pada perangkat sasaran; ukur startup, rebuffer, buffer memory, bitrate switching. Jadikan buffer policy berdasarkan data dan profil perangkat/jaringan, bukan sekadar menaikkan buffer.

#### [MEDIUM] Label akselerasi hardware tidak sesuai implementasi

**Lokasi:** `ui/PlayerManager.kt:169-174`; `PlaybackPreferencesRepository.kt:18-25`

Setting `hardwareAccel` mengubah `EXTENSION_RENDERER_MODE_ON/OFF`, yang mengatur extension renderers, bukan sakelar langsung untuk hardware acceleration decoder. Label “Akselerasi Hardware” menyesatkan.

**Perbaikan:** ubah label ke fungsi yang benar (misalnya opsi extension decoder bila memang dibutuhkan), atau hapus toggle dan gunakan kemampuan MediaCodec default. Ukur dampak dan jelaskan secara jujur.

#### [MEDIUM] Kualitas track dapat menyisakan pilihan lama

**Lokasi:** `ui/PlayerManager.kt:215-239`

Daftar kualitas hanya diperbarui saat `detectedHeights` tidak kosong. Jika stream berikutnya tidak mengirim height metadata, nilai dari stream lama berpotensi tertinggal.

**Perbaikan:** reset state ke `Auto` saat track berubah/stream baru; bedakan daftar track yang benar-benar tersedia dari preset label 360p/480p/720p/1080p; jangan map semua height ≥1000 ke 1080p jika stream 1440p/2160p.

### 4.5 Scraper, repository dan cache data

#### [HIGH] Search multi-source kehilangan hasil parsial ketika satu source lambat

**Lokasi:** `data/AnimeRepository.kt:120-145`

Tiga request dijalankan bersamaan, tetapi `withTimeoutOrNull(timeout) { awaitAll(d1,d2,d3) }` membungkus keseluruhan kumpulan. Ketika deadline habis, hasil yang sudah selesai dari source cepat berpotensi ikut hilang karena `awaitAll` belum mengembalikan seluruh daftar.

**Perbaikan:** deadline per source; kumpulkan hasil sukses yang sudah selesai, tandai source yang timeout/fail, lalu merge dan deduplicate. UI sebaiknya boleh menampilkan hasil parsial dengan penanda source.

#### [HIGH] CookieJar custom mengabaikan path/domain/expiry/secure

**Lokasi:** `data/BaseAnimestreamScraper.kt:182-199`

Cookie disimpan hanya per `url.host` dan dideduplikasi berdasarkan nama. Implementasi ini tidak menegakkan semantik cookie lengkap (`Domain`, `Path`, `Expires/Max-Age`, `Secure`, `HttpOnly`, `SameSite`). Cookie lama atau cookie untuk path lain pada host yang sama berpotensi terkirim lebih luas dari seharusnya.

**Perbaikan:** pakai implementasi CookieJar yang mematuhi aturan OkHttp atau implementasi persistence yang menyimpan dan mencocokkan atribut cookie secara lengkap. Jangan membuat cookie global per host.

#### [MEDIUM] Timeout/error scraper dikembalikan sebagai null/empty terlalu dini

**Lokasi:** `AnimeRepository.kt:147-207` dan fungsi timeout detail/episode

Banyak kegagalan dapat berubah menjadi `null` atau `emptyList`. UI sulit membedakan tidak ditemukan, offline, timeout, blocked, parser berubah, atau source disabled.

**Perbaikan:** gunakan `SourceFetchResult<T>` sealed type: `Success`, `Empty`, `Timeout`, `NetworkError`, `Blocked`, `ParseError`, `Cancelled`. Cancellation tetap dilempar dan tidak boleh menjadi error normal.

#### [MEDIUM] TTL cache menggunakan wall clock dan forceRefresh belum memaksa fetch baru

**Lokasi:** `data/cache/TtlMemoryCache.kt:26-75, 87-89`

- TTL menggunakan `System.currentTimeMillis()`, yang dapat berubah akibat koreksi jam sistem.
- `forceRefresh=true` melewati cache value, tetapi tetap bergabung ke `inFlight` lama pada baris 48-50.
- `clear()` hanya menghapus entries, bukan kebijakan in-flight request.

**Perbaikan:** gunakan monotonic clock untuk TTL. Definisikan semantik force refresh: buat generation/key yang berbeda atau batalkan/jadwalkan fetch baru sesuai policy. Dokumentasikan apakah `clear()` membiarkan in-flight fetch mengisi cache kembali; implementasikan behavior yang konsisten dan tes race conditions.

#### [MEDIUM] Penghapusan bookmark lama tidak memperlihatkan migrasi

**Lokasi:** `data/PlaybackPreferencesRepository.kt:60-64`

Saat repository dibuat, key SharedPreferences `bookmarks` dihapus langsung. Di source yang ditinjau, belum terlihat proses migrasi dari key tersebut ke Room sebelum penghapusan. Bila versi lama menyimpan bookmark di sana, ini berpotensi menghilangkan data pengguna saat update.

**Perbaikan:** telusuri versi aplikasi lama dan format key itu. Implementasikan migrasi idempotent: baca legacy → validasi/normalisasi → insert ke Room dalam transaction → verifikasi → baru hapus legacy key. Jika tidak pernah dipakai di release, dokumentasikan bukti itu sebelum menyatakan aman.

#### [MEDIUM] Playback progress menggunakan String.hashCode sebagai key

**Lokasi:** `data/PlaybackPreferencesRepository.kt:125-154`

`hashCode()` bukan identifier unik; collision dapat menimpa progress anime/episode yang berbeda.

**Perbaikan:** gunakan stable database ID atau SHA-256 atas canonical URL; simpan URL asli dan validasi kecocokan saat membaca data lama. Buat migrasi dari key hash lama.

#### [MEDIUM] Clear cache melaporkan sukses semu

**Lokasi:** `data/PlaybackPreferencesRepository.kt:170-188`

`clearAppCache()` menghapus seluruh `cacheDir` dan `externalCacheDir`, menelan exception, lalu selalu mengembalikan `"0 KB"`. UI tidak bisa tahu jumlah file yang dihapus atau kegagalan operasi. Penghapusan seluruh cache juga dapat mengganggu cache WebView/komponen lain saat aktif.

**Perbaikan:** hapus hanya direktori cache yang dimiliki aplikasi, ukur byte sebelum/sesudah, kembalikan `CacheClearResult(deletedBytes, failedPaths)`, dan blokir/koordinasikan operasi saat player/WebView masih aktif jika direktori yang dibersihkan dipakai.

#### [MEDIUM] Room schema dan migration belum siap untuk evolusi

**Lokasi:** `data/AppDatabase.kt:8-25`

Database version 1 dengan `exportSchema=false` dan tidak terlihat migration path. Perubahan entity di masa depan dapat membuat upgrade gagal jika tidak ada migration.

**Perbaikan:** aktifkan schema export, simpan schema JSON ke version control, buat migration eksplisit, dan test migration dari setiap versi yang pernah dirilis.

### 4.6 Keamanan dan privasi aplikasi

#### Hal yang sudah baik

- `AndroidManifest.xml:20-21` menetapkan `usesCleartextTraffic=false` dan `networkSecurityConfig`.
- `network_security_config.xml` hanya mempercayai system certificates; tidak terlihat trust terhadap user-installed CA.
- Tidak ditemukan `addJavascriptInterface()` pada jalur WebView yang diperiksa.
- `allowFileAccess=false` dan `allowContentAccess=false` pada WebView.
- Ada redaksi URL pada beberapa log dan bounded sample 4 KB di validator.

#### [MEDIUM] Backup enabled tanpa kebijakan eksplisit

**Lokasi:** `AndroidManifest.xml:13-15`; `res/xml/backup_rules.xml`; `res/xml/data_extraction_rules.xml`

`allowBackup=true`, tetapi file backup masih berupa template/sample dengan aturan belum dikustomisasi. Belum jelas apakah preferensi, riwayat, bookmark, atau state lain memang ingin dibackup.

**Perbaikan:** tentukan klasifikasi data dan kebijakan backup. Include hanya data yang memang layak dipulihkan; exclude credential/token/session/cache; tes backup dan restore. Jangan mematikan backup secara membabi buta bila ada data pengguna yang perlu dipertahankan.

#### [MEDIUM] WebView mixed content dan JavaScript perlu dibatasi per kebutuhan

**Lokasi:** `ui/player/WebPlayerView.kt:207-218, 230-241`

JavaScript dan DOM storage aktif (mungkin diperlukan oleh player), `mixedContentMode=COMPATIBILITY_MODE`, dan SOFTWARE layer dipakai. Scheme intent tertentu diblokir, tetapi tidak terlihat allowlist navigasi per host di snippet yang ditinjau.

**Perbaikan:** batasi navigasi ke origin yang diizinkan untuk konteks player; cegah top-level navigation yang tidak diharapkan; gunakan mixed content mode yang paling ketat yang masih memenuhi requirement teruji; nonaktifkan JavaScript/DOM storage di halaman yang tidak membutuhkannya; jaga file access tetap off; handle WebView renderer crash. Jangan gunakan WebView sebagai browser umum tanpa threat model.

#### [MEDIUM] HLS.js fallback remote CDN

**Lokasi:** `ui/player/WebPlayerView.kt:114-120`

Jika asset lokal tidak tersedia, script diambil dari CDN eksternal. Ini menambah ketergantungan jaringan pihak ketiga dan risiko supply-chain/runtime drift.

**Perbaikan:** bundel versi yang terpin dan audit checksum/license; hindari CDN fallback kecuali memang ada kebutuhan yang terdokumentasi dan mekanisme integritasnya jelas.

---

## 5. Audit UI/UX

**Metode:** pembacaan Compose source dan theme; bukan evaluasi screenshot runtime atau usability test dengan pengguna. Temuan visual yang disebut di sini adalah temuan desain/struktur source, bukan hasil pengukuran visual otomatis.

### 5.1 Kekuatan desain saat ini

- Theme gelap **Editorial Midnight Cinema** mempunyai identitas visual yang jelas dan palet aksen crimson/sky/amber/jade yang konsisten.
- Typeface Space Grotesk, Plus Jakarta Sans, dan JetBrains Mono memberi hierarki yang cukup kuat.
- Navigasi responsif sudah membedakan bottom navigation untuk layar kecil dan navigation rail untuk layar lebar (`MainActivity.kt`, `BrandNavigation.kt`).
- Fitur inti pengguna sudah tercermin di struktur layar: Home, Catalog, Search, Detail, Episode, Schedule, My List, Profile.
- Ada skeleton/state view, player controls overlay, error overlay, dan countdown autoplay.
- Pemisahan sebagian komponen UI ke `components/` dan `player/` sudah menjadi fondasi yang baik.

### 5.2 Kekurangan UI/UX yang terlihat di source

#### [HIGH] Status pipeline terlalu sederhana untuk troubleshooting pengguna

Saat stream gagal, pengguna perlu tahu apakah aplikasi sedang mengambil data episode, membaca iframe, menemukan kandidat, memeriksa format, menyiapkan player, atau buffering. Sekarang UI memiliki loading/error overlay, tetapi belum terlihat sistem status terstruktur yang membawa tahap pipeline dan alasan kegagalan secara konsisten.

**Desain yang disarankan:**
- `Memuat detail episode`
- `Mencari sumber video`
- `Memeriksa format stream`
- `Menyiapkan pemutar`
- `Menghubungkan video`
- `Buffering`
- `Siap diputar`

Jangan tampilkan 8 tahap sekaligus pada pengguna awam. Tampilkan satu status aktif dan progress/indikator sederhana. Beri detail teknis melalui panel “Diagnostik” yang dapat dibuka, bukan memenuhi layar utama.

#### [HIGH] Server selection tidak menjelaskan alasan pilihan

`EpisodeScreen` memilih server berdasar label `1080p`, `720p`, `HD`, `Max`, atau preferred token (`EpisodeScreen.kt:73-85`). Nama server tidak menjamin resolusi actual atau kualitas playback.

**Desain yang disarankan:** setiap server card menampilkan:
- Nama sumber/server.
- Label kualitas **berdasar metadata yang tersedia**, bukan tebakan dari nama.
- Status pemeriksaan: belum diperiksa / terjangkau / format dikenali / belum dapat dipastikan.
- Kecepatan awal atau kualitas stabil hanya setelah benar-benar diukur dari sesi.
- Penanda “Direkomendasikan” dengan alasan singkat seperti “format didukung dan hasil probe lebih kuat”.
- Tombol pilih server yang memiliki state selected/disabled/loading jelas.

Jangan menampilkan ping/bitrate palsu dari probe kecil.

#### [MEDIUM] Preferensi subtitle dan notifikasi tidak terhubung ke runtime

`subtitleStyle` dan `notifyUpdates` tersimpan dan dapat diubah di `ProfileScreen`, tetapi pencarian penggunaan di source hanya menemukan model/repository, ViewModel setter, dan UI Profile; belum ditemukan konsumen yang menerapkan style subtitle ke Media3 atau yang menjadwalkan notifikasi update.

**Perbaikan UX:**
- Jika fitur belum dibuat, ubah jadi disabled dengan label “Segera hadir” atau sembunyikan sampai berfungsi.
- Jika dibuat, integrasikan style ke `TrackSelection`/subtitle styling dan implementasikan notification permission + scheduler/channel yang jelas.
- Setiap setting harus punya efek nyata, state tersimpan, dan tes.

#### [MEDIUM] Pengaturan akselerasi hardware tidak akurat

Ubah nama dan deskripsi kontrol agar sesuai implementasi; atau hapus sampai fungsi teknis yang benar tersedia. Pengaturan tidak boleh membuat pengguna percaya bahwa hardware decoding dapat dimatikan/diaktifkan lewat flag yang sebenarnya memilih extension renderer.

#### [MEDIUM] Tema menerima parameter darkTheme tetapi selalu memakai dark palette

**Lokasi:** `ui/theme/Theme.kt:52-69`

`darkTheme` tersedia di signature tetapi tidak dipakai dalam pemilihan color scheme. Jika app memang dark-only, hilangkan parameter atau dokumentasikan; jika tidak, implementasikan light scheme. Jangan biarkan API tema memberi ilusi dukungan tema terang.

#### [MEDIUM] Lifecycle state collection

Banyak screen menggunakan `collectAsState()` (`MainActivity.kt`, `HomeScreen.kt`, `DetailScreen.kt`, `EpisodeScreen.kt`, dan screen lain). Untuk state yang bergantung lifecycle, gunakan `collectAsStateWithLifecycle()` agar collection berhenti/menyesuaikan saat UI tidak aktif.

#### [MEDIUM] Navigasi state kustom harus diuji atau diganti

`AGENTS.md` menyebut navigation stack, tetapi `MainActivity` membaca `activeScreen` dari ViewModel dan source menunjukkan state navigasi kustom. Dependency Navigation Compose tersedia, tetapi belum tampak dipakai di flow layar yang ditinjau. Bila tetap custom, pastikan back stack, deep link (jika ada), saved state/process death, duplicate destination, dan back navigation diuji. Jika kompleksitas bertambah, gunakan NavHost.

#### [MEDIUM] Komponen/screen terlalu besar

Ukuran file yang menonjol:
- `ProfileScreen.kt`: sekitar 864 baris.
- `PlayerControlsOverlay.kt`: sekitar 710 baris.
- `MediaCards.kt`: sekitar 635 baris.
- `DetailScreen.kt`: sekitar 534 baris.
- `PlayerManager.kt`: sekitar 610 baris.

File panjang bukan bug otomatis, tetapi meningkatkan coupling dan risiko perubahan. Pecah berdasarkan tanggung jawab: `ProfilePlaybackSettings`, `ProfileAccountSection`, `PlayerGestureLayer`, `PlayerQualitySelector`, `PlayerSubtitleControls`, `MediaPosterCard`, `MediaMetadataRow`, dan state holder/viewmodel khusus bila tepat.

#### [MEDIUM] Aksesibilitas/test semantics tidak merata

Source memakai `testTag` dan `contentDescription`, tetapi penyebarannya tidak sebanding dengan jumlah interaksi di beberapa layar panjang. Contoh: `ProfileScreen` hanya memiliki beberapa tag/description sementara banyak item pengaturan. `EpisodeScreen` juga memiliki tombol/picker dengan target minimum 44dp di salah satu area, padahal standar internal AGENTS.md meminta 48dp.

**Perbaikan:**
- Semua tombol ikon diberi semantic label yang menjelaskan aksi, bukan tampilan.
- Minimum target sentuh 48dp (atau spacing yang membuat area efektif setara).
- Tambahkan `testTag` stabil untuk elemen yang memang menjadi target UI test.
- Pastikan label/value/state untuk switch dan slider dibacakan TalkBack.
- Uji font scale besar, kontras, landscape, tablet, dan screen reader.

#### [LOW] Identitas nama project belum konsisten

Root project name masih `My Application`, package/namespace masih mengandung `com.example`/`com.aistudio...`, sementara README dan artifact memakai Vibestream. Ini tidak langsung merusak playback, tetapi membuat build metadata, dokumentasi, analytics, dan release branding terlihat belum final. Bersihkan hanya setelah keputusan applicationId/package resmi agar tidak memutus instalasi/update existing app.

### 5.3 Rekomendasi tata letak player

```text
┌─────────────────────────────────────────┐
│ ← Episode 08                 Server ▾    │
│                                         │
│               VIDEO                     │
│                                         │
│  [status singkat: Menyiapkan stream]     │
│                                         │
├─────────────────────────────────────────┤
│ Episode 08 • Judul Anime                 │
│ 00:32:10 ━━━━━━━━━●━━━━ 00:48:22        │
│                                         │
│ [−10s]       [PLAY]       [+10s]         │
│                                         │
│ Kualitas ▾   Subtitle ▾   Kecepatan ▾   │
│                                         │
│ Server: Auto · Format: HLS               │
│ [Diagnostik]                   [Next]     │
└─────────────────────────────────────────┘
```

Prinsipnya: video adalah fokus utama; kontrol utama memiliki hit area yang cukup; status tidak menutupi video terlalu lama; pilihan kualitas/subtitle/server berada pada tingkat sekunder; diagnosa teknis disembunyikan dalam panel terpisah.

---

## 6. Audit agent system dan engineering workflow

### Keadaan saat ini

`AGENTS.md` mendefinisikan satu role `TechLead` dan memuat aturan arsitektur/coding yang cukup lengkap. Dokumen tersebut **bukan implementasi sistem multi-agent**. Tidak ditemukan dari ZIP ini bukti runtime agent registry, task scheduler, tool permission engine, shared task context, delegation, peer-review engine, retry/timeout manager, evidence store, atau audit trail agent.

### Rekomendasi agent system

Jika Varelis ingin memakai banyak spesialis, mulai dari lima peran yang memiliki kontrak jelas; jangan menambah puluhan persona tanpa runtime:

| Role | Tanggung jawab | Batas perubahan |
|---|---|---|
| Ciel / Orchestrator | Pecah task, pilih spesialis, urutkan dependency, satukan laporan | Tidak mengklaim test tanpa output tool |
| Pipeline Engineer | Resolver, extractor, validator, ranking, routing | Tidak mengubah UI atau security policy tanpa review |
| Playback Engineer | Media3, player lifecycle, recovery, subtitle | Tidak mengubah scraper tanpa kontrak |
| Security Reviewer | Network policy, WebView, cookies, backup, logging | Review/read-only kecuali diberi izin eksplisit |
| UI/UX + Accessibility | Compose layout, states, interaction, semantics | Tidak mengubah playback data contract sendirian |
| QA/Verification | Test fixture, regression, device matrix, CI | Tidak menyatakan PASS jika test tidak dijalankan |

### Kontrak wajib untuk setiap task agent

Setiap task harus memiliki:
- `task_id`, objective, scope in/out, acceptance criteria.
- Input file/commit yang tepat dan baseline branch.
- Daftar file yang boleh diubah.
- Tool permission: read, edit, shell, network, commit, push dipisahkan.
- Output: ringkasan perubahan, file changed, bukti test, command yang dijalankan, error, risiko tersisa.
- Status per klaim: `FACT`, `HYPOTHESIS`, `ASSUMPTION`, `UNKNOWN`, `VERIFIED`.
- Reviewer yang berbeda untuk perubahan pipeline/security kritis.

### Workflow tim yang direkomendasikan

`Mission → Repository Discovery → Baseline Build/Test → Architecture Plan → Implementation Squad → Test Evidence → Independent Review → Security Review → Regression → Release Gate → Final Report`

Jangan menganggap role di prompt sebagai agen autonomous. Agen menjadi operasional ketika ada orchestrator, tool execution, permission boundaries, shared state, dan evidence log yang dapat diperiksa.

---

## 7. Rencana penyelesaian berurutan

### Phase 0 — Safety baseline dan reproducibility

**Tujuan:** semua perubahan dapat diukur, diulang, dan dibatalkan.

1. Buat branch `audit/remediation-baseline`; jangan force-push dan jangan menghapus data/branch.
2. Simpan checksum/source snapshot; catat commit awal.
3. Tambahkan Gradle Wrapper resmi yang cocok dengan versi Gradle project; jangan sekadar mengandalkan Gradle global agent.
4. Pastikan Android SDK/JDK terdeteksi pada CI dan local build environment.
5. Jalankan baseline build + tests + lint; simpan report sebagai artifact.
6. Catat semua baseline failures sebelum refactor.

**Acceptance:** developer/CI dapat menjalankan command yang sama dari wrapper; versi JDK/Gradle/SDK tercatat; baseline build/test report tersimpan.

### Phase 1 — Tutup bug P0 pada stream pipeline

1. Perbaiki off-by-one `ContainerSniffer`.
2. Pisahkan hasil `REACHABLE`, `IDENTIFIED`, `SUPPORTED`, `PLAYBACK_CONFIRMED`, `INCONCLUSIVE`, `REJECTED`.
3. Simpan status HTTP aktual pada hasil validasi.
4. Ubah cache key menjadi URL + request context fingerprint; TTL monotonic.
5. Ubah container direct candidate default ke `UNKNOWN`.
6. Jangan menandai probe timeout berbasis ekstensi sebagai validated.
7. Tambahkan unit test boundary dan HTTP fake response.

**Acceptance:** seluruh test boundary container, status HTTP, cache header context dan timeout pass. Tidak ada `isValidated=true` hanya berdasar ekstensi URL.

### Phase 2 — Perbaiki RequestPolicy dan pipeline request

1. Pertahankan objek `RequestPolicy` dari candidate sampai playback.
2. Buat policy per jenis resource/origin (manifest, segment, key, subtitle).
3. Implementasikan DataSource/request layer yang memilih header berdasarkan request context.
4. Scope cookie/authorization ke origin yang sesuai.
5. Tambahkan test menggunakan MockWebServer dengan host/endpoint berbeda untuk manifest, segment, key, subtitle.
6. Sanitasi diagnostic log dan redaksi token query.

**Acceptance:** tes membuktikan tidak ada header rahasia yang bocor antar-origin atau ke subtitle host; policy tidak hilang saat candidate → resolved → player.

### Phase 3 — Resolver + extractor jadi pipeline terukur

1. Tambahkan `ResolutionContext` dengan deadline global, per-stage timeout, visited URL, max iframe depth, max response bytes, cancellation token.
2. Tetapkan batas body untuk HTML/JSON; hentikan response oversized.
3. Deduplicate candidate berdasarkan URL canonical + policy fingerprint, bukan URL mentah saja.
4. Jalankan Headless WebView hanya jika static path belum menemukan candidate yang benar-benar layak.
5. Tambahkan extraction reason: `FOUND_DIRECT`, `FOUND_EMBED`, `NO_MEDIA`, `BLOCKED`, `TIMEOUT`, `PARSE_FAILURE`.
6. Jangan swallow exception tanpa kategori; cancellation harus tetap dipropagasi.
7. Buat parser fixture per provider dari HTML lokal yang disimpan sebagai test resources.

**Acceptance:** resolver mengembalikan kandidat + evidence + stage timing; test tidak membutuhkan internet; seluruh traversal punya batas.

### Phase 4 — Ranking, compatibility dan routing

1. Bentuk `PlaybackDescriptor` canonical dengan protocol, container, codec, MIME, quality, headers policy, evidence status, source, expiry.
2. Satukan overload `PlaybackRouter` agar semua input menghasilkan satu keputusan.
3. Tambahkan compatibility evaluator berbasis Media3 modules dan device codecs.
4. Ranking harus mengembalikan alasan terstruktur, bukan hanya score.
5. Terapkan user preference kualitas dan data saver sebagai policy yang diuji.
6. Verifikasi RTSP/SmoothStreaming; tambahkan module atau drop klaim support.
7. Simpan top N candidate dengan alasan fallback untuk troubleshooting.

**Acceptance:** property test routing candidate vs canonical descriptor konsisten; urutan kandidat reproducible; alasan ranking dapat dijelaskan.

### Phase 5 — Player lifecycle dan error propagation

1. Pisahkan player runtime adapter dari UI state.
2. `PlayerManager.prepare*` harus menghasilkan typed success/failure.
3. Semua `onPlayerError`, `onPlaybackStateChanged`, dan retry event mengalir ke `PlaybackController`.
4. Pertahankan generation guard untuk mencegah hasil sesi lama menimpa sesi baru.
5. Tetapkan batas retry/re-resolve/fallback per session dan hindari loop.
6. Uji pause/resume, activity lifecycle, app background/foreground, rotation, source switching, dan player release.
7. Reset available quality/track state tiap sesi.

**Acceptance:** setiap kegagalan yang disimulasikan menghasilkan state UI yang jelas; tidak ada sesi lama mengendalikan player setelah episode diganti.

### Phase 6 — Scraper dan repository reliability

1. Gunakan cookie handling sesuai RFC/OkHttp behavior.
2. Berikan timeout per source, bukan satu timeout yang membuang semua hasil pencarian.
3. Gunakan typed fetch result.
4. Beri max response bytes untuk semua HTML/JSON.
5. Tambahkan parser fixtures untuk semua scraper dan regression test.
6. Perbaiki `TtlMemoryCache` force refresh/clear/monotonic time.
7. Migrasikan bookmark lama sebelum menghapus key.
8. Ganti String.hashCode untuk progress IDs.
9. Perbaiki `clearAppCache()` agar hasilnya akurat dan hanya menghapus cache milik aplikasi.
10. Tambahkan Room schema export + migration tests.

**Acceptance:** source yang timeout tidak menghilangkan hasil source lain; data lama dipertahankan; hasil clear cache sesuai jumlah aktual; migration test pass.

### Phase 7 — UI/UX Pipeline dan product settings

1. Buat satu `PlaybackUiState` dengan tahap loading terstruktur.
2. Tampilkan satu status yang sedang berjalan; jangan expose log teknis sebagai default.
3. Buat server list yang membedakan metadata kualitas dan hasil uji.
4. Tambahkan detail “Kenapa server ini dipilih?” dari ranking evidence.
5. Sambungkan `subtitleStyle` ke player atau tandai belum tersedia.
6. Sambungkan `notifyUpdates` ke notification flow atau sembunyikan/disabled.
7. Ganti label `hardwareAccel` atau hapus toggle.
8. Perbaiki theme dark/light contract.
9. Refactor screen dan overlay yang terlalu panjang berdasarkan fungsi.
10. Audit touch target, TalkBack semantics, font scaling, contrast, landscape/tablet, dan lifecycle-aware state collection.

**Acceptance:** tidak ada setting yang tampak aktif tanpa efek; state loading/error/empty/success dapat dibedakan; semua interaksi kritis accessible dan punya UI test.

### Phase 8 — CI, quality gates dan release readiness

CI minimal harus menjalankan:

```bash
./gradlew --version
./gradlew clean
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
./gradlew :app:lintDebug
```

Tahap tambahan yang direkomendasikan:
- Upload unit-test XML/HTML dan lint report.
- Run parser fixture dan playback pipeline tests offline.
- Dependency vulnerability/license scan.
- Secret scan pada repository.
- APK artifact upload + checksum.
- Release build/signing terpisah dari debug keystore.
- UI tests/emulator matrix untuk perangkat kecil dan tablet pada workflow terpisah.

**Catatan versi:** pada snapshot ini AGP `9.1.1`, Kotlin plugin `2.2.10`, dan workflow Gradle `9.3.1` terlihat selaras dengan metadata kompatibilitas resmi Android Gradle Plugin 9.1.1. Jangan melakukan downgrade/upgrade versi ini tanpa alasan hasil build/test. Masalah build reproducibility yang terlihat adalah tidak adanya Gradle Wrapper di ZIP, bukan mismatch versi tersebut.

**Acceptance:** CI tidak hanya membangun APK, tetapi juga menjalankan test/lint dan menyimpan report. Pull request gagal bila quality gate gagal.

---

## 8. Test matrix wajib

| Area | Test case | Hasil yang diharapkan |
|---|---|---|
| ContainerSniffer | byte length 0/1/187/188/189/376 | Tidak crash; hasil sesuai bukti |
| ContainerSniffer | MP4/WebM/MKV/TS/FMP4 signature | Container terdeteksi atau UNKNOWN tanpa tebakan |
| Validator | 200 + video MIME + body evidence | Reachable/identified sesuai evidence |
| Validator | 200 + HTML challenge | Rejected sebagai HTML, bukan media |
| Validator | 204 / body kosong | Tidak dianggap playable |
| Validator | 206 Partial Content | Status 206 dipertahankan |
| Validator | timeout/DNS/TLS failure + .m3u8 | Inconclusive, bukan validated |
| Cache | URL sama, cookie/header berbeda | Cache entry tidak tertukar |
| RequestPolicy | manifest/segment/key/subtitle host berbeda | Header scope benar per request |
| Resolver | static HLS/DASH/progressive candidate sudah layak | Tidak memanggil Headless WebView tanpa alasan |
| Resolver | nested iframe cycle / max depth | Berhenti sesuai batas |
| Resolver | HTML oversized | Terhenti dengan reason BODY_TOO_LARGE |
| Ranking | quality, codec, device support, evidence | Urutan + alasan dapat diuji |
| Router | candidate vs canonical model | Engine decision konsisten |
| Player | prepare exception | Controller menerima typed failure dan UI menampilkan error |
| Player | ganti episode saat resolver berjalan | hasil sesi lama diabaikan |
| Scraper | satu source timeout, dua source berhasil | hasil parsial tetap muncul |
| Scraper | parser provider fixtures | Hasil deterministik tanpa internet |
| Cookie | path/domain/expiry/secure mismatch | Cookie tidak dikirim ke request yang salah |
| Cache | forceRefresh dan clear saat inFlight | Semantik konsisten dan race teruji |
| Data migration | legacy bookmarks/progress | data tidak hilang dan migrasi idempotent |
| UI | loading/error/empty/success | state benar dan tidak ambigu |
| UI | TalkBack/font scale/48dp | kontrol dapat ditemukan/digunakan |

---

## 9. Logging, diagnostics dan observability

Setiap pipeline run perlu memiliki `resolutionId`/`playbackSessionId` yang stabil selama satu percobaan. Log harus berupa event terstruktur dan tidak membocorkan token.

Contoh event:

```text
RESOLUTION_STARTED
SOURCE_PAGE_FETCHED
EXTRACTOR_STARTED
CANDIDATE_DISCOVERED
CANDIDATE_DEDUPED
PROTOCOL_IDENTIFIED
PROBE_COMPLETED
CANDIDATE_RANKED
ENGINE_SELECTED
PLAYER_PREPARE_STARTED
PLAYER_READY
PLAYBACK_FAILED
FALLBACK_STARTED
RESOLUTION_FINISHED
```

Field minimal:
- session ID acak non-identifying,
- stage name dan durasi,
- provider/source label,
- protocol/container/MIME,
- sanitized host (hindari path/query sensitif),
- response code jika ada,
- evidence status,
- failure category,
- candidate rank + reason.

Jangan simpan cookie, authorization, query token, signed URL lengkap, atau body response mentah pada log produksi. Diagnostic bundle yang dibagikan pengguna harus consent-based dan disanitasi.

---

## 10. Definition of Done untuk AI coding agent

Agent **tidak boleh menyatakan pekerjaan selesai** hanya karena file berhasil diedit. Semua syarat berikut wajib:

1. Membaca repository aktual dan membandingkan baseline; tidak berasumsi dari dokumen lama.
2. Memastikan perubahan tidak merusak API/contract di caller lain.
3. Membuat test reproduksi untuk bug yang diperbaiki.
4. Menjalankan build/test/lint yang tersedia dan menuliskan command beserta hasil aktual.
5. Jika tool/environment tidak tersedia, status wajib `UNVERIFIED/BLOCKED`, bukan `PASS`.
6. Menyertakan daftar file berubah, ringkasan alasan, risiko, dan rollback plan.
7. Perubahan security/header/backup memerlukan review independen.
8. Tidak force-push, tidak menghapus branch, tidak mengganti applicationId, tidak menghapus data pengguna tanpa approval.
9. Tidak menambahkan agent persona baru tanpa task contract dan runtime yang benar-benar dipakai.
10. Final report harus memberi status `PASS`, `PARTIAL`, `FAILED`, `BLOCKED`, atau `UNVERIFIED` berdasarkan bukti.

### Format laporan final agent

```text
[STATUS]
PARTIAL / PASS / FAILED / BLOCKED / UNVERIFIED

[CHANGES]
- file:
- perubahan:
- alasan:

[VERIFICATION]
- command:
- result:
- artifact/report:

[REGRESSION RISK]
- risk:
- mitigation:

[NOT VERIFIED]
- item yang tidak sempat/tidak bisa diuji:

[NEXT BLOCKERS]
- blocker:
- owner:
```

---

## 11. Ringkasan keputusan

**Yang harus dipertahankan:** modular extractor registry, state controller, generation guard, repository abstraction, cache/in-flight concept, dark visual identity, responsive nav, dan bounded 4 KB media sample.

**Yang harus diperbaiki dahulu:** validasi yang terlalu optimistis, deteksi container, request header policy, cache key, error propagation player, dan build/test pipeline.

**Yang perlu dirapikan setelahnya:** scraper result typing, cookie semantics, cache/data migration, preference wiring, accessibility/test tags, component size, dan observability.

**Yang belum boleh diklaim:** multi-agent runtime yang sudah aktif, dukungan semua protokol, kualitas otomatis 1080p, header handoff identik antara ExoPlayer dan WebView, app ringan/cepat pada perangkat target, atau release-ready.

**Urutan rekomendasi:** Phase 0 → Phase 1 → Phase 2 → Phase 3 → Phase 4 → Phase 5 → Phase 6 → Phase 7 → Phase 8. Jangan memulai redesign visual besar sebelum kontrak pipeline dan state player stabil; sebaliknya, jangan menunda perbaikan status UI karena pengguna perlu memahami apa yang sedang dilakukan aplikasi.

---

## 12. Referensi resmi yang perlu dipakai saat implementasi

- Android Gradle Plugin 9.1.1 release notes: https://developer.android.com/build/releases/gradle-plugin#9-1-1
- Android Gradle Plugin / Gradle compatibility: https://developer.android.com/build/releases/about-agp#compatibility
- Gradle 9.3.1 release notes: https://docs.gradle.org/9.3.1/release-notes.html
- Android backup guidance: https://developer.android.com/guide/topics/data/autobackup
- Android WebView security guidance: https://developer.android.com/privacy-and-security/risks/webview-unsafe-uri-loading
- Android lifecycle-aware collection: https://developer.android.com/topic/libraries/architecture/lifecycle
- Android Media3 documentation: https://developer.android.com/media/media3

Selalu cek ulang dokumentasi resmi untuk versi dependency yang benar-benar dipakai sebelum melakukan perubahan versi atau API.
