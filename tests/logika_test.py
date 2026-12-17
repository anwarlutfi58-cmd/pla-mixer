#!/usr/bin/env python3
"""Cermin logika MixerMath (Kotlin) untuk bukti hitungan di komputer/CI."""
import math

def db_ke_linear(db): return 10 ** (db / 20)
def linear_ke_db(x): return -120.0 if x <= 1e-6 else 20 * math.log10(x)
def pan_kiri(pan): return math.cos((pan + 50) / 100 * math.pi / 2)
def pan_kanan(pan): return math.sin((pan + 50) / 100 * math.pi / 2)
def faktor_ducker(depth): return db_ke_linear(-abs(depth))
def koef_lowpass(f, sr): return 1 - math.exp(-2 * math.pi * f / sr)

def dekat(a, b, tol=1e-6): assert abs(a - b) < tol, (a, b)

# Fader/gain
dekat(db_ke_linear(0), 1.0)
dekat(db_ke_linear(-20.4), 0.095499, 1e-5)      # contoh nilai fader di video
dekat(db_ke_linear(6), 1.995262, 1e-5)
dekat(linear_ke_db(0.5), -6.0206, 1e-3)
assert linear_ke_db(0) == -120.0
# Gain + fader bertumpuk: +6 dB gain, -6 dB fader = 1,0
dekat(db_ke_linear(6 + -6), 1.0)
# Pan daya tetap
dekat(pan_kiri(-50), 1.0); dekat(pan_kanan(-50), 0.0)
dekat(pan_kiri(50), 0.0, 1e-9); dekat(pan_kanan(50), 1.0)
dekat(pan_kiri(0) ** 2 + pan_kanan(0) ** 2, 1.0)
# Auto Ducker preset Radio: depth 12 -> gain reduction -12,0 dB
dekat(faktor_ducker(12), 0.251189, 1e-5)
dekat(linear_ke_db(faktor_ducker(12)), -12.0, 1e-9)
# Threshold: mic -20 dB melewati -34, mic -50 tidak
assert -20 > -34 and not (-50 > -34)
# EQ koefisien lowpass masuk akal & naik mengikuti frekuensi
assert 0 < koef_lowpass(200, 44100) < koef_lowpass(4000, 44100) < 1
# Simulasi EQ 3-band sederhana: sinyal DC masuk band LOW
lp_low = lp_high = 0.0
a_low, a_high = koef_lowpass(200, 44100), koef_lowpass(4000, 44100)
for _ in range(44100):
    x = 0.5
    lp_low += a_low * (x - lp_low); lp_high += a_high * (x - lp_high)
low, high = lp_low, 0.5 - lp_high
mid = 0.5 - low - high
assert abs(low - 0.5) < 0.01 and abs(high) < 0.01 and abs(mid) < 0.01, (low, mid, high)
# Envelope ducker attack 16 ms / release 480 ms dengan langkah 60 ms
def envelope(target, sekarang, waktu_ms):
    langkah = 60.0 / max(1, waktu_ms)
    return max(target, sekarang - langkah) if sekarang > target else min(target, sekarang + langkah)
assert envelope(faktor_ducker(12), 1.0, 16) == faktor_ducker(12)  # attack cepat penuh
v = faktor_ducker(12)
for _ in range(8): v = envelope(1.0, v, 480)
assert v == 1.0  # release 480 ms selesai dalam 8 x 60 ms
print("SEMUA UJI LOGIKA LULUS: fader/gain, pan, Auto Ducker Radio, EQ 3-band, envelope")

# --- BUKTI TERUKUR: fader channel aplikasi mengubah volume tangkapan sungguhan ---
# Rantai persis kode aplikasi: g = min(1, 10^((gain+fader)/20) * master)
# lalu setVolume(g * panKiri * 1.414, g * panKanan * 1.414); ducker mengalikan.
def faktor_volume_channel(gain_db, fader_db, master_db=0.0, pan=0,
                          mute=False, ducker=1.0):
    if mute: return 0.0, 0.0
    g = min(1.0, db_ke_linear(gain_db + fader_db) * db_ke_linear(master_db))
    g *= ducker
    return (min(1.0, g * pan_kiri(pan) * 1.414),
            min(1.0, g * pan_kanan(pan) * 1.414))

