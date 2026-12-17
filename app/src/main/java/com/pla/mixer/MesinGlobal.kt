package com.pla.mixer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.sin

/**
 * Setelan mixer GLOBAL: satu-satunya bunyi yang dikontrol adalah bunyi
 * keseluruhan HP (semua aplikasi), seperti equalizer global pla-Manager.
 * Android tidak mengizinkan aplikasi pihak ketiga mengontrol fader/pan/
 * mute aplikasi lain satu per satu, jadi tidak ada kontrol per aplikasi
 * di sini — semuanya global dan sungguhan.
 */
data class SetelanGlobal(
    val aktif: Boolean = false,
    val lowDb: Double = 0.0,
    val midDb: Double = 0.0,
    val highDb: Double = 0.0,
    val masterDb: Double = 0.0,
    val bassBoost: Int = 0,          // 0..1000, seperti BassBoost Android
    val panMaster: Int = 0,          // -50 kiri penuh .. 50 kanan penuh
    val panLow: Int = 0,
    val panMid: Int = 0,
    val panHigh: Int = 0,
    val muteMaster: Boolean = false,
    val muteLow: Boolean = false,
    val muteMid: Boolean = false,
    val muteHigh: Boolean = false,
    val soloLow: Boolean = false,
    val soloMid: Boolean = false,
    val soloHigh: Boolean = false,
    val duckDb: Double = 0.0         // 0 atau negatif (Auto Ducker global)
)

/** Hitungan murni gain pita global: diuji cerminnya di tests/logika_test.py. */
object HitungGlobal {
    val FREK_ISO = intArrayOf(
        20, 25, 31, 39, 49, 61, 76, 95, 119, 149, 186, 232, 290, 362, 453, 566,
        707, 883, 1100, 1380, 1720, 2150, 2690, 3360, 4200, 5250, 6560, 8200,
        10250, 12810, 16010, 20000
    )

    /** 0 = LOW (<=250 Hz), 1 = MID (<=4000 Hz), 2 = HIGH. */
    fun kelompok(frekHz: Int): Int = when {
        frekHz <= 250 -> 0
        frekHz <= 4000 -> 1
        else -> 2
    }

    /** Bobot rak rendah Bass Boost per frekuensi: menipis bertahap (pla-Manager). */
    fun bobotBass(frekHz: Int): Double = when {
        frekHz <= 31 -> 1.0
        frekHz <= 44 -> 0.9
        frekHz <= 61 -> 0.8
        frekHz <= 80 -> 0.65
        frekHz <= 119 -> 0.45
        frekHz <= 149 -> 0.3
        frekHz <= 186 -> 0.15
        else -> 0.0
    }

    private fun panKiri(pan: Int): Double = cos((pan + 50) / 100.0 * Math.PI / 2.0)
    private fun panKanan(pan: Int): Double = sin((pan + 50) / 100.0 * Math.PI / 2.0)

    /**
     * Geseran pan global satu sisi dalam dB (hukum daya tetap, pan master
     * dan pan kelompok bertumpuk). Di tengah hasilnya 0 dB; sisi yang
     * ditinggalkan paling dalam -24 dB (batas alat equalizer global,
     * dinyatakan jujur di aplikasi — bukan senyap mutlak).
     */
    fun geserPanDb(panMaster: Int, panKelompok: Int, kanan: Boolean): Double {
        val fMaster = if (kanan) panKanan(panMaster) else panKiri(panMaster)
        val fKelompok = if (kanan) panKanan(panKelompok) else panKiri(panKelompok)
        val faktor = fMaster * fKelompok * 2.0
        if (faktor <= 0.000001) return -24.0
        return (20.0 * log10(faktor)).coerceIn(-24.0, 6.0)
    }

    /**
     * Gain akhir satu pita global: fader kelompok LOW/MID/HIGH + master +
     * Auto Ducker + rak Bass Boost + geseran pan sisi itu, dijepit
     * -24..+24 dB (rentang alat). Mute master / mute kelompok / solo
     * kelompok lain menarik pita ke -24 dB.
     */
    fun gainPitaDb(frekHz: Int, kanan: Boolean, s: SetelanGlobal): Double {
        if (s.muteMaster) return -24.0
        val k = kelompok(frekHz)
        val adaSolo = s.soloLow || s.soloMid || s.soloHigh
        val muteKelompok = when (k) { 0 -> s.muteLow; 1 -> s.muteMid; else -> s.muteHigh }
        val soloKelompok = when (k) { 0 -> s.soloLow; 1 -> s.soloMid; else -> s.soloHigh }
        if (muteKelompok || (adaSolo && !soloKelompok)) return -24.0
        val dasarKelompok = when (k) { 0 -> s.lowDb; 1 -> s.midDb; else -> s.highDb }
        val panKelompok = when (k) { 0 -> s.panLow; 1 -> s.panMid; else -> s.panHigh }
        val rakBass = (s.bassBoost / 1000.0) * 6.0 * bobotBass(frekHz)
        val total = dasarKelompok + s.masterDb + s.duckDb + rakBass +
            geserPanDb(s.panMaster, panKelompok, kanan)
        return total.coerceIn(-24.0, 24.0)
    }
}

