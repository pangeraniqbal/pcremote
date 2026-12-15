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