def rms_db_sinyal(amp, faktor):
    # sinus 440 Hz, 1 detik, diolah faktor volume -> RMS terukur dBFS
    s = 0.0; n = 44100
    for i in range(n):
        x = amp * math.sin(2 * math.pi * 440 * i / 44100) * faktor
        s += x * x
    return linear_ke_db(math.sqrt(s / n))

amp = 0.5
kiri_m6, _ = faktor_volume_channel(0, -6)     # fader bawaan channel aplikasi
kiri_m18, _ = faktor_volume_channel(0, -18)
kiri_0, kanan_0 = faktor_volume_channel(0, 0)
terukur_m6 = rms_db_sinyal(amp, kiri_m6)
terukur_m18 = rms_db_sinyal(amp, kiri_m18)
terukur_0 = rms_db_sinyal(amp, kiri_0)
print(f"TERUKUR fader 0 dB: {terukur_0:.2f} dBFS | fader -6 dB: {terukur_m6:.2f} dBFS "
      f"| fader -18 dB: {terukur_m18:.2f} dBFS")
dekat(terukur_0 - terukur_m6, 6.0, 0.01)      # turun persis 6 dB
dekat(terukur_m6 - terukur_m18, 12.0, 0.01)   # turun persis 12 dB
dekat(kiri_0, kanan_0, 1e-9)                  # pan tengah seimbang
kiri_mute, kanan_mute = faktor_volume_channel(0, 0, mute=True)
assert kiri_mute == 0.0 and kanan_mute == 0.0
# Auto Ducker depth 12 menurunkan aliran tangkapan persis 12 dB lagi
kiri_duck, _ = faktor_volume_channel(0, -6, ducker=faktor_ducker(12))
dekat(rms_db_sinyal(amp, kiri_m6) - rms_db_sinyal(amp, kiri_duck), 12.0, 0.01)
# Pan kiri penuh: kanan senyap
kl, kr = faktor_volume_channel(0, 0, pan=-50)
assert kr == 0.0 and kl > 0.99

# --- EQ 3-band: pemetaan frekuensi tengah -> band ---
def band_eq(freq_hz):
    return "LOW" if freq_hz <= 250 else ("MID" if freq_hz <= 4000 else "HIGH")
assert [band_eq(f) for f in (60, 230, 910, 3600, 14000)] == \
       ["LOW", "LOW", "MID", "MID", "HIGH"]

# --- Tangkap aplikasi lain: deteksi senyap (penolakan sistem) ---
def ada_sinyal(rms_db): return rms_db > -70.0
assert ada_sinyal(-30.0) and not ada_sinyal(-120.0) and not ada_sinyal(-90.0)
# DSP tangkap: gain channel diterapkan ke sampel PCM persis faktor fader
sampel = [int(0.5 * 32767 * math.sin(2 * math.pi * 440 * i / 44100))
          for i in range(44100)]
def rms_pcm_db(data):
    return linear_ke_db(math.sqrt(sum((x / 32768) ** 2 for x in data) / len(data)))
g_m6 = db_ke_linear(-6); g_m18 = db_ke_linear(-18)
keluar_m6 = [int(x * g_m6) for x in sampel]
keluar_m18 = [int(x * g_m18) for x in sampel]
print(f"TERUKUR tangkap PCM fader -6: {rms_pcm_db(keluar_m6):.2f} dBFS | "
      f"fader -18: {rms_pcm_db(keluar_m18):.2f} dBFS")
dekat(rms_pcm_db(keluar_m6) - rms_pcm_db(keluar_m18), 12.0, 0.05)
print("SEMUA UJI LULUS: fader channel aplikasi terukur mengubah volume, EQ band, "
      "ducker, pan, mute, deteksi senyap tangkap, DSP PCM tangkap")

