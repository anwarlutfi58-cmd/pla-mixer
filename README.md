# PLA Mixer

Mixer digital Android untuk Lutfi Anwar, terinspirasi tutorial
"Fitur Baru! Setel Youtube di Mixer Digital ArSonMix" dari channel
SonKuPik (Mas Ari): https://youtu.be/cQmeTpnAkmo

Kontrol mengikuti video, dirapikan vertikal satu baris satu kontrol
dengan label TalkBack Bahasa Indonesia:

- Menu: Mixer, Player, FX Rack, Routing, Scenes, Audio I/O
- Channel tidak terbatas, halaman channel `< CH 01-06 >`, + Audio Track
- Channel bawaan: Mic, Stereo Input, YouTube, LOW, MID, HIGH,
  Sound FX, MASTER MAIN
- Tiap channel: nama, IN (None, Mic HP, Stereo Input, Music Player,
  YouTube, SoundPad, Browser Audio, From Application...), OUT, EXT,
  GAIN, fader dB, pan, Mute, Solo, meter level, FX RACK + Add FX
- Panel YouTube di dalam mixer: pencarian karaoke, Dock L, Dock R,
  Float (jendela terpisah), Layar Penuh
- Music Player dan SoundPad sungguhan lewat fader channelnya
- Mic sungguhan: gain/fader/pan/EQ 3-band/de-Ezzer ke master
- Auto Ducker preset Radio (depth 12, attack 16 ms, hold 220 ms,
  release 480 ms, gain reduction -12,0 dB, threshold -34 dB,
  Stereo Link Post Fader, Edit source CH01-CH06, Cancel/Apply)
- Routing IN menuju OUT, Scenes simpan/muat/hapus, Audio I/O
  perangkat terdeteksi + sample rate + buffer
- Semua pengaturan tersimpan

## YouTube di dalam aplikasi + tangkap aplikasi lain

Panel YouTube mencari lagu/karaoke (InnerTube, cadangan Invidious — pola
PLA Player) dan memutar aliran audionya DI DALAM PLA Mixer sendiri, bukan
membuka aplikasi YouTube. Karena itu fader/gain/pan/Mute/Solo/EQ 3-band/
FX/Auto Ducker channel YouTube sungguhan bekerja pada bunyinya (terbukti
uji terukur di tests/logika_test.py: fader -6 ke -18 dB menurunkan
keluaran persis 12,0 dB).

"From Application..." menangkap audio aplikasi lain lewat izin resmi
Android (MediaProjection + AudioPlaybackCapture, Android 10+): PCM masuk
channel dan diolah gain/fader/pan/EQ/de-Ezzer/Auto Ducker. Aplikasi yang
melarang penangkapan (allowAudioPlaybackCapture=false, contohnya
YouTube) tidak akan tertangkap — status senyapnya dinyatakan terus
terang di kartu channel, bukan ditutupi tombol palsu.

## Build

Hanya di GitHub Actions (`.github/workflows/bangun-apk.yml`), dua
varian dalam satu Release: `PLA-Mixer-64bit` (arm64-v8a) dan
`PLA-Mixer-32bit` (armeabi-v7a), ditandatangani kunci PLA bersama.
