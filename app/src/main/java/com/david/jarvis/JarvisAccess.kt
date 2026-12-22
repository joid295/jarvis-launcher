package com.david.jarvis

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Path
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/** Manos de Jarvis: acciones globales y toques por voz. No guarda ni envía nada de lo que ve. */
class JarvisAccess : AccessibilityService() {
    companion object { @Volatile var inst: JarvisAccess? = null }

    override fun onServiceConnected() { inst = this; BankGuard.start(this) }
    override fun onUnbind(intent: Intent?): Boolean { inst = null; return super.onUnbind(intent) }
    override fun onAccessibilityEvent(e: AccessibilityEvent?) { if (e != null && BankGuard.isBank(e.packageName?.toString())) BankGuard.bankOpened(this) }
    override fun onInterrupt() {}

    fun act(a: Int) = performGlobalAction(a)

    private fun norm(s: CharSequence?) = java.text.Normalizer.normalize((s ?: "").toString().lowercase(), java.text.Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "")

    /** Toca el botón o texto visible cuyo nombre contenga [t]. */
    fun clickText(t: String): Boolean {
        val root = rootInActiveWindow ?: return false
        val want = norm(t).trim()
        val hits = ArrayList<AccessibilityNodeInfo>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null) return
            if (norm(n.text).contains(want) || norm(n.contentDescription).contains(want) || norm(n.viewIdResourceName).contains(want)) hits.add(n)
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        for (h in hits) {
            var n: AccessibilityNodeInfo? = h
            while (n != null && !n.isClickable) n = n.parent
            if (n != null && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true
        }
        return false
    }

    /** Prueba varios nombres hasta que uno se pueda tocar. */
    fun clickAny(vararg names: String): Boolean = names.any { clickText(it) }

    /** Escribe [text] en el campo que tenga el foco (o el primer campo editable). Solo pone lo que tú dictas. */
    fun typeText(text: String): Boolean {
        val root = rootInActiveWindow ?: return false
        var target: AccessibilityNodeInfo? = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?.takeIf { it.isEditable }
        if (target == null) {
            fun walk(n: AccessibilityNodeInfo?) { if (n == null || target != null) return; if (n.isEditable) { target = n; return }; for (i in 0 until n.childCount) walk(n.getChild(i)) }
            walk(root)
        }
        val t = target ?: return false
        t.performAction(AccessibilityNodeInfo.ACTION_FOCUS)
        val b = android.os.Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return t.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b)
    }

    /** Nombres de los botones visibles (solo etiquetas de botones, no el contenido de chats). Sirve para afinar. */
    fun buttonLabels(): List<String> {
        val root = rootInActiveWindow ?: return emptyList()
        val out = LinkedHashSet<String>()
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || out.size >= 14) return
            if (n.isClickable && !n.isEditable) {
                val d = n.contentDescription?.toString()?.trim().orEmpty()
                val id = n.viewIdResourceName?.substringAfter(":id/").orEmpty()
                val l = if (d.isNotEmpty() && d.length <= 24) d else if (id.isNotEmpty()) id else ""
                if (l.isNotEmpty()) out.add(l)
            }
            for (i in 0 until n.childCount) walk(n.getChild(i))
        }
        walk(root)
        return out.toList()
    }

    fun tap(xf: Float, yf: Float) {
        val m = resources.displayMetrics
        val p = Path().apply { moveTo(m.widthPixels * xf, m.heightPixels * yf) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 60)).build(), null, null)
    }

    fun swipe(down: Boolean) {
        val m = resources.displayMetrics; val x = m.widthPixels / 2f
        val a = m.heightPixels * (if (down) 0.7f else 0.3f); val b = m.heightPixels * (if (down) 0.3f else 0.7f)
        val p = Path().apply { moveTo(x, a); lineTo(x, b) }
        dispatchGesture(GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(p, 0, 350)).build(), null, null)
    }
}