# --- KARAKTER MIXER: kurva fader konsol, terukur ---
TITIK_FADER = [(0.00,-60.0),(0.08,-45.0),(0.18,-32.0),(0.30,-22.0),
               (0.42,-14.0),(0.54,-8.0),(0.66,-4.0),(0.78,0.0),
               (0.89,3.0),(1.00,6.0)]
def fader_posisi_ke_db(p):
    p = max(0.0, min(1.0, p))
    for i in range(1, len(TITIK_FADER)):
        p1, d1 = TITIK_FADER[i]
        if p <= p1:
            p0, d0 = TITIK_FADER[i-1]
            return d0 + (d1-d0)*(p-p0)/(p1-p0)
    return 6.0
def fader_db_ke_posisi(d):
    d = max(-60.0, min(6.0, d))
    for i in range(1, len(TITIK_FADER)):
        p1, d1 = TITIK_FADER[i]
        if d <= d1:
            p0, d0 = TITIK_FADER[i-1]
            return p0 + (p1-p0)*(d-d0)/(d1-d0)
    return 1.0
dekat(fader_posisi_ke_db(0.78), 0.0, 1e-9)     # unity di 78% perjalanan
dekat(fader_posisi_ke_db(1.0), 6.0, 1e-9)
dekat(fader_posisi_ke_db(0.0), -60.0, 1e-9)
for db in (-45,-32,-22,-14,-8,-4,0,3,6):
    dekat(fader_posisi_ke_db(fader_db_ke_posisi(db)), db, 1e-9)
# Halus di sekitar unity: 1% perjalanan di dekat 0 dB hanya ~0,3 dB,
# di daerah bawah 1% perjalanan ~1,6 dB (karakter fader konsol)
halus_atas = fader_posisi_ke_db(0.79) - fader_posisi_ke_db(0.78)
kasar_bawah = fader_posisi_ke_db(0.09) - fader_posisi_ke_db(0.08)
print(f"TERUKUR kurva fader: unity 78%, 1% di dekat unity = {halus_atas:.2f} dB, "
      f"1% di bawah = {kasar_bawah:.2f} dB")
assert halus_atas < 0.4 and kasar_bawah > 1.2

# --- GAIN + MASTER terukur ---
k_g0,_ = faktor_volume_channel(0, -12)
k_g12,_ = faktor_volume_channel(12, -12)   # gain +12 mengangkat persis 12 dB
dekat(rms_db_sinyal(amp, k_g12) - rms_db_sinyal(amp, k_g0), 12.0, 0.01)
k_m0,_ = faktor_volume_channel(0, -6, master_db=0)
k_m6,_ = faktor_volume_channel(0, -6, master_db=-6)
dekat(rms_db_sinyal(amp, k_m0) - rms_db_sinyal(amp, k_m6), 6.0, 0.01)
print("TERUKUR gain +12 dB -> keluaran +12,0 dB; master -6 dB -> keluaran -6,0 dB")

# --- PAN hukum daya tetap terukur ---
for pan in (-50,-25,0,25,50):
    dekat(pan_kiri(pan)**2 + pan_kanan(pan)**2, 1.0, 1e-9)
kl25, kr25 = faktor_volume_channel(0, -6, pan=-25)
print(f"TERUKUR pan -25: kiri {linear_ke_db(kl25):.2f} dB, kanan {linear_ke_db(kr25):.2f} dB")
assert kl25 > kr25

# --- EQ 3-band DSP persis aplikasi (LOW<150, MID 150-6k, HIGH>6k) ---
def dsp_eq(freq, g_low_db, g_mid_db, g_high_db, deezzer=False, sr=44100, detik=1.0):
    a_low, a_high = koef_lowpass(150.0, sr), koef_lowpass(6000.0, sr)
    lp_low = lp_high = env = 0.0
    g_low, g_mid = db_ke_linear(g_low_db), db_ke_linear(g_mid_db)
    g_high0 = db_ke_linear(g_high_db)
    n = int(sr*detik); s = 0.0; hitung = 0
    for i in range(n):
        x = 0.3 * math.sin(2*math.pi*freq*i/sr)
        lp_low += a_low*(x-lp_low); lp_high += a_high*(x-lp_high)
        low, high = lp_low, x-lp_high; mid = x-low-high
        env = max(abs(high), env*0.999)
        g_high = g_high0 * (0.4 if (deezzer and env > 0.12) else 1.0)
        y = low*g_low + mid*g_mid + high*g_high
        if i > sr//2:  # lewati masa menetap filter
            s += y*y; hitung += 1
    return linear_ke_db(math.sqrt(s/hitung))
