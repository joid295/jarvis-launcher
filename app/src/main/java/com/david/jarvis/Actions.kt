package com.david.jarvis

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.net.Uri
import android.provider.Settings
import java.util.Calendar

/** Acciones nativas de Jarvis (sustituyen macros de MacroDroid). */
object Actions {
    private fun prefs(c: Context) = c.getSharedPreferences("act", Context.MODE_PRIVATE)

    /** Falta algún permiso? Devuelve el nombre o "" si todo listo. */
    fun missing(c: Context): String {
        if (!Settings.System.canWrite(c)) return "write"
        val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (!nm.isNotificationPolicyAccessGranted) return "dnd"
        return ""
    }

    fun openPermission(c: Context, which: String) {
        val i = when (which) {
            "write" -> Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:" + c.packageName))
            "dnd" -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
            else -> Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:" + c.packageName))
        }
        try { c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
    }

    private val NIGHT_KICK_PKGS = listOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.instagram.android")

    /** Android no deja que una app cierre el proceso de otra -lo bloquearon a propósito desde
     *  Android 5-; lo único real que se puede hacer es: si TikTok o Instagram estaban al frente,
     *  mandarte a la pantalla de inicio (como si presionaras Inicio), y de paso pedirle al
     *  sistema que mate su proceso en segundo plano -esto último solo funciona si ya no están al
     *  frente; si siguen abiertas, Android lo ignora sin avisar-. */
    private fun kickOutOfSocialApps(c: Context) {
        try { c.startActivity(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        try {
            val am = c.getSystemService(Context.ACTIVITY_SERVICE) as android.app.ActivityManager
            NIGHT_KICK_PKGS.forEach { am.killBackgroundProcesses(it) }
        } catch (_: Exception) {}
    }

    /** Modo noche: brillo 5%, volumen multimedia 0, No molestar (solo alarmas), y te saca de
     *  TikTok/Instagram si estaban abiertas (ver kickOutOfSocialApps). */
    fun noche(c: Context): Boolean {
        if (missing(c).isNotEmpty()) return false
        val cr = c.contentResolver
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 13)
        (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        prefs(c).edit().putBoolean("night", true).apply()
        kickOutOfSocialApps(c)
        return true
    }

    /** Modo día: brillo automático, volumen multimedia al 40%, sin No molestar. */
    fun dia(c: Context): Boolean {
        if (missing(c).isNotEmpty()) return false
        Settings.System.putInt(c.contentResolver, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC)
        val am = c.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        am.setStreamVolume(AudioManager.STREAM_MUSIC, (am.getStreamMaxVolume(AudioManager.STREAM_MUSIC) * 0.4).toInt(), 0)
        (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
        prefs(c).edit().putBoolean("night", false).apply()
        return true
    }

    fun isNight(c: Context) = prefs(c).getBoolean("night", false)

    fun autoOn(c: Context) = prefs(c).getBoolean("nocheAuto", false)

    fun setAuto(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("nocheAuto", on).putBoolean("autoOff", !on).apply()
        if (on) schedule(c) else cancel(c)
    }

    private fun pi(c: Context, code: Int, cls: Class<*>) = PendingIntent.getBroadcast(
        c, code, Intent(c, cls).setPackage(c.packageName),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun at(hour: Int, min: Int = 0): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, min); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
    }.timeInMillis

    fun schedule(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!am.canScheduleExactAlarms()) return
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at(23), pi(c, 23, NocheReceiver::class.java))
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at(6), pi(c, 6, DiaReceiver::class.java))
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at(23, 30), pi(c, 2330, LateReceiver::class.java))
    }

    fun cancel(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pi(c, 23, NocheReceiver::class.java)); am.cancel(pi(c, 6, DiaReceiver::class.java)); am.cancel(pi(c, 2330, LateReceiver::class.java))
    }

    // ---- recordatorio de agua: cuántos vasos, entre qué horas, repartidos a lo largo del día ----
    fun waterOn(c: Context) = prefs(c).getBoolean("waterOn", false)

    private fun waterRollDay(p: android.content.SharedPreferences) {
        val today = java.text.SimpleDateFormat("yyyyMMdd", java.util.Locale.US).format(java.util.Date())
        if (p.getString("waterDate", "") != today) p.edit().putString("waterDate", today).putInt("waterCount", 0).apply()
    }

    fun waterStatus(c: Context): String {
        val p = prefs(c); waterRollDay(p)
        return org.json.JSONObject()
            .put("on", p.getBoolean("waterOn", false))
            .put("target", p.getInt("waterTarget", 8))
            .put("count", p.getInt("waterCount", 0))
            .put("startH", p.getInt("waterStartH", 8))
            .put("endH", p.getInt("waterEndH", 21))
            .toString()
    }

    fun waterAdd(c: Context, delta: Int) {
        val p = prefs(c); waterRollDay(p)
        val cur = p.getInt("waterCount", 0)
        p.edit().putInt("waterCount", (cur + delta).coerceIn(0, 99)).apply()
    }

    private fun waterPi(c: Context) = PendingIntent.getBroadcast(
        c, 7781, Intent(c, WaterReceiver::class.java).setPackage(c.packageName),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    /** Reparte los recordatorios a lo largo de la ventana [startH,endH): un aviso cada
     *  (duración de la ventana) / (vasos que faltan), entre 30 y 180 minutos. Si ya se cumplió
     *  la hora de fin de hoy, o la meta de hoy, salta directo a mañana a la hora de inicio. */
    private fun nextWaterFire(c: Context): Long {
        val p = prefs(c)
        val target = p.getInt("waterTarget", 8).coerceAtLeast(1)
        val startH = p.getInt("waterStartH", 8).coerceIn(0, 23)
        val endH = p.getInt("waterEndH", 21).coerceIn(startH + 1, 24)
        val windowMin = (endH - startH) * 60
        val intervalMin = (windowMin / target).coerceIn(30, 180)
        val cal = Calendar.getInstance()
        cal.add(Calendar.MINUTE, intervalMin)
        if (cal.get(Calendar.HOUR_OF_DAY) < startH || cal.get(Calendar.HOUR_OF_DAY) >= endH) {
            if (cal.get(Calendar.HOUR_OF_DAY) >= endH) cal.add(Calendar.DAY_OF_YEAR, 1)
            cal.set(Calendar.HOUR_OF_DAY, startH); cal.set(Calendar.MINUTE, 0); cal.set(Calendar.SECOND, 0)
        }
        return cal.timeInMillis
    }

    fun scheduleWater(c: Context): Boolean {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!am.canScheduleExactAlarms()) return false
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, nextWaterFire(c), waterPi(c))
        return true
    }

    fun cancelWater(c: Context) {
        (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(waterPi(c))
    }

    /** true si pudo programarlo (permiso de alarma exacta concedido), false si falta el permiso. */
    fun waterConfig(c: Context, target: Int, startH: Int, endH: Int): Boolean {
        prefs(c).edit()
            .putInt("waterTarget", target.coerceIn(1, 20))
            .putInt("waterStartH", startH.coerceIn(0, 23))
            .putInt("waterEndH", endH.coerceIn(1, 24))
            .putBoolean("waterOn", true)
            .apply()
        return scheduleWater(c)
    }

    fun waterOff(c: Context) {
        prefs(c).edit().putBoolean("waterOn", false).apply()
        cancelWater(c)
    }
}

class NocheReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Actions.autoOn(c)) { Actions.noche(c); Actions.schedule(c) }
    }
}

class DiaReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Actions.autoOn(c)) { Actions.dia(c); Actions.schedule(c) }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Actions.autoOn(c)) Actions.schedule(c)
        if (Actions.waterOn(c)) Actions.scheduleWater(c)
    }
}

/** Recordatorio de tomar agua, repartido dentro de la ventana de horas que David configuró.
 *  No avisa si ya cumplió su meta de hoy, y siempre se reprograma el siguiente aviso a sí mismo. */
class WaterReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (!Actions.waterOn(c)) return
        try {
            val st = org.json.JSONObject(Actions.waterStatus(c))
            val count = st.getInt("count"); val target = st.getInt("target")
            if (count < target) {
                val canNotify = android.os.Build.VERSION.SDK_INT < 33 ||
                    c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") == android.content.pm.PackageManager.PERMISSION_GRANTED
                if (canNotify) {
                    val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
                    nm.createNotificationChannel(android.app.NotificationChannel("jarvis", "Avisos de Jarvis", NotificationManager.IMPORTANCE_DEFAULT))
                    nm.notify(4821, android.app.Notification.Builder(c, "jarvis")
                        .setSmallIcon(android.R.drawable.ic_dialog_info)
                        .setContentTitle("Hora de tomar agua 💧")
                        .setContentText("Llevas $count de $target vasos hoy")
                        .setAutoCancel(true).build())
                }
            }
        } catch (_: Exception) {}
        Actions.scheduleWater(c)
    }
}

/** Tras actualizarse, Jarvis se vuelve a abrir solo (necesita «Mostrar sobre otras apps»). */
class UpdatedReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Settings.canDrawOverlays(c)) {
            try { c.startActivity(Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) {}
        }
    }
}

/** 23:30: si sigues en una app de redes, te avisa una sola vez por noche (solo cuenta uso, no mira contenido). */
class LateReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (!Actions.autoOn(c)) return
        Actions.schedule(c)
        try {
            val social = setOf("com.zhiliaoapp.musically", "com.ss.android.ugc.trill", "com.instagram.android", "com.facebook.katana", "com.google.android.youtube", "com.twitter.android")
            val um = c.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val now = System.currentTimeMillis()
            val ev = um.queryEvents(now - 15 * 60000, now)
            val e = android.app.usage.UsageEvents.Event(); var hit: String? = null
            while (ev.hasNextEvent()) { ev.getNextEvent(e); if (e.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED && e.packageName in social) hit = e.packageName }
            if (hit == null) return
            if (android.os.Build.VERSION.SDK_INT >= 33 && c.checkSelfPermission("android.permission.POST_NOTIFICATIONS") != android.content.pm.PackageManager.PERMISSION_GRANTED) return
            val nm = c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(android.app.NotificationChannel("jarvis", "Avisos de Jarvis", NotificationManager.IMPORTANCE_DEFAULT))
            nm.notify(23, android.app.Notification.Builder(c, "jarvis").setSmallIcon(android.R.drawable.ic_lock_idle_alarm).setContentTitle("Ya son las 23:30").setContentText("Sigues con el teléfono. Mañana te lo agradeces: a dormir.").build())
        } catch (_: Exception) {}
    }
}
