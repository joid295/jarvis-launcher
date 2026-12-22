package com.david.jarvis

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/** Solo CUENTA avisos pendientes. Nunca lee ni guarda título ni texto. */
class NotifService : NotificationListenerService() {
    companion object {
        @Volatile var inst: NotifService? = null
        fun byPkg(): Map<String, Int> {
            val s = inst ?: return emptyMap()
            return try {
                s.activeNotifications.filter { n: StatusBarNotification ->
                    !n.isOngoing && n.packageName != s.packageName && (n.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0
                }.groupingBy { it.packageName }.eachCount()
            } catch (e: Exception) { emptyMap() }
        }
        fun count(): Int {
            val s = inst ?: return -1
            return try {
                s.activeNotifications.count { n: StatusBarNotification ->
                    !n.isOngoing && n.packageName != s.packageName &&
                        (n.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0
                }
            } catch (e: Exception) { -1 }
        }
    }
    override fun onListenerConnected() { inst = this; BankGuard.start(this) }
    override fun onListenerDisconnected() { inst = null }
}
