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
import kotlin.math.abs
import kotlin.math.max

/**
 * Penangkapan audio aplikasi lain lewat izin RESMI Android:
 * MediaProjection (dialog persetujuan pengguna) + AudioPlaybackCapture
 * (Android 10/API 29 ke atas). Audio yang tertangkap masuk channel
 * "From Application..." dan melewati gain, fader, pan, EQ 3-band,
 * de-Ezzer, dan Auto Ducker sungguhan (diolah PCM di aplikasi ini).
 *
 * Batas jujur Android: aplikasi sumber boleh melarang penangkapan
 * (allowAudioPlaybackCapture=false) — contohnya YouTube. Audio aplikasi
 * seperti itu TIDAK akan tertangkap; yang masuk hanya senyap. Keadaan
 * itu dinyatakan terus terang di layar, bukan ditutupi tombol palsu.
 */
object TangkapAudio {

    data class Param(
        val gainKiri: Double, val gainKanan: Double,
        val eqLow: Double, val eqMid: Double, val eqHigh: Double,
        val deEzzer: Boolean
    )

    /** Diisi MainActivity: parameter channel From Application saat ini. */
    @Volatile var penyedia: (() -> Param)? = null
    @Volatile var berjalan = false
    @Volatile var levelDb = -120.0
    @Volatile var status = "Penangkapan belum dimulai."
    @Volatile var sinyalTerakhirMs = 0L
    @Volatile var mulaiMs = 0L

    fun didukung(): Boolean = Build.VERSION.SDK_INT >= 29

    /** Teks status jujur untuk layar, termasuk dugaan penolakan sistem. */
    fun statusJujur(): String {
        if (!didukung()) return "HP ini Android di bawah 10: penangkapan audio " +
            "aplikasi lain tidak disediakan Android."
        if (!berjalan) return status
        val sekarang = System.currentTimeMillis()
        val senyapDetik = (sekarang - max(sinyalTerakhirMs, mulaiMs)) / 1000
        return if (sinyalTerakhirMs > 0 && sekarang - sinyalTerakhirMs < 3000) {
            "Menangkap: audio aplikasi lain masuk channel dan melewati fader. " +
            "Level ${String.format(java.util.Locale("id", "ID"), "%.1f", levelDb)} dB."
        } else if (senyapDetik >= 6) {
            "Izin tangkap aktif, tetapi sudah $senyapDetik detik tidak ada audio " +
            "tertangkap. Kemungkinan: aplikasi sumber belum berbunyi, atau aplikasi " +
            "itu melarang penangkapan (contohnya YouTube — audionya memang ditandai " +
            "tidak boleh ditangkap). Untuk YouTube pakai panel YouTube di dalam " +
            "PLA Mixer, audionya diputar aplikasi ini sendiri sehingga fader bekerja."
        } else {
            "Menangkap: menunggu audio aplikasi lain berbunyi..."
        }
    }

    fun mulai(ctx: Context, resultCode: Int, data: Intent) {
        val intent = Intent(ctx, LayananTangkap::class.java).apply {
            putExtra("resultCode", resultCode)
            putExtra("data", data)
        }
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
        else ctx.startService(intent)
    }

    fun berhenti(ctx: Context) {
        berjalan = false
        status = "Penangkapan dihentikan."
        levelDb = -120.0
        try { ctx.stopService(Intent(ctx, LayananTangkap::class.java)) } catch (e: Exception) { }
    }
}

class LayananTangkap : Service() {
    private var projection: MediaProjection? = null
    @Volatile private var jalan = false
    private var thread: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        buatNotifikasi()
        val resultCode = intent?.getIntExtra("resultCode", 0) ?: 0
        @Suppress("DEPRECATION")
        val data: Intent? = intent?.getParcelableExtra("data")
        if (data == null || Build.VERSION.SDK_INT < 29) {
            TangkapAudio.status = "Penangkapan gagal: izin tangkap tidak lengkap."
            stopSelf(); return START_NOT_STICKY
        }
        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            val proj = mpm.getMediaProjection(resultCode, data)
            projection = proj
            proj.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() {
                    jalan = false
                    TangkapAudio.berjalan = false
                    TangkapAudio.status = "Izin tangkap dicabut sistem/pengguna."
                    stopSelf()
                }
            }, null)
            jalan = true
            TangkapAudio.berjalan = true
            TangkapAudio.mulaiMs = System.currentTimeMillis()
            TangkapAudio.sinyalTerakhirMs = 0L
            TangkapAudio.status = "Menangkap audio aplikasi lain."
            thread = Thread { jalankanTangkap(proj) }.apply { start() }
        } catch (e: Exception) {
            TangkapAudio.berjalan = false
            TangkapAudio.status = "Penangkapan gagal dimulai: ${e.message}"
            stopSelf()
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
        val notif: Notification = Notification.Builder(this, "tangkap")
            .setContentTitle("PLA Mixer menangkap audio aplikasi lain")
            .setContentText("Audio masuk channel From Application dan melewati fader.")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(41, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(41, notif)
        }
    }

    private fun jalankanTangkap(proj: MediaProjection) {
        val sr = 44100
        val config = AudioPlaybackCaptureConfiguration.Builder(proj)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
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
                .setAudioPlaybackCaptureConfig(config)
                .build()
        } catch (e: Exception) {
            TangkapAudio.status = "Penangkapan ditolak sistem: ${e.message}"
            TangkapAudio.berjalan = false; stopSelf(); return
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
            TangkapAudio.status = "Keluaran audio gagal: ${e.message}"
            TangkapAudio.berjalan = false; stopSelf(); return
        }
        try {
            record.startRecording(); track.play()
            val masuk = ShortArray(2048)
            val keluar = ShortArray(2048)
            var lpLowL = 0.0; var lpHighL = 0.0; var lpLowR = 0.0; var lpHighR = 0.0
            var envHigh = 0.0
            val aLow = MixerMath.koefLowPass(150.0, sr)
            val aHigh = MixerMath.koefLowPass(6000.0, sr)
            while (jalan && TangkapAudio.berjalan) {
                val n = record.read(masuk, 0, masuk.size)
                if (n <= 0) continue
                val rms = MixerMath.rmsDb(masuk, n)
                TangkapAudio.levelDb = rms
                if (rms > -70.0) TangkapAudio.sinyalTerakhirMs = System.currentTimeMillis()
                val p = TangkapAudio.penyedia?.invoke()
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
                    val highL = xL - lpHighL; val highR = xR - lpHighR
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
            TangkapAudio.status = "Penangkapan berhenti karena galat: ${e.message}"
        } finally {
            TangkapAudio.berjalan = false
            TangkapAudio.levelDb = -120.0
            try { record.stop() } catch (e: Exception) { }
            try { track.stop() } catch (e: Exception) { }
            record.release(); track.release()
            try { projection?.stop() } catch (e: Exception) { }
            stopSelf()
        }
    }

    override fun onDestroy() {
        jalan = false
        TangkapAudio.berjalan = false
        super.onDestroy()
    }
}