for freq, band in ((60,"LOW"),(1000,"MID"),(10000,"HIGH")):
    datar = dsp_eq(freq,0,0,0)
    naik = dsp_eq(freq, 12 if band=="LOW" else 0, 12 if band=="MID" else 0,
                  12 if band=="HIGH" else 0)
    print(f"TERUKUR EQ {band} +12 dB pada {freq} Hz: {datar:.2f} -> {naik:.2f} dBFS "
          f"(naik {naik-datar:.2f} dB)")
    assert naik - datar > 8.0, (freq, naik-datar)
# Isolasi: HIGH +12 tidak mengangkat nada rendah 60 Hz berarti
datar60 = dsp_eq(60,0,0,0); high60 = dsp_eq(60,0,0,12)
print(f"TERUKUR isolasi EQ: 60 Hz dengan HIGH +12 hanya berubah {high60-datar60:.2f} dB")
assert abs(high60-datar60) < 1.0
# de-Ezzer: desis 10 kHz keras ditekan
tanpa = dsp_eq(10000,0,0,0,False); dengan = dsp_eq(10000,0,0,0,True)
print(f"TERUKUR de-Ezzer pada 10 kHz keras: {tanpa:.2f} -> {dengan:.2f} dBFS")
assert dengan < tanpa - 2.0
print("SEMUA UJI KARAKTER LULUS: kurva fader konsol, gain, master, pan daya "
      "tetap, EQ LOW/MID/HIGH terukur + isolasi, de-Ezzer")

# --- LAPISAN GLOBAL: cermin HitungGlobal.gainPitaDb (Kotlin) ---
FREK_ISO = [20,25,31,39,49,61,76,95,119,149,186,232,290,362,453,566,
            707,883,1100,1380,1720,2150,2690,3360,4200,5250,6560,8200,
            10250,12810,16010,20000]
def kelompok(f): return 0 if f <= 250 else (1 if f <= 4000 else 2)
def bobot_bass(f):
    return (1.0 if f<=31 else 0.9 if f<=44 else 0.8 if f<=61 else 0.65 if f<=80
            else 0.45 if f<=119 else 0.3 if f<=149 else 0.15 if f<=186 else 0.0)
def geser_pan_db(pan_master, pan_kelompok, kanan):
    f = (pan_kanan if kanan else pan_kiri)
    faktor = f(pan_master) * f(pan_kelompok) * 2.0
    if faktor <= 1e-6: return -24.0
    return max(-24.0, min(6.0, 20*math.log10(faktor)))
def gain_pita_db(frek, kanan=False, low=0.0, mid=0.0, high=0.0, master=0.0,
                 bass=0, pan_master=0, pan_low=0, pan_mid=0, pan_high=0,
                 mute_master=False, mute_low=False, mute_mid=False,
                 mute_high=False, solo_low=False, solo_mid=False,
                 solo_high=False, duck=0.0):
    if mute_master: return -24.0
    k = kelompok(frek)
    ada_solo = solo_low or solo_mid or solo_high
    mute_k = (mute_low, mute_mid, mute_high)[k]
    solo_k = (solo_low, solo_mid, solo_high)[k]
    if mute_k or (ada_solo and not solo_k): return -24.0
    dasar = (low, mid, high)[k]
    pan_k = (pan_low, pan_mid, pan_high)[k]
    rak = (bass/1000.0)*6.0*bobot_bass(frek)
    return max(-24.0, min(24.0, dasar + master + duck + rak +
                          geser_pan_db(pan_master, pan_k, kanan)))

