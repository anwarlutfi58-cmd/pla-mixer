# PLA Mixer

Mixer dan equalizer GLOBAL Android untuk Lutfi Anwar, terinspirasi
tutorial "Fitur Baru! Setel Youtube di Mixer Digital ArSonMix" dari
channel SonKuPik (Mas Ari): https://youtu.be/cQmeTpnAkmo — lalu
diarahkan Lutfi (17 Des 2026): YouTube TIDAK ditanam di dalam aplikasi.
PLA Mixer menjadi global seperti equalizer pla-Manager, PLUS channel
per aplikasi.

## Lapisan global (semua aplikasi)

Mekanisme yang sama dengan GlobalFxEngine pla-Manager: DynamicsProcessing
32 pita ISO per kanal kiri/kanan + Limiter (API 28+; cadangan Equalizer
bawaan + BassBoost), ditempel ke sesi campuran global (0) dan ke sesi
aplikasi lain yang mulai memutar (siaran
ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION), dijalankan layanan latar
depan dengan notifikasi dan tombol matikan.

- Saklar Mixer Global + tombol Segarkan (kembalikan semua band ke normal,
  seperti equalizer pla-Manager)
- Fader/gain/pan/Mute/Solo channel LOW, MID, HIGH, MASTER = kontrol
  global sungguhan; EQ LOW/MID/HIGH dan Bass Boost global di FX Rack
- Auto Ducker memelankan bunyi global saat mic memicu
- Pan global lewat gain pita per kanal; sisi yang ditinggalkan paling
  dalam -24 dB (batas alat, dinyatakan di aplikasi)

## Channel per aplikasi

"+ Channel Aplikasi (From Application)": pengguna memilih aplikasi dari
daftar terpasang. Bunyinya ditangkap lewat izin resmi Android
(MediaProjection + AudioPlaybackCapture per uid aplikasi, Android 10+),
diputar ulang melewati gain, fader, pan, Mute, Solo, EQ, de-Ezzer, dan
Auto Ducker channel itu, sementara aplikasinya tetap berjalan di luar.
Kontrol sesi media (putar/jeda/berikutnya/sebelumnya/volume) tersedia
sejauh Android mengizinkan, dengan akses notifikasi dari pengguna;
layanan pendengarnya tidak membaca isi notifikasi.

Batas jujur: aplikasi yang melarang penangkapan (allowAudioPlaybackCapture
=false, contohnya YouTube) tidak tertangkap; channel-nya menyatakan terus
terang audionya ditolak sistem, dan yang tetap bekerja adalah lapisan
global + kontrol sesi medianya. Fader/pan/Mute/Solo terpisah per aplikasi
tanpa tangkapan tidak diizinkan Android — tidak ada tombol palsu.

Kontrol lain mengikuti video, dirapikan vertikal satu baris satu kontrol
dengan label TalkBack Bahasa Indonesia: menu Mixer, Player, FX Rack,
Routing, Scenes, Audio I/O; channel tidak terbatas; Music Player,
SoundPad, dan mic sungguhan; Auto Ducker preset Radio; semua pengaturan
tersimpan. Bukti terukur di tests/logika_test.py (cermin hitungan persis
kode: respons global per kontrol + DSP PCM tangkapan).

## Build

Hanya di GitHub Actions (`.github/workflows/bangun-apk.yml`), dua
varian dalam satu Release: `PLA-Mixer-64bit` (arm64-v8a) dan
`PLA-Mixer-32bit` (armeabi-v7a), ditandatangani kunci PLA bersama.
Belum masuk PLA Store — Lutfi mengunduh dan menguji dulu.
