# Musepisu

Aplikasi Android fokus Muse saja: banyak akun Muse dalam satu aplikasi,
tanpa layanan lain. Fork dari Onepisu.

## Fitur

- 9 slot akun Muse siap pakai (bisa ditambah), cookie tiap akun tersimpan terpisah
- v1.4 mode bebas ngebut: klik akun langsung membuka halaman, tanpa
  pemeriksaan IP dan tanpa blokir. Pool 4 WebView akun terakhir +
  prewarm + preload akun terakhir, pindah akun terasa instan
- SSH bawaan opsional (saklar manual) + proxy manual: SSH menyala =
  lewat tunnel, SSH mati/putus = direct dan menyambung ulang otomatis
  di latar belakang. Catatan: saat direct dengan IP Indonesia, Muse
  bisa menolak wilayah
- Cookie pihak ketiga menyala, WebRTC mati, download lewat tunnel
  saat tunnel terhubung, backup & cleartext traffic dimatikan
- Export/Import Sync terenkripsi password, ikut membawa pengaturan SSH;
  file lama tetap bisa diimport, import hanya mengisi cookie yang kosong
- Identitas browser Pixel 8

## Install

Paket aplikasi `com.mrunited.musepisu`, berbeda dari Onepisu
jadi Musepisu bisa diinstall berdampingan
dengan Onepisu di HP yang sama. Data akun dan pengaturan SSH terpisah.

Build APK lewat GitHub Actions (workflow "Build Musepisu APK",
artifact `Musepisu-release-apk`).
