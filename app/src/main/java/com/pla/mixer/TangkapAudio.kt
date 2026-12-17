package com.pla.mixer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.max

/**
 * Channel PER APLIKASI lewat penangkapan audio izin RESMI Android:
 * MediaProjection (dialog persetujuan pengguna, sekali untuk semua
 * channel) + AudioPlaybackCapture (Android 10/API 29 ke atas), satu
 * aliran tangkapan per aplikasi yang dipilih pengguna (disaring per
 * uid aplikasi itu). Bunyi tangkapan diputar ulang melewati channel
 * aplikasi tersebut — gain, fader, pan, Mute, Solo, EQ LOW/MID/HIGH,
 * de-Ezzer, dan Auto Ducker channel itu sungguhan bekerja pada PCM-nya,
 * sementara aplikasinya tetap berjalan di luar PLA Mixer.
 *
 * Batas jujur Android: aplikasi sumber boleh melarang penangkapan
 * (allowAudioPlaybackCapture=false) — contohnya YouTube. Bunyi aplikasi
 * seperti itu TIDAK tertangkap; yang masuk hanya senyap, dan keadaan
 * itu dinyatakan terus terang DI CHANNEL aplikasi itu. Untuk aplikasi
 * seperti itu yang tetap bekerja adalah lapisan mixer global dan
 * kontrol sesi medianya, bukan fader channel tangkapannya.
 *
 * Catatan jujur lain: bunyi asli aplikasi sumber tetap terdengar dari
 * aplikasinya sendiri; tangkapan diputar ulang lewat channel, jadi
 * bila terdengar dobel, kecilkan volume di aplikasi sumbernya.
 */
object TangkapAudio {

    data class Param(
        val gainKiri: Double, val gainKanan: Double,
        val eqLow: Double, val eqMid: Double, val eqHigh: Double,
        val deEzzer: Boolean
    )

    class Keadaan {
        @Volatile var berjalan = false
        @Volatile var levelDb = -120.0
        @Volatile var status = "Penangkapan channel ini belum dimulai."
        @Volatile var sinyalTerakhirMs = 0L
        @Volatile var mulaiMs = 0L
    }

    /** Diisi MainActivity: parameter channel aplikasi [paket] saat ini. */
    @Volatile var penyedia: ((paket: String) -> Param)? = null
    @Volatile var izinAktif = false
    val keadaan = ConcurrentHashMap<String, Keadaan>()

    fun didukung(): Boolean = Build.VERSION.SDK_INT >= 29

    fun keadaanUntuk(paket: String): Keadaan =
        keadaan.getOrPut(paket) { Keadaan() }

    /** Teks status jujur per channel aplikasi, termasuk penolakan sistem. */
    fun statusJujur(paket: String, namaAplikasi: String): String {
        if (!didukung()) return "HP ini Android di bawah 10: penangkapan audio " +
            "aplikasi lain tidak disediakan Android. Yang bekerja hanya mixer global."
        val k = keadaanUntuk(paket)
        if (!k.berjalan) return k.status
        val sekarang = System.currentTimeMillis()
        val senyapDetik = (sekarang - max(k.sinyalTerakhirMs, k.mulaiMs)) / 1000
        val nama = namaAplikasi.ifBlank { "aplikasi ini" }
        return if (k.sinyalTerakhirMs > 0 && sekarang - k.sinyalTerakhirMs < 3000) {
            "Menangkap $nama: bunyinya masuk channel ini dan melewati " +
            "fader, gain, pan, Mute, Solo, dan EQ channel ini. Level " +
            "${String.format(java.util.Locale("id", "ID"), "%.1f", k.levelDb)} dB."
        } else if (senyapDetik >= 6) {
            "Izin tangkap aktif, tetapi sudah $senyapDetik detik tidak ada bunyi " +
            "$nama tertangkap. Kemungkinan: $nama belum berbunyi, atau $nama " +
            "melarang penangkapan audionya (contohnya YouTube — audionya memang " +
            "ditandai tidak boleh ditangkap, jadi fader channel ini tidak bisa " +
            "bekerja pada bunyi yang tidak tertangkap). Yang tetap bekerja untuk " +
            "$nama adalah mixer global (LOW, MID, HIGH, MASTER) dan kontrol " +
            "sesi medianya di bawah."
        } else {
            "Menangkap $nama: menunggu aplikasinya berbunyi..."
        }
    }

