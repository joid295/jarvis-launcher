package com.david.jarvis

import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/** Actualizador propio: mira Releases de GitHub, descarga el APK nuevo y lo instala. */
object Updater {
    private const val API = "https://api.github.com/repos/joid295/jarvis-launcher/releases/latest"
    private const val EVERY_MS = 10 * 60 * 1000L
    @Volatile private var busy = false

    private fun prefs(c: Context) = c.getSharedPreferences("upd", Context.MODE_PRIVATE)
    private fun apk(c: Context) = File(c.cacheDir, "update.apk")

    private fun currentCode(c: Context): Long =
        c.packageManager.getPackageInfo(c.packageName, 0).longVersionCode

    private fun onWifi(c: Context): Boolean {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
    }

    @Volatile var pendingConfirm: Intent? = null

    /** "none" | "ready" (descargada, falta instalar) | "perm" (falta permitir instalar) */
    fun state(c: Context): String {
        val pend = prefs(c).getLong("pending", 0)
        if (pend <= currentCode(c) || !apk(c).exists()) return "none"
        return if (c.packageManager.canRequestPackageInstalls()) "ready" else "perm"
    }

    /** Toque del usuario en «ACTUALIZACIÓN LISTA». */
    fun installNow(act: Activity) {
        if (!act.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(act, "Activa «Permitir de esta fuente» para Jarvis y vuelve", Toast.LENGTH_LONG).show()
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            return
        }
        installIfReady(act)
    }

    /** Llamar en onResume (primer plano). Descarga si hay versión nueva. */
    fun check(act: Activity, force: Boolean = false, onChange: () -> Unit = {}) {
        val p = prefs(act)
        val pending = p.getLong("pending", 0)
        if (pending in 1..currentCode(act)) { apk(act).delete(); p.edit().remove("pending").apply() }
        if (busy || (!force && System.currentTimeMillis() - p.getLong("last", 0) < EVERY_MS)) return
        if (!onWifi(act)) { if (force) act.runOnUiThread { Toast.makeText(act, "Necesito wifi para buscar actualizaciones", Toast.LENGTH_SHORT).show() }; return }
        busy = true
        Thread {
            try {
                val j = JSONObject(get(API))
                val tag = j.getString("tag_name")               // v0.1.N
                val code = 100L + (tag.substringAfterLast('.').toLongOrNull() ?: 0L)
                p.edit().putLong("last", System.currentTimeMillis()).apply()
                if (force && code <= currentCode(act)) act.runOnUiThread { Toast.makeText(act, "Jarvis está al día (" + tag + ")", Toast.LENGTH_SHORT).show() }
                if (code > currentCode(act) && p.getLong("pending", 0) != code) {
                    val assets = j.getJSONArray("assets")
                    var url: String? = null
                    for (i in 0 until assets.length()) {
                        val a = assets.getJSONObject(i)
                        if (a.getString("name").endsWith(".apk")) { url = a.getString("browser_download_url"); break }
                    }
                    if (url != null && download(url, apk(act))) {
                        p.edit().putLong("pending", code).apply()
                        act.runOnUiThread { onChange() }
                    }
                }
            } catch (_: Exception) {
            } finally { busy = false }
        }.start()
    }

    /** Llamar en onStop (la app ya no está al frente): instala lo descargado. */
    fun installIfReady(c: Context) {
        val f = apk(c)
        if (prefs(c).getLong("pending", 0) <= currentCode(c)) return
        if (!f.exists() || f.length() < 500_000 || !c.packageManager.canRequestPackageInstalls()) return
        try {
            val pi = c.packageManager.packageInstaller
            val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
            params.setAppPackageName(c.packageName)
            if (Build.VERSION.SDK_INT >= 31) params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            val id = pi.createSession(params)
            pi.openSession(id).use { s ->
                f.inputStream().use { i -> s.openWrite("jarvis", 0, f.length()).use { o -> i.copyTo(o); s.fsync(o) } }
                val intent = Intent(c, UpdateReceiver::class.java).setPackage(c.packageName)
                val pend = PendingIntent.getBroadcast(c, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
                s.commit(pend.intentSender)
            }
        } catch (_: Exception) {}
    }

    private fun get(u: String): String {
        val h = URL(u).openConnection() as HttpURLConnection
        h.connectTimeout = 15000; h.readTimeout = 20000
        h.setRequestProperty("Accept", "application/vnd.github+json")
        return h.inputStream.bufferedReader().use { it.readText() }
    }

    private fun download(u: String, to: File): Boolean {
        val h = URL(u).openConnection() as HttpURLConnection
        h.connectTimeout = 15000; h.readTimeout = 60000; h.instanceFollowRedirects = true
        val tmp = File(to.path + ".part")
        h.inputStream.use { i -> tmp.outputStream().use { o -> i.copyTo(o) } }
        val head = tmp.inputStream().use { val b = ByteArray(2); it.read(b); b }
        if (tmp.length() < 500_000 || head[0] != 'P'.code.toByte() || head[1] != 'K'.code.toByte()) { tmp.delete(); return false }
        to.delete(); return tmp.renameTo(to)
    }
}

class UpdateReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1) == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            @Suppress("DEPRECATION")
            val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
            confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (MainActivity.visible) {
                try { c.startActivity(confirm) } catch (_: Exception) { Updater.pendingConfirm = confirm }
            } else {
                // Android no deja abrir pantallas desde segundo plano: se muestra al volver a Jarvis.
                Updater.pendingConfirm = confirm
            }
        }
    }
}
