package com.pla.mixer

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.provider.Settings
import android.service.notification.NotificationListenerService

/**
 * Kontrol sesi media aplikasi lain (putar/jeda/berikutnya/sebelumnya dan
 * volume aplikasi itu), sejauh Android mengizinkan: Android hanya
 * memberi daftar sesi media aktif kepada aplikasi yang diberi pengguna
 * akses notifikasi (Notification Listener). Tanpa izin itu, atau bila
 * aplikasi itu tidak sedang mempunyai sesi media, keadaannya dinyatakan
 * terus terang — tidak ada tombol yang mengaku bekerja.
 *
 * Layanan pendengar notifikasi ini sendiri tidak membaca isi notifikasi
 * apa pun; ia hanya syarat Android agar sesi media boleh dilihat.
 */
class LayananNotifikasi : NotificationListenerService()

object SesiMedia {

    fun aksesDiberikan(ctx: Context): Boolean {
        return try {
            val daftar = Settings.Secure.getString(
                ctx.contentResolver, "enabled_notification_listeners") ?: ""
            daftar.split(":").any {
                it.startsWith(ctx.packageName + "/") || it == ctx.packageName
            }
        } catch (e: Exception) {
            false
        }
    }

    fun bukaPengaturanAkses(ctx: Context) {
        try {
            ctx.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        } catch (e: Exception) { }
    }

    /** Pengendali sesi media aplikasi [paket], atau null bila tidak ada. */
    fun pengendali(ctx: Context, paket: String): MediaController? {
        if (paket.isBlank() || !aksesDiberikan(ctx)) return null
        return try {
            val msm = ctx.getSystemService(Context.MEDIA_SESSION_SERVICE)
                as MediaSessionManager
            val komponen = ComponentName(ctx, LayananNotifikasi::class.java)
            msm.getActiveSessions(komponen).firstOrNull { it.packageName == paket }
        } catch (e: Exception) {
            null
        }
    }

    /** Teks status jujur sesi media satu aplikasi. */
    fun statusJujur(ctx: Context, paket: String, namaAplikasi: String): String {
        val nama = namaAplikasi.ifBlank { "aplikasi ini" }
        if (!aksesDiberikan(ctx)) {
            return "Kontrol sesi media $nama belum bisa: Android mensyaratkan " +
                "akses notifikasi untuk melihat sesi media aplikasi lain. " +
                "Ketuk tombol Beri akses notifikasi, nyalakan PLA Mixer di " +
                "daftar, lalu kembali ke sini. PLA Mixer tidak membaca isi " +
                "notifikasi apa pun."
        }
        val kontrol = pengendali(ctx, paket)
            ?: return "Sesi media $nama tidak ditemukan: aplikasinya belum " +
                "memutar apa pun, atau tidak menyediakan sesi media. " +
                "Putar dulu di $nama, lalu segarkan halaman ini."
        val judul = try {
            kontrol.metadata?.getString(MediaMetadata.METADATA_KEY_TITLE) ?: ""
        } catch (e: Exception) { "" }
        val keadaan = try {
            when (kontrol.playbackState?.state) {
                PlaybackState.STATE_PLAYING -> "sedang memutar"
                PlaybackState.STATE_PAUSED -> "jeda"
                PlaybackState.STATE_BUFFERING -> "memuat"
                else -> "berhenti"
            }
        } catch (e: Exception) { "tidak diketahui" }
        return "Sesi media $nama ditemukan: $keadaan" +
            (if (judul.isNotBlank()) ", judul \"$judul\"" else "") +
            ". Tombol putar, jeda, berikutnya, sebelumnya, dan volume di " +
            "bawah mengontrol $nama langsung."
    }
}