    /** Mulai dengan izin baru: [paket] aplikasi channel yang meminta. */
    fun mulai(ctx: Context, resultCode: Int, data: Intent, paket: String) {
        val intent = Intent(ctx, LayananTangkap::class.java).apply {
            putExtra("resultCode", resultCode)
            putExtra("data", data)
            putExtra("paket", paket)
        }
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
        else ctx.startService(intent)
    }

    /** Tambah channel aplikasi lain memakai izin tangkap yang sudah aktif. */
    fun tambahChannel(ctx: Context, paket: String) {
        val intent = Intent(ctx, LayananTangkap::class.java).apply {
            putExtra("paket", paket)
        }
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
        else ctx.startService(intent)
    }

    fun berhentiChannel(ctx: Context, paket: String) {
        keadaanUntuk(paket).apply {
            berjalan = false
            status = "Penangkapan channel ini dihentikan."
            levelDb = -120.0
        }
        val intent = Intent(ctx, LayananTangkap::class.java).apply {
            putExtra("berhentiPaket", paket)
        }
        try { ctx.startService(intent) } catch (e: Exception) { }
    }

    fun berhentiSemua(ctx: Context) {
        keadaan.values.forEach {
            it.berjalan = false
            it.status = "Penangkapan dihentikan."
            it.levelDb = -120.0
        }
        izinAktif = false
        try { ctx.stopService(Intent(ctx, LayananTangkap::class.java)) }
        catch (e: Exception) { }
    }
}

