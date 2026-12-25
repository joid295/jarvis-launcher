package com.david.jarvis

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

/**
 * Cuenta avisos pendientes y, desde dic/2026, también expone su contenido (recent()) en la
 * pantalla de inicio -David pidió explícitamente ver qué dicen los avisos, sabiendo que eso
 * sale a la vista en el panel principal-. Para «responde a…» mira además el NOMBRE del chat en
 * los avisos de WhatsApp. Nada de esto se guarda en disco: se lee al vuelo y se muestra.
 */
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

        /** Los avisos más recientes con su contenido (título + texto), más recientes primero.
         *  David pidió explícitamente ver qué dicen, no solo cuántos son; antes esto se
         *  quedaba solo en la cuenta y la hora. */
        fun recent(limit: Int = 6): List<org.json.JSONObject> {
            val s = inst ?: return emptyList()
            return try {
                s.activeNotifications.filter { n: StatusBarNotification ->
                    !n.isOngoing && n.packageName != s.packageName && (n.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0
                }.sortedByDescending { it.postTime }.take(limit).map { n ->
                    val ex = n.notification.extras
                    val title = ex.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()
                    val text = (ex.getCharSequence(android.app.Notification.EXTRA_TEXT)
                        ?: ex.getCharSequence(android.app.Notification.EXTRA_BIG_TEXT))?.toString().orEmpty()
                    val label = try { s.packageManager.getApplicationLabel(s.packageManager.getApplicationInfo(n.packageName, 0)).toString() } catch (_: Exception) { n.packageName }
                    org.json.JSONObject().put("app", label).put("title", title).put("text", text).put("ms", n.postTime)
                }
            } catch (e: Exception) { emptyList() }
        }

        /** Hace cuánto llegó el aviso más reciente de cada app (solo la hora, nunca el contenido). */
        fun lastTimeByPkg(): Map<String, Long> {
            val s = inst ?: return emptyMap()
            return try {
                s.activeNotifications.filter { n: StatusBarNotification ->
                    !n.isOngoing && n.packageName != s.packageName && (n.notification.flags and android.app.Notification.FLAG_GROUP_SUMMARY) == 0
                }.groupBy { it.packageName }.mapValues { (_, list) -> list.maxOf { it.postTime } }
            } catch (e: Exception) { emptyMap() }
        }
        private fun norm(s: String) = java.text.Normalizer.normalize(s.lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")
        private fun replyAction(n: android.app.Notification) = n.actions?.firstOrNull { a -> a.remoteInputs?.any { it.allowFreeFormInput } == true }

        /** Chats de WhatsApp con aviso pendiente cuyo nombre coincide: (clave del aviso, nombre). null = sin acceso a avisos. */
        fun chats(name: String): List<Pair<String, String>>? {
            val s = inst ?: return null
            val q = norm(name).split(" ").filter { it.length >= 2 && it !in setOf("mi", "la", "el", "al", "de", "del") }
            if (q.isEmpty()) return emptyList()
            return try {
                val all = s.activeNotifications.filter { it.packageName.startsWith("com.whatsapp") && replyAction(it.notification) != null }
                    .map { Pair(it.key, it.notification.extras.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString().orEmpty()) }
                val exact = all.filter { norm(it.second) == q.joinToString(" ") }
                (if (exact.isNotEmpty()) exact else all.filter { c -> val t = norm(c.second).split(" "); q.all { w -> t.any { it.startsWith(w) } } })
                    .distinctBy { it.second }
            } catch (e: Exception) { emptyList() }
        }

        /** Envía [text] con el botón «Responder» del aviso. */
        fun reply(key: String, text: String): Boolean {
            val s = inst ?: return false
            return try {
                val a = s.activeNotifications.firstOrNull { it.key == key }?.let { replyAction(it.notification) } ?: return false
                val inputs = a.remoteInputs ?: return false
                val i = android.content.Intent()
                val b = android.os.Bundle()
                inputs.forEach { b.putCharSequence(it.resultKey, text) }
                android.app.RemoteInput.addResultsToIntent(inputs, i, b)
                a.actionIntent.send(s, 0, i)
                true
            } catch (e: Exception) { false }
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
    override fun onListenerConnected() { inst = this }
    override fun onListenerDisconnected() { inst = null }
}
