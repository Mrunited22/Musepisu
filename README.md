# Musepisu

Aplikasi Android fokus Muse saja: banyak akun Muse dalam satu aplikasi,
tanpa layanan lain. Fork dari Onepisu v1.4.

## Fitur

- 9 slot akun Muse siap pakai (bisa ditambah), cookie tiap akun tersimpan terpisah
- Tunnel SSH bawaan + proxy manual, Strict Lock anti bocor IP
- Gerbang anti-IP-Indonesia untuk Muse + watchdog 20 detik
- Cookie pihak ketiga mati secara bawaan (ada tombol untuk menyalakan lagi)
- WebRTC mati, download lewat tunnel, backup & cleartext traffic dimatikan
- Cek IP disimpan 3 menit biar pindah akun Muse lebih cepat
- Identitas browser Pixel 8

## Install

Paket aplikasi `com.mrunited.musepisu`, berbeda dari Onepisu
jadi Musepisu bisa diinstall berdampingan
dengan Onepisu di HP yang sama. Data akun dan pengaturan SSH terpisah.

Build APK lewat GitHub Actions (workflow "Build Musepisu APK",
artifact `Musepisu-release-apk`).
