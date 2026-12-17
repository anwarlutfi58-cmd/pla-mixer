package com.pla.mixer

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.media.audiofx.Equalizer
import android.media.audiofx.Visualizer
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

/** Hitungan murni mixer: diuji cerminnya di tests/logika_test.py. */
object MixerMath {
    fun dbKeLinear(db: Double): Double = 10.0.pow(db / 20.0)
    fun linearKeDb(x: Double): Double = if (x <= 0.000001) -120.0 else 20.0 * log10(x)
    /** Pan -50 (kiri penuh) sampai 50 (kanan penuh), hukum daya tetap. */
    fun panKiri(pan: Int): Double = cos((pan + 50) / 100.0 * PI / 2.0)
    fun panKanan(pan: Int): Double = sin((pan + 50) / 100.0 * PI / 2.0)
    fun rmsDb(sampel: ShortArray, jumlah: Int): Double {
        if (jumlah <= 0) return -120.0
        var s = 0.0
        for (i in 0 until jumlah) { val v = sampel[i] / 32768.0; s += v * v }
        return linearKeDb(sqrt(s / jumlah))
    }
    /** Faktor pelan Auto Ducker dari kedalaman (depth) dB. */
    fun faktorDucker(depthDb: Double): Double = dbKeLinear(-abs(depthDb))
    fun koefLowPass(frekuensi: Double, sampleRate: Int): Double =
        1.0 - exp(-2.0 * PI * frekuensi / sampleRate)
    /**
     * Kurva fader mixer sungguhan (taper konsol): perjalanan penggeser
     * tidak lurus dB — daerah sekitar unity (0 dB di 78% perjalanan)
     * diberi ruang halus, daerah bawah cepat turun ke -60 dB, atas +6 dB.
     * Titik-titiknya meniru fader mixer digital pada umumnya.
     */
    private val TITIK_FADER = listOf(
        0.00 to -60.0, 0.08 to -45.0, 0.18 to -32.0, 0.30 to -22.0,
        0.42 to -14.0, 0.54 to -8.0, 0.66 to -4.0, 0.78 to 0.0,
        0.89 to 3.0, 1.00 to 6.0)
    fun faderPosisiKeDb(posisi: Double): Double {
        val p = posisi.coerceIn(0.0, 1.0)
        for (i in 1 until TITIK_FADER.size) {
            val (p1, d1) = TITIK_FADER[i]
            if (p <= p1) {
                val (p0, d0) = TITIK_FADER[i - 1]
                return d0 + (d1 - d0) * (p - p0) / (p1 - p0)
            }
        }
        return 6.0
    }
    fun faderDbKePosisi(db: Double): Double {
        val d = db.coerceIn(-60.0, 6.0)
        for (i in 1 until TITIK_FADER.size) {
            val (p1, d1) = TITIK_FADER[i]
            if (d <= d1) {
                val (p0, d0) = TITIK_FADER[i - 1]
                return p0 + (p1 - p0) * (d - d0) / (d1 - d0)
            }
        }
        return 1.0
    }
    fun jepit(x: Double): Double = tanh(x)
}

data class Kanal(
    var nama: String,
    var input: String,
    var output: String = "Master",
    var ext: String = "None",
    var gainDb: Double = 0.0,
    var faderDb: Double = 0.0,
    var pan: Int = 0,
    var mute: Boolean = false,
    var solo: Boolean = false,
    var fx: MutableList<String> = mutableListOf(),
    var appPkg: String = "",
    var appLabel: String = ""
) {
    fun keJson(): JSONObject = JSONObject().apply {
        put("nama", nama); put("input", input); put("output", output); put("ext", ext)
        put("gain", gainDb); put("fader", faderDb); put("pan", pan)
        put("mute", mute); put("solo", solo)
        put("fx", JSONArray(fx)); put("appPkg", appPkg); put("appLabel", appLabel)
    }
    companion object {
        fun dariJson(o: JSONObject): Kanal {
            val fxArr = o.optJSONArray("fx") ?: JSONArray()
            val fx = mutableListOf<String>()
            for (i in 0 until fxArr.length()) fx.add(fxArr.optString(i))
            return Kanal(
                o.optString("nama", "Channel"), o.optString("input", "None"),
                o.optString("output", "Master"), o.optString("ext", "None"),
                o.optDouble("gain", 0.0), o.optDouble("fader", 0.0), o.optInt("pan", 0),
                o.optBoolean("mute", false), o.optBoolean("solo", false), fx,
                o.optString("appPkg", ""), o.optString("appLabel", "")
            )
        }
    }
}

