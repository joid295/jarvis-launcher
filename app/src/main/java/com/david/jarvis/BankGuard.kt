package com.david.jarvis

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings

/** Apaga la accesibilidad de Jarvis mientras el banco está abierto y la vuelve a encender al salir. No lee nada de la pantalla del banco. */
object BankGuard {
    private const val SVC = "com.david.jarvis/com.david.jarvis.JarvisAccess"
    private val PKGS = listOf("pichincha")
    private var h: Handler? = null
    @Volatile private var off = false
    private var ctx: Context? = null
    @Volatile private var holdUntil = 0L

    fun isBank(pkg: String?) = pkg != null && PKGS.any { pkg.lowercase().contains(it) }
    fun granted(c: Context) = c.checkSelfPermission("android.permission.WRITE_SECURE_SETTINGS") == PackageManager.PERMISSION_GRANTED

    private fun list(c: Context) = (Settings.Secure.getString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: "").split(":").filter { it.isNotBlank() }

    /** Abre una app. Si es el banco, primero apaga la accesibilidad, avisa cómo quedó y recién abre. */
    fun open(c: Context, i: android.content.Intent, pkg: String) {
        if (!isBank(pkg)) { c.startActivity(i); return }
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        // los toques de la pantalla llegan por un hilo interno: todo esto se hace en el principal
        main.post {
            val msg = try {
                val before = list(c).size
                holdUntil = android.os.SystemClock.elapsedRealtime() + 8000 // no restaurar mientras el banco carga
                bankOpened(c)
                status(c) + " · antes había $before encendida(s)"
            } catch (e: Exception) { "Modo banco falló: " + (e.message ?: e.javaClass.simpleName).take(120) }
            Report.add(c, msg)
            // se guarda para mostrarlo al volver a Jarvis, por si el aviso flotante no se ve
            c.getSharedPreferences("act", Context.MODE_PRIVATE).edit().putString("bankMsg", msg).commit()
            try { android.widget.Toast.makeText(c.applicationContext, msg, android.widget.Toast.LENGTH_LONG).show() } catch (_: Exception) {}
            main.postDelayed({ try { c.startActivity(i) } catch (_: Exception) {} }, 1500)
        }
    }

    /** Lo que de verdad dice Android en este momento. */
    private fun status(c: Context): String {
        if (!granted(c)) return "Modo banco: a Jarvis le falta el permiso"
        val l = list(c)
        return if (l.isEmpty()) "Modo banco: toda la accesibilidad apagada" else "Modo banco: NO pude apagar ${l.size} servicio(s) de accesibilidad"
    }

    /** Llamado cuando se detecta el banco en primer plano. Solo apaga (y luego restaura) si estaba encendida. */
    fun bankOpened(c: Context) {
        ctx = c.applicationContext
        if (!granted(c)) return
        try {
            val all = list(c)
            if (all.isEmpty()) return // nada encendido: no se toca
            // primero se anota lo que había, para devolverlo igual aunque Jarvis muera a medias
            c.getSharedPreferences("act", Context.MODE_PRIVATE).edit().putString("bankSaved", ((if (off) (c.getSharedPreferences("act", Context.MODE_PRIVATE).getString("bankSaved", "") ?: "").split(":") else emptyList()) + all).filter { it.isNotBlank() }.distinct().joinToString(":")).putBoolean("bankOff", true).commit()
            Settings.Secure.putString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, "")
            Settings.Secure.putInt(c.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0)
            off = true
            start(c)
        } catch (_: Exception) {}
    }

    /** «modo normal»: vuelve a encender lo que Jarvis apagó. */
    fun normal(c: Context): String {
        holdUntil = 0L
        if (!off) return "No estaba en modo banco"
        restore(c); return "Modo normal"
    }

    private fun restore(c: Context) {
        if (!granted(c)) return
        try {
            val l = list(c)
            val saved = (c.getSharedPreferences("act", Context.MODE_PRIVATE).getString("bankSaved", SVC) ?: SVC).split(":").filter { it.isNotBlank() }
            Settings.Secure.putString(c.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES, (l + saved).distinct().joinToString(":"))
            Settings.Secure.putInt(c.contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 1)
        } catch (_: Exception) {}
        off = false
        Report.add(c, "modo banco terminado: accesibilidad devuelta")
        c.getSharedPreferences("act", Context.MODE_PRIVATE).edit().putBoolean("bankOff", false).apply()
    }

    /** Si el teléfono se reinició o Jarvis murió con la accesibilidad apagada, la devuelve. */
    fun start(c: Context) {
        ctx = c.applicationContext
        if (c.getSharedPreferences("act", Context.MODE_PRIVATE).getBoolean("bankOff", false)) off = true
        if (h == null) { val t = HandlerThread("bankguard"); t.start(); h = Handler(t.looper) }
        h!!.removeCallbacksAndMessages(null)
        h!!.post(object : Runnable { override fun run() { tick(); h?.postDelayed(this, if (off) 1500 else 20000) } })
    }

    private fun foreground(c: Context): String? {
        return try {
            val um = c.getSystemService(Context.USAGE_STATS_SERVICE) as UsageStatsManager
            val now = System.currentTimeMillis()
            val ev = um.queryEvents(now - 15000, now); val e = UsageEvents.Event(); var last: String? = null
            while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == UsageEvents.Event.ACTIVITY_RESUMED || e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) last = e.packageName }
            last
        } catch (_: Exception) { null }
    }

    private fun tick() {
        val c = ctx ?: return
        if (off) {
            val f = foreground(c)
            // si no hay evento nuevo en 15 s, se asume que sigue la última app; solo se restaura al ver otra app
            if (f != null && !isBank(f) && f != "android" && !f.contains("systemui") && !f.contains("permissioncontroller") && android.os.SystemClock.elapsedRealtime() > holdUntil) restore(c)
        } else {
            val f = foreground(c)
            if (isBank(f)) bankOpened(c)
        }
    }
}