/**
 * Mesin mixer/equalizer GLOBAL — mekanisme yang sama dengan
 * GlobalFxEngine pla-Manager yang terbukti bekerja:
 * 1. Sesi campuran global (audio session 0) ditempeli saat layanan jalan,
 *    menjangkau pemutaran aplikasi mana pun.
 * 2. Aplikasi yang mulai memutar menyiarkan
 *    ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION; layanan menangkapnya dan
 *    menempelkan efek yang sama ke sesi itu, dilepas saat sesi ditutup.
 * 3. Mesin utama DynamicsProcessing (API 28+): EQ 32 pita ISO per kanal
 *    kiri/kanan (pan global sungguhan lewat gain pita per kanal) +
 *    Limiter pengaman. Cadangan API < 28: Equalizer bawaan + BassBoost
 *    (pan global tidak tersedia di cadangan, dinyatakan jujur).
 *
 * Saklar mati = tidak ada satu pun efek menempel, di sesi mana pun.
 * BATAS JUJUR: sebagian ROM/HP membatasi efek sesi 0 dan antar-aplikasi;
 * keberhasilan di perangkat tertentu hanya terbukti di perangkat itu.
 */
object MesinGlobal {
    @Volatile var setelan: SetelanGlobal = SetelanGlobal()

    private class SesiFx(val sessionId: Int) {
        var dp: DynamicsProcessing? = null
        var eq: Equalizer? = null
        var bass: BassBoost? = null
        var dpKey: String? = null
        var dpBuatUlang: Runnable? = null
        fun ada(): Boolean = dp != null || eq != null || bass != null
        fun lepas() {
            dpBuatUlang?.let { handler.removeCallbacks(it) }
            dpBuatUlang = null
            try { dp?.release() } catch (_: Throwable) {}
            try { eq?.release() } catch (_: Throwable) {}
            try { bass?.release() } catch (_: Throwable) {}
            dp = null; eq = null; bass = null
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val sesi = LinkedHashMap<Int, SesiFx>()
    private val sesiPaket = HashMap<Int, String>()

    fun pakaiDynamicsProcessing(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P

    fun labelMesin(): String =
        if (pakaiDynamicsProcessing()) "DynamicsProcessing 32 pita + Limiter"
        else "Equalizer bawaan perangkat (cadangan, pan global tidak tersedia)"

    @Synchronized
    fun tempel(sessionId: Int, namaPaket: String? = null): Boolean {
        if (sessionId < 0) return false
        if (!setelan.aktif) return false
        if (namaPaket != null) sesiPaket[sessionId] = namaPaket
        sesi[sessionId]?.let { terapkanKe(it); return true }
        val fx = SesiFx(sessionId)
        if (pakaiDynamicsProcessing()) {
            fx.dp = cobaBuatDp(sessionId)
            if (fx.dp != null) fx.dpKey = kunciSetelan()
        }
        if (fx.dp == null) {
            fx.eq = try { Equalizer(0, sessionId) } catch (_: Throwable) { null }
        }
        fx.bass = try { BassBoost(0, sessionId) } catch (_: Throwable) { null }
        if (!fx.ada()) return false
        sesi[sessionId] = fx
        terapkanKe(fx)
        return true
    }

    private fun cobaBuatDp(sessionId: Int): DynamicsProcessing? {
        return try {
            val s = setelan
            fun eqKanal(kanan: Boolean): DynamicsProcessing.Eq {
                val eq = DynamicsProcessing.Eq(true, true, HitungGlobal.FREK_ISO.size)
                HitungGlobal.FREK_ISO.forEachIndexed { i, frek ->
                    eq.setBand(i, DynamicsProcessing.EqBand(
                        true, frek.toFloat(),
                        HitungGlobal.gainPitaDb(frek, kanan, s).toFloat()))
                }
                return eq
            }
            val builder = DynamicsProcessing.Config.Builder(
                DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
                2,
                true, HitungGlobal.FREK_ISO.size,
                false, 1,
                false, 1,
                true
            )
            builder.setPreEqByChannelIndex(0, eqKanal(false))
            builder.setPreEqByChannelIndex(1, eqKanal(true))
            builder.setLimiterAllChannelsTo(
                DynamicsProcessing.Limiter(true, true, 0, 1f, 250f, 10f, -1f, 0f)
            )
            DynamicsProcessing(0, sessionId, builder.build())
        } catch (_: Throwable) {
            null
        }
    }

    /** Kunci setelan (dibulatkan 0,1 dB) agar buat-ulang hanya saat berubah. */
    private fun kunciSetelan(): String {
        val s = setelan
        val kiri = HitungGlobal.FREK_ISO.joinToString(",") {
            String.format(java.util.Locale.US, "%.1f", HitungGlobal.gainPitaDb(it, false, s))
        }
        val kanan = HitungGlobal.FREK_ISO.joinToString(",") {
            String.format(java.util.Locale.US, "%.1f", HitungGlobal.gainPitaDb(it, true, s))
        }
        return "$kiri|$kanan|${s.bassBoost}"
    }

    @Synchronized
    fun terapkanSemua() {
        if (!setelan.aktif) { lepasSemua(); return }
        sesi.values.forEach { terapkanKe(it) }
    }

    private fun terapkanKe(fx: SesiFx) {
        val s = setelan
        try {
            fx.dp?.let { dp ->
                val kunci = kunciSetelan()
                if (fx.dpKey != kunci) {
                    // DynamicsProcessing yang hidup tidak bisa diubah pitanya;
                    // buat ulang, digabung jeda 150 ms seperti pla-Manager.
                    fx.dpBuatUlang?.let { handler.removeCallbacks(it) }
                    val sessionId = fx.sessionId
                    val tugas = Runnable {
                        synchronized(MesinGlobal) {
                            if (sesi[sessionId] === fx) {
                                try { fx.dp?.release() } catch (_: Throwable) {}
                                fx.dp = cobaBuatDp(sessionId)
                                fx.dpKey = kunciSetelan()
                                try { fx.dp?.setEnabled(setelan.aktif) } catch (_: Throwable) {}
                                if (fx.dp == null && fx.eq == null) {
                                    fx.eq = try { Equalizer(0, sessionId) }
                                        catch (_: Throwable) { null }
                                    terapkanKe(fx)
                                }
                            }
                        }
                    }
                    fx.dpBuatUlang = tugas
                    handler.postDelayed(tugas, 150)
                }
                try { dp.setEnabled(s.aktif) } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        try {
            fx.eq?.let { eq ->
                eq.enabled = s.aktif
                if (s.aktif) {
                    val rentang = eq.bandLevelRange
                    for (i in 0 until eq.numberOfBands.toInt()) {
                        val tengahHz = try {
                            eq.getCenterFreq(i.toShort()) / 1000
                        } catch (_: Throwable) { 0 }
                        val terdekat = HitungGlobal.FREK_ISO.minByOrNull {
                            kotlin.math.abs(it - tengahHz)
                        } ?: HitungGlobal.FREK_ISO[0]
                        val levelMb = (HitungGlobal.gainPitaDb(terdekat, false, s) * 100)
                            .toInt().coerceIn(rentang[0].toInt(), rentang[1].toInt()).toShort()
                        try { eq.setBandLevel(i.toShort(), levelMb) } catch (_: Throwable) {}
                    }
                }
            }
        } catch (_: Throwable) {}
        try {
            fx.bass?.let { bass ->
                bass.enabled = s.aktif && s.bassBoost > 0 && !s.muteMaster && !s.muteLow
                if (bass.strengthSupported) {
                    try { bass.setStrength(s.bassBoost.toShort()) } catch (_: Throwable) {}
                }
            }
        } catch (_: Throwable) {}
    }

    @Synchronized
    fun lepasSesi(sessionId: Int) {
        sesi.remove(sessionId)?.lepas()
        sesiPaket.remove(sessionId)
    }

    /**
     * Segarkan tempelan: sesi global ditempel lagi, sesi aplikasi lain
     * yang dikenal dilepas lalu ditempeli ulang dari nol. Mengembalikan
     * jumlah sesi menempel, atau -1 bila mixer global sedang mati
     * (tidak menyalakan diam-diam).
     */
    @Synchronized
    fun segarkanTempelan(): Int {
        if (!setelan.aktif) return -1
        val dikenal = sesiPaket.toMap()
        sesi.values.forEach { it.lepas() }
        sesi.clear(); sesiPaket.clear()
        tempel(0)
        for ((sessionId, paket) in dikenal) {
            if (sessionId != 0) tempel(sessionId, paket)
        }
        terapkanSemua()
        return sesi.size
    }

    @Synchronized
    fun lepasSemua() {
        sesi.values.forEach { it.lepas() }
        sesi.clear(); sesiPaket.clear()
    }

    @Synchronized fun sesiGlobalMenempel(): Boolean = sesi.containsKey(0)
    @Synchronized fun jumlahSesiLain(): Int = sesi.keys.count { it != 0 }
}

/**
 * Layanan latar depan Mixer Global, pola GlobalEqualizerService
 * pla-Manager: menempel ke sesi campuran global (0), menangkap siaran
 * sesi efek aplikasi lain, notifikasi dengan tombol matikan.
 */
class LayananGlobal : Service() {
    companion object {
        const val AKSI_BERHENTI = "com.pla.mixer.action.BERHENTI_GLOBAL"
        private const val KANAL_ID = "mixer_global"
        private const val NOTIF_ID = 4545
    }

    private var penerimaTerdaftar = false

    private val penerimaSesi = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val sessionId = intent.getIntExtra(AudioEffect.EXTRA_AUDIO_SESSION, -1)
            if (sessionId <= 0) return
            when (intent.action) {
                AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION -> {
                    val paket = intent.getStringExtra(AudioEffect.EXTRA_PACKAGE_NAME)
                    if (paket != packageName) {
                        MesinGlobal.tempel(sessionId, paket)
                        segarkanNotifikasi()
                    }
                }
                AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION -> {
                    MesinGlobal.lepasSesi(sessionId)
                    segarkanNotifikasi()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        startForeground(NOTIF_ID, buatNotifikasi())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == AKSI_BERHENTI) {
            MesinGlobal.setelan = MesinGlobal.setelan.copy(aktif = false)
            getSharedPreferences("pla_mixer", MODE_PRIVATE).edit()
                .putBoolean("globalAktif", false).apply()
            MesinGlobal.lepasSemua()
            stopSelf()
            return START_NOT_STICKY
        }
        MesinGlobal.tempel(0)
        daftarkanPenerima()
        segarkanNotifikasi()
        return START_STICKY
    }

    private fun daftarkanPenerima() {
        if (penerimaTerdaftar) return
        val filter = IntentFilter().apply {
            addAction(AudioEffect.ACTION_OPEN_AUDIO_EFFECT_CONTROL_SESSION)
            addAction(AudioEffect.ACTION_CLOSE_AUDIO_EFFECT_CONTROL_SESSION)
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(penerimaSesi, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                registerReceiver(penerimaSesi, filter)
            }
            penerimaTerdaftar = true
        } catch (_: Throwable) {}
    }

    private fun buatNotifikasi(): Notification {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val kanal = NotificationChannel(
                KANAL_ID, "Mixer Global", NotificationManager.IMPORTANCE_LOW)
            getSystemService(NotificationManager::class.java).createNotificationChannel(kanal)
        }
        val bukaPi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val berhentiPi = PendingIntent.getService(
            this, 1, Intent(this, LayananGlobal::class.java).setAction(AKSI_BERHENTI),
            PendingIntent.FLAG_IMMUTABLE)
        val teks = "Mesin ${MesinGlobal.labelMesin()}. Sesi global " +
            (if (MesinGlobal.sesiGlobalMenempel()) "menempel" else "belum menempel") +
            "; ${MesinGlobal.jumlahSesiLain()} sesi aplikasi lain sedang ditempeli. " +
            "Fader LOW, MID, HIGH, dan MASTER mengontrol bunyi semua aplikasi."
        val pembangun = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, KANAL_ID)
        } else {
            @Suppress("DEPRECATION") Notification.Builder(this)
        }
        return pembangun
            .setContentTitle("Mixer Global Aktif")
            .setContentText(teks)
            .setStyle(Notification.BigTextStyle().bigText(teks))
            .setSmallIcon(R.drawable.ic_launcher)
            .setContentIntent(bukaPi)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel,
                "Matikan Mixer Global", berhentiPi)
            .setOngoing(true)
            .build()
    }

    private fun segarkanNotifikasi() {
        try {
            getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buatNotifikasi())
        } catch (_: Throwable) {}
    }

    override fun onDestroy() {
        if (penerimaTerdaftar) {
            try { unregisterReceiver(penerimaSesi) } catch (_: Throwable) {}
            penerimaTerdaftar = false
        }
        MesinGlobal.lepasSemua()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