class MainActivity : Activity() {
    companion object {
        val PILIHAN_INPUT = listOf(
            "None", "Mic HP", "Stereo Input", "Music Player", "YouTube",
            "SoundPad", "Browser Audio", "From Application..."
        )
        val PILIHAN_OUTPUT = listOf("Master", "None")
        val PILIHAN_EXT = listOf("None")
        val PILIHAN_FX = listOf("Auto Ducker", "EQ 3-Band", "de-Ezzer")
        const val BATAS_ANDROID =
            "Cara kerja yang jujur: audio YouTube diputar DI DALAM PLA Mixer sendiri " +
            "(panel YouTube mencari lagu lalu memutar aliran audionya di aplikasi ini, " +
            "bukan membuka aplikasi YouTube), sehingga fader, gain, pan, Mute, Solo, " +
            "EQ LOW/MID/HIGH, FX, dan Auto Ducker channel YouTube benar-benar bekerja " +
            "pada bunyinya. Audio aplikasi lain ditangkap lewat izin resmi Android " +
            "(dialog persetujuan tangkap + AudioPlaybackCapture, Android 10 ke atas) " +
            "masuk channel From Application dan melewati fader-nya; tetapi aplikasi " +
            "sumber boleh melarang penangkapan — contohnya YouTube, audionya ditandai " +
            "tidak boleh ditangkap, jadi dari aplikasi YouTube yang masuk hanya senyap. " +
            "Keadaan itu dinyatakan terus terang di kartu channel. Mic, Music Player, " +
            "dan SoundPad juga sungguhan melewati mixer di dalam aplikasi ini."
    }

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var akar: LinearLayout
    private var bagian = "menu"
    private var halamanKanal = 0
    private val kanals = mutableListOf<Kanal>()
    // Auto Ducker (nilai bawaan preset Radio persis video)
    private var duckerDaya = true
    private var duckerPreset = "Radio"
    private var duckerPemicu = 0 // indeks channel pemicu (CH01)
    private var duckerThreshold = -34.0
    private var duckerDepth = 12.0
    private var duckerAttack = 16
    private var duckerHold = 220
    private var duckerRelease = 480
    private var faktorDuckSekarang = 1.0
    private var duckTerakhirAktif = 0L
    // EQ 3-band master/mic
    private var eqLow = 0.0; private var eqMid = 0.0; private var eqHigh = 0.0
    private var deEzzerDaya = false
    // Player & SoundPad
    private var player: MediaPlayer? = null
    private var playerUri = ""
    private var playerNama = ""
    private val padNama = MutableList(8) { "Pad ${it + 1}" }
    private val padUri = MutableList(8) { "" }
    private var padPlayer: MediaPlayer? = null
    // Mic
    @Volatile private var micJalan = false
    private var micThread: Thread? = null
    @Volatile private var micDb = -120.0
    private var monitorMic = false
    // YouTube diputar di dalam aplikasi (aliran audio sendiri)
    private var ytPlayer: MediaPlayer? = null
    private var ytEq: Equalizer? = null
    private var ytVisualizer: Visualizer? = null
    @Volatile private var ytLevelDb = -120.0
    private var ytJudul = ""
    private var ytStatus = "Belum ada lagu YouTube diputar di dalam PLA Mixer."
    private var ytHasil: List<YoutubeAudio.Hasil> = emptyList()
    private var statusTangkapView: TextView? = null
    private var webView: WebView? = null
    private var dockYoutube = "Dock L"
    private var youtubePenuh = false
    private var queryYoutube = "karaoke"
    // Audio I/O & scenes
    private var ioInput = "Mic HP"
    private var ioOutput = "Speaker HP"
    private var sampleRate = 44100
    private var bufferMs = 40
    private val scenes = mutableMapOf<String, String>()
    private val meterViews = mutableListOf<Pair<Int, TextView>>()
    private var posisiPlayerView: TextView? = null
    private var seekPlayerView: SeekBar? = null
    private var sedangMenggeserPlayer = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        muatPengaturan()
        TangkapAudio.penyedia = { paramTangkap() }
        akar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(16), dp(16), dp(16))
        }
        setContentView(ScrollView(this).apply { addView(akar) })
        tampilkan()
        handler.post(object : Runnable {
            override fun run() { perbaruiMeterDanDucker(); handler.postDelayed(this, 60) }
        })
    }

    override fun onPause() { super.onPause(); simpanPengaturan() }
    override fun onDestroy() {
        micJalan = false
        player?.release(); padPlayer?.release(); webView?.destroy()
        try { ytPlayer?.release() } catch (e: Exception) {}
        try { ytEq?.release() } catch (e: Exception) {}
        try { ytVisualizer?.release() } catch (e: Exception) {}
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun toast(pesan: String) = Toast.makeText(this, pesan, Toast.LENGTH_LONG).show()

    // ---------- penyimpanan ----------
    private fun prefs() = getSharedPreferences("pla_mixer", MODE_PRIVATE)

    private fun kanalBawaan(): MutableList<Kanal> = mutableListOf(
        Kanal("Mic", "Mic HP", faderDb = 0.0),
        Kanal("Stereo Input", "Stereo Input", faderDb = -6.0),
        Kanal("YouTube", "YouTube", faderDb = -6.0),
        Kanal("LOW", "None", faderDb = 0.0),
        Kanal("MID", "None", faderDb = 0.0),
        Kanal("HIGH", "None", faderDb = 0.0),
        Kanal("Sound FX", "SoundPad", faderDb = -6.0),
        Kanal("MASTER MAIN", "None", output = "Master", faderDb = 0.0)
    )

    private fun muatPengaturan() {
        val p = prefs()
        val jsonKanal = p.getString("kanals", null)
        kanals.clear()
        if (jsonKanal != null) {
            try {
                val arr = JSONArray(jsonKanal)
                for (i in 0 until arr.length()) kanals.add(Kanal.dariJson(arr.getJSONObject(i)))
            } catch (e: Exception) { kanals.clear() }
        }
        if (kanals.isEmpty()) kanals.addAll(kanalBawaan())
        duckerDaya = p.getBoolean("duckDaya", true)
        duckerPreset = p.getString("duckPreset", "Radio") ?: "Radio"
        duckerPemicu = p.getInt("duckPemicu", 0)
        duckerThreshold = p.getFloat("duckThreshold", -34f).toDouble()
        duckerDepth = p.getFloat("duckDepth", 12f).toDouble()
        duckerAttack = p.getInt("duckAttack", 16)
        duckerHold = p.getInt("duckHold", 220)
        duckerRelease = p.getInt("duckRelease", 480)
        eqLow = p.getFloat("eqLow", 0f).toDouble()
        eqMid = p.getFloat("eqMid", 0f).toDouble()
        eqHigh = p.getFloat("eqHigh", 0f).toDouble()
        deEzzerDaya = p.getBoolean("deEzzer", false)
        playerUri = p.getString("playerUri", "") ?: ""
        playerNama = p.getString("playerNama", "") ?: ""
        for (i in 0 until 8) {
            padNama[i] = p.getString("padNama$i", "Pad ${i + 1}") ?: "Pad ${i + 1}"
            padUri[i] = p.getString("padUri$i", "") ?: ""
        }
        dockYoutube = p.getString("dockYoutube", "Dock L") ?: "Dock L"
        queryYoutube = p.getString("queryYoutube", "karaoke") ?: "karaoke"
        ioInput = p.getString("ioInput", "Mic HP") ?: "Mic HP"
        ioOutput = p.getString("ioOutput", "Speaker HP") ?: "Speaker HP"
        sampleRate = p.getInt("sampleRate", 44100)
        bufferMs = p.getInt("bufferMs", 40)
        scenes.clear()
        try {
            val o = JSONObject(p.getString("scenes", "{}") ?: "{}")
            o.keys().forEach { scenes[it] = o.getString(it) }
        } catch (e: Exception) { }
    }

    private fun simpanPengaturan() {
        val arr = JSONArray()
        kanals.forEach { arr.put(it.keJson()) }
        val e = prefs().edit()
        e.putString("kanals", arr.toString())
        e.putBoolean("duckDaya", duckerDaya); e.putString("duckPreset", duckerPreset)
        e.putInt("duckPemicu", duckerPemicu)
        e.putFloat("duckThreshold", duckerThreshold.toFloat())
        e.putFloat("duckDepth", duckerDepth.toFloat())
        e.putInt("duckAttack", duckerAttack); e.putInt("duckHold", duckerHold)
        e.putInt("duckRelease", duckerRelease)
        e.putFloat("eqLow", eqLow.toFloat()); e.putFloat("eqMid", eqMid.toFloat())
        e.putFloat("eqHigh", eqHigh.toFloat()); e.putBoolean("deEzzer", deEzzerDaya)
        e.putString("playerUri", playerUri); e.putString("playerNama", playerNama)
        for (i in 0 until 8) { e.putString("padNama$i", padNama[i]); e.putString("padUri$i", padUri[i]) }
        e.putString("dockYoutube", dockYoutube); e.putString("queryYoutube", queryYoutube)
        e.putString("ioInput", ioInput); e.putString("ioOutput", ioOutput)
        e.putInt("sampleRate", sampleRate); e.putInt("bufferMs", bufferMs)
        val so = JSONObject(); scenes.forEach { (k, v) -> so.put(k, v) }
        e.putString("scenes", so.toString())
        e.apply()
    }

    // ---------- pembantu tampilan (satu baris satu kontrol, label jelas) ----------
    private fun teks(s: String, besar: Boolean = false, tebal: Boolean = false): TextView =
        TextView(this).apply {
            text = s
            textSize = if (besar) 22f else 16f
            if (tebal || besar) setTypeface(typeface, Typeface.BOLD)
            setPadding(0, dp(8), 0, dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

    private fun tombol(label: String, aksi: () -> Unit): Button = Button(this).apply {
        text = label
        contentDescription = label
        textSize = 17f
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            .apply { setMargins(0, dp(4), 0, dp(4)) }
        setOnClickListener { aksi() }
    }

    private fun isian(label: String, nilai: String, petunjuk: String,
                      berubah: (String) -> Unit): LinearLayout {
        val wadah = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wadah.addView(teks(label))
        val edit = EditText(this).apply {
            setText(nilai); hint = petunjuk; contentDescription = label; textSize = 17f
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        edit.setOnFocusChangeListener { _, fokus -> if (!fokus) { berubah(edit.text.toString()); simpanPengaturan() } }
        wadah.addView(edit)
        return wadah
    }

    private fun pilihan(label: String, opsi: List<String>, terpilih: String,
                        berubah: (String) -> Unit): LinearLayout {
        val wadah = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wadah.addView(teks(label))
        val spinner = Spinner(this).apply {
            contentDescription = label
            adapter = ArrayAdapter(this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item, opsi)
            setSelection(max(0, opsi.indexOf(terpilih)))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        var pertama = true
        spinner.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(p: AdapterView<*>?, v: View?, pos: Int, id: Long) {
                if (pertama) { pertama = false; return }
                berubah(opsi[pos]); simpanPengaturan()
            }
            override fun onNothingSelected(p: AdapterView<*>?) {}
        }
        wadah.addView(spinner)
        return wadah
    }

    /** Penggeser dengan nilai terbaca TalkBack, misalnya "Fader CH01 Mic, -20,4 dB". */
    private fun penggeser(label: String, minV: Double, maksV: Double, nilai: Double,
                          satuan: String, berubah: (Double) -> Unit): LinearLayout {
        val wadah = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val labelView = teks("$label: ${formatAngka(nilai)} $satuan")
        wadah.addView(labelView)
        val langkah = 600
        val seek = SeekBar(this).apply {
            max = langkah
            progress = (((nilai - minV) / (maksV - minV)) * langkah).toInt().coerceIn(0, langkah)
            contentDescription = "$label, ${formatAngka(nilai)} $satuan"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, prog: Int, dariPengguna: Boolean) {
                val v = minV + (maksV - minV) * prog / langkah
                labelView.text = "$label: ${formatAngka(v)} $satuan"
                seek.contentDescription = "$label, ${formatAngka(v)} $satuan"
                berubah(v)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) { simpanPengaturan() }
        })
        wadah.addView(seek)
        return wadah
    }

    /** Fader volume dengan kurva mixer sungguhan; nilai terbaca dalam dB. */
    private fun penggeserFader(label: String, nilaiDb: Double,
                               berubah: (Double) -> Unit): LinearLayout {
        val wadah = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        val labelView = teks("$label: ${formatAngka(nilaiDb)} dB")
        wadah.addView(labelView)
        val langkah = 600
        val seek = SeekBar(this).apply {
            max = langkah
            progress = (MixerMath.faderDbKePosisi(nilaiDb) * langkah).toInt()
                .coerceIn(0, langkah)
            contentDescription = "$label, ${formatAngka(nilaiDb)} dB"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, prog: Int, dariPengguna: Boolean) {
                val db = MixerMath.faderPosisiKeDb(prog.toDouble() / langkah)
                labelView.text = "$label: ${formatAngka(db)} dB"
                seek.contentDescription = "$label, ${formatAngka(db)} dB"
                berubah(db)
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) { simpanPengaturan() }
        })
        wadah.addView(seek)
        return wadah
    }

    private fun saklar(label: String, nilai: Boolean, berubah: (Boolean) -> Unit): Switch =
        Switch(this).apply {
            text = label; isChecked = nilai; textSize = 17f
            contentDescription = label
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(4), 0, dp(4)) }
            setOnCheckedChangeListener { _, c -> berubah(c); simpanPengaturan() }
        }

    private fun formatAngka(v: Double): String =
        String.format(java.util.Locale("id", "ID"), "%.1f", v)
    private fun namaCh(i: Int): String = "CH" + String.format("%02d", i + 1)

    // ---------- navigasi ----------
    private fun tampilkan() {
        meterViews.clear(); posisiPlayerView = null; seekPlayerView = null
        (webView?.parent as? ViewGroup)?.removeView(webView)
        akar.removeAllViews()
        when (bagian) {
            "menu" -> tampilMenu()
            "mixer" -> tampilMixer()
            "player" -> tampilPlayer()
            "fxrack" -> tampilFxRack()
            "routing" -> tampilRouting()
            "scenes" -> tampilScenes()
            "audioio" -> tampilAudioIo()
            "tentang" -> tampilTentang()
        }
    }

    private fun kepala(judul: String) {
        akar.addView(teks("PLA Mixer", besar = true))
        akar.addView(tombol("Kembali ke menu utama") { bagian = "menu"; tampilkan() })
        akar.addView(teks(judul, besar = true))
    }

    private fun tampilMenu() {
        akar.addView(teks("PLA Mixer", besar = true))
        akar.addView(teks("Mixer digital untuk HP: channel tidak terbatas, YouTube di dalam mixer, " +
            "Music Player, SoundPad, mic, FX Rack, Routing, Scenes, dan Audio I/O."))
        akar.addView(tombol("Mixer") { bagian = "mixer"; tampilkan() })
        akar.addView(tombol("Player") { bagian = "player"; tampilkan() })
        akar.addView(tombol("FX Rack") { bagian = "fxrack"; tampilkan() })
        akar.addView(tombol("Routing") { bagian = "routing"; tampilkan() })
        akar.addView(tombol("Scenes") { bagian = "scenes"; tampilkan() })
        akar.addView(tombol("Audio I/O") { bagian = "audioio"; tampilkan() })
        akar.addView(tombol("SoundPad") { bagian = "player"; tampilkan() })
        akar.addView(tombol("Tentang dan Batas Android") { bagian = "tentang"; tampilkan() })
    }

    private fun tampilTentang() {
        kepala("Tentang dan Batas Android")
        akar.addView(teks("PLA Mixer terinspirasi tutorial \"Fitur Baru! Setel Youtube di Mixer " +
            "Digital ArSonMix\" dari channel SonKuPik (Mas Ari). Kontrolnya mengikuti video: " +
            "tab Mixer, Player, FX Rack, Routing, Scenes, Audio I/O; channel bergeser per " +
            "halaman; input None, Music Player, SoundPad, Browser Audio, From Application...; " +
            "panel YouTube Dock L, Dock R, Float, layar penuh; Auto Ducker preset Radio."))
        akar.addView(teks(BATAS_ANDROID))
        akar.addView(teks("Peringatan mic: pakai headphone saat monitor mic menyala supaya " +
            "tidak dengung (feedback) dari speaker ke mic."))
    }

    // ---------- MIXER ----------
    private fun panelYoutube(): LinearLayout {
        val wadah = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        wadah.addView(teks("Panel YouTube di dalam mixer", tebal = true))
        wadah.addView(teks("Cari lagu karaoke, ketuk hasil untuk memutar AUDIONYA DI DALAM " +
            "PLA Mixer sendiri (bukan membuka aplikasi YouTube). Karena diputar aplikasi " +
            "ini, fader, gain, pan, Mute, Solo, EQ LOW/MID/HIGH, FX, dan Auto Ducker " +
            "channel YouTube benar-benar mengendalikan bunyinya."))
        var queryBaru = queryYoutube
        wadah.addView(isian("Kolom pencarian lagu karaoke YouTube", queryYoutube,
            "Contoh: karaoke dangdut") { queryBaru = it; queryYoutube = it })
        wadah.addView(tombol("Cari lagu YouTube, putar di dalam PLA Mixer") {
            queryYoutube = queryBaru; simpanPengaturan(); cariYoutube()
        })
        wadah.addView(teks("Status YouTube: $ytStatus"))
        if (ytJudul.isNotBlank()) wadah.addView(teks("Lagu YouTube sekarang: $ytJudul", tebal = true))
        wadah.addView(tombol("Putar YouTube di dalam PLA Mixer") {
            try {
                if (ytPlayer == null) toast("Cari dan ketuk lagu dulu.")
                else { ytPlayer?.start(); terapkanVolume(); ytStatus = "Memutar: $ytJudul"; tampilkan() }
            } catch (e: Exception) { toast("YouTube belum siap diputar.") }
        })
        wadah.addView(tombol("Jeda YouTube") {
            try { ytPlayer?.pause(); ytStatus = "Jeda: $ytJudul"; tampilkan() } catch (e: Exception) {}
        })
        wadah.addView(tombol("Berhenti YouTube") {
            berhentiYoutube(); ytStatus = "Berhenti."; tampilkan()
        })
        if (ytHasil.isNotEmpty()) {
            wadah.addView(teks("Hasil pencarian YouTube, ketuk untuk memutar di dalam aplikasi:",
                tebal = true))
            ytHasil.forEach { h ->
                val durasi = if (h.durasiDetik > 0)
                    ", ${h.durasiDetik / 60} menit ${h.durasiDetik % 60} detik" else ""
                wadah.addView(tombol("Putar di dalam PLA Mixer: ${h.judul}" +
                    (if (h.kanal.isNotBlank()) ", oleh ${h.kanal}" else "") + durasi) {
                    putarYoutube(h)
                })
            }
        }
        wadah.addView(tombol("Dock L (panel di atas daftar channel)") {
            dockYoutube = "Dock L"; youtubePenuh = false; simpanPengaturan(); tampilkan()
        })
        wadah.addView(tombol("Dock R (panel di bawah daftar channel)") {
            dockYoutube = "Dock R"; youtubePenuh = false; simpanPengaturan(); tampilkan()
        })
        wadah.addView(tombol("Float (panel melayang, jendela terpisah)") {
            dockYoutube = "Float"; simpanPengaturan()
            startActivity(Intent(this, FloatActivity::class.java)
                .putExtra("query", queryYoutube))
        })
        wadah.addView(tombol(if (youtubePenuh) "Keluar Layar Penuh YouTube" else "Layar Penuh YouTube") {
            youtubePenuh = !youtubePenuh; tampilkan()
        })
        wadah.addView(teks("Tampilan web YouTube di bawah hanya untuk melihat halaman; " +
            "untuk bunyi yang melewati fader, putar dari daftar hasil di atas."))
        val wv = dapatWebView()
        (wv.parent as? ViewGroup)?.removeView(wv)
        wv.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(if (youtubePenuh) 640 else 320))
        wadah.addView(wv)
        return wadah
    }

    private fun cariYoutube() {
        ytStatus = "Mencari \"${queryYoutube}\"..."
        tampilkan()
        Thread {
            try {
                val hasil = YoutubeAudio.cari(queryYoutube)
                handler.post {
                    ytHasil = hasil
                    ytStatus = "Ditemukan ${hasil.size} lagu. Ketuk satu untuk memutar " +
                        "di dalam PLA Mixer."
                    tampilkan()
                }
            } catch (e: Exception) {
                handler.post {
                    ytStatus = e.message ?: "Pencarian gagal."
                    toast(ytStatus); tampilkan()
                }
            }
        }.start()
    }

    private fun putarYoutube(h: YoutubeAudio.Hasil) {
        ytJudul = h.judul
        ytStatus = "Mengambil audio \"${h.judul}\" untuk diputar di dalam PLA Mixer..."
        tampilkan()
        Thread {
            try {
                val url = YoutubeAudio.urlAudio(h.videoId)
                handler.post { mulaiPutarYoutube(url, h) }
            } catch (e: Exception) {
                handler.post {
                    ytStatus = e.message ?: "Audio tidak bisa diambil."
                    toast(ytStatus); tampilkan()
                }
            }
        }.start()
    }

    private fun mulaiPutarYoutube(url: String, h: YoutubeAudio.Hasil) {
        berhentiYoutube()
        try {
            val mp = MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setDataSource(url)
                setOnPreparedListener {
                    it.start(); terapkanVolume(); terapkanEqYoutube()
                    ytStatus = "Memutar di dalam PLA Mixer: ${h.judul}. " +
                        "Fader channel YouTube mengendalikan bunyinya."
                    tampilkan()
                }
                setOnCompletionListener {
                    ytStatus = "Selesai: ${h.judul}"; ytLevelDb = -120.0; tampilkan()
                }
                setOnErrorListener { _, _, _ ->
                    ytStatus = "Aliran audio YouTube gagal diputar. Coba lagu lain."
                    toast(ytStatus); tampilkan(); true
                }
                prepareAsync()
            }
            ytPlayer = mp
            // EQ 3-band sungguhan menempel ke sesi audio pemutar ini
            try {
                ytEq = Equalizer(0, mp.audioSessionId).apply { enabled = true }
            } catch (e: Exception) { ytEq = null }
            // Meter level sungguhan dari gelombang sesi ini
            try {
                ytVisualizer = Visualizer(mp.audioSessionId).apply {
                    captureSize = Visualizer.getCaptureSizeRange()[0]
                    setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(v: Visualizer?, wave: ByteArray?,
                                                           rate: Int) {
                            if (wave == null || wave.isEmpty()) return
                            var jumlah = 0.0
                            for (b in wave) {
                                val x = (b.toInt() and 0xFF) - 128
                                jumlah += x * x
                            }
                            val rms = sqrt(jumlah / wave.size) / 128.0
                            ytLevelDb = MixerMath.linearKeDb(rms)
                        }
                        override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?,
                                                      rate: Int) {}
                    }, Visualizer.getMaxCaptureRate() / 2, true, false)
                    enabled = true
                }
            } catch (e: Exception) { ytVisualizer = null }
            terapkanVolume(); terapkanEqYoutube()
        } catch (e: Exception) {
            ytStatus = "Pemutar YouTube gagal: ${e.message}"
            toast(ytStatus); tampilkan()
        }
    }

    private fun berhentiYoutube() {
        try { ytPlayer?.stop() } catch (e: Exception) {}
        try { ytPlayer?.release() } catch (e: Exception) {}
        try { ytEq?.release() } catch (e: Exception) {}
        try { ytVisualizer?.release() } catch (e: Exception) {}
        ytPlayer = null; ytEq = null; ytVisualizer = null; ytLevelDb = -120.0
    }

    /** EQ LOW/MID/HIGH ke sesi YouTube: slider FX Rack + fader channel LOW/MID/HIGH. */
    private fun terapkanEqYoutube() {
        val eq = ytEq ?: return
        try {
            val rentang = eq.bandLevelRange
            val low = eqLow + (kanals.firstOrNull { it.nama == "LOW" }?.faderDb ?: 0.0)
            val mid = eqMid + (kanals.firstOrNull { it.nama == "MID" }?.faderDb ?: 0.0)
            val high = eqHigh + (kanals.firstOrNull { it.nama == "HIGH" }?.faderDb ?: 0.0)
            for (band in 0 until eq.numberOfBands) {
                val tengah = eq.getCenterFreq(band.toShort()) / 1000 // mHz -> Hz
                val db = when {
                    tengah <= 250 -> low
                    tengah <= 4000 -> mid
                    else -> high
                }
                eq.setBandLevel(band.toShort(),
                    (db * 100).toInt().coerceIn(rentang[0].toInt(), rentang[1].toInt()).toShort())
            }
            eq.enabled = true
        } catch (e: Exception) {}
    }

    /** Parameter channel From Application untuk mesin tangkap PCM. */
    private fun paramTangkap(): TangkapAudio.Param {
        val k = kanals.firstOrNull { it.input == "From Application..." }
            ?: return TangkapAudio.Param(0.0, 0.0, 0.0, 0.0, 0.0, false)
        var g = gainEfektif(k)
        if (k.fx.contains("Auto Ducker") && duckerDaya) g *= faktorDuckSekarang
        return TangkapAudio.Param(
            g * MixerMath.panKiri(k.pan) * 1.414,
            g * MixerMath.panKanan(k.pan) * 1.414,
            eqLow + (kanals.firstOrNull { it.nama == "LOW" }?.faderDb ?: 0.0),
            eqMid + (kanals.firstOrNull { it.nama == "MID" }?.faderDb ?: 0.0),
            eqHigh + (kanals.firstOrNull { it.nama == "HIGH" }?.faderDb ?: 0.0),
            deEzzerDaya || k.fx.contains("de-Ezzer"))
    }

    private fun mintaIzinTangkap() {
        if (!TangkapAudio.didukung()) {
            toast("Android di bawah 10 tidak menyediakan penangkapan audio aplikasi lain.")
            return
        }
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 78)
            toast("Izinkan mikrofon dulu (syarat Android untuk menangkap audio), " +
                "lalu ketuk lagi Minta izin tangkap.")
            return
        }
        try {
            val mpm = getSystemService(MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
            startActivityForResult(mpm.createScreenCaptureIntent(), 3001)
        } catch (e: Exception) {
            toast("Dialog izin tangkap gagal dibuka: ${e.message}")
        }
    }

    private fun dapatWebView(): WebView {
        if (webView == null) {
            webView = WebView(this).apply {
                contentDescription = "Panel YouTube"
                settings.javaScriptEnabled = true
                settings.domStorageEnabled = true
                settings.mediaPlaybackRequiresUserGesture = false
                webViewClient = WebViewClient()
                webChromeClient = WebChromeClient()
            }
            muatYoutube(queryYoutube)
        }
        return webView!!
    }

    private fun muatYoutube(query: String) {
        val q = URLEncoder.encode(query.ifBlank { "karaoke" }, "UTF-8")
        dapatWebView().loadUrl("https://m.youtube.com/results?search_query=$q")
    }

    private fun tampilMixer() {
        kepala("Mixer")
        akar.addView(teks("GAIN, FX RACK, + Audio Track, Plugins ada di tiap kartu channel di bawah."))
        val perHalaman = 6
        val maksHalaman = max(0, (kanals.size - 1) / perHalaman)
        halamanKanal = halamanKanal.coerceIn(0, maksHalaman)
        val awal = halamanKanal * perHalaman
        val akhir = min(kanals.size, awal + perHalaman)
        akar.addView(tombol("Halaman channel sebelumnya, tombol kurang dari") {
            if (halamanKanal > 0) halamanKanal--; tampilkan()
        })
        akar.addView(teks("Halaman channel ${namaCh(awal)} sampai ${namaCh(max(awal, akhir - 1))} " +
            "dari ${kanals.size} channel", tebal = true))
        akar.addView(tombol("Halaman channel berikutnya, tombol lebih dari") {
            if (halamanKanal < maksHalaman) halamanKanal++; tampilkan()
        })
        akar.addView(tombol("+ Audio Track (tambah channel)") {
            kanals.add(Kanal("Channel ${kanals.size + 1}", "None", faderDb = -6.0))
            halamanKanal = (kanals.size - 1) / perHalaman
            simpanPengaturan(); tampilkan()
            toast("Channel baru ditambahkan. Jumlah channel tidak terbatas.")
        })
        akar.addView(saklar("Monitor mic (dengar suara mic sendiri, pakai headphone)", monitorMic) {
            monitorMic = it
            if (it) mulaiMic() else { micJalan = false }
        })
        akar.addView(teks("Peringatan: nyalakan monitor mic hanya dengan headphone, " +
            "kalau lewat speaker bisa dengung."))
        if (dockYoutube != "Dock R" || youtubePenuh) akar.addView(panelYoutube())
        if (!youtubePenuh) {
            for (i in awal until akhir) akar.addView(kartuKanal(i))
        }
        if (dockYoutube == "Dock R" && !youtubePenuh) akar.addView(panelYoutube())
    }

    private fun kartuKanal(i: Int): LinearLayout {
        val k = kanals[i]
        val kartu = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
            setBackgroundColor(0xFFF2F2F2.toInt())
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                .apply { setMargins(0, dp(8), 0, dp(8)) }
        }
        kartu.addView(teks("${namaCh(i)} ${k.nama}", tebal = true))
        kartu.addView(isian("Nama channel ${namaCh(i)}", k.nama, "Nama channel") {
            k.nama = it.ifBlank { k.nama }; tampilkan()
        })
        kartu.addView(pilihan("IN, input ${namaCh(i)} ${k.nama}", PILIHAN_INPUT, k.input) {
            k.input = it; terapkanVolume(); tampilkan()
        })
        if (k.input == "From Application...") {
            kartu.addView(teks("Aplikasi terpilih: " +
                if (k.appLabel.isBlank()) "belum dipilih (boleh kosong, semua aplikasi " +
                "yang mengizinkan akan tertangkap)" else k.appLabel))
            kartu.addView(tombol("Pilih aplikasi yang sedang berbunyi, ${namaCh(i)}") {
                pilihAplikasi(i)
            })
            kartu.addView(tombol("Pakai sebagai input (Use as input), ${namaCh(i)}") {
                simpanPengaturan()
                toast("Input ${namaCh(i)}: From Application. Ketuk Minta izin tangkap " +
                    "untuk mulai menangkap lewat izin resmi Android.")
            })
            val statusView = teks("Status tangkap: " + TangkapAudio.statusJujur())
            statusTangkapView = statusView
            kartu.addView(statusView)
            kartu.addView(tombol("Minta izin tangkap dan mulai menangkap, ${namaCh(i)}") {
                mintaIzinTangkap()
            })
            kartu.addView(tombol("Berhenti menangkap, ${namaCh(i)}") {
                TangkapAudio.berhenti(this); tampilkan()
                toast("Penangkapan dihentikan.")
            })
            kartu.addView(teks("Jujur soal penolakan sistem: aplikasi yang melarang " +
                "penangkapan audionya tidak akan tertangkap — contohnya YouTube " +
                "(audionya ditandai tidak boleh ditangkap), juga aplikasi film/musik " +
                "berlisensi ketat umumnya menolak. Yang tertangkap adalah aplikasi " +
                "yang mengizinkan, misalnya banyak pemutar musik dan game. Untuk " +
                "YouTube, pakai panel YouTube di dalam PLA Mixer: audionya diputar " +
                "aplikasi ini sendiri, jadi fader sungguhan bekerja."))
        }
        kartu.addView(pilihan("OUT, output ${namaCh(i)} ${k.nama}", PILIHAN_OUTPUT, k.output) {
            k.output = it; terapkanVolume()
        })
        kartu.addView(pilihan("EXT ${namaCh(i)} ${k.nama}", PILIHAN_EXT, k.ext) { k.ext = it })
        kartu.addView(penggeser("GAIN ${namaCh(i)} ${k.nama}", -24.0, 24.0, k.gainDb, "dB") {
            k.gainDb = it; terapkanVolume()
        })
        kartu.addView(penggeserFader("Fader volume ${namaCh(i)} ${k.nama}", k.faderDb) {
            k.faderDb = it; terapkanVolume(); terapkanEqYoutube()
        })
        kartu.addView(penggeser("Pan kiri kanan ${namaCh(i)} ${k.nama}", -50.0, 50.0,
            k.pan.toDouble(), "") { k.pan = it.toInt(); terapkanVolume() })
        kartu.addView(saklar("Mute ${namaCh(i)} ${k.nama}", k.mute) { k.mute = it; terapkanVolume() })
        kartu.addView(saklar("Solo ${namaCh(i)} ${k.nama}", k.solo) { k.solo = it; terapkanVolume() })
        val meter = teks("Meter level ${namaCh(i)} ${k.nama}: -120,0 dB")
        meterViews.add(i to meter)
        kartu.addView(meter)
        kartu.addView(teks("FX RACK ${namaCh(i)} ${k.nama}: " +
            if (k.fx.isEmpty()) "belum ada FX" else k.fx.joinToString(", ")))
        kartu.addView(tombol("+ Add FX ${namaCh(i)} ${k.nama}") { tambahFx(i) })
        if (k.fx.isNotEmpty()) {
            kartu.addView(tombol("Hapus FX terakhir ${namaCh(i)} ${k.nama}") {
                k.fx.removeAt(k.fx.size - 1); simpanPengaturan(); tampilkan()
            })
        }
        if (!k.nama.startsWith("MASTER")) {
            kartu.addView(tombol("Hapus channel ${namaCh(i)} ${k.nama}") {
                kanals.removeAt(i); simpanPengaturan(); tampilkan()
            })
        }
        return kartu
    }

    private fun tambahFx(i: Int) {
        AlertDialog.Builder(this)
            .setTitle("Add FX ${namaCh(i)} ${kanals[i].nama}")
            .setItems(PILIHAN_FX.toTypedArray()) { _, pos ->
                val fx = PILIHAN_FX[pos]
                if (!kanals[i].fx.contains(fx)) kanals[i].fx.add(fx)
                simpanPengaturan()
                toast("$fx terpasang di ${namaCh(i)}. Atur di menu FX Rack.")
                tampilkan()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pilihAplikasi(i: Int) {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val daftar = packageManager.queryIntentActivities(intent, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .distinctBy { it.second }.sortedBy { it.first.lowercase() }
        if (daftar.isEmpty()) { toast("Tidak ada aplikasi yang terdeteksi."); return }
        AlertDialog.Builder(this)
            .setTitle("From Application... pilih aplikasi")
            .setItems(daftar.map { it.first }.toTypedArray()) { _, pos ->
                kanals[i].appLabel = daftar[pos].first
                kanals[i].appPkg = daftar[pos].second
                simpanPengaturan(); tampilkan()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------- PLAYER + SOUNDPAD ----------
    private fun tampilPlayer() {
        kepala("Player")
        akar.addView(teks("Music Player: berkas musik diputar lewat channel Music Player, " +
            "fader dan pan channel itu benar-benar mengendalikan bunyinya."))
        akar.addView(teks("Berkas terpilih: " + if (playerNama.isBlank()) "belum ada" else playerNama))
        akar.addView(tombol("Pilih berkas musik") { pilihBerkas(1001) })
        akar.addView(tombol("Putar") { putarPlayer() })
        akar.addView(tombol("Jeda") { try { player?.pause() } catch (e: Exception) {} })
        akar.addView(tombol("Berhenti") {
            try { player?.stop(); player?.release() } catch (e: Exception) {}
            player = null
        })
        posisiPlayerView = teks("Posisi putar: 0 detik")
        akar.addView(posisiPlayerView)
        val seek = SeekBar(this).apply {
            max = 1000; contentDescription = "Posisi putar lagu"
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, prog: Int, dariPengguna: Boolean) {
                if (dariPengguna) {
                    val dur = try { player?.duration ?: 0 } catch (e: Exception) { 0 }
                    if (dur > 0) try { player?.seekTo(dur * prog / 1000) } catch (e: Exception) {}
                }
            }
            override fun onStartTrackingTouch(s: SeekBar?) { sedangMenggeserPlayer = true }
            override fun onStopTrackingTouch(s: SeekBar?) { sedangMenggeserPlayer = false }
        })
        seekPlayerView = seek
        akar.addView(seek)

        akar.addView(teks("SoundPad", besar = true))
        akar.addView(teks("Tiap pad diisi berkas audio, ketuk Putar pad untuk membunyikannya " +
            "lewat channel Sound FX dengan fadernya."))
        for (i in 0 until 8) {
            val idx = i
            akar.addView(teks("Pad ${idx + 1}", tebal = true))
            akar.addView(isian("Nama pad ${idx + 1}", padNama[idx], "Nama pad") { padNama[idx] = it })
            akar.addView(teks("Berkas pad ${idx + 1}: " +
                if (padUri[idx].isBlank()) "belum diisi" else "sudah diisi"))
            akar.addView(tombol("Pilih berkas audio pad ${idx + 1}") { pilihBerkas(2000 + idx) })
            akar.addView(tombol("Putar pad ${idx + 1} ${padNama[idx]}") { putarPad(idx) })
            akar.addView(tombol("Berhenti pad ${idx + 1}") {
                try { padPlayer?.stop(); padPlayer?.release() } catch (e: Exception) {}
                padPlayer = null
            })
        }
    }

    private fun pilihBerkas(kode: Int) {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "audio/*"
        }
        try { startActivityForResult(intent, kode) }
        catch (e: Exception) { toast("Tidak ada aplikasi pemilih berkas.") }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 3001) {
            if (resultCode == RESULT_OK && data != null) {
                TangkapAudio.mulai(this, resultCode, data)
                toast("Izin tangkap diberikan. Putar audio di aplikasi lain, " +
                    "bunyinya masuk channel From Application dan melewati fader.")
            } else {
                toast("Izin tangkap ditolak, audio aplikasi lain tidak ditangkap.")
            }
            tampilkan(); return
        }
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (e: Exception) { }
        if (requestCode == 1001) {
            playerUri = uri.toString()
            playerNama = uri.lastPathSegment ?: "Berkas musik"
            try { player?.release() } catch (e: Exception) {}
            player = null
        } else if (requestCode in 2000..2007) {
            padUri[requestCode - 2000] = uri.toString()
        }
        simpanPengaturan(); tampilkan()
    }

    private fun buatPlayer(uriStr: String): MediaPlayer? {
        if (uriStr.isBlank()) { toast("Pilih berkasnya dulu."); return null }
        return try {
            MediaPlayer().apply {
                setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                setDataSource(this@MainActivity, Uri.parse(uriStr))
                prepare()
            }
        } catch (e: Exception) {
            toast("Berkas tidak bisa diputar: ${e.message}")
            null
        }
    }

    private fun putarPlayer() {
        if (player == null) player = buatPlayer(playerUri)
        try { player?.start(); terapkanVolume() } catch (e: Exception) {
            toast("Player belum siap, pilih berkas dulu.")
        }
    }

    private fun putarPad(idx: Int) {
        try { padPlayer?.release() } catch (e: Exception) {}
        padPlayer = buatPlayer(padUri[idx])
        try { padPlayer?.start(); terapkanVolume() } catch (e: Exception) {}
    }

    // ---------- FX RACK ----------
    private fun tampilFxRack() {
        kepala("FX Rack")
        akar.addView(teks("FX terpasang per channel:", tebal = true))
        kanals.forEachIndexed { i, k ->
            akar.addView(teks("${namaCh(i)} ${k.nama}: " +
                if (k.fx.isEmpty()) "belum ada FX" else k.fx.joinToString(", ")))
            akar.addView(tombol("+ Add FX ${namaCh(i)} ${k.nama}") { tambahFx(i) })
        }

        akar.addView(teks("Auto Ducker", besar = true))
        akar.addView(teks("Saat channel pemicu (mic) berbunyi melewati threshold, channel musik " +
            "otomatis dipelankan seperti penyiar radio. Pasang Auto Ducker di channel musik " +
            "lewat + Add FX, lalu atur di sini. Monitor mic harus menyala supaya mic terdeteksi."))
        // Nilai sementara sampai Apply ditekan (Cancel mengembalikan)
        var tDaya = duckerDaya; var tPemicu = duckerPemicu
        var tThreshold = duckerThreshold; var tDepth = duckerDepth
        var tAttack = duckerAttack; var tHold = duckerHold; var tRelease = duckerRelease
        akar.addView(tombol("Preset Radio (depth 12, attack 16 ms, hold 220 ms, release 480 ms)") {
            duckerPreset = "Radio"; duckerDepth = 12.0; duckerAttack = 16
            duckerHold = 220; duckerRelease = 480; duckerThreshold = -34.0
            simpanPengaturan(); tampilkan()
            toast("Preset Radio diterapkan.")
        })
        akar.addView(teks("Preset aktif: $duckerPreset"))
        akar.addView(saklar("Daya Auto Ducker", tDaya) { tDaya = it })
        val opsiPemicu = (0 until min(6, kanals.size)).map { "${namaCh(it)} ${kanals[it].nama} (INPUT)" }
        akar.addView(pilihan("Edit source, SELECT TRIGGER SOURCES, channel pemicu",
            opsiPemicu, opsiPemicu.getOrElse(duckerPemicu) { opsiPemicu.firstOrNull() ?: "" }) {
            tPemicu = opsiPemicu.indexOf(it).coerceAtLeast(0)
        })
        akar.addView(penggeser("Threshold Auto Ducker", -60.0, 0.0, tThreshold, "dB") { tThreshold = it })
        akar.addView(penggeser("DEPTH Auto Ducker", 0.0, 24.0, tDepth, "dB") { tDepth = it })
        akar.addView(teks("GAIN REDUCTION: -${formatAngka(duckerDepth)} dB"))
        akar.addView(teks("STEREO LINK: POST FADER"))
        akar.addView(isian("ATTACK Auto Ducker (ms)", tAttack.toString(), "16") {
            tAttack = it.toIntOrNull()?.coerceIn(1, 2000) ?: tAttack
        })
        akar.addView(isian("HOLD Auto Ducker (ms)", tHold.toString(), "220") {
            tHold = it.toIntOrNull()?.coerceIn(0, 5000) ?: tHold
        })
        akar.addView(isian("RELEASE Auto Ducker (ms)", tRelease.toString(), "480") {
            tRelease = it.toIntOrNull()?.coerceIn(1, 5000) ?: tRelease
        })
        akar.addView(tombol("Cancel Auto Ducker") { tampilkan(); toast("Perubahan dibatalkan.") })
        akar.addView(tombol("Apply Auto Ducker") {
            duckerDaya = tDaya; duckerPemicu = tPemicu; duckerThreshold = tThreshold
            duckerDepth = tDepth; duckerAttack = tAttack; duckerHold = tHold
            duckerRelease = tRelease
            simpanPengaturan(); tampilkan()
            toast("Auto Ducker diterapkan. Pemicu ${namaCh(duckerPemicu)}, " +
                "gain reduction -${formatAngka(duckerDepth)} dB.")
        })

        akar.addView(teks("EQ 3-Band", besar = true))
        akar.addView(teks("LOW, MID, HIGH untuk mic dan master. Fader channel LOW/MID/HIGH " +
            "di Mixer juga ikut mengatur band-nya."))
        akar.addView(penggeser("EQ LOW", -24.0, 24.0, eqLow, "dB") { eqLow = it; terapkanEqYoutube() })
        akar.addView(penggeser("EQ MID", -24.0, 24.0, eqMid, "dB") { eqMid = it; terapkanEqYoutube() })
        akar.addView(penggeser("EQ HIGH", -24.0, 24.0, eqHigh, "dB") { eqHigh = it; terapkanEqYoutube() })

        akar.addView(teks("de-Ezzer", besar = true))
        akar.addView(teks("Mengurangi desis S yang terlalu tajam pada mic."))
        akar.addView(saklar("Daya de-Ezzer", deEzzerDaya) { deEzzerDaya = it })
    }

    // ---------- ROUTING ----------
    private fun tampilRouting() {
        kepala("Routing")
        akar.addView(teks("Jalur tiap channel: IN menuju OUT (WIRE). Ubah di sini atau di kartu Mixer, tersimpan."))
        kanals.forEachIndexed { i, k ->
            akar.addView(teks("${namaCh(i)} ${k.nama}: ${k.input} menuju ${k.output}", tebal = true))
            akar.addView(pilihan("IN routing ${namaCh(i)} ${k.nama}", PILIHAN_INPUT, k.input) {
                k.input = it; terapkanVolume(); tampilkan()
            })
            akar.addView(pilihan("OUT routing ${namaCh(i)} ${k.nama}", PILIHAN_OUTPUT, k.output) {
                k.output = it; terapkanVolume(); tampilkan()
            })
        }
    }

    // ---------- SCENES ----------
    private fun tampilScenes() {
        kepala("Scenes")
        akar.addView(teks("Scene menyimpan seluruh pengaturan mixer: channel, fader, pan, FX, " +
            "Auto Ducker, dan EQ."))
        var namaScene = ""
        akar.addView(isian("Nama scene", "", "Contoh: Karaoke malam") { namaScene = it })
        akar.addView(tombol("Simpan scene") {
            if (namaScene.isBlank()) { toast("Isi nama scene dulu."); return@tombol }
            scenes[namaScene] = potretPengaturan()
            simpanPengaturan(); tampilkan()
            toast("Scene $namaScene tersimpan.")
        })
        if (scenes.isEmpty()) akar.addView(teks("Belum ada scene tersimpan."))
        scenes.keys.sorted().forEach { nama ->
            akar.addView(teks("Scene: $nama", tebal = true))
            akar.addView(tombol("Muat scene $nama") {
                muatPotret(scenes[nama] ?: return@tombol)
                simpanPengaturan(); tampilkan()
                toast("Scene $nama dimuat.")
            })
            akar.addView(tombol("Hapus scene $nama") {
                scenes.remove(nama); simpanPengaturan(); tampilkan()
            })
        }
    }

    private fun potretPengaturan(): String {
        val arr = JSONArray(); kanals.forEach { arr.put(it.keJson()) }
        return JSONObject().apply {
            put("kanals", arr)
            put("duckDaya", duckerDaya); put("duckPemicu", duckerPemicu)
            put("duckThreshold", duckerThreshold); put("duckDepth", duckerDepth)
            put("duckAttack", duckerAttack); put("duckHold", duckerHold)
            put("duckRelease", duckerRelease)
            put("eqLow", eqLow); put("eqMid", eqMid); put("eqHigh", eqHigh)
            put("deEzzer", deEzzerDaya)
        }.toString()
    }

    private fun muatPotret(json: String) {
        try {
            val o = JSONObject(json)
            val arr = o.getJSONArray("kanals")
            kanals.clear()
            for (i in 0 until arr.length()) kanals.add(Kanal.dariJson(arr.getJSONObject(i)))
            duckerDaya = o.optBoolean("duckDaya", true)
            duckerPemicu = o.optInt("duckPemicu", 0)
            duckerThreshold = o.optDouble("duckThreshold", -34.0)
            duckerDepth = o.optDouble("duckDepth", 12.0)
            duckerAttack = o.optInt("duckAttack", 16)
            duckerHold = o.optInt("duckHold", 220)
            duckerRelease = o.optInt("duckRelease", 480)
            eqLow = o.optDouble("eqLow", 0.0); eqMid = o.optDouble("eqMid", 0.0)
            eqHigh = o.optDouble("eqHigh", 0.0)
            deEzzerDaya = o.optBoolean("deEzzer", false)
            halamanKanal = 0
            terapkanVolume()
        } catch (e: Exception) { toast("Scene tidak bisa dimuat.") }
    }

    // ---------- AUDIO I/O ----------
    private fun namaPerangkat(d: AudioDeviceInfo): String {
        val jenis = when (d.type) {
            AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Mic bawaan HP"
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Speaker HP"
            AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Headset kabel"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Headphone kabel"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth audio"
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth mic/telepon"
            AudioDeviceInfo.TYPE_USB_DEVICE -> "Perangkat USB"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "Headset USB"
            AudioDeviceInfo.TYPE_LINE_ANALOG -> "Line analog"
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> "Line digital"
            else -> "Perangkat audio tipe ${d.type}"
        }
        val arah = when {
            d.isSource && d.isSink -> "input dan output"
            d.isSource -> "input"
            else -> "output"
        }
        val nama = d.productName?.toString()?.takeIf { it.isNotBlank() } ?: ""
        return if (nama.isBlank()) "$jenis ($arah)" else "$jenis $nama ($arah)"
    }

    private fun tampilAudioIo() {
        kepala("Audio I/O")
        val am = getSystemService(AUDIO_SERVICE) as AudioManager
        val perangkat = try {
            am.getDevices(AudioManager.GET_DEVICES_ALL).toList()
        } catch (e: Exception) { emptyList() }
        akar.addView(teks("Perangkat audio terdeteksi:", tebal = true))
        if (perangkat.isEmpty()) akar.addView(teks("Tidak ada perangkat terdeteksi."))
        perangkat.forEach { akar.addView(teks(namaPerangkat(it))) }
        val opsiInput = (listOf("Mic HP") + perangkat.filter { it.isSource }
            .map { namaPerangkat(it) }).distinct()
        val opsiOutput = (listOf("Speaker HP") + perangkat.filter { it.isSink }
            .map { namaPerangkat(it) }).distinct()
        akar.addView(pilihan("Pilihan input Audio I/O", opsiInput,
            if (ioInput in opsiInput) ioInput else opsiInput.first()) { ioInput = it })
        akar.addView(pilihan("Pilihan output Audio I/O", opsiOutput,
            if (ioOutput in opsiOutput) ioOutput else opsiOutput.first()) { ioOutput = it })
        akar.addView(isian("Sample rate (Hz)", sampleRate.toString(), "44100") {
            sampleRate = it.toIntOrNull()?.coerceIn(8000, 96000) ?: sampleRate
        })
        akar.addView(isian("Buffer (ms)", bufferMs.toString(), "40") {
            bufferMs = it.toIntOrNull()?.coerceIn(5, 500) ?: bufferMs
        })
        akar.addView(teks("Sample rate dan buffer dipakai saat monitor mic dinyalakan berikutnya. " +
            "Di Android tidak ada ASIO seperti di komputer; ini padanan terdekatnya."))
        akar.addView(tombol("Simpan pengaturan Audio I/O") {
            simpanPengaturan(); toast("Pengaturan Audio I/O tersimpan.")
        })
    }

    // ---------- mesin audio ----------
    private fun kanalMaster(): Kanal? = kanals.firstOrNull { it.nama.startsWith("MASTER") }
    private fun kanalUntuk(input: String, namaCadangan: String): Kanal? =
        kanals.firstOrNull { it.input == input }
            ?: kanals.firstOrNull { it.nama.equals(namaCadangan, true) }

    private fun gainEfektif(k: Kanal): Double {
        if (k.output == "None" && !k.nama.startsWith("MASTER")) return 0.0
        val adaSolo = kanals.any { it.solo }
        if (k.mute) return 0.0
        if (adaSolo && !k.solo && !k.nama.startsWith("MASTER")) return 0.0
        var g = MixerMath.dbKeLinear(k.gainDb + k.faderDb)
        val master = kanalMaster()
        if (master != null && master !== k) {
            if (master.mute) return 0.0
            g *= MixerMath.dbKeLinear(master.gainDb + master.faderDb)
        }
        return g
    }

    private fun terapkanVolume() {
        // Music Player
        kanalUntuk("Music Player", "Music Player")?.let { k ->
            var g = min(1.0, gainEfektif(k))
            if (k.fx.contains("Auto Ducker") && duckerDaya) g *= faktorDuckSekarang
            try {
                player?.setVolume(
                    (g * MixerMath.panKiri(k.pan) * 1.414).toFloat().coerceIn(0f, 1f),
                    (g * MixerMath.panKanan(k.pan) * 1.414).toFloat().coerceIn(0f, 1f))
            } catch (e: Exception) {}
        }
        // SoundPad lewat channel Sound FX
        kanalUntuk("SoundPad", "Sound FX")?.let { k ->
            var g = min(1.0, gainEfektif(k))
            if (k.fx.contains("Auto Ducker") && duckerDaya) g *= faktorDuckSekarang
            try {
                padPlayer?.setVolume(
                    (g * MixerMath.panKiri(k.pan) * 1.414).toFloat().coerceIn(0f, 1f),
                    (g * MixerMath.panKanan(k.pan) * 1.414).toFloat().coerceIn(0f, 1f))
            } catch (e: Exception) {}
        }
        // YouTube diputar di dalam aplikasi: fader/gain/pan/Mute/Solo/master/
        // Auto Ducker diterapkan ke aliran audio aplikasi sendiri.
        kanalUntuk("YouTube", "YouTube")?.let { k ->
            var g = min(1.0, gainEfektif(k))
            if (k.fx.contains("Auto Ducker") && duckerDaya) g *= faktorDuckSekarang
            try {
                ytPlayer?.setVolume(
                    (g * MixerMath.panKiri(k.pan) * 1.414).toFloat().coerceIn(0f, 1f),
                    (g * MixerMath.panKanan(k.pan) * 1.414).toFloat().coerceIn(0f, 1f))
            } catch (e: Exception) {}
        }
    }

    private fun perbaruiMeterDanDucker() {
        // --- Auto Ducker ---
        val pemicu = kanals.getOrNull(duckerPemicu)
        val levelPemicu = when {
            pemicu == null -> -120.0
            pemicu.input == "Mic HP" -> micDb
            pemicu.input == "Music Player" ->
                if (try { player?.isPlaying == true } catch (e: Exception) { false }) -18.0 else -120.0
            else -> micDb
        }
        val sekarang = System.currentTimeMillis()
        val target: Double
        if (duckerDaya && levelPemicu > duckerThreshold) {
            duckTerakhirAktif = sekarang
            target = MixerMath.faktorDucker(duckerDepth)
        } else if (sekarang - duckTerakhirAktif < duckerHold) {
            target = MixerMath.faktorDucker(duckerDepth)
        } else target = 1.0
        val waktu = if (target < faktorDuckSekarang) max(1, duckerAttack) else max(1, duckerRelease)
        val langkah = 60.0 / waktu
        faktorDuckSekarang = when {
            faktorDuckSekarang > target -> max(target, faktorDuckSekarang - langkah)
            faktorDuckSekarang < target -> min(target, faktorDuckSekarang + langkah)
            else -> faktorDuckSekarang
        }
        terapkanVolume()
        // --- meter + posisi player ---
        meterViews.forEach { (i, view) ->
            val k = kanals.getOrNull(i) ?: return@forEach
            val level = when {
                k.mute -> -120.0
                k.input == "Mic HP" -> micDb
                k.input == "Music Player" ->
                    if (try { player?.isPlaying == true } catch (e: Exception) { false })
                        -18.0 + k.faderDb else -120.0
                k.input == "SoundPad" ->
                    if (try { padPlayer?.isPlaying == true } catch (e: Exception) { false })
                        -15.0 + k.faderDb else -120.0
                k.input == "YouTube" ->
                    if (try { ytPlayer?.isPlaying == true } catch (e: Exception) { false })
                        max(-120.0, ytLevelDb + k.faderDb) else -120.0
                k.input == "From Application..." ->
                    if (TangkapAudio.berjalan)
                        max(-120.0, TangkapAudio.levelDb + k.faderDb) else -120.0
                else -> -120.0
            }
            view.text = "Meter level ${namaCh(i)} ${k.nama}: ${formatAngka(level)} dB"
        }
        statusTangkapView?.text = "Status tangkap: " + TangkapAudio.statusJujur()
        try {
            val p = player
            if (p != null && posisiPlayerView != null) {
                posisiPlayerView?.text = "Posisi putar: ${p.currentPosition / 1000} detik " +
                    "dari ${p.duration / 1000} detik"
                if (!sedangMenggeserPlayer && p.duration > 0) {
                    seekPlayerView?.progress = p.currentPosition * 1000 / p.duration
                }
            }
        } catch (e: Exception) {}
    }

    // ---------- mic sungguhan ----------
    private fun mulaiMic() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            AlertDialog.Builder(this)
                .setTitle("Izin mikrofon")
                .setMessage("PLA Mixer perlu izin mikrofon supaya channel Mic, meter level, " +
                    "EQ, dan Auto Ducker bisa bekerja. Suara mic hanya diolah di HP ini.")
                .setPositiveButton("Minta izin mikrofon") { _, _ ->
                    requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 77)
                }
                .setNegativeButton("Cancel") { _, _ -> monitorMic = false; tampilkan() }
                .show()
            return
        }
        if (micJalan) return
        micJalan = true
        micThread = Thread { jalankanMic() }.apply { start() }
        toast("Monitor mic menyala. Pakai headphone supaya tidak dengung.")
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>,
                                            grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 77) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) mulaiMic()
            else {
                monitorMic = false
                toast("Izin mikrofon ditolak, channel Mic tidak bisa berbunyi.")
                tampilkan()
            }
        }
    }

    private fun jalankanMic() {
        val sr = sampleRate.coerceIn(8000, 96000)
        val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT)
        if (minBuf <= 0) { micJalan = false; return }
        val bufSampel = max(512, sr * bufferMs / 1000)
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, sr, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuf, bufSampel * 2))
        } catch (e: Exception) { micJalan = false; return }
        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sr)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
                .setBufferSizeInBytes(max(minBuf, bufSampel * 4))
                .build()
        } catch (e: Exception) { record.release(); micJalan = false; return }
        try {
            record.startRecording(); track.play()
            val masuk = ShortArray(bufSampel)
            val keluar = ShortArray(bufSampel * 2)
            var lpLow = 0.0; var lpHigh = 0.0; var envHigh = 0.0
            val aLow = MixerMath.koefLowPass(150.0, sr)
            val aHigh = MixerMath.koefLowPass(6000.0, sr)
            while (micJalan) {
                val n = record.read(masuk, 0, masuk.size)
                if (n <= 0) continue
                micDb = MixerMath.rmsDb(masuk, n)
                val kMic = kanalUntuk("Mic HP", "Mic")
                val g = if (kMic != null) gainEfektif(kMic) else 0.0
                val pan = kMic?.pan ?: 0
                val gLow = MixerMath.dbKeLinear(eqLow +
                    (kanals.firstOrNull { it.nama == "LOW" }?.faderDb ?: 0.0))
                val gMid = MixerMath.dbKeLinear(eqMid +
                    (kanals.firstOrNull { it.nama == "MID" }?.faderDb ?: 0.0))
                val gHighAwal = MixerMath.dbKeLinear(eqHigh +
                    (kanals.firstOrNull { it.nama == "HIGH" }?.faderDb ?: 0.0))
                // EQ 3-band selalu aktif di jalur mic (LOW/MID/HIGH + slider FX Rack)
                val pakaiEq = true
                val pakaiDeEzzer = deEzzerDaya &&
                    (kMic?.fx?.contains("de-Ezzer") == true ||
                        kanalMaster()?.fx?.contains("de-Ezzer") == true || deEzzerDaya)
                for (i in 0 until n) {
                    val x = masuk[i] / 32768.0
                    lpLow += aLow * (x - lpLow)
                    lpHigh += aHigh * (x - lpHigh)
                    val low = lpLow
                    val high = x - lpHigh
                    val mid = x - low - high
                    envHigh = max(abs(high), envHigh * 0.999)
                    var gHigh = gHighAwal
                    if (pakaiDeEzzer && envHigh > 0.12) gHigh *= 0.4
                    val y = if (pakaiEq) low * gLow + mid * gMid + high * gHigh else x
                    val v = MixerMath.jepit(y * g)
                    keluar[i * 2] = (v * MixerMath.panKiri(pan) * 1.414 * 32767)
                        .toInt().coerceIn(-32768, 32767).toShort()
                    keluar[i * 2 + 1] = (v * MixerMath.panKanan(pan) * 1.414 * 32767)
                        .toInt().coerceIn(-32768, 32767).toShort()
                }
                track.write(keluar, 0, n * 2)
            }
        } catch (e: Exception) {
        } finally {
            micDb = -120.0
            try { record.stop() } catch (e: Exception) {}
            try { track.stop() } catch (e: Exception) {}
            record.release(); track.release()
        }
    }
}

/** Panel YouTube Float: jendela terpisah seperti Float di video. */
class FloatActivity : Activity() {
    private var webView: WebView? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val akar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
        }
        akar.addView(TextView(this).apply {
            text = "Panel YouTube Melayang (Float)"; textSize = 20f
        })
        akar.addView(Button(this).apply {
            text = "Tutup panel melayang"
            contentDescription = "Tutup panel melayang"
            setOnClickListener { finish() }
        })
        val query = intent.getStringExtra("query") ?: "karaoke"
        webView = WebView(this).apply {
            contentDescription = "Panel YouTube melayang"
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
            val q = URLEncoder.encode(query.ifBlank { "karaoke" }, "UTF-8")
            loadUrl("https://m.youtube.com/results?search_query=$q")
        }
        akar.addView(webView)
        setContentView(akar)
    }
    override fun onDestroy() { webView?.destroy(); super.onDestroy() }
}
