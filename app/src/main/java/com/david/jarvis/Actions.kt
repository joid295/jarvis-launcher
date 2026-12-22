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
        return true
    }

    fun autoOn(c: Context) = prefs(c).getBoolean("nocheAuto", false)

    fun setAuto(c: Context, on: Boolean) {
        prefs(c).edit().putBoolean("nocheAuto", on).apply()
        if (on) schedule(c) else cancel(c)
    }

    private fun pi(c: Context) = PendingIntent.getBroadcast(
        c, 23, Intent(c, NocheReceiver::class.java).setPackage(c.packageName),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun schedule(c: Context) {
        val am = c.getSystemService(Context.ALARM_SERVICE) as AlarmManager
        if (!am.canScheduleExactAlarms()) return
        val t = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 23); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(Calendar.DAY_OF_YEAR, 1)
        }
        am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, t.timeInMillis, pi(c))
    }

    fun cancel(c: Context) {
        (c.getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pi(c))
    }
}

class NocheReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Actions.autoOn(c)) { Actions.noche(c); Actions.schedule(c) }
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        if (Actions.autoOn(c)) Actions.schedule(c)
    }
}
