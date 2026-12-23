package com.david.jarvis

import android.content.Context
import android.content.Intent

/** Registro de fallos para que David lo comparta si quiere. Solo estados y errores: nada de mensajes, contactos ni lo que se dicta. */
object Report {
    private fun p(c: Context) = c.getSharedPreferences("report", Context.MODE_PRIVATE)

    fun add(c: Context, line: String) {
        val t = java.text.SimpleDateFormat("dd/MM HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        val all = ((p(c).getString("log", "") ?: "").split("\n").filter { it.isNotBlank() } + "$t $line").takeLast(60)
        p(c).edit().putString("log", all.joinToString("\n")).apply()
    }

    fun text(c: Context): String {
        val ver = try { c.packageManager.getPackageInfo(c.packageName, 0).versionName } catch (_: Exception) { "?" }
        val crash = try { java.io.File(c.filesDir, "crash.txt").takeIf { it.exists() }?.readText()?.take(1500) } catch (_: Exception) { null }
        return "REPORTE JARVIS $ver · Android ${android.os.Build.VERSION.RELEASE} · ${android.os.Build.MODEL}\n" +
            "permiso modo banco: ${BankGuard.granted(c)} · accesibilidad de Jarvis activa: ${JarvisAccess.inst != null}\n" +
            (p(c).getString("log", "") ?: "").ifEmpty { "(sin eventos)" } +
            (if (crash != null) "\n--- último cierre ---\n$crash" else "")
    }

    fun share(c: Context) {
        val i = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text(c))
        c.startActivity(Intent.createChooser(i, "Enviar reporte").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
