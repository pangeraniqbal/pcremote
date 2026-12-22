# PC Remote — Android ⇄ Windows lewat Wi-Fi

Kontrol PC Windows dari HP Android: musik, aplikasi, tombol pintas, trackpad + keyboard realtime, kontrol daya,
mixer volume per-aplikasi, macro, dan hotkey kustom. Pairing PIN **sekali saja**; setelah itu tersambung otomatis.

```
PCRemote/
├─ windows/   C# .NET 8 (WinForms minimal + tray) — server
└─ android/   Kotlin + Jetpack Compose — aplikasi HP
```

## 1. Build Windows
1. Pasang **.NET 8 SDK**.
2. Jalankan `windows\build.bat` → hasil `windows\dist\PCRemote.exe` (butuh .NET 8 Desktop Runtime).
   Tanpa runtime: `build-standalone.bat` (~60 MB).
3. Jalankan `PCRemote.exe`. Klik **Izinkan di Firewall (sekali saja)** → setujui UAC.
   (Atau pilih *Allow* pada dialog firewall Windows, centang jaringan Private **dan** Public.)
4. Centang *Jalankan saat Windows menyala* bila ingin otomatis. Jendela bisa ditutup; aplikasi tetap di tray.

## 2. Build Android
1. Buka folder `android/` di **Android Studio** (Ladybug atau lebih baru). Biarkan Gradle sync (butuh internet sekali).
2. HP: aktifkan *Developer options → USB debugging*, lalu **Run ▶**. Atau `Build → Build APK(s)` lalu pasang APK.
   (Via terminal: jalankan `gradle wrapper` sekali, lalu `./gradlew assembleRelease`.)

## 3. Pairing (sekali)
1. PC & HP satu Wi-Fi. Buka PC Remote di Windows → tampil **PIN 6 digit** dan alamat IP.
2. Buka aplikasi di HP → pilih PC yang muncul (atau ketik IP manual) → masukkan PIN → **Hubungkan**.
3. Selesai. Pairing tersimpan di HP (token) dan PC (hash token). Lain kali cukup buka aplikasi.
   Bila IP PC berubah, HP mencari ulang PC berdasarkan ID-nya secara otomatis.

Reset: di HP menu ⋮ → *Lupakan PC ini*; di PC pilih perangkat → *Hapus perangkat terpilih*.

## 4. Keamanan
- Semua lalu lintas **TLS** (sertifikat self-signed dibuat di PC). HP **mengunci sidik jari sertifikat** saat pairing;
  bila berubah, HP menolak dan meminta pairing ulang (mirip SSH).
- PIN sekali pakai, otomatis ganti setelah dipakai / 10 menit / 5 salah. Salah 5× → terkunci 30 dtk, 60 dtk, 2 mnt … (maks 15 mnt).
- Token acak 256-bit; PC hanya menyimpan hash-nya.
- Siapa pun yang sudah dipasangkan bisa menjalankan aplikasi & mengetik di PC — jangan pasangkan perangkat yang tidak dipercaya.

## 5. Protokol (ringkas)
WebSocket (teks JSON) di TCP **45820** (TLS); penemuan PC lewat UDP broadcast ke port **45820** (`PCREMOTE_DISCOVER`).
Pesan pertama: `hello` (token) atau `pair` (PIN). Perintah: `media.cmd/seek`, `vol.set/step/mute`, `mic.toggle`,
`mixer.get/set`, `apps.list`, `app.launch`, `key.combo`, `key.text`, `mouse.move/btn/scroll`, `pc.power`, `macro.run`.
PC mengirim `media` & `audio` hanya saat berubah (posisi lagu dihitung lokal di HP) → hemat baterai & jaringan.

## 6. Checklist uji manual (±15 menit) — **wajib dijalankan sebelum dipakai rutin**
Kode ini belum bisa dikompilasi/diuji di lingkungan pembuatnya (tanpa SDK .NET/Android & tanpa perangkat).
Beri tanda ✔ setiap item; laporkan yang gagal beserta pesan error/Logcat.

**Koneksi**
- [ ] Build Windows & Android tanpa error
- [ ] HP menemukan PC otomatis (atau lewat IP manual), PIN salah ditolak, PIN benar tersambung
- [ ] Tutup & buka ulang aplikasi HP → tersambung otomatis tanpa PIN
- [ ] Restart PC Remote di PC → HP tersambung lagi sendiri (status "Terputus…" lalu "Terhubung")
- [ ] Matikan Wi-Fi HP 10 dtk lalu nyalakan → tersambung lagi