class LayananTangkap : Service() {
    private var projection: MediaProjection? = null
    private val aliranJalan = ConcurrentHashMap<String, Boolean>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        buatNotifikasi()
        val berhentiPaket = intent?.getStringExtra("berhentiPaket")
        if (berhentiPaket != null) {
            aliranJalan[berhentiPaket] = false
            if (aliranJalan.values.none { it }) {
                TangkapAudio.izinAktif = false
                try { projection?.stop() } catch (e: Exception) { }
                stopSelf()
            }
            return START_NOT_STICKY
        }
        val paket = intent?.getStringExtra("paket") ?: ""
        if (projection == null) {
            val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
            @Suppress("DEPRECATION")
            val data: Intent? = intent?.getParcelableExtra("data")
            if (data == null || Build.VERSION.SDK_INT < 29) {
                TangkapAudio.keadaanUntuk(paket).status =
                    "Penangkapan gagal: izin tangkap tidak lengkap."
                stopSelf(); return START_NOT_STICKY
            }
            try {
                val mpm = getSystemService(MEDIA_PROJECTION_SERVICE)
                    as MediaProjectionManager
                val proj = mpm.getMediaProjection(resultCode, data)
                projection = proj
                TangkapAudio.izinAktif = true
                proj.registerCallback(object : MediaProjection.Callback() {
                    override fun onStop() {
                        aliranJalan.keys.forEach { aliranJalan[it] = false }
                        TangkapAudio.izinAktif = false
                        TangkapAudio.keadaan.values.forEach {
                            it.berjalan = false
                            it.status = "Izin tangkap dicabut sistem/pengguna."
                        }
                        stopSelf()
                    }
                }, null)
            } catch (e: Exception) {
                TangkapAudio.keadaanUntuk(paket).status =
                    "Penangkapan gagal dimulai: ${e.message}"
                stopSelf(); return START_NOT_STICKY
            }
        }
        val proj = projection
        if (proj != null && aliranJalan[paket] != true) {
            aliranJalan[paket] = true
            val k = TangkapAudio.keadaanUntuk(paket)
            k.berjalan = true
            k.mulaiMs = System.currentTimeMillis()
            k.sinyalTerakhirMs = 0L
            k.status = "Menangkap audio aplikasi ini."
            Thread { jalankanAliran(proj, paket) }.start()
        }
        return START_NOT_STICKY
    }

    private fun buatNotifikasi() {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(
                "tangkap", "Penangkapan audio PLA Mixer",
                NotificationManager.IMPORTANCE_LOW))
        }
        val pembangun = if (Build.VERSION.SDK_INT >= 26) {
            Notification.Builder(this, "tangkap")
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        val notif = pembangun
            .setContentTitle("PLA Mixer menangkap audio aplikasi")
            .setContentText("Bunyi aplikasi masuk channel-nya dan melewati fader channel itu.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(41, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(41, notif)
        }
    }

    private fun jalankanAliran(proj: MediaProjection, paket: String) {
        val k = TangkapAudio.keadaanUntuk(paket)
        val sr = 44100
        val pembangunConfig = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
        if (paket.isNotBlank()) {
            try {
                val uid = packageManager.getApplicationInfo(paket, 0).uid
                pembangunConfig.addMatchingUid(uid)
            } catch (e: Exception) {
                k.status = "Aplikasi channel ini tidak ditemukan di HP."
                k.berjalan = false; aliranJalan[paket] = false; return
            }
        }
        val format = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sr)
            .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
            .build()
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_STEREO,
            AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord.Builder()
                .setAudioFormat(format)
                .setBufferSizeInBytes(max(minBuf, sr))
                .setAudioPlaybackCaptureConfig(pembangunConfig.build())
                .build()
        } catch (e: Exception) {
            k.status = "Penangkapan channel ini ditolak sistem: ${e.message}"
            k.berjalan = false; aliranJalan[paket] = false; return
        }
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(max(minBuf, sr))
                .build()
        } catch (e: Exception) {
            record.release()
            k.status = "Keluaran audio channel ini gagal: ${e.message}"
            k.berjalan = false; aliranJalan[paket] = false; return
        }
        try {
            record.startRecording(); track.play()
            val masuk = ShortArray(2048)
            val keluar = ShortArray(2048)
            var lpLowL = 0.0; var lpHighL = 0.0; var lpLowR = 0.0; var lpHighR = 0.0
            var envHigh = 0.0
            val aLow = MixerMath.koefLowPass(150.0, sr)
            val aHigh = MixerMath.koefLowPass(6000.0, sr)
            while (aliranJalan[paket] == true && k.berjalan) {
                val n = record.read(masuk, 0, masuk.size)
                if (n <= 0) continue
                val rms = MixerMath.rmsDb(masuk, n)
                k.levelDb = rms
                if (rms > -70.0) k.sinyalTerakhirMs = System.currentTimeMillis()
                val p = TangkapAudio.penyedia?.invoke(paket)
                    ?: TangkapAudio.Param(0.0, 0.0, 0.0, 0.0, 0.0, false)
                val gLow = MixerMath.dbKeLinear(p.eqLow)
                val gMid = MixerMath.dbKeLinear(p.eqMid)
                val gHighAwal = MixerMath.dbKeLinear(p.eqHigh)
                var i = 0
                while (i + 1 < n) {
                    val xL = masuk[i] / 32768.0
                    val xR = masuk[i + 1] / 32768.0
                    lpLowL += aLow * (xL - lpLowL); lpHighL += aHigh * (xL - lpHighL)
                    lpLowR += aLow * (xR - lpLowR); lpHighR += aHigh * (xR - lpHighR)
                    val highL = xL - lpLowL; val highR = xR - lpLowR
                    envHigh = max(max(abs(highL), abs(highR)), envHigh * 0.999)
                    var gHigh = gHighAwal
                    if (p.deEzzer && envHigh > 0.12) gHigh *= 0.4
                    val yL = lpLowL * gLow + (xL - lpLowL - highL) * gMid + highL * gHigh
                    val yR = lpLowR * gLow + (xR - lpLowR - highR) * gMid + highR * gHigh
                    keluar[i] = (MixerMath.jepit(yL * p.gainKiri) * 32767)
                        .toInt().coerceIn(-32768, 32767).toShort()
                    keluar[i + 1] = (MixerMath.jepit(yR * p.gainKanan) * 32767)
                        .toInt().coerceIn(-32768, 32767).toShort()
                    i += 2
                }
                track.write(keluar, 0, n)
            }
        } catch (e: Exception) {
            k.status = "Penangkapan channel ini berhenti karena galat: ${e.message}"
        } finally {
            k.berjalan = false
            k.levelDb = -120.0
            aliranJalan[paket] = false
            try { record.stop() } catch (e: Exception) { }
            try { track.stop() } catch (e: Exception) { }
            record.release(); track.release()
        }
    }

    override fun onDestroy() {
        aliranJalan.keys.forEach { aliranJalan[it] = false }
        TangkapAudio.izinAktif = false
        TangkapAudio.keadaan.values.forEach { it.berjalan = false }
        super.onDestroy()
    }
}
