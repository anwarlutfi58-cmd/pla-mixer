package com.pla.mixer

import org.json.JSONArray
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * Audio YouTube diputar DI DALAM PLA Mixer sendiri (bukan membuka aplikasi
 * YouTube, bukan WebView): pola yang sama dengan PLA Player yang sudah
 * terbukti — InnerTube (youtubei) untuk pencarian dan URL aliran audio,
 * cadangan Invidious. Karena alirannya diputar aplikasi ini, fader/EQ/FX/
 * Auto Ducker channel YouTube benar-benar bekerja padanya.
 *
 * Semua panggilan blocking; panggil dari thread latar.
 */
object YoutubeAudio {

    data class Hasil(val videoId: String, val judul: String, val kanal: String,
                     val durasiDetik: Long)

    // Kunci klien publik YouTube sendiri (sama seperti di PLA Player).
    private const val KEY_WEB = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val KEY_ANDROID = "AIzaSyA8eiZmM1FaDVjRy-df2KTyQ_vz_yYM39w"
    private const val UA_WEB =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val UA_ANDROID = "com.google.android.youtube/19.02.35 (Linux; U; Android 11) gzip"

    /** Cari lagu/karaoke: InnerTube WEB dulu, Invidious cadangan. */
    fun cari(query: String): List<Hasil> {
        var galat: Exception? = null
        try {
            val hasil = cariInnerTube(query)
            if (hasil.isNotEmpty()) return hasil
        } catch (e: Exception) { galat = e }
        try {
            val hasil = cariInvidious(query)
            if (hasil.isNotEmpty()) return hasil
        } catch (e: Exception) { galat = e }
        throw IllegalStateException(
            "Pencarian YouTube gagal: ${galat?.message ?: "tidak ada hasil"}. " +
            "Periksa internet lalu coba lagi.")
    }

    /** URL aliran audio langsung untuk diputar MediaPlayer aplikasi ini. */
    fun urlAudio(videoId: String): String {
        var galat: Exception? = null
        try { return urlInnerTube(videoId) } catch (e: Exception) { galat = e }
        try { return urlInvidious(videoId) } catch (e: Exception) { galat = e }
        throw IllegalStateException(
            "Audio YouTube tidak bisa diambil: ${galat?.message}. Coba lagu lain.")
    }

    // ---------------- InnerTube ----------------

    private fun cariInnerTube(query: String): List<Hasil> {
        val body = JSONObject().apply {
            put("context", JSONObject().put("client", JSONObject().apply {
                put("clientName", "WEB"); put("clientVersion", "2.20240111.01.00")
                put("userAgent", UA_WEB); put("hl", "id"); put("gl", "ID")
            }))
            put("query", query)
        }
        val json = postJson("https://www.youtube.com/youtubei/v1/search?key=$KEY_WEB&prettyPrint=false",
            body, UA_WEB, "1", "2.20240111.01.00")
        val out = mutableListOf<Hasil>()
        kumpulkanVideo(json, out)
        return out.distinctBy { it.videoId }.take(30)
    }