**Musik** (putar lagu di Spotify/YouTube Chrome/VLC)
- [ ] Judul tampil · Play/Pause · Next · Previous · geser durasi · slider volume · mute · tombol volume fisik HP

**Aplikasi**
- [ ] Tombol + menampilkan daftar aplikasi PC, tambah 3 aplikasi, tekan → terbuka di PC, tekan lama → hapus
- [ ] Tutup & buka aplikasi HP → daftar masih ada

**Tools**
- [ ] Work: Copy, Paste, Undo, Redo, Desktop, Switch tab, All windows, Screenshot, Close window
- [ ] Movie (YouTube/VLC): Pause/Resume, Backward, Forward, Mute, Full screen
- [ ] Present (PowerPoint): Start, Next, Back, Black screen, End
- [ ] Util: Mic on/off (cek di Pengaturan Windows → Suara → Input), Record, Screenshot, Snip, Switch tab
- [ ] Other → App Mixer: ubah volume Chrome tanpa mengubah aplikasi lain; mute per-aplikasi
- [ ] Other → Macro: buat macro (buka VS Code → jeda 2000 → buka URL → buka Spotify), jalankan
- [ ] Other → Hotkey: buat `Ctrl+Shift+S` & `Win+E`, jalankan

**Pad**
- [ ] Gerak kursor mulus, ketuk = klik kiri, 2 jari ketuk = klik kanan, 2 jari geser = scroll, strip scroll
- [ ] Ketuk-tahan-geser = seret jendela, tombol Klik kiri/kanan
- [ ] Keyboard: ketik huruf, spasi, hapus (termasuk saat field kosong), Enter, panah, Ctrl+C lewat chip Ctrl, teks Indonesia/emoji

**PC**
- [ ] Lock · Sleep · Restart · Shutdown (muncul konfirmasi)

## 7. Keterbatasan yang perlu diketahui
- Aplikasi Windows yang berjalan **sebagai Administrator** (atau layar UAC) tidak menerima input dari PC Remote
  biasa. Solusi: jalankan PC Remote juga sebagai Administrator (klik kanan → Run as administrator).
- *Record* memakai Win+Alt+R (Xbox Game Bar harus aktif). *Screenshot* = Win+PrtSc (tersimpan di Gambar\Screenshots).
- Tombol Movie memakai pintasan umum (Space, ←/→, F). Pemutar yang berbeda (mis. MPC-HC memakai Alt+Enter untuk layar penuh)
  bisa diatasi lewat Hotkey Mapper.
- *Other* diletakkan sebagai tab ke-5 di halaman **Tools** (agar bottom bar tetap 5 item). Mudah dipindah jadi halaman sendiri.
- Saat PC sleep, koneksi putus; PC tidak bisa dibangunkan dari HP (Wake-on-LAN belum ada).
- Jaringan dengan *AP isolation* / VPN aktif dapat memblokir penemuan otomatis → pakai IP manual.
- Android 16+ dapat meminta izin "akses jaringan lokal" bila aplikasi ditargetkan ke API lebih baru; izinkan jika muncul.

## 8. Tanpa install apa pun: biarkan GitHub yang build (.exe + .apk)
1. Buat akun di github.com → **New repository** (Private) → unggah seluruh isi folder ini (termasuk folder `.github`).
   Bila `.github` tidak ikut terunggah: *Add file → Create new file*, nama `.github/workflows/build.yml`, tempel isi `build.yml`.
2. Buka tab **Actions** → tunggu ±5–8 menit sampai kedua job hijau.
3. Klik run terbaru → bagian **Artifacts** → unduh `PCRemote-Windows-EXE` (PCRemote.exe) dan `PCRemote-Android-APK` (app-release.apk).
4. EXE bisa langsung dijalankan di Windows 10/11. APK dikirim ke HP dan dipasang (izinkan "pasang dari sumber tidak dikenal").
Bila build gagal, salin log merah dari Actions dan kirim ke saya untuk diperbaiki.

## 9. Log Update

