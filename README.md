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

## Batas Android (jujur)

Di komputer mixer desktop memakai ASIO/VST3 dan bisa mengambil audio
aplikasi lain sebagai input. Android tidak mengizinkan aplikasi
mengambil audio YouTube/WebView atau aplikasi lain untuk diolah
fader/EQ terpisah. Di PLA Mixer fader channel YouTube mengatur volume
media sistem, dan pilihan "From Application..." menyimpan aplikasi
pilihan tanpa bisa menarik audionya masuk channel. Mic, Music Player,
dan SoundPad sungguhan melewati mixer di dalam aplikasi.

## Build

Hanya di GitHub Actions (`.github/workflows/bangun-apk.yml`), dua
varian dalam satu Release: `PLA-Mixer-64bit` (arm64-v8a) dan
`PLA-Mixer-32bit` (armeabi-v7a), ditandatangani kunci PLA bersama.
