# Vibestream — Anime & Donghua untuk Android

Aplikasi Android berbasis Kotlin dan Jetpack Compose untuk menjelajah anime/donghua, menyimpan daftar tontonan, dan memutar video dari sumber yang tersedia. Antarmuka menggunakan Material 3 dengan tema **Editorial Midnight Cinema**.

> **Status penting:** README ini mendokumentasikan kondisi dan batasan proyek. Perubahan pada README **tidak memperbaiki bug, loop pemuatan, waktu tunggu, kompatibilitas hoster, atau ukuran APK**. Ketersediaan sumber eksternal dapat berubah sewaktu-waktu dan aplikasi tidak menjamin setiap episode atau server dapat diputar.

## Fitur dan komponen

- **UI:** Kotlin, Jetpack Compose, Material 3, layar Home, Detail, Episode, Schedule, Catalog, Search, My List, dan Profile.
- **Data lokal:** Room untuk data tersimpan/riwayat dan repository preferensi pemutaran.
- **Sumber anime:** scraper untuk Samehadaku, Anichin, Donghub, serta metadata MAL/Jikan.
- **Pencarian stream:** resolver dan extractor hoster untuk menemukan kandidat video; validasi dan pemeringkatan kandidat dilakukan sebelum pemutaran.
- **Pemutaran:** LibVLC untuk media direct; WebView tersedia sebagai fallback untuk halaman embed yang didukung.
- **Cache:** cache TTL dengan deduplikasi request yang sedang berjalan.

## Struktur proyek

```text
app/src/main/java/com/example/
├── MainActivity.kt
├── data/
│   ├── AnimeRepository.kt / ScheduleRepository.kt
│   ├── SavedAnimeRepository.kt / PlaybackPreferencesRepository.kt
│   ├── AppDatabase.kt / SavedAnimeDao.kt
│   ├── *Scraper.kt
│   ├── cache/TtlMemoryCache.kt
│   └── stream/
│       ├── StreamResolver.kt / StreamValidator.kt / HeadlessStreamExtractor.kt
│       ├── detector/          # Deteksi protokol dan container
│       ├── extractor/         # Plugin extractor hoster
│       ├── model/             # Kandidat dan kebijakan request
│       └── ranking/           # Pemeringkatan kandidat
├── playback/
│   ├── PlaybackController.kt / VlcBackend.kt
│   ├── router/PlaybackRouter.kt
│   └── proxy/LocalStreamProxy.kt
└── ui/
    ├── AnimeViewModel.kt / PlayerManager.kt / VlcVideoPlayer.kt
    ├── player/                # WebView, stage, dan kontrol pemutar
    └── screens/               # Layar aplikasi
```

## Menyiapkan build

### Persyaratan

- Android Studio dengan dukungan Android Gradle Plugin yang digunakan proyek.
- JDK yang kompatibel dengan Gradle wrapper proyek.
- Android SDK untuk `compileSdk 36`.
- Perangkat/emulator Android API 24 atau lebih baru untuk menjalankan aplikasi.

### Build dan pemeriksaan

```bash
# Unit test dan Robolectric
./gradlew :app:testDebugUnitTest

# Android lint
./gradlew :app:lintDebug

# APK debug
./gradlew :app:assembleDebug
```

APK debug biasanya tersedia di `app/build/outputs/apk/debug/`. Untuk build release, siapkan konfigurasi signing yang valid terlebih dahulu; jangan commit keystore atau password ke repository.

## Batasan dan troubleshooting

### Pemuatan lama atau berulang

Resolusi stream bergantung pada situs sumber, koneksi internet, redirect, halaman embed, dan hoster pihak ketiga. Situs dapat lambat, sedang tidak tersedia, mengubah format, atau menerapkan proteksi otomatis. Akibatnya, pencarian kandidat dan fallback dapat memerlukan waktu atau gagal. Cache hanya membantu request yang dapat digunakan kembali; cache tidak membuat server eksternal menjadi lebih cepat.

Jika pemuatan berulang atau terlalu lama:

1. Coba jaringan lain dan ulangi episode yang sama.
2. Pilih server/sumber lain jika tersedia.
3. Periksa apakah masalah terjadi pada satu episode, satu sumber, atau semua sumber.
4. Catat tahap terakhir yang terlihat (misalnya mencari server, validasi stream, atau membuka pemutar) dan sertakan log yang sudah disensor saat melaporkan masalah.
5. Jangan mengulang tap berkali-kali saat request masih berlangsung; hal itu dapat menambah request dan membuat gejala tampak seperti loop.

### Video tidak otomatis ditemukan atau diputar

Pemilihan otomatis hanya dapat bekerja jika sumber menghasilkan URL media/embed yang dikenali dan hoster mengizinkan akses. Tidak semua link dapat diekstrak atau diputar langsung. Beberapa hoster memerlukan halaman embed, header/cookie, atau alur yang tidak kompatibel dengan pemutar native. Gunakan pilihan server atau fallback yang disediakan aplikasi bila ada. Hindari menganggap sebuah URL valid hanya berdasarkan ekstensi; keputusan akhir perlu diuji pada perangkat dan sumber terkait.

### Ukuran APK besar

Dependensi LibVLC membawa pustaka native untuk beberapa ABI, sehingga APK universal dapat berukuran besar. Build debug juga tidak merepresentasikan ukuran distribusi akhir. Untuk mengecilkan unduhan, langkah yang dapat dievaluasi berikutnya adalah menghasilkan APK terpisah per ABI atau Android App Bundle, lalu mengukur ukuran artefak release. Menghapus ABI atau mengganti engine pemutar adalah perubahan build/kode dan **belum dilakukan oleh perubahan dokumentasi ini**.

## Prioritas investigasi teknis

Dokumentasi ini mencatat urutan investigasi yang disarankan; item di bawah bukan klaim bahwa perbaikannya sudah diterapkan:

1. Tambahkan batas waktu per tahap resolver dan tampilkan status/tahap yang sedang berjalan agar pemuatan tidak tampak tanpa akhir.
2. Pastikan retry/fallback memiliki batas percobaan, jeda, dan pencegahan request ganda untuk satu episode.
3. Tambahkan diagnostik terstruktur untuk durasi request, jumlah kandidat, alasan kandidat ditolak, dan backend yang dipilih; sensor token, cookie, dan URL bertanda tangan.
4. Ukur APK release per ABI sebelum mengubah dependency atau backend.
5. Pertahankan test offline untuk state machine playback dan resolver; uji sumber live secara terpisah karena bergantung pada layanan eksternal.

## Pelaporan bug

Sertakan versi aplikasi/commit, model perangkat dan versi Android, nama sumber/hoster, langkah reproduksi, apakah masalah konsisten, serta tahap pemuatan terakhir. Hapus atau sensor token, cookie, URL bertanda tangan, dan informasi akun dari screenshot maupun log. Jangan menyertakan data pribadi.

## Catatan sumber dan penggunaan

Aplikasi ini mengakses layanan/situs pihak ketiga yang ketersediaan dan ketentuannya dapat berubah. Gunakan aplikasi sesuai hukum dan ketentuan yang berlaku di wilayah Anda. Proyek ini tidak menyatakan afiliasi dengan situs sumber atau pemegang hak cipta.