- **v22.7** — Perbaikan penuh mode **Tampil Layar Fullscreen**: otomatis berputar ke Landscape penuh *edge-to-edge* hingga area *punch-hole cutout* (`values-v28`/`values-v30` + `LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS`) dengan tampilan bawaan **Penuh** (nol *black screen* di sekeliling layar, taskbar & bar judul Windows 100% terlihat) plus tombol ganti rasio **Penuh / Crop / Asli** & tombol **Putar** di HUD tanpa flicker `TextureView`; perombakan gestur **Scroll 2 Jari** di Fullscreen (berfungsi mulus baik di mode **Pad** maupun **Sentuh Langsung** dengan pemisah akurat antara cubit zoom vs geser 2 jari sejajar, penguncian sumbu vertikal/horizontal, dan auto-hover kursor di bawah 2 jari pada mode Sentuh).
- **v22.6** — Upgrade **Gyro Pointer 360° Adaptif Penuh**: kerangka laser-pointer 3D murni berbasis fusi 6-sumbu bebas gangguan magnet (`TYPE_GAME_ROTATION_VECTOR` 100 Hz → fallback `TYPE_GRAVITY` → `Accelerometer` anti-spike) dengan proyeksi sumbu kanan `r = f × u` & yaw bebas *roll cross-talk* — arah kursor kini tetap 100% akurat & senyaman remote TV di segala sudut putar HP (layar ke atas, miring 45°, miring 90° kiri/kanan, layar ke bawah 180°, hingga tegak lurus vertikal 90° tanpa *gimbal lock*); kunci orientasi layar otomatis sementara selama mode Gyro aktif agar UI tidak ikut berputar saat HP dimiringkan ke samping (otomatis dilepas saat Gyro mati/pindah tab/buka keyboard).
- **v22.5** — Perombakan besar **Gyro Pointer ala Magic Remote TV**: pemetaan sudut **1:1 linear murni** (tanpa akselerasi ganda), jalur baru `Input.MoveLinear` di Windows (UDP `kind=3`) yang melewati *Enhance Pointer Precision* & nol lag smoother (aman terhadap burst Wi-Fi), filter ultra-cepat (`< 8 ms` + *instant stop snap* nol *overshoot*), *Precision Tightening* kontinu tanpa jeda untuk bidikan ikon kecil, polling Gyro 200 Hz tersinkronisasi hardware timestamp, serta mempercayai kalibrasi hardware `TYPE_GYROSCOPE` agar tidak melawan bidikan pelan; mode bawaan Gyro diubah ke **Tahan bidik** (dilengkapi *grace-window* 55 ms & ambang gerak 8 px agar ketuk cepat selalu jadi klik kiri bebas goyang); penataan ulang layout **Keyboard Portrait** sehingga tombol **Klik kiri & Klik kanan** berada persis di bawah touchpad dan di atas baris **Text field + Dikte + Keyboard toggle**.
- **v22.4** — Fitur baru **Gyro Pointer (Air Mouse)** di halaman Pad: gerakkan kursor Windows cukup dengan mengarahkan HP (100 Hz sub-pixel UDP, proyeksi gravitasi adaptif segala orientasi Portrait/Landscape/rebahan, filter One-Euro anti-tremor, kalibrasi bias otomatis anti-drift, *Click Freeze* anti-miss saat klik & dukungan Drag & Drop); mode bawaan **Toggle aktif** (tahan area pad sebagai *clutch* jeda sementara, ketuk cepat = klik kiri bebas goyang, 2 jari = klik kanan/scroll) serta opsi **Tahan bidik** & slider **Sensitivitas Gyro** di Pengaturan (ikut tersimpan di Backup & Restore); tombol cepat **Tengah** untuk melompatkan kursor tepat ke pusat layar utama Windows.
- **v22.3** — Bottom sheet kini interaktif: tahan & geser garis pegangan putih ke atas/bawah untuk mengatur tinggi popup (termasuk memperluas daftar aplikasi, mixer, & hotkey), tarik ke bawah untuk menutup, atau ketuk ganda untuk toggle ukuran penuh; perbaikan teks sublabel abu-abu terpotong di Launcher Landscape (grid `4×2` lega + `lineHeight` presisi) dan teks tombol navigasi terpotong di Shortcut Tools Landscape + Tampil Layar (`70 dp`); penyeragaman penuh ukuran tombol setara (`Klik kiri` & `Klik kanan` sama besar di Pad Landscape, tinggi `Kunci layar / Sleep / Restart / Shutdown` 100% konsisten di PC Portrait, kolom PC Landscape simetris, ubin Aplikasi/Macro & tombol aksi popup `48 dp` seragam).
- **v22.2** — Perbaikan bug keyboard tidak bisa dibuka di mode Landscape + Tampil Layar dan penyeragaman seluruh mode keyboard Landscape menjadi Fullscreen Keyboard Dock (lengkap dengan tombol Dikte & trackpad atas saat tanpa layar); penghapusan label *Tangkap & ketik* dan *Edit* pada Shortcut Landscape serta penghapusan teks terpotong `Window/Tab/Semua/Desktop` pada D-Pad & mode Tampil Layar; Shortcut Tools di Landscape + Tampil Layar kini bisa di-scroll dengan tombol lega; halaman PC dibuat non-scroll di Portrait, Portrait + Layar, dan Landscape (tetap scrollable di Landscape + Layar); penambahan animasi interaktif halus (press-scale, pil geser segmented control, track slider menebal saat digeser, transisi tab/lirik/D-Pad/overlay).
- **v22.1** — Perbaikan tampilan Windows & QR agar tidak terpotong di semua skala DPI/teks; migrasi semua bottom sheet & dialog Android ke overlay dalam jendela utama sehingga tombol bawah selalu aman di atas navigation bar & keyboard pada portrait maupun landscape; perbaikan multi-touch Pad (menahan Klik kiri/kanan kini bisa bersamaan menggeser trackpad untuk seret/seleksi); penghapusan label kombinasi shortcut (`Alt + Tab`, `Ctrl + Tab`, dll.) & banner status otomatis di Shortcut/Deck; penyesuaian grid Launcher (3×2 saat Landscape+Layar), HUD Fullscreen portrait, dan Musik landscape agar bebas terpotong.
- **v21.0 (UI V2 + Perbaikan Dikte & Volume)** — Redesign penuh seluruh UI Android & Windows ke tema OLED Dark (`#000000`) + System Blue (`#0A6CDB`) mengikuti desain Figma V2 (termasuk dark system tray & QR pairing baru); perbaikan bug dikte suara di Windows 11 (`SendInput` per karakter dengan Waitable Timer, `VK_SPACE` asli, dukungan emoji/surrogate pair, antrean FIFO); tombol volume fisik HP kini mengatur volume Windows khusus di halaman Musik saat Speaker HP tidak aktif + indikator Volume PC sesaat.
- **v21.0** — Login/pairing instan lewat scan QR (CameraX + ZXing offline + certificate pinning + jendela QR di Windows); tombol toggle D-Pad (Arrow & Enter) di Shortcut Tools.
- **v20.0** — Mode streaming adaptif (`Otomatis / Mulus / Seimbang / Realtime`), dukungan koneksi kabel USB/ADB (`127.0.0.1`), tombol Mode Admin & perbaikan startup Windows, serta deteksi aplikasi Deck otomatis penuh di belakang layar.
- **v19.0** — Jalur cepat mouse UDP presisi sub-pixel + smoother 250 Hz, watchdog pelepasan tombol otomatis saat putus, peningkatan stabilitas jitter buffer Opus/audio & koneksi macro.
- **v18.0 – v18.1** — Upgrade Tampil Layar ke DXGI Desktop Duplication + Intel QuickSync H.264 (Windows) & MediaCodec TextureView (Android); upgrade audio Speaker HP ke codec Opus.
- **v17.0 – v17.2** — Mode layar penuh (*Fullscreen*) dengan pilihan Trackpad / Sentuh Langsung + keyboard mengambang; 9 sumber lirik paralel; perbaikan reconnect Speaker HP & Layar jangka panjang; optimasi untuk Intel i5-1135G7 & Android 120 Hz.
- **v16.0 – v16.4** — Fitur Backup & Restore (JSON + suara), halaman Pengaturan khusus, Soundboard di Macro dengan progres bar monofonik, folder + drag-and-drop lintas slide untuk Aplikasi & Macro, pop-up Volume Mixer & Hotkey, serta penataan ulang tab `Launcher` & `Shortcut`.
- **v13.0 – v15.x** — Tampil Layar Windows real-time dengan zoom 2 jari & mode split landscape, tombol cepat Speaker HP & Layar di header, perbaikan stabilitas reconnect pasca-sleep, dan penyederhanaan UI Windows.
- **v10.0 – v12.2** — Fitur Speaker HP (alirkan audio PC ke HP via WASAPI Loopback) beserta perbaikan stabilitas koneksi & mixer audio Windows.
- **v1.0 – v9.x** — Rilis awal & fondasi: pairing PIN TLS + certificate pinning, kontrol Musik & lirik tersinkronisasi, App Launcher, Context-Aware Deck, Trackpad + Keyboard realtime + Dikte Suara, Volume Mixer per-aplikasi, Macro, Hotkey kustom, kontrol daya & timer PC, serta workflow build GitHub Actions.

