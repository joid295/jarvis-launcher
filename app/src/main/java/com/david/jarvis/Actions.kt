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

    /** Modo noche: brillo 5%, volumen multimedia 0, No molestar (solo alarmas). */
    fun noche(c: Context): Boolean {
        if (missing(c).isNotEmpty()) return false
        val cr = c.contentResolver
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, 13)
        (c.getSystemService(Context.AUDIO_SERVICE) as AudioManager).setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        (c.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager)
            .setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALARMS)
        prefs(c).edit().putBoolean("night", true).apply()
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

    private fun at(hour: Int): Long = Calendar.getInstance().apply {
        set(Calendar.HOUR_OF_DAY, hour); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
    }.timeInMillis

    fun schedule(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!am.canScheduleExactAlarms()) return
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at(23), pi(c, 23, NocheReceiver::class.java))
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at(6), pi(c, 6, DiaReceiver::class.java))
    }

    fun cancel(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        am.cancel(pi(c, 23, NocheReceiver::class.java)); am.cancel(pi(c, 6, DiaReceiver::class.java))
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
