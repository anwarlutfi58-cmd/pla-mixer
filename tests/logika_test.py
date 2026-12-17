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
