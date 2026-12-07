# Sticker Maker — com.hozinking.stickermaker

[![Build debug APK](https://github.com/hozin-king/sticker-maker/actions/workflows/build.yml/badge.svg)](https://github.com/hozin-king/sticker-maker/actions/workflows/build.yml)

Repo: https://github.com/hozin-king/sticker-maker

Aplikasi Android pembuat paket stiker WhatsApp (statis), dengan import
resmi lewat content provider + intent `ENABLE_STICKER_PACK`.

Kelanjutan langsung dari analisis REA WhatsApp 2.26.47.82
(`~/workspace/whatsapp-apk/REA-STICKER-SOUND.md`).

## Status build — GitHub Actions

APK dibangun oleh GitHub Actions, bukan lagi build manual lokal:
workflow [`.github/workflows/build.yml`](.github/workflows/build.yml)
menjalankan `./gradlew assembleDebug` di `ubuntu-latest` (JDK 17,
Android platform 35 + build-tools 35.0.0) setiap push ke `main`
dan bisa dipicu manual (`workflow_dispatch`). APK hasil build
diunggah sebagai artifact bernama `app-debug`
(`app/build/outputs/apk/debug/app-debug.apk`).

Cara ambil APK: buka tab **Actions** di repo → pilih run terbaru
yang hijau → unduh artifact **app-debug**.

Alasan pindah ke Actions: APK debug hasil build manual lokal
(`build-manual/build.sh`: aapt2 → kotlinc/javac → d8 → zipalign →
apksigner) dilaporkan **crash di HP** pada 2026-12-07. Pemeriksaan
statis APK manual itu tidak menemukan cacat yang jelas —
`apksigner verify` lolos (v2 + v3), `classes.dex` 5,4 MB berisi
`MainActivity`, `StickerContentProvider`, `PackStore`,
`ImageUtils`, `AppCompatActivity` dan `RecyclerView`, `resources.arsc`
dan layout lengkap — jadi penyebab crash belum terbukti tanpa
logcat. Build Gradle resmi dari Actions menghilangkan satu
variabel besar (perbedaan toolchain manual vs AGP), dan APK
hasilnya perlu diuji install/jalan di HP sebelum dinyatakan
beres.

## Cara build lokal

Butuh Android SDK (platform 35 + build-tools 35.0.0) dan JDK 17+.

```bash
export ANDROID_HOME=$HOME/tools/android-sdk   # atau isi local.properties
./gradlew assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

Kalau Gradle daemon diblokir sandbox (seperti di mesin ini —
sandbox memblokir koneksi TCP antar-proses Java, daemon Gradle
komunikasi lewat loopback TCP dan koneksi ditolak), pakai jalur
manual yang setara:

```bash
./build-manual/build.sh
# APK: app-debug.apk (disalin juga ke app/build/outputs/apk/debug/)
```

Catatan: `build-manual/libs/` (20 MB AAR/JAR) dan
`build-manual/debug.keystore` **tidak** ikut di-commit (lihat
`.gitignore`) — libs bisa diambil lagi dari cache Gradle/Maven,
keystore dibuat ulang otomatis oleh script bila belum ada.

Pola Gradle mengikuti `~/workspace/pak-unpacker/` (AGP 8.5.2,
Kotlin 1.9.24, Gradle 8.7, compileSdk/targetSdk 35, minSdk 24).
Tidak ada NDK di project ini.

## Cara pakai

1. Buka aplikasi, tekan **Buat Paket Baru**, isi nama + publisher,
   pilih gambar tray (opsional — kalau kosong dipakai ikon senyum bawaan).
2. Buka paketnya, tekan **Tambah Stiker dari Galeri**. Gambar di-crop
   tengah jadi persegi, di-resize ke 512x512, dan di-convert ke WebP
   (kualitas diturunkan bertahap sampai file ≤ 100 KB; kalau tetap
   kebesaran, gambar ditolak).
3. Ketuk emoji di samping stiker untuk mengubahnya (default 😀).
4. Maksimal **100 stiker per paket** (aturan WhatsApp) — lewat dari itu
   aplikasi menampilkan pesan batas.
5. Tekan **Tambah ke WhatsApp**: aplikasi mengirim intent resmi
   `com.whatsapp.intent.action.ENABLE_STICKER_PACK` (identifier +
   authority + name). WhatsApp membaca metadata pack lewat
   `StickerContentProvider` aplikasi ini, lalu pengguna konfirmasi
   di `AddThirdPartyStickerPackActivity`.

Pack tersimpan di penyimpanan internal aplikasi
(`filesDir/sticker_packs/<identifier>/`): `metadata.json` + `tray.webp`
+ file stiker `.webp`. Tidak ada internet, tidak ada izin penyimpanan —
gambar dipilih lewat pemilih sistem.

## Batasan suara — baca ini dulu

**Import stiker bersuara langsung TIDAK BISA lewat jalur resmi.**
Bukti dari dump WhatsApp 2.26.47.82 (analisis statis, laporan
`REA-STICKER-SOUND.md`):

- Stiker bersuara di WhatsApp = gambar WebP 512x512 **+ klip audio
  Opus terpisah** (bukan suara di dalam WebP). Kelas
  `com.whatsapp.stickers.sound.creation.StickerOpusEncoder`
  mengubah PCM jadi Opus; pesan stiker membawa media key, SHA-256,
  panjang, dan MIME audio sendiri.
- Jalur import paket pihak ketiga (`ENABLE_STICKER_PACK`,
  `AddThirdPartyStickerPackActivity`, provider
  `com.whatsapp.provider.sticker_whitelist_check`, permission
  `com.whatsapp.sticker.READ`) hanya mengenal skema
  `identifier / name / publisher / tray_image_file /
  stickers[].image_file / emojis`. Tidak ada kolom audio.
  Database WhatsApp menyimpan stiker pihak ketiga sebagai
  `image/webp` tanpa kolom audio.

Jadi aplikasi ini **hanya** membuat dan mengimport bagian gambarnya.
Suara ditambah di dalam WhatsApp sesudahnya — ada layar panduan
**"Tambah Suara — Panduan"** di dalam aplikasi yang menjelaskan
langkahnya: kirim stiker, ketuk stiker, buka sound sheet WhatsApp,
rekam / import / potong klip audio di sana.

Yang masih belum terverifikasi (jangan diasumsikan):
- Apakah stiker hasil import pihak ketiga selalu bisa ditempeli suara
  di sound sheet, atau hanya stiker yang dibuat di dalam WhatsApp.
- Batas ukuran/durasi klip audio yang diterima WhatsApp.
- Daftar MIME audio yang diterima (`StickerSoundFileImporter`).

## Arsitektur

- `MainActivity.kt` — satu activity, dua mode (daftar pack / isi pack),
  RecyclerView, dialog buat pack / edit emoji / panduan suara.
- `StickerPack.kt` — model + `PackStore`: simpan/baca
  `metadata.json`, tambah/hapus stiker, batas 100 stiker.
- `StickerContentProvider.kt` — provider resmi WhatsApp:
  `query()` metadata pack + daftar stiker, `openFile()` tray/stiker,
  `getType()`. Authority:
  `com.hozinking.stickermaker.stickercontentprovider`.
- `ImageUtils.kt` — center-crop + resize 512x512 (tray 96x96),
  encode WebP dengan penurunan kualitas sampai ≤ 100 KB (tray ≤ 50 KB).