    private fun kumpulkanVideo(node: Any?, out: MutableList<Hasil>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("videoRenderer")?.let { vr ->
                    try {
                        val id = vr.getString("videoId")
                        val judul = vr.getJSONObject("title").getJSONArray("runs")
                            .getJSONObject(0).getString("text")
                        val kanal = vr.optJSONObject("ownerText")?.optJSONArray("runs")
                            ?.optJSONObject(0)?.optString("text") ?: ""
                        val durasi = vr.optJSONObject("lengthText")?.optString("simpleText")
                            ?.let { parseDurasi(it) } ?: 0L
                        // Shorts (<=60 detik bertanda shorts) jangan masuk daftar karaoke
                        if (!vr.toString().contains("\"shorts\"") || durasi > 60) {
                            out.add(Hasil(id, judul, kanal, durasi))
                        }
                    } catch (e: Exception) { }
                }
                val keys = node.keys()
                while (keys.hasNext()) kumpulkanVideo(node.opt(keys.next()), out)
            }
            is JSONArray -> for (i in 0 until node.length()) kumpulkanVideo(node.opt(i), out)
        }
    }

    private fun urlInnerTube(videoId: String): String {
        val percobaan = listOf(
            Triple("ANDROID", KEY_ANDROID, "3") to "19.02.35",
            Triple("WEB", KEY_WEB, "1") to "2.20240111.01.00"
        )
        var galat: Exception? = null
        for ((meta, versi) in percobaan) {
            val (nama, key, clientId) = meta
            val ua = if (nama == "ANDROID") UA_ANDROID else UA_WEB
            try {
                val client = JSONObject().apply {
                    put("clientName", nama); put("clientVersion", versi)
                    if (nama == "ANDROID") put("androidSdkVersion", 30)
                    put("userAgent", ua)
                }
                val body = JSONObject().apply {
                    put("context", JSONObject().apply {
                        put("client", client)
                        put("user", JSONObject().put("lockedSafetyMode", false))
                        put("request", JSONObject().put("useSsl", true))
                    })
                    put("videoId", videoId)
                    put("playbackContext", JSONObject().put("contentPlaybackContext",
                        JSONObject().put("signatureTimestamp", 20073)))
                    put("racyCheckOk", true); put("contentCheckOk", true)
                }
                val json = postJson(
                    "https://www.youtube.com/youtubei/v1/player?key=$key&prettyPrint=false",
                    body, ua, clientId, versi)
                val status = json.optJSONObject("playabilityStatus")?.optString("status")
                if (status != "OK") throw IllegalStateException("player $nama: $status")
                val formats = json.optJSONObject("streamingData")
                    ?.optJSONArray("adaptiveFormats")
                    ?: throw IllegalStateException("player $nama: tidak ada streamingData")
                var terbaik: String? = null; var bitrateTerbaik = -1L
                for (i in 0 until formats.length()) {
                    val f = formats.getJSONObject(i)
                    if (!f.optString("mimeType").startsWith("audio")) continue
                    val u = f.optString("url")
                    val br = f.optLong("bitrate", 0)
                    // Utamakan m4a (audio/mp4) supaya MediaPlayer semua HP bisa;
                    // opus/webm hanya bila tidak ada m4a.
                    val mp4 = f.optString("mimeType").contains("mp4")
                    val skor = br + if (mp4) 1000000L else 0L
                    if (u.isNotBlank() && skor > bitrateTerbaik) {
                        bitrateTerbaik = skor; terbaik = u
                    }
                }
                if (terbaik != null) return terbaik
                throw IllegalStateException("player $nama: tidak ada format audio")
            } catch (e: Exception) { galat = e }
        }
        throw IllegalStateException("InnerTube gagal: ${galat?.message}")
    }

    // ---------------- Invidious (cadangan) ----------------

    private val instanceCadangan = listOf(
        "https://yt.chocolatemoo53.com", "https://inv.nadeko.net",
        "https://invidious.nerdvpn.de", "https://invidious.f5.si")

    private fun instances(): List<String> {
        return try {
            val arr = JSONArray(getTeks("https://api.invidious.io/instances.json", "PLA Mixer"))
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val info = arr.optJSONArray(i)?.optJSONObject(1) ?: continue
                if (info.optString("type") != "https") continue
                if (!info.optBoolean("api", false)) continue
                val uri = info.optString("uri")
                if (uri.isNotBlank()) out.add(uri.trimEnd('/'))
            }
            (out + instanceCadangan).distinct()
        } catch (e: Exception) { instanceCadangan }
    }

    private fun cariInvidious(query: String): List<Hasil> {
        val q = URLEncoder.encode(query, "UTF-8")
        var galat: Exception? = null
        for (base in instances().take(6)) {
            try {
                val arr = JSONArray(getTeks("$base/api/v1/search?q=$q&type=video", UA_WEB))
                val out = mutableListOf<Hasil>()
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    if (o.optString("type") != "video") continue
                    val id = o.optString("videoId"); if (id.isBlank()) continue
                    out.add(Hasil(id, o.optString("title"), o.optString("author"),
                        o.optLong("lengthSeconds", 0)))
                }
                if (out.isNotEmpty()) return out.take(30)
            } catch (e: Exception) { galat = e }
        }
        throw IllegalStateException("Invidious gagal: ${galat?.message}")
    }

    private fun urlInvidious(videoId: String): String {
        var galat: Exception? = null
        for (base in instances().take(6)) {
            try {
                val o = JSONObject(getTeks("$base/api/v1/videos/$videoId", UA_WEB))
                val formats = o.optJSONArray("adaptiveFormats") ?: continue
                var terbaik: String? = null; var skorTerbaik = -1L
                for (i in 0 until formats.length()) {
                    val f = formats.getJSONObject(i)
                    val tipe = f.optString("type")
                    if (!tipe.startsWith("audio")) continue
                    val u = f.optString("url"); if (u.isBlank()) continue
                    val br = f.optString("bitrate").toLongOrNull() ?: 0L
                    val skor = br + if (tipe.contains("mp4")) 1000000L else 0L
                    if (skor > skorTerbaik) {
                        skorTerbaik = skor
                        // URL googlevideo terikat IP instance; lewatkan proxy instance
                        terbaik = try {
                            val asal = URL(u)
                            URL("https", URL(base).host,
                                asal.path + "?" + (asal.query ?: "")).toString()
                        } catch (e: Exception) { u }
                    }
                }
                if (terbaik != null) return terbaik
            } catch (e: Exception) { galat = e }
        }
        throw IllegalStateException("Invidious gagal: ${galat?.message}")
    }

    // ---------------- HTTP ----------------

    private fun postJson(url: String, body: JSONObject, ua: String,
                         clientId: String, versi: String): JSONObject {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = "POST"
        conn.connectTimeout = 15000; conn.readTimeout = 25000
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("User-Agent", ua)
        conn.setRequestProperty("X-Youtube-Client-Name", clientId)
        conn.setRequestProperty("X-Youtube-Client-Version", versi)
        conn.doOutput = true
        OutputStreamWriter(conn.outputStream, "UTF-8").use { it.write(body.toString()) }
        val kode = conn.responseCode
        val teks = (if (kode in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText() ?: ""
        conn.disconnect()
        if (kode !in 200..299) throw IllegalStateException("HTTP $kode dari YouTube")
        return JSONObject(teks)
    }

    private fun getTeks(url: String, ua: String): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000; conn.readTimeout = 25000
        conn.setRequestProperty("User-Agent", ua)
        val kode = conn.responseCode
        val teks = (if (kode in 200..299) conn.inputStream else conn.errorStream)
            ?.bufferedReader()?.readText() ?: ""
        conn.disconnect()
        if (kode !in 200..299) throw IllegalStateException("HTTP $kode")
        return teks
    }

    private fun parseDurasi(teks: String): Long {
        val bagian = teks.trim().split(":").mapNotNull { it.toLongOrNull() }
        return when (bagian.size) {
            2 -> bagian[0] * 60 + bagian[1]
            3 -> bagian[0] * 3600 + bagian[1] * 60 + bagian[2]
            else -> 0L
        }
    }
}
