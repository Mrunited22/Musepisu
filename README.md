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
artifact `Musepisu-release-apk`, `Musepisu2-release-apk`, dan `Musepisu45-release-apk`).

## Musepisu45 (v1.4.6)

Flavor ketiga `empatlima`, paket `com.mrunited.musepisu45`, nama
**Musepisu45**, badge icon 45, data terpisah dan bisa dipasang
berdampingan dengan Musepisu/Musepisu 2.

- Khusus SSH atau proxy manual; tidak ada mode direct.
- Halaman Muse/Split hanya dimuat sesudah ProxyController override
  terpasang tanpa fallback direct dan cek IP lewat tunnel/proxy
  membuktikan negara exit bukan Indonesia.
- SSH/proxy putus, ganti WiFi/data, atau aplikasi kembali aktif:
  halaman langsung dikunci/dikosongkan, pool dihentikan, request
  diblokir, override tetap menunjuk tunnel/proxy mati. Reconnect
  memakai pengaturan yang sama dan halaman hanya dibuka lagi
  sesudah verifikasi negara non-Indonesia berhasil.
- Backup tetap format `musepisu-sync-encrypted` yang sama dengan
  Musepisu, Musepisu 2, Onepisu, dan Desktop. Backup lama mode
  DIRECT diarahkan ke SSH/proxy tanpa membuang pengaturan.
- Musepisu dan Musepisu 2 tetap mode bebas/manual seperti v1.4.5;
  gerbang hanya aktif di Musepisu45.

Workflow tiga APK siap tempel ada di `docs/workflow-tiga-apk.yml`;
di repo GitHub, isi itu menggantikan `.github/workflows/main.yml`.

Zona waktu/locale Musepisu45 mengikuti exit terverifikasi secara
best-effort: verifikasi wajib negara + timezone non-Indonesia,
document-start JavaScript mengatur `Intl.DateTimeFormat`,
`resolvedOptions().timeZone`, `Date.getTimezoneOffset()`, locale
tanggal, dan `navigator.language(s)` ke exit. Aplikasi memakai
locale en-US. Batasnya: Android WebView tidak punya API resmi
timezone per-WebView, jam/epoch sistem tidak berubah, dan sinyal
font/canvas/WebGL/hardware tidak disamarkan sempurna.