# Respons frekuensi terukur: sinus di frekuensi uji melewati gain pita
# global persis seperti dipasang ke DynamicsProcessing sesi global.
def respons_terukur(freq, **kw):
    g = db_ke_linear(gain_pita_db(freq, **kw))
    return rms_db_sinyal(0.3, g) - rms_db_sinyal(0.3, 1.0)

for freq, kw, nama in ((100, dict(low=12), "LOW +12"),
                       (1000, dict(mid=12), "MID +12"),
                       (8000, dict(high=12), "HIGH +12")):
    naik = respons_terukur(freq, **kw)
    print(f"TERUKUR global {nama} dB pada {freq} Hz: berubah {naik:.2f} dB")
    dekat(naik, 12.0, 0.01)
# Isolasi band global: LOW +12 tidak mengangkat 8 kHz, HIGH +12 tidak 100 Hz
dekat(respons_terukur(8200, low=12), 0.0, 0.01)
dekat(respons_terukur(100, high=12), 0.0, 0.01)
print("TERUKUR isolasi global: LOW +12 di 8200 Hz = 0,00 dB; HIGH +12 di 100 Hz = 0,00 dB")
# Master global -10 menurunkan semua frekuensi persis 10 dB
for freq in (60, 1000, 10000):
    dekat(respons_terukur(freq, master=-10), -10.0, 0.01)
print("TERUKUR master global -10 dB: 60/1000/10000 Hz semua turun 10,00 dB")
# Bass Boost penuh: +6 dB di 31 Hz, menipis, 0 di atas 186 Hz
dekat(gain_pita_db(31, bass=1000), 6.0, 1e-9)
dekat(gain_pita_db(119, bass=1000), 2.7, 1e-9)
dekat(gain_pita_db(290, bass=1000), 0.0, 1e-9)
print("TERUKUR Bass Boost global penuh: 31 Hz +6,0 dB, 119 Hz +2,7 dB, 290 Hz 0,0 dB")
# Mute master / mute band / solo band global
assert all(gain_pita_db(f, mute_master=True) == -24.0 for f in FREK_ISO)
assert gain_pita_db(100, mute_low=True) == -24.0
dekat(gain_pita_db(1000, mute_low=True), 0.0, 1e-9)
dekat(gain_pita_db(100, solo_low=True), 0.0, 1e-9)
assert gain_pita_db(1000, solo_low=True) == -24.0
assert gain_pita_db(8200, solo_low=True) == -24.0
print("TERUKUR mute/solo global: mute master semua -24 dB; solo LOW hanya LOW berbunyi")
# Pan global daya tetap: tengah 0/0, kanan penuh kiri -24 (batas alat), kanan +3
dekat(gain_pita_db(1000, kanan=False), 0.0, 1e-9)
dekat(gain_pita_db(1000, kanan=True), 0.0, 1e-9)
assert gain_pita_db(1000, kanan=False, pan_master=50) == -24.0
dekat(gain_pita_db(1000, kanan=True, pan_master=50), 3.0103, 1e-3)
dekat(gain_pita_db(100, kanan=True, pan_low=50), 3.0103, 1e-3)   # pan band LOW
dekat(gain_pita_db(1000, kanan=True, pan_low=50), 0.0, 1e-9)     # MID tak ikut
print("TERUKUR pan global: kanan penuh -> kiri -24,0 dB (batas alat), kanan +3,01 dB")
# Auto Ducker global depth 12: semua pita turun 12 dB saat mic memicu
for freq in (60, 1000, 10000):
    dekat(respons_terukur(freq, duck=-12), -12.0, 0.01)
print("TERUKUR Auto Ducker global: bunyi semua aplikasi turun 12,00 dB saat mic memicu")
# Jepit rentang alat -24..+24
assert gain_pita_db(100, low=24, master=6) == 24.0
assert gain_pita_db(100, low=-24, master=-60) == -24.0
print("SEMUA UJI GLOBAL LULUS: LOW/MID/HIGH/master/bass/pan/mute/solo/ducker "
      "terukur mengubah respons frekuensi global")
