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
- Cookie pihak ketiga menyala, WebRTC mati, download streaming
  native lewat tunnel saat tunnel terhubung, upload file/galeria
  bekerja, backup & cleartext traffic dimatikan
- Export/Import Sync terenkripsi password, ikut membawa pengaturan SSH;
  file lama tetap bisa diimport, import hanya mengisi cookie yang kosong
- Identitas browser Pixel 8

## Install

Paket aplikasi `com.mrunited.musepisu`, berbeda dari Onepisu
jadi Musepisu bisa diinstall berdampingan
dengan Onepisu di HP yang sama. Data akun dan pengaturan SSH terpisah.

Build APK lewat GitHub Actions (workflow "Build Musepisu APK",
artifact `Musepisu-release-apk`, `Musepisu2-release-apk`, `Musepisu45-release-apk`, dan `Musepisu55-release-apk`; workflow empat APK siap tempel di `docs/workflow-empat-apk.yml`).

## Musepisu45 (v1.4.8)

Flavor ketiga `empatlima`, paket `com.mrunited.musepisu45`, nama
**Musepisu45**, badge icon 45, data terpisah dan bisa dipasang
berdampingan dengan Musepisu/Musepisu 2.

- Khusus SSH, proxy manual, atau VPN eksternal; tidak ada mode direct.
- Mode VPN eksternal memakai aplikasi VPN lain (WireGuard/OpenVPN/dll):
  akun hanya terbuka bila Android melaporkan transport VPN aktif dan
  cek IP lewat rute sistem/VPN membuktikan negara + timezone
  non-Indonesia. Tanpa VPN tidak ada cek IP direct dan WebView
  dipasangi proxy mati. VPN putus/berubah mengunci halaman dan
  memasang proxy mati lagi sampai verifikasi ulang lolos. Untuk kill
  switch terkuat aktifkan Always-on VPN + Block connections without
  VPN di pengaturan Android, dan pastikan split tunneling memasukkan
  Musepisu45 ke dalam VPN.
- Halaman Muse/Split hanya dimuat sesudah ProxyController override
  terpasang tanpa fallback direct dan cek IP lewat tunnel/proxy
  membuktikan negara exit bukan Indonesia.
- SSH/proxy/VPN eksternal putus atau ganti WiFi/data: halaman
  dibekukan di tempat di belakang overlay "Koneksi putus,
  menyambung ulang..." tanpa dikosongkan/dihancurkan. Tab, Split,
  DOM, scroll, dan sesi dipertahankan; request diblokir dan
  override menunjuk proxy mati. Reconnect otomatis memakai
  pengaturan yang sama, negara + timezone diverifikasi ulang, lalu
  halaman yang sehat di-resume tanpa reload. Reload hanya bila
  halaman error/masih memuat. Balik dari pemilih file atau jeda
  singkat dengan rute sama tidak membekukan halaman.
- Download file: Musepisu 1/2 direct memakai DownloadManager.
  Tunnel aktif dan Musepisu45 memakai streaming native lewat rute
  SSH/proxy/VPN eksternal terverifikasi (cookie + User-Agent,
  redirect, nama Content-Disposition, folder Download), bukan
  fetch halaman/CORS/base64. Tunnel putus di tengah download =
  gagal dan file parsial dihapus, tidak lanjut direct. Blob
  dikirim per potongan 256 KB. Popup dari sentuhan user dibuka di
  WebView terkunci yang sama dengan download/upload yang sama.
- Upload file/foto dari galeri atau file manager bekerja di
  halaman utama, Split, dan popup. Kamera/mikrofon/lokasi web
  tetap ditolak; tidak ada izin kamera yang diminta.
- Mode Gelap sederhana di dashboard untuk kulit aplikasi
  (dashboard, toolbar, overlay, dialog), tersimpan lokal dan ikut
  backup sebagai field tambahan yang aman untuk backup lama.
  Pastel terang tetap default dan halaman web tidak dipaksa
  gelap.
- Backup tetap format `musepisu-sync-encrypted` yang sama dengan
  Musepisu, Musepisu 2, Onepisu, dan Desktop. Backup lama mode
  DIRECT diarahkan ke SSH/proxy tanpa membuang pengaturan; mode
  VPN eksternal dipertahankan di Musepisu45 dan dinormalkan ke
  direct di Musepisu 1/2 tanpa membuang field SSH/proxy.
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


## Musepisu55 (v1.4.9)

Flavor keempat `limlima`, paket `com.mrunited.musepisu55`, nama
**Musepisu55**, badge icon 55, data terpisah, bisa dipasang
berdampingan dengan Musepisu/Musepisu 2/Musepisu45. Backup format
sama persis (`musepisu-sync-encrypted`) dengan semua versi Pisu;
field baru (saklar kunci, peran slot, akun utama, pilihan komando)
aditif dan diabaikan aplikasi lama. Backup lama default saklar OFF.

- Saklar **Kunci Luar Negeri** (default OFF): ON = persis
  Musepisu45, hanya SSH/proxy/VPN eksternal, tidak bisa direct sama
  sekali, halaman dan perintah tidak jalan sebelum negara+timezone
  non-Indonesia terverifikasi, disconnect membekukan halaman dan
  verifikasi ulang (fail-closed). OFF = mode normal seperti
  Musepisu 1/2, direct bebas semua akun, SSH/proxy manual opsional,
  tanpa blocker.
- **Papan Komando**: tulis perintah bebas (singkat juga bisa),
  centang slot, beri peran per slot, tunjuk akun utama, kirim ke
  akun terpilih. Antrean sekuensial satu akun sekali jalan karena
  cookie WebView Android global per proses — bukan paralel. Hasil
  per akun tampil sebagai kartu (lihat/salin/buka slot), Salin
  Semua, Rangkum Semua lewat akun utama, riwayat tersimpan lokal.
  Otomasi DOM best-effort generik; tampilan Muse berubah bisa
  membuat kirim/ekstrak jawaban gagal dan dilaporkan per akun.
- Upload/download file, Split, tab floating, hemat baterai, dan
  mode gelap dipertahankan.
